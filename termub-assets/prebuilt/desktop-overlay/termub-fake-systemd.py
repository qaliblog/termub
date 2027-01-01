#!/usr/bin/env python3
# termub-fake-systemd.py - minimal systemd *user* manager for the TermUB guest.
#
# Lomiri in Staged/Windowed usage mode only shows applications it knows about
# through lomiri-app-launch (LAL), and LAL discovers/starts apps by talking to a
# systemd user manager on the session bus (org.freedesktop.systemd1).  The proot
# guest has no systemd, so this daemon implements the small subset of the
# systemd D-Bus API LAL uses: Manager.Subscribe/ListUnits/GetUnit/LoadUnit/
# StartUnit/StopUnit/ResetFailedUnit/StartTransientUnit, the transient units it
# creates (with Unit and Service properties), cgroup PID files under
# LOMIRI_APP_LAUNCH_SYSTEMD_CGROUP_ROOT and lifecycle signals.

import json
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import time

import dbus
import dbus.mainloop.glib
import dbus.service
from gi.repository import GLib, Gio

BUS_NAME = "org.freedesktop.systemd1"
MANAGER_PATH = "/org/freedesktop/systemd1"
MANAGER_IFACE = "org.freedesktop.systemd1.Manager"
UNIT_IFACE = "org.freedesktop.systemd1.Unit"
SERVICE_IFACE = "org.freedesktop.systemd1.Service"
PROPS_IFACE = dbus.PROPERTIES_IFACE

RUNTIME_DIR = os.environ.get("XDG_RUNTIME_DIR", "/run/termub/runtime")
LOG_PATH = os.path.join(RUNTIME_DIR, "fake-systemd.log")
WAYLAND_HINT = os.path.join(RUNTIME_DIR, "termub-lomiri-wayland")
# TermUB Parallel Execution Manager (guest daemon in the same PRoot). App
# launches are delegated to it when its socket is available; when TPEM is not
# running (or disabled) the code below falls back to spawning directly, so the
# desktop keeps working exactly as before.
TPEM_SOCKET = os.environ.get("TERMUB_TPEM_SOCKET", os.path.join(RUNTIME_DIR, "tpem.sock"))
TPEM_ENABLED = os.environ.get("TERMUB_TPEM", "1") not in ("0", "false", "no", "off")
TPEM_EXIT_PREFIX = "tpem-exit-"
CGROUP_ROOT = os.environ.get(
    "LOMIRI_APP_LAUNCH_SYSTEMD_CGROUP_ROOT", "/run/termub/cgroup"
)
# The Android host publishes the sidebar/launcher visibility here ("0" hidden,
# "1" visible). It lives directly in the shared /run/termub directory, next to
# the framebuffer and the other host/guest control files.
SIDEBAR_STATE = os.path.join(os.path.dirname(RUNTIME_DIR), "sidebar-visible")
# Mirrors what the session script last applied, so the next session can skip the
# gsettings spawn when the wanted state did not change.
SIDEBAR_CACHE = os.path.join(
    os.environ.get("HOME", "/root"), ".config", "termub", "sidebar-autohide"
)

_log_file = None


def log(msg):
    global _log_file
    now = time.time()
    line = "[%s.%03d] %s" % (
        time.strftime("%H:%M:%S", time.localtime(now)),
        int((now * 1000) % 1000),
        msg,
    )
    try:
        if _log_file is None:
            _log_file = open(LOG_PATH, "a", buffering=1)
        _log_file.write(line + "\n")
        _log_file.flush()
    except Exception:
        pass


def tpem_request(req, timeout=1.5):
    """Send one newline-delimited JSON request to TPEM; None when unavailable."""
    if not TPEM_ENABLED:
        return None
    sock = None
    try:
        sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        sock.settimeout(timeout)
        sock.connect(TPEM_SOCKET)
        sock.sendall((json.dumps(req, separators=(",", ":")) + "\n").encode("utf-8"))
        buf = b""
        while b"\n" not in buf:
            chunk = sock.recv(65536)
            if not chunk:
                break
            buf += chunk
        if b"\n" in buf:
            return json.loads(buf.split(b"\n", 1)[0].decode("utf-8", "replace"))
    except Exception:
        return None
    finally:
        if sock is not None:
            try:
                sock.close()
            except Exception:
                pass
    return None


class TpemProcess(object):
    """Popen-compatible view of a process started by TPEM.

    TPEM is the parent and the only reaper of spawned apps, so poll() observes
    the exit marker TPEM writes instead of waitpid() (which would raise
    ECHILD here). It keeps the same .pid/.poll()/.terminate()/.kill() surface
    the unit lifecycle code already uses.
    """

    def __init__(self, pid, exit_marker=""):
        self.pid = int(pid)
        self.returncode = None
        self._exit_marker = exit_marker or os.path.join(
            RUNTIME_DIR, TPEM_EXIT_PREFIX + str(pid)
        )
        self._missing_polls = 0

    def poll(self):
        if self.returncode is not None:
            return self.returncode
        try:
            with open(self._exit_marker) as f:
                raw = f.read().strip()
            if raw:
                self.returncode = int(raw)
                return self.returncode
        except (OSError, ValueError):
            pass
        if not os.path.exists("/proc/%d" % self.pid):
            # TPEM writes the marker right after reaping; allow one poll cycle
            # for that race, then report a generic success instead of leaving
            # the unit stuck in "active" forever.
            self._missing_polls += 1
            if self._missing_polls >= 2:
                self.returncode = 0
                return 0
        else:
            self._missing_polls = 0
        return None

    def terminate(self):
        try:
            os.kill(self.pid, signal.SIGTERM)
        except OSError:
            pass

    def kill(self):
        try:
            os.kill(self.pid, signal.SIGKILL)
        except OSError:
            pass


_sidebar_state = {"last_hidden": None, "settings": None, "monitor": None}


def _write_sidebar_cache(hidden):
    try:
        os.makedirs(os.path.dirname(SIDEBAR_CACHE), exist_ok=True)
        with open(SIDEBAR_CACHE, "w") as f:
            f.write("true\n" if hidden else "false\n")
    except OSError:
        pass


def _read_sidebar_visible():
    """Return True/False from the control file, or None when it is absent/unusable."""
    try:
        with open(SIDEBAR_STATE) as f:
            raw = f.read().strip().lower()
    except OSError:
        return None
    if raw in ("1", "true", "yes", "on", "visible"):
        return True
    if raw in ("0", "false", "no", "off", "hidden"):
        return False
    return None


def apply_sidebar_state(initial=False):
    """Mirror the host control file into com.lomiri.Shell autohide-launcher.

    autohide-launcher=true means the launcher is hidden (lockedByUser false in
    Shell.qml); false means it is locked visible. A missing/invalid file is left
    alone so the session script's startup value (TERMUB_SIDEBAR_VISIBLE, default
    hidden) stays in effect until the host writes a definite state.
    """
    visible = _read_sidebar_visible()
    if visible is None:
        if initial:
            log("sidebar control file %s missing; keeping startup launcher state" % SIDEBAR_STATE)
        return False
    hidden = not visible
    if _sidebar_state["last_hidden"] == hidden:
        return False
    try:
        if _sidebar_state["settings"] is None:
            _sidebar_state["settings"] = Gio.Settings.new("com.lomiri.Shell")
        _sidebar_state["settings"].set_boolean("autohide-launcher", hidden)
        _sidebar_state["last_hidden"] = hidden
        _write_sidebar_cache(hidden)
        log("sidebar %s (autohide-launcher=%s)" % ("visible" if visible else "hidden", hidden))
    except Exception as exc:
        log("sidebar GSettings update failed (%s); using gsettings fallback" % exc)
        try:
            subprocess.Popen(
                ["gsettings", "set", "com.lomiri.Shell", "autohide-launcher",
                 "true" if hidden else "false"],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
            _sidebar_state["last_hidden"] = hidden
            _write_sidebar_cache(hidden)
        except Exception as exc2:
            log("sidebar gsettings fallback failed: %s" % exc2)
    return False


def _sidebar_poll():
    apply_sidebar_state()
    return True


def setup_sidebar_watcher():
    apply_sidebar_state(initial=True)
    try:
        control_file = Gio.File.new_for_path(SIDEBAR_STATE)
        monitor = control_file.monitor_file(Gio.FileMonitorFlags.NONE, None)
        def _on_changed(_monitor, _file, _other, _event_type):
            GLib.idle_add(apply_sidebar_state)
            return False
        monitor.connect("changed", _on_changed)
        _sidebar_state["monitor"] = monitor
    except Exception as exc:
        log("sidebar file monitor unavailable (%s); polling" % exc)
    # Cheap safety net for filesystems/event queues that drop the watch event.
    GLib.timeout_add(1000, _sidebar_poll)


def esc_path(name):
    """systemd-style escaping: keep [A-Za-z0-9], encode everything else."""
    out = []
    for ch in name:
        if ch.isalnum():
            out.append(ch)
        else:
            out.append("_%02x" % ord(ch))
    return "".join(out) or "_"


def lomiri_wayland_socket():
    """Pick the Wayland socket of Lomiri's own Mir server (not the outer one)."""
    try:
        with open(WAYLAND_HINT) as f:
            name = f.read().strip()
        if name:
            return name
    except OSError:
        pass
    try:
        names = sorted(
            n
            for n in os.listdir(RUNTIME_DIR)
            if n.startswith("wayland-") and not n.endswith(".lock")
        )
    except OSError:
        names = []
    # outer Mir server owns wayland-0; Lomiri's socket takes the next name.
    for n in names:
        if n != "wayland-0":
            return n
    if names:
        return names[0]
    return "wayland-1"


def normalize_exec(exec_start):
    """Return argv for ExecStart, stripping the AppArmor aa-exec wrapper."""
    path, argv = exec_start[0], list(exec_start[1])
    if not argv:
        argv = [path]
    base = os.path.basename(argv[0])
    if base == "aa-exec" or os.path.basename(path) == "aa-exec":
        rest = argv[1:]
        # aa-exec [-p profile] [-P profile] [--] command...
        i = 0
        while i < len(rest):
            if rest[i] in ("-p", "-P", "-n", "-f"):
                i += 2
                continue
            if rest[i] == "--":
                i += 1
                break
            if rest[i].startswith("-"):
                i += 1
                continue
            break
        if i < len(rest):
            argv = rest[i:]
            path = argv[0]
    exe = path if os.path.isabs(path) else (shutil.which(path) or path)
    if not os.path.exists(exe):
        found = shutil.which(argv[0])
        if found:
            exe = found
    return [exe] + argv[1:]


class UnitObject(dbus.service.Object):
    def __init__(self, bus, path, manager, name):
        super().__init__(bus, path)
        self.manager = manager
        self.name = name
        self.path = path
        self.description = name
        self.active_state = "inactive"
        self.sub_state = "dead"
        self.result = ""
        self.main_pid = 0
        self.control_group = ""
        self.exec_start = []
        self.environment = []
        self.working_directory = ""
        self.unit_type = "simple"
        self.following = ""
        self.removed = False
        self.proc = None

    # ---- properties -------------------------------------------------------
    def unit_props(self):
        return {
            "Id": dbus.String(self.name),
            "Names": dbus.Array([dbus.String(self.name)], signature="s"),
            "LoadState": dbus.String("loaded"),
            "ActiveState": dbus.String(self.active_state),
            "SubState": dbus.String(self.sub_state),
            "Description": dbus.String(self.description),
            "Following": dbus.String(self.following),
            "FragmentPath": dbus.String(""),
            "UnitFileState": dbus.String(""),
        }

    def service_props(self):
        return {
            "MainPID": dbus.UInt32(self.main_pid),
            "ControlGroup": dbus.String(self.control_group),
            "Result": dbus.String(self.result),
            "ExecStart": dbus.Array(
                [
                    dbus.Struct(
                        (
                            dbus.String(es[0]),
                            dbus.Array([dbus.String(a) for a in es[1]], signature="s"),
                            dbus.Boolean(es[2]),
                        ),
                        signature="sasb",
                    )
                    for es in self.exec_start
                ],
                signature="(sasb)",
            ),
            "Environment": dbus.Array(
                [dbus.String(e) for e in self.environment], signature="s"
            ),
            "Type": dbus.String(self.unit_type),
            "WorkingDirectory": dbus.String(self.working_directory),
            "RemainAfterExit": dbus.Boolean(False),
        }

    def all_props(self, iface=None):
        if iface == UNIT_IFACE:
            return self.unit_props()
        if iface == SERVICE_IFACE:
            return self.service_props()
        d = {}
        d.update(self.unit_props())
        d.update(self.service_props())
        return d

    def get_prop(self, iface, prop):
        props = self.all_props(iface)
        if prop in props:
            return props[prop]
        raise dbus.exceptions.DBusException(
            "Unknown property %s on %s" % (prop, iface),
            name="org.freedesktop.DBus.Error.InvalidArgs",
        )

    @dbus.service.method(PROPS_IFACE, in_signature="ss", out_signature="v")
    def Get(self, iface, prop):
        return self.get_prop(str(iface), str(prop))

    @dbus.service.method(PROPS_IFACE, in_signature="s", out_signature="a{sv}")
    def GetAll(self, iface):
        return dbus.Dictionary(
            {dbus.String(k): v for k, v in self.all_props(str(iface)).items()},
            signature="sv",
        )

    @dbus.service.method(PROPS_IFACE, in_signature="ssv", out_signature="")
    def Set(self, iface, prop, value):
        raise dbus.exceptions.DBusException(
            "Property %s is read-only" % prop,
            name="org.freedesktop.DBus.Error.PropertyReadOnly",
        )

    @dbus.service.signal(PROPS_IFACE, signature="sa{sv}as")
    def PropertiesChanged(self, iface, changed, invalidated):
        pass

    def emit_props_changed(self, iface, changed):
        self.PropertiesChanged(
            dbus.String(iface),
            dbus.Dictionary(
                {dbus.String(k): v for k, v in changed.items()}, signature="sv"
            ),
            dbus.Array([], signature="s"),
        )


class Manager(dbus.service.Object):
    def __init__(self, bus):
        super().__init__(bus, MANAGER_PATH)
        self.bus = bus
        self.units = {}
        self.jobs = {}
        self.next_job = 1

    # ---- signals ----------------------------------------------------------
    @dbus.service.signal(MANAGER_IFACE, signature="b")
    def Reloading(self, active):
        pass

    @dbus.service.signal(MANAGER_IFACE, signature="so")
    def UnitNew(self, name, path):
        pass

    @dbus.service.signal(MANAGER_IFACE, signature="so")
    def UnitRemoved(self, name, path):
        pass

    @dbus.service.signal(MANAGER_IFACE, signature="uos")
    def JobNew(self, job_id, job_path, unit_name):
        pass

    @dbus.service.signal(MANAGER_IFACE, signature="uoss")
    def JobRemoved(self, job_id, job_path, unit_name, result):
        pass

    # ---- helpers ----------------------------------------------------------
    def _err(self, name, msg):
        raise dbus.exceptions.DBusException(msg, name=name)

    def _unit_tuple(self, unit):
        return (
            dbus.String(unit.name),
            dbus.String(unit.description),
            dbus.String("loaded"),
            dbus.String(unit.active_state),
            dbus.String(unit.sub_state),
            dbus.String(unit.following),
            dbus.ObjectPath(unit.path),
            dbus.UInt32(0),
            dbus.String(""),
            dbus.ObjectPath("/"),
        )

    def _new_job(self, unit_name):
        jid = self.next_job
        self.next_job += 1
        jpath = "/org/freedesktop/systemd1/job/%d" % jid
        self.JobNew(dbus.UInt32(jid), dbus.ObjectPath(jpath), dbus.String(unit_name))
        return jid, jpath

    def _finish_job(self, jid, jpath, unit_name, result="done"):
        self.JobRemoved(
            dbus.UInt32(jid),
            dbus.ObjectPath(jpath),
            dbus.String(unit_name),
            dbus.String(result),
        )

    # ---- Manager API ------------------------------------------------------
    @dbus.service.method(MANAGER_IFACE, in_signature="", out_signature="")
    def Subscribe(self):
        log("Subscribe()")
        return None

    @dbus.service.method(MANAGER_IFACE, in_signature="", out_signature="a(ssssssouso)")
    def ListUnits(self):
        log("ListUnits() -> %d units" % len(self.units))
        return dbus.Array(
            [self._unit_tuple(u) for u in self.units.values()],
            signature="(ssssssouso)",
        )

    @dbus.service.method(MANAGER_IFACE, in_signature="s", out_signature="o")
    def GetUnit(self, name):
        name = str(name)
        unit = self.units.get(name)
        log("GetUnit(%s) -> %s" % (name, unit.path if unit else "NoSuchUnit"))
        if unit is None:
            self._err(
                "org.freedesktop.systemd1.NoSuchUnit",
                "Unit %s not loaded." % name,
            )
        return dbus.ObjectPath(unit.path)

    @dbus.service.method(MANAGER_IFACE, in_signature="s", out_signature="o")
    def LoadUnit(self, name):
        return self.GetUnit(name)

    @dbus.service.method(MANAGER_IFACE, in_signature="ss", out_signature="o")
    def StartUnit(self, name, mode):
        name = str(name)
        unit = self.units.get(name)
        if unit is None:
            self._err(
                "org.freedesktop.systemd1.NoSuchUnit",
                "Unit %s not loaded." % name,
            )
        log("StartUnit(%s, %s)" % (name, str(mode)))
        jid, jpath = self._new_job(name)
        GLib.idle_add(self._complete_noop_job, jid, jpath, name)
        return dbus.ObjectPath(jpath)

    @dbus.service.method(MANAGER_IFACE, in_signature="ss", out_signature="o")
    def StopUnit(self, name, mode):
        name = str(name)
        unit = self.units.get(name)
        if unit is None:
            self._err(
                "org.freedesktop.systemd1.NoSuchUnit",
                "Unit %s not loaded." % name,
            )
        log("StopUnit(%s, %s) main_pid=%d" % (name, str(mode), unit.main_pid))
        jid, jpath = self._new_job(name)
        GLib.idle_add(self._do_stop, unit, jid, jpath)
        return dbus.ObjectPath(jpath)

    @dbus.service.method(MANAGER_IFACE, in_signature="s", out_signature="")
    def ResetFailedUnit(self, name):
        name = str(name)
        log("ResetFailedUnit(%s)" % name)
        unit = self.units.get(name)
        if unit is not None and unit.active_state == "failed":
            unit.active_state = "inactive"
            unit.sub_state = "dead"
            unit.result = ""
            unit.emit_props_changed(
                UNIT_IFACE,
                {
                    "ActiveState": dbus.String("inactive"),
                    "SubState": dbus.String("dead"),
                },
            )
        return None

    @dbus.service.method(MANAGER_IFACE, in_signature="ssa(sv)a(sa(sv))",
                         out_signature="o")
    def StartTransientUnit(self, name, mode, properties, aux):
        name = str(name)
        if name in self.units:
            log("StartTransientUnit(%s) -> UnitExists" % name)
            self._err(
                "org.freedesktop.systemd1.UnitExists",
                "Unit %s already exists." % name,
            )
        props = {}
        for item in properties:
            key = str(item[0])
            val = item[1]
            props[key] = val
            try:
                log("  prop %s = %r (type %s)" % (key, val, type(val).__name__))
            except Exception:
                pass
        log("StartTransientUnit(%s, mode=%s)" % (name, str(mode)))

        upath = "/org/freedesktop/systemd1/unit/" + esc_path(name)
        unit = UnitObject(self.bus, upath, self, name)
        unit.description = str(props.get("Description", name))
        if "WorkingDirectory" in props:
            unit.working_directory = str(props["WorkingDirectory"])
        if "Type" in props:
            unit.unit_type = str(props["Type"])
        if "Environment" in props:
            try:
                unit.environment = [str(e) for e in props["Environment"]]
            except Exception:
                unit.environment = []
        if "ExecStart" in props:
            try:
                for es in props["ExecStart"]:
                    path = str(es[0])
                    argv = [str(a) for a in es[1]]
                    ignore = bool(es[2])
                    unit.exec_start.append((path, argv, ignore))
            except Exception as exc:
                log("  WARNING: failed to parse ExecStart: %s" % exc)
        if not unit.exec_start:
            log("  ERROR: no ExecStart property; cannot spawn %s" % name)
        unit.active_state = "activating"
        unit.sub_state = "start"
        unit.result = ""
        unit.control_group = "/lal/" + esc_path(name)
        self.units[name] = unit

        jid, jpath = self._new_job(name)
        GLib.idle_add(self._start_unit, unit, jid, jpath)
        return dbus.ObjectPath(jpath)

    # ---- lifecycle --------------------------------------------------------
    def _complete_noop_job(self, jid, jpath, name):
        self._finish_job(jid, jpath, name)
        return False

    def _write_cgroup_pid(self, unit, pid):
        cg_dir = os.path.join(CGROUP_ROOT, unit.control_group.lstrip("/"))
        try:
            os.makedirs(cg_dir, exist_ok=True)
            for fname in ("tasks", "cgroup.procs"):
                with open(os.path.join(cg_dir, fname), "w") as f:
                    f.write("%d\n" % pid)
            log("wrote cgroup pid %d to %s" % (pid, cg_dir))
        except Exception as exc:
            log("ERROR writing cgroup pid files under %s: %s" % (cg_dir, exc))

    def _has_live_unit(self):
        for u in self.units.values():
            if u.main_pid and u.active_state in ("active", "activating"):
                return True
        return False

    def _tpem_spawn(self, unit, argv, env, cwd, logpath):
        """Ask TPEM (same persistent PRoot) to start the unit.

        Returns a TpemProcess, or None when TPEM is disabled/absent so the
        caller can fall back to spawning directly. TPEM deduplicates relaunches
        of an app that is still alive and bounds concurrent spawns, so the
        desktop never pays for a second copy of a running application.
        """
        if not TPEM_ENABLED:
            return None
        app_id = env.get("APP_ID", "") or re.sub(r"@.*$", "", unit.name)
        req = {
            "op": "launch",
            "unit": unit.name,
            "app_id": app_id,
            "argv": argv,
            "cwd": cwd or "",
            "log": logpath,
            "priority": "interactive",
            "env": ["%s=%s" % (k, v) for k, v in env.items()],
        }
        for _attempt in range(40):
            resp = tpem_request(req, timeout=3.0)
            if resp is None:
                return None
            if resp.get("ok") and resp.get("pid"):
                if resp.get("state") == "dedup":
                    log("  TPEM: %s is already running (pid %s)" % (unit.name, resp["pid"]))
                else:
                    log("  TPEM: spawned %s pid=%s spawn_ms=%s queue_ms=%s" % (
                        unit.name, resp.get("pid"), resp.get("spawn_ms"), resp.get("queue_ms")))
                return TpemProcess(int(resp["pid"]), str(resp.get("exit_marker", "")))
            if resp.get("ok") and resp.get("state") == "queued":
                # Another instance of this app is being spawned right now.
                time.sleep(0.05)
                continue
            log("  TPEM could not start %s: %r" % (unit.name, resp.get("error", resp)))
            return None
        return None

    def _start_unit(self, unit, jid, jpath):
        if unit.removed:
            self._finish_job(jid, jpath, unit.name, "failed")
            return False
        argv = []
        if unit.exec_start:
            try:
                argv = normalize_exec(unit.exec_start[0])
            except Exception as exc:
                log("ERROR normalising ExecStart: %s" % exc)
        log("starting %s argv=%r" % (unit.name, argv))
        if not argv:
            unit.active_state = "failed"
            unit.sub_state = "failed"
            unit.result = "exec-failed"
            unit.emit_props_changed(
                SERVICE_IFACE, {"Result": dbus.String("exec-failed")}
            )
            self._finish_job(jid, jpath, unit.name, "failed")
            return False

        env = dict(os.environ)
        env.pop("LD_PRELOAD", None)
        # sensible defaults for a Qt Wayland client inside the guest
        env.setdefault("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
        env["XDG_RUNTIME_DIR"] = RUNTIME_DIR
        env["QT_QPA_PLATFORM"] = "wayland"
        env["QSG_RENDER_LOOP"] = "basic"
        env["QT_ENABLE_HIGHDPI_SCALING"] = "0"
        env["GRID_UNIT_PX"] = "12"
        # App QML uses Lomiri toolkit icons (Icon { name: ... }) through the
        # image://theme provider. Without a theme hint the provider asks Qt's
        # default Adwaita theme, which lacks most Suru action icons; every miss
        # triggers a slow icon-theme directory scan on the proot filesystem.
        env["UITK_ICON_THEME"] = "suru"
        # Writable QML sources are not cached by default, so every launch used to
        # recompile the app's QML (and Lomiri's shared components) from scratch.
        # Share the shell's warm disk cache so later launches load compiled units.
        env["QML_FORCE_DISK_CACHE"] = "1"
        env["QML_DISK_CACHE_PATH"] = "/root/.cache/qmlcache"
        env.setdefault("TERM", "xterm-256color")
        env.setdefault("SHELL", "/bin/bash")
        env.setdefault("LANG", "en_US.UTF-8")
        for entry in unit.environment:
            if "=" in entry:
                k, v = entry.split("=", 1)
                env[k] = v
            else:
                env[entry] = ""
        # Capture application selections for the Android clipboard bridge (QtMir
        # only sends selection events to the focused client).
        clipboard_shim = "/usr/local/lib/termub-clipboard-shim.so"
        if os.path.exists(clipboard_shim):
            existing_preload = env.get("LD_PRELOAD", "")
            if clipboard_shim not in existing_preload.split(":"):
                env["LD_PRELOAD"] = clipboard_shim + ((":" + existing_preload) if existing_preload else "")
        wl = lomiri_wayland_socket()
        env["WAYLAND_DISPLAY"] = wl
        env["QT_QPA_PLATFORM"] = "wayland"
        log("  env WAYLAND_DISPLAY=%s APP_ID=%s" % (wl, env.get("APP_ID", "")))

        logpath = os.path.join(RUNTIME_DIR, "app-%s.log" % esc_path(unit.name))
        cwd = unit.working_directory or None
        if cwd and not os.path.isdir(cwd):
            log("  working directory %s missing, using /" % cwd)
            cwd = "/"
        proc = self._tpem_spawn(unit, argv, env, cwd, logpath)
        if proc is None:
            # TPEM unavailable/disabled: preserve the original direct spawn
            # path so launcher apps still start in the same persistent PRoot.
            try:
                logf = open(logpath, "ab", buffering=0)
                proc = subprocess.Popen(
                    argv,
                    env=env,
                    cwd=cwd,
                    stdin=subprocess.DEVNULL,
                    stdout=logf,
                    stderr=subprocess.STDOUT,
                    start_new_session=True,
                    close_fds=True,
                )
                logf.close()
            except Exception as exc:
                log("ERROR spawning %r: %s" % (argv, exc))
                unit.active_state = "failed"
                unit.sub_state = "failed"
                unit.result = "exec-failed"
                unit.emit_props_changed(
                    SERVICE_IFACE, {"Result": dbus.String("exec-failed")}
                )
                self.UnitNew(dbus.String(unit.name), dbus.ObjectPath(unit.path))
                self._finish_job(jid, jpath, unit.name, "failed")
                return False
        else:
            log("spawned %s via TPEM pid=%d log=%s" % (unit.name, proc.pid, logpath))

        unit.proc = proc
        unit.main_pid = proc.pid
        unit.active_state = "active"
        unit.sub_state = "running"
        unit.result = "success"
        self._write_cgroup_pid(unit, proc.pid)
        self.UnitNew(dbus.String(unit.name), dbus.ObjectPath(unit.path))
        self._finish_job(jid, jpath, unit.name)
        GLib.timeout_add(200, self._poll_unit, unit)
        return False

    def _poll_unit(self, unit):
        if unit.removed:
            return False
        if unit.proc is None:
            return False
        rc = unit.proc.poll()
        if rc is None:
            return True
        self._on_unit_exit(unit, rc)
        return False

    def _refresh_all_cgroups(self):
        # Keep the PID lists current for apps that fork helpers. One shared
        # scan per second replaces a per-unit `ps` every 200 ms, which was
        # costly under proot and could stall the D-Bus loop during launches.
        units = [
            u for u in self.units.values()
            if u.control_group and u.proc is not None and u.proc.poll() is None
        ]
        if not units:
            return True
        for unit in units:
            cg_dir = os.path.join(CGROUP_ROOT, unit.control_group.lstrip("/"))
            try:
                # Walk the process tree through /proc/<pid>/task/<pid>/children
                # instead of spawning ps every second: under proot each spawned
                # process costs an exec plus SELinux audit traffic even when idle.
                pids = set()
                stack = [unit.main_pid]
                while stack:
                    p = stack.pop()
                    if p in pids:
                        continue
                    pids.add(p)
                    try:
                        with open("/proc/%d/task/%d/children" % (p, p)) as f:
                            kids = f.read().split()
                        stack.extend(int(k) for k in kids if k.isdigit())
                    except OSError:
                        pass
                if pids:
                    for fname in ("tasks", "cgroup.procs"):
                        with open(os.path.join(cg_dir, fname), "w") as f:
                            for p in sorted(pids):
                                f.write("%d\n" % p)
            except Exception:
                pass
        return True

    def _on_unit_exit(self, unit, rc):
        if unit.removed:
            return
        result = "success" if rc == 0 else "exit-code"
        unit.main_pid = 0
        unit.result = result
        if rc == 0:
            unit.active_state = "inactive"
            unit.sub_state = "dead"
        else:
            unit.active_state = "failed"
            unit.sub_state = "failed"
        log("unit %s exited rc=%s result=%s" % (unit.name, rc, result))
        unit.emit_props_changed(
            UNIT_IFACE,
            {
                "ActiveState": dbus.String(unit.active_state),
                "SubState": dbus.String(unit.sub_state),
            },
        )
        unit.emit_props_changed(
            SERVICE_IFACE,
            {
                "Result": dbus.String(result),
                "MainPID": dbus.UInt32(0),
            },
        )
        GLib.timeout_add(250, self._remove_unit, unit)

    def _remove_unit(self, unit):
        if unit.removed:
            return False
        unit.removed = True
        if self.units.get(unit.name) is unit:
            del self.units[unit.name]
        log("removing unit %s" % unit.name)
        self.UnitRemoved(dbus.String(unit.name), dbus.ObjectPath(unit.path))
        try:
            unit.remove_from_connection()
        except Exception:
            pass
        return False

    def _do_stop(self, unit, jid, jpath):
        if unit.proc is not None and unit.proc.poll() is None:
            log("StopUnit: terminating pid=%d" % unit.proc.pid)
            try:
                os.killpg(os.getpgid(unit.proc.pid), signal.SIGTERM)
            except Exception:
                try:
                    unit.proc.terminate()
                except Exception:
                    pass
            GLib.timeout_add(1500, self._force_kill, unit)
        self._finish_job(jid, jpath, unit.name)
        return False

    def _force_kill(self, unit):
        if unit.proc is not None and unit.proc.poll() is None:
            log("StopUnit: SIGKILL pid=%d" % unit.proc.pid)
            try:
                os.killpg(os.getpgid(unit.proc.pid), signal.SIGKILL)
            except Exception:
                try:
                    unit.proc.kill()
                except Exception:
                    pass
        return False


def main():
    os.makedirs(RUNTIME_DIR, exist_ok=True)
    os.makedirs(CGROUP_ROOT, exist_ok=True)
    log("starting fake systemd user manager pid=%d cgroup_root=%s" % (os.getpid(), CGROUP_ROOT))
    dbus.mainloop.glib.DBusGMainLoop(set_as_default=True)
    bus = dbus.SessionBus()
    try:
        name = dbus.service.BusName(BUS_NAME, bus, do_not_queue=True)
    except dbus.exceptions.NameExistsException:
        log("ERROR: %s already owned on this bus; exiting" % BUS_NAME)
        return 1
    manager = Manager(bus)
    GLib.timeout_add(1000, manager._refresh_all_cgroups)
    setup_sidebar_watcher()
    loop = GLib.MainLoop()

    def _quit(*_args):
        log("signal received, quitting")
        loop.quit()

    signal.signal(signal.SIGTERM, _quit)
    signal.signal(signal.SIGINT, _quit)
    try:
        from gi.repository import GLibUnix
        GLibUnix.signal_add(GLib.PRIORITY_DEFAULT, signal.SIGTERM, lambda: loop.quit() or False)
        GLibUnix.signal_add(GLib.PRIORITY_DEFAULT, signal.SIGINT, lambda: loop.quit() or False)
    except Exception:
        GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, signal.SIGTERM, lambda: loop.quit() or False)
        GLib.unix_signal_add(GLib.PRIORITY_DEFAULT, signal.SIGINT, lambda: loop.quit() or False)
    log("ready as %s on %s" % (BUS_NAME, MANAGER_PATH))
    try:
        loop.run()
    finally:
        log("exiting")
    return 0


if __name__ == "__main__":
    sys.exit(main())
