#!/usr/bin/env python3
# termub-tpem.py - TermUB Parallel Execution Manager (guest side)
#
# Runs INSIDE the persistent primary PRoot session next to the desktop. It does
# NOT start another PRoot instance: all work happens in the existing guest, so
# the display, D-Bus session and filesystem view stay shared with Lomiri, Mir and
# every application.
#
# Responsibilities (kept deliberately small, stdlib only - importing GLib/dbus
# here would cost about half a second of guest startup):
#   * launch requests from the desktop launcher (forwarded by fake systemd):
#     deduplicated, spawned from lightweight worker threads with the existing
#     session environment, and reported back with a pid + exit marker;
#   * background resource preparation (metadata index, cache checks, bounded
#     frequency-driven page-cache warming) started only after the desktop is
#     interactive, with nice +10/+15 so it never competes with painting;
#   * a low-overhead performance monitor that samples /proc/stat, /proc/meminfo
#     and the shared framebuffer sequence number, and uses the result to bound
#     background concurrency and pause background work during interactive bursts.
#
# IPC: newline-delimited JSON over a Unix socket in XDG_RUNTIME_DIR.
# Copyright (c) TermUB Contributors
# SPDX-License-Identifier: MIT

import collections
import json
import os
import selectors
import signal
import socket
import subprocess
import sys
import threading
import time

RUNTIME_DIR = os.environ.get("XDG_RUNTIME_DIR", "/run/termub/runtime")
SOCKET_PATH = os.environ.get(
    "TERMUB_TPEM_SOCKET", os.path.join(RUNTIME_DIR, "tpem.sock")
)
# The shared framebuffer header is 32 bytes; seq lives at offset 24.
FB_PATH = os.environ.get("TERMUB_DESKTOP_FB", "/run/termub/fb.buf")
FB_DIR = os.path.dirname(FB_PATH) if "/" in FB_PATH else "."
FIRST_FRAME_MARKER = FB_PATH + ".first-frame"
CACHE_DIR = os.path.join(
    os.path.expanduser("~"), ".cache", "termub", "tpem"
)
FREQ_PATH = os.path.join(CACHE_DIR, "frequency.json")
INDEX_PATH = os.path.join(CACHE_DIR, "app-index.json")
CONF_PATH = os.path.join(
    os.path.expanduser("~"), ".config", "termub", "tpem.conf"
)
LOG_PATH = os.path.join(RUNTIME_DIR, "tpem.log")

# Resource Preparation / Background Workers honour these (also settable in
# ~/.config/termub/tpem.conf as key=value lines).
PREWARM_ENABLED = os.environ.get("TERMUB_TPEM_PREWARM", "1") not in ("0", "false", "no", "off")
BACKGROUND_ENABLED = os.environ.get("TERMUB_TPEM_BG", "1") not in ("0", "false", "no", "off")
DEBUG = os.environ.get("TERMUB_TPEM_DEBUG", "") not in ("", "0", "false", "no")

# Hard ceilings; the effective limits adapt at runtime from memory/CPU/frames.
MAX_INTERACTIVE_WORKERS = 2      # spawn workers: Popen only, never holds a slot for the app lifetime
MAX_BACKGROUND_WORKERS = 2
DEFAULT_INTERACTIVE_START_WINDOW = 1.5  # seconds a launch counts as "starting"

EXIT_PREFIX = "tpem-exit-"


def _load_conf():
    global PREWARM_ENABLED, BACKGROUND_ENABLED
    try:
        with open(CONF_PATH) as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                k, v = line.split("=", 1)
                k, v = k.strip(), v.strip().lower()
                if k == "prewarm":
                    PREWARM_ENABLED = v not in ("0", "false", "no", "off")
                elif k == "background":
                    BACKGROUND_ENABLED = v not in ("0", "false", "no", "off")
    except OSError:
        pass


_log_lock = threading.Lock()
_log_file = None
_quiet = True


def log(msg):
    """Log only at startup, on errors, or when debug is enabled."""
    if _quiet and not DEBUG:
        return
    try:
        with _log_lock:
            global _log_file
            if _log_file is None:
                _log_file = open(LOG_PATH, "a", buffering=1)
            now = time.time()
            _log_file.write(
                "[%s.%03d] %s\n"
                % (
                    time.strftime("%H:%M:%S", time.localtime(now)),
                    int((now * 1000) % 1000),
                    msg,
                )
            )
    except Exception:
        pass


def log_always(msg):
    global _quiet
    _quiet = False
    log(msg)
    _quiet = True


def read_mem_available_kb():
    try:
        with open("/proc/meminfo") as f:
            for line in f:
                if line.startswith("MemAvailable:"):
                    return int(line.split()[1])
    except (OSError, ValueError):
        pass
    return 0


def read_total_mem_kb():
    try:
        with open("/proc/meminfo") as f:
            for line in f:
                if line.startswith("MemTotal:"):
                    return int(line.split()[1])
    except (OSError, ValueError):
        pass
    return 0


def read_proc_stat():
    """Return (total_jiffies, idle_jiffies) from /proc/stat."""
    try:
        with open("/proc/stat") as f:
            parts = f.readline().split()
        if not parts or parts[0] != "cpu":
            return (0, 0)
        vals = [int(x) for x in parts[1:11]]
        total = sum(vals)
        idle = vals[3] + (vals[4] if len(vals) > 4 else 0)
        return (total, idle)
    except (OSError, ValueError):
        return (0, 0)


def read_fb_seq():
    try:
        fd = os.open(FB_PATH, os.O_RDONLY)
        try:
            raw = os.pread(fd, 4, 24)
            if len(raw) == 4:
                return int.from_bytes(raw, "little", signed=False)
        finally:
            os.close(fd)
    except OSError:
        pass
    return 0


def read_rss_kb(pid):
    try:
        with open("/proc/%d/statm" % pid) as f:
            parts = f.read().split()
        if len(parts) >= 2:
            return int(parts[1]) * (os.sysconf("SC_PAGE_SIZE") // 1024)
    except (OSError, ValueError):
        pass
    return 0


def read_proc_cpu_ticks(pid):
    try:
        with open("/proc/%d/stat" % pid) as f:
            data = f.read()
        # comm may contain spaces/parentheses; split after the last ')'
        idx = data.rfind(")")
        if idx < 0:
            return 0
        fields = data[idx + 2 :].split()
        # fields[0] is state (field 3); utime=14, stime=15 -> indices 11, 12
        return int(fields[11]) + int(fields[12])
    except (OSError, ValueError, IndexError):
        pass
    return 0


class LaunchRecord(object):
    __slots__ = (
        "unit",
        "app_id",
        "pid",
        "argv",
        "spawn_started",
        "spawn_done",
        "start_time",
        "exit_marker",
        "priority",
        "returncode",
        "exit_notified",
        "first_frame_ms",
        "fb_seq_start",
        "queue_ms",
    )

    def __init__(self, unit, app_id, priority):
        self.unit = unit
        self.app_id = app_id
        self.pid = 0
        self.argv = []
        self.spawn_started = time.time()
        self.spawn_done = 0.0
        self.start_time = 0.0
        self.exit_marker = ""
        self.priority = priority
        self.returncode = None
        self.exit_notified = False
        self.first_frame_ms = None
        self.fb_seq_start = 0
        self.queue_ms = 0


class Tpem(object):
    def __init__(self):
        self.lock = threading.Lock()
        self.stop_event = threading.Event()
        self.records = {}          # pid -> LaunchRecord
        self.by_app = {}           # app_id -> pid (for dedup)
        self._pending_apps = set()
        self._active_inter = 0
        self._active_bg = 0
        self._waiting_launches = 0
        self._spawn_cv = threading.Condition(self.lock)
        self.launch_queue = collections.deque(maxlen=64)
        self.launch_history = collections.deque(maxlen=64)
        self.exit_recent = {}      # pid -> (rc, monotonic_ts)
        self.frequency = self._load_frequency()
        self.frequency_lock = threading.Lock()
        self.desktop_ready = False
        self.desktop_ready_at = 0.0
        self.started_at = time.time()
        self.monitor = {
            "cpu_busy_pct": 0.0,
            "mem_available_kb": read_mem_available_kb(),
            "mem_total_kb": read_total_mem_kb(),
            "fb_seq": 0,
            "fb_fps": 0.0,
            "managed_procs": 0,
            "managed_rss_kb": 0,
            "active_workers": 0,
            "interactive_workers": 0,
            "background_workers": 0,
            "bg_limit": 0,
            "queue_len": 0,
            "frame_busy": False,
            "last_interactive_launch": 0.0,
            "interactive_limit": 2,
            "prewarm_enabled": PREWARM_ENABLED,
            "background_enabled": BACKGROUND_ENABLED,
            "primes": 1,
            "tpem_version": 1,
        }
        self._last_cpu = (0, 0)
        self._last_cpu_ts = 0.0
        self._last_fb_seq = 0
        self._last_fb_ts = 0.0
        self._fb_seq_at_launch = 0
        self._pending_frame_marks = []  # (record, timeout)
        self._wake = threading.Event()
        self._bg_lock = threading.Lock()
        self._worker_seq = 0
        self._prep_done = set()
        self._prewarm_done = False
        self._prep_checks = 0

    # ---- persistence -----------------------------------------------------
    def _load_frequency(self):
        try:
            with open(FREQ_PATH) as f:
                data = json.load(f)
            if isinstance(data, dict):
                return {str(k): int(v) for k, v in data.items()}
        except Exception:
            pass
        return {}

    def _save_frequency(self):
        try:
            os.makedirs(CACHE_DIR, exist_ok=True)
            tmp = FREQ_PATH + ".tmp"
            with open(tmp, "w") as f:
                json.dump(self.frequency, f, sort_keys=True)
            os.replace(tmp, FREQ_PATH)
        except Exception as exc:
            log_always("frequency save failed: %s" % exc) if DEBUG else None

    def _bump_frequency(self, app_id):
        if not app_id:
            return
        with self.frequency_lock:
            self.frequency[app_id] = self.frequency.get(app_id, 0) + 1
        # Saving on every launch under proot costs a write; leave it to the
        # background monitor unless it is a background-enabled moment.
        self._freq_dirty = True

    # ---- adaptive limits -------------------------------------------------
    def _adjust_limits(self):
        mem_kb = self.monitor["mem_available_kb"]
        cpu = self.monitor["cpu_busy_pct"]
        # Memory-aware background concurrency.
        if not BACKGROUND_ENABLED or not self.desktop_ready:
            bg = 0
        elif mem_kb < 1200000:
            bg = 0
        elif mem_kb < 2000000 or cpu > 70.0:
            bg = 1
        elif mem_kb > 2600000 and cpu < 35.0:
            bg = 2
        else:
            bg = 1
        # Interactive spawn workers are only for Popen; keep 2 unless the
        # device is extremely low on memory.
        inter = 2 if mem_kb > 700000 else 1
        self.monitor["bg_limit"] = bg
        self.monitor["interactive_limit"] = inter

    # ---- launch path -----------------------------------------------------
    def enqueue_launch(self, req):
        unit = str(req.get("unit", ""))
        app_id = str(req.get("app_id", "") or "")
        argv = req.get("argv") or []
        if not isinstance(argv, list) or not argv:
            return {"ok": False, "error": "no argv"}
        argv = [str(a) for a in argv]
        cwd = req.get("cwd") or None
        if cwd and not os.path.isdir(str(cwd)):
            cwd = None
        env_entries = req.get("env") or []
        logpath = str(req.get("log") or "")
        if not logpath:
            safe = "".join(c if c.isalnum() else "_" for c in (app_id or unit or "app"))
            logpath = os.path.join(RUNTIME_DIR, "app-%s.log" % safe)
        priority = str(req.get("priority", "interactive"))
        if priority not in ("interactive", "background"):
            priority = "interactive"
        nice_inc = int(req.get("nice", 0) or 0)

        now = time.time()
        wait_start = time.monotonic()
        with self.lock:
            # Deduplicate by application id while the previous instance is
            # alive (or while another launch of the same app is being spawned).
            existing_pid = self.by_app.get(app_id) if app_id else None
            if existing_pid:
                # Only dedup against a process that is actually alive. A record
                # left behind after an immediate crash must not block relaunch.
                if existing_pid > 0 and os.path.exists("/proc/%d" % existing_pid):
                    return {
                        "ok": True,
                        "state": "dedup",
                        "pid": existing_pid,
                        "exit_marker": EXIT_PREFIX + str(existing_pid),
                    }
                self.by_app.pop(app_id, None)
                self.records.pop(existing_pid, None)
            if app_id and app_id in self._pending_apps:
                return {
                    "ok": True,
                    "state": "queued",
                    "pid": 0,
                    "exit_marker": "",
                }
            if app_id:
                self._pending_apps.add(app_id)
            rec = LaunchRecord(unit, app_id, priority)
            rec.argv = argv
            rec.spawn_started = now
            if priority == "interactive":
                self.monitor["last_interactive_launch"] = time.monotonic()
                self.launch_queue.append(("q", app_id, now))

            # Spawn workers are only held for the Popen call itself, never for
            # the lifetime of the application. Interactive launches get a
            # dedicated (adaptive) concurrency budget and are never dropped;
            # background units only run when the adaptive limit allows.
            deadline = time.monotonic() + 3.0
            while True:
                if self.stop_event.is_set():
                    if app_id:
                        self._pending_apps.discard(app_id)
                    return {"ok": False, "error": "shutting down"}
                if priority == "background":
                    limit = int(self.monitor.get("bg_limit", 0))
                    if not BACKGROUND_ENABLED or not self.desktop_ready or limit <= 0:
                        if app_id:
                            self._pending_apps.discard(app_id)
                        return {"ok": False, "error": "background disabled"}
                    active = self._active_bg
                else:
                    limit = max(1, int(self.monitor.get("interactive_limit", 2)))
                    active = self._active_inter
                if active < limit or time.monotonic() >= deadline:
                    if priority == "interactive":
                        self._active_inter += 1
                        self.monitor["interactive_workers"] = self._active_inter
                    else:
                        self._active_bg += 1
                        self.monitor["background_workers"] = self._active_bg
                    break
                self._waiting_launches += 1
                self.monitor["queue_len"] = self._waiting_launches
                self._spawn_cv.wait(0.05)
                self._waiting_launches = max(0, self._waiting_launches - 1)
                self.monitor["queue_len"] = self._waiting_launches
            rec.queue_ms = int((time.monotonic() - wait_start) * 1000)

        try:
            pid = self._spawn_process(
                rec, argv, env_entries, cwd, logpath, nice_inc, priority
            )
        finally:
            with self.lock:
                if priority == "interactive":
                    self._active_inter = max(0, self._active_inter - 1)
                    self.monitor["interactive_workers"] = self._active_inter
                else:
                    self._active_bg = max(0, self._active_bg - 1)
                    self.monitor["background_workers"] = self._active_bg
                if app_id:
                    self._pending_apps.discard(app_id)
                self._spawn_cv.notify_all()

        if pid:
            return {
                "ok": True,
                "state": "started",
                "pid": pid,
                "exit_marker": EXIT_PREFIX + str(pid),
                "spawn_ms": int((rec.spawn_done - rec.spawn_started) * 1000),
                "queue_ms": rec.queue_ms,
            }
        return {"ok": False, "error": "spawn failed", "unit": unit}

    def _spawn_process(self, rec, argv, env_entries, cwd, logpath, nice_inc, priority):
        env = dict(os.environ)
        env.pop("LD_PRELOAD", None)
        env.setdefault(
            "PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        )
        env["XDG_RUNTIME_DIR"] = RUNTIME_DIR
        env.setdefault("LANG", "en_US.UTF-8")
        env.setdefault("TERM", "xterm-256color")
        if env_entries:
            for entry in env_entries:
                entry = str(entry)
                if "=" in entry:
                    k, v = entry.split("=", 1)
                    env[k] = v
                else:
                    env[entry] = ""
        try:
            logf = open(logpath, "ab", buffering=0)
        except OSError:
            logf = open(os.devnull, "ab", buffering=0)
        preexec = None
        if nice_inc:
            def _preexec(inc=nice_inc):
                try:
                    os.nice(inc)
                except OSError:
                    pass
            preexec = _preexec
        try:
            proc = subprocess.Popen(
                argv,
                env=env,
                cwd=cwd,
                stdin=subprocess.DEVNULL,
                stdout=logf,
                stderr=subprocess.STDOUT,
                start_new_session=True,
                close_fds=True,
                preexec_fn=preexec,
            )
            logf.close()
        except Exception as exc:
            try:
                logf.close()
            except Exception:
                pass
            log_always("spawn failed for %s: %s" % (argv, exc))
            rec.spawn_done = time.time()
            return 0
        rec.pid = proc.pid
        rec.start_time = time.time()
        rec.spawn_done = rec.start_time
        rec.exit_marker = EXIT_PREFIX + str(proc.pid)
        rec.fb_seq_start = self.monitor.get("fb_seq", 0)
        with self.lock:
            self.records[proc.pid] = rec
            if rec.app_id:
                self.by_app[rec.app_id] = proc.pid
            if priority == "interactive":
                self.monitor["last_interactive_launch"] = time.monotonic()
            self._pending_frame_marks.append((proc.pid, time.time() + 30.0))
            self.launch_history.append(
                {
                    "app_id": rec.app_id,
                    "unit": rec.unit,
                    "pid": proc.pid,
                    "spawn_ms": int((rec.spawn_done - rec.spawn_started) * 1000),
                    "queue_ms": rec.queue_ms,
                    "queued": 1 if rec.queue_ms >= 5 else 0,
                    "ts": rec.start_time,
                }
            )
        self._bump_frequency(rec.app_id)
        self._wake.set()
        return proc.pid

    # ---- monitor loop ----------------------------------------------------
    def monitor_loop(self):
        last_sample = 0.0
        last_status = 0.0
        last_freq_save = time.time()
        while not self.stop_event.is_set():
            now = time.time()
            # Reap children cheaply (we are the parent of every launched app).
            self._reap_children()
            # Read frame sequence every tick; a header pread is a few bytes.
            seq = read_fb_seq()
            mono = time.monotonic()
            if self._last_fb_ts:
                dt = mono - self._last_fb_ts
                if dt > 0:
                    fps = max(0.0, (seq - self._last_fb_seq) / dt) if seq >= self._last_fb_seq else 0.0
                    self.monitor["fb_fps"] = round(fps, 2)
                    self.monitor["frame_busy"] = fps >= 4.0 and (seq != self._last_fb_seq)
            self._last_fb_seq = seq
            self._last_fb_ts = mono
            self.monitor["fb_seq"] = seq
            if not self.desktop_ready and os.path.exists(FIRST_FRAME_MARKER):
                # The session script (or the bridge) publishes this marker as
                # soon as the first desktop frame reaches shared memory. Seeing
                # it here avoids spawning an IPC client on the startup path.
                with self.lock:
                    if not self.desktop_ready:
                        self.desktop_ready = True
                        self.desktop_ready_at = time.time()
                self._wake.set()
            if self._pending_frame_marks:
                self._mark_first_frames(seq, now)

            if now - last_sample >= 2.0:
                last_sample = now
                self._sample_system()
                self._adjust_limits()
            if now - last_status >= 5.0:
                last_status = now
                self._write_status()
            if getattr(self, "_freq_dirty", False) and now - last_freq_save >= 5.0:
                last_freq_save = now
                self._freq_dirty = False
                self._save_frequency()
            self._wake.wait(0.5)
            self._wake.clear()

    def _mark_first_frames(self, seq, now):
        remaining = []
        for pid, deadline in self._pending_frame_marks:
            rec = self.records.get(pid)
            if rec is None:
                continue
            if seq > rec.fb_seq_start and seq > 0:
                if rec.first_frame_ms is None:
                    rec.first_frame_ms = int((now - rec.start_time) * 1000)
                continue
            if now < deadline:
                remaining.append((pid, deadline))
        self._pending_frame_marks = remaining

    def _reap_children(self):
        finished = []
        while True:
            try:
                pid, status = os.waitpid(-1, os.WNOHANG)
            except ChildProcessError:
                break
            except OSError:
                break
            if pid == 0:
                break
            finished.append((pid, status))
        if not finished:
            return
        for pid, status in finished:
            rc = 0
            if os.WIFEXITED(status):
                rc = os.WEXITSTATUS(status)
            elif os.WIFSIGNALED(status):
                rc = -os.WTERMSIG(status)
            with self.lock:
                rec = self.records.pop(pid, None)
                if rec is not None:
                    rec.returncode = rc
                    if rec.app_id and self.by_app.get(rec.app_id) == pid:
                        self.by_app.pop(rec.app_id, None)
                self.exit_recent[pid] = (rc, time.time())
                if len(self.exit_recent) > 128:
                    for old in list(self.exit_recent.keys())[:64]:
                        self.exit_recent.pop(old, None)
            # Exit marker lets fake systemd report the exact result without a
            # per-poll IPC round trip.
            try:
                marker = os.path.join(RUNTIME_DIR, EXIT_PREFIX + str(pid))
                with open(marker, "w") as f:
                    f.write(str(rc))
            except OSError:
                pass

    def _sample_system(self):
        total, idle = read_proc_stat()
        now = time.monotonic()
        if self._last_cpu[0] and total > self._last_cpu[0]:
            dtot = total - self._last_cpu[0]
            didle = idle - self._last_cpu[1]
            busy = max(0.0, min(100.0, (dtot - didle) * 100.0 / dtot))
            self.monitor["cpu_busy_pct"] = round(busy, 1)
        self._last_cpu = (total, idle)
        self._last_cpu_ts = now
        self.monitor["mem_available_kb"] = read_mem_available_kb()
        if not self.monitor["mem_total_kb"]:
            self.monitor["mem_total_kb"] = read_total_mem_kb()
        rss = 0
        count = 0
        with self.lock:
            for pid in list(self.records.keys()):
                if os.path.exists("/proc/%d" % pid):
                    count += 1
                    rss += read_rss_kb(pid)
        self.monitor["managed_procs"] = count
        self.monitor["managed_rss_kb"] = rss
        self.monitor["queue_len"] = self._waiting_launches

    def _write_status(self):
        try:
            snap = dict(self.monitor)
            snap["desktop_ready"] = self.desktop_ready
            snap["uptime_s"] = round(time.time() - self.started_at, 1)
            snap["active_workers"] = self._active_inter + self._active_bg
            snap["prewarm_done"] = self._prewarm_done
            snap["prep_done"] = sorted(self._prep_done)
            snap["launch_history"] = list(self.launch_history)[-20:]
            tmp = os.path.join(RUNTIME_DIR, "tpem-status.json.tmp")
            with open(tmp, "w") as f:
                json.dump(snap, f, separators=(",", ":"))
            os.replace(tmp, os.path.join(RUNTIME_DIR, "tpem-status.json"))
        except Exception:
            pass

    # ---- background preparation -----------------------------------------
    def _bg_thread(self):
        try:
            os.nice(10)
        except OSError:
            pass
        # Wait until the desktop is interactive and the user is not launching.
        while not self.stop_event.is_set() and not self.desktop_ready:
            self._wake.wait(0.25)
        if self.stop_event.is_set():
            return
        while not self.stop_event.is_set():
            if not BACKGROUND_ENABLED:
                self._wake.wait(1.0)
                continue
            mono = time.monotonic()
            launch_recent = mono - self.monitor.get("last_interactive_launch", 0.0) < 2.0
            if self.monitor["bg_limit"] <= 0 or launch_recent or self.monitor["frame_busy"]:
                self._wake.wait(1.0)
                continue
            try:
                self._run_one_prep()
            except Exception as exc:
                log_always("prep task failed: %s" % exc)
            self._wake.wait(0.35)

    def _run_one_prep(self):
        if "app-index" not in self._prep_done:
            self._prep_desktop_index()
            return
        if "fontconfig" not in self._prep_done:
            self._prep_fontconfig()
            return
        if "icons" not in self._prep_done:
            self._prep_icons()
            return
        if "gio" not in self._prep_done:
            self._prep_gio()
            return
        if PREWARM_ENABLED and not self._prewarm_done:
            self._prep_prewarm()
            return
        # All checks done; sleep long (the monitor/reactivation wakes us).
        if self._freq_dirty:
            self._freq_dirty = False
            self._save_frequency()
        self._wake.wait(4.0)

    def _prep_desktop_index(self):
        dirs = ["/usr/share/applications", os.path.expanduser("~/.local/share/applications")]
        entries = {}
        signature = []
        for d in dirs:
            try:
                names = sorted(n for n in os.listdir(d) if n.endswith(".desktop"))
            except OSError:
                continue
            for name in names:
                path = os.path.join(d, name)
                try:
                    st = os.stat(path)
                except OSError:
                    continue
                signature.append("%s:%d:%d" % (path, st.st_mtime_ns, st.st_size))
                try:
                    with open(path, "r", errors="ignore") as f:
                        text = f.read(8192)
                except OSError:
                    continue
                exec_line = ""
                icon = ""
                title = ""
                for line in text.splitlines():
                    if line.startswith("Exec=") and not exec_line:
                        exec_line = line[5:].strip()
                    elif line.startswith("Icon=") and not icon:
                        icon = line[5:].strip()
                    elif line.startswith("Name=") and not title:
                        title = line[5:].strip()
                entries[name] = {
                    "exec": exec_line,
                    "icon": icon,
                    "name": title,
                    "path": path,
                }
        try:
            old = None
            with open(INDEX_PATH) as f:
                old = json.load(f)
            unchanged = old.get("signature") == signature
        except Exception:
            old = None
            unchanged = False
        if not unchanged:
            try:
                os.makedirs(CACHE_DIR, exist_ok=True)
                tmp = INDEX_PATH + ".tmp"
                with open(tmp, "w") as f:
                    json.dump({"signature": signature, "entries": entries}, f)
                os.replace(tmp, INDEX_PATH)
            except Exception:
                pass
        self._prep_done.add("app-index")

    def _prep_fontconfig(self):
        # Never rebuild an existing persistent cache. Only generate one when no
        # cache files are present at all (fresh rootfs).
        cache_dirs = ["/var/cache/fontconfig", os.path.expanduser("~/.cache/fontconfig")]
        has_cache = False
        for d in cache_dirs:
            try:
                for name in os.listdir(d):
                    if name.endswith(".cache-8") or name.startswith("CACHEDIR"):
                        continue
                    has_cache = True
                    break
            except OSError:
                continue
            if has_cache:
                break
        if not has_cache:
            self._run_low_priority(["fc-cache", "-f"], "fontconfig cache")
        self._prep_done.add("fontconfig")

    def _prep_icons(self):
        base = "/usr/share/icons"
        need = []
        try:
            for theme in sorted(os.listdir(base)):
                p = os.path.join(base, theme)
                try:
                    if not os.path.isdir(p):
                        continue
                    has_index = os.path.exists(os.path.join(p, "index.theme"))
                    has_cache = os.path.exists(os.path.join(p, "icon-theme.cache"))
                    if has_index and not has_cache:
                        need.append(p)
                except OSError:
                    continue
        except OSError:
            pass
        if need:
            for p in need[:2]:
                self._run_low_priority(
                    ["gtk-update-icon-cache", "-q", "-t", "-f", p], "icon cache"
                )
        self._prep_done.add("icons")

    def _prep_gio(self):
        # Only inspect the standard multiarch path; do not run apt/dpkg.
        for base in ("/usr/lib/aarch64-linux-gnu/gio/modules", "/usr/lib/gio/modules"):
            try:
                if os.path.isdir(base) and not os.path.exists(
                    os.path.join(base, "giomodule.cache")
                ):
                    self._run_low_priority(["gio-querymodules", base], "GIO modules")
            except OSError:
                continue
        self._prep_done.add("gio")

    def _run_low_priority(self, argv, label):
        """Run a cache generator under a single lock; never concurrently."""
        try:
            if not self._bg_lock.acquire(False):
                return
            try:
                exe = argv[0]
                if not any(
                    os.access(os.path.join(p, exe), os.X_OK)
                    for p in os.environ.get(
                        "PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
                    ).split(":")
                ):
                    return
                t0 = time.time()
                def _pre():
                    try:
                        os.nice(15)
                    except OSError:
                        pass
                subprocess.run(
                    argv,
                    stdin=subprocess.DEVNULL,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    preexec_fn=_pre,
                    timeout=120,
                    check=False,
                )
                self.launch_history.append(
                    {
                        "app_id": "bg:" + label,
                        "duration_ms": int((time.time() - t0) * 1000),
                        "ts": time.time(),
                    }
                )
            finally:
                self._bg_lock.release()
        except Exception:
            pass

    def _prep_prewarm(self):
        # Warm the most frequently launched apps' binaries and shared
        # libraries into the page cache. Reads only; never launches apps and
        # never loads a whole program into anonymous memory.
        if read_mem_available_kb() < 1500000:
            return  # try again later once memory pressure drops
        items = sorted(self.frequency.items(), key=lambda kv: (-kv[1], kv[0]))[:3]
        if not items:
            self._prewarm_done = True
            return
        try:
            with open(INDEX_PATH) as f:
                index = json.load(f)
            entries = index.get("entries", {})
        except Exception:
            entries = {}
        budget = 48 * 1024 * 1024
        started = time.time()
        for app_id, count in items:
            if self.monitor["bg_limit"] <= 0 or self.monitor["frame_busy"]:
                return
            # Find desktop file entry for the app id.
            exec_line = ""
            for name, ent in entries.items():
                stem = name[:-8] if name.endswith(".desktop") else name
                if stem == app_id or ent.get("name", "") == app_id:
                    exec_line = ent.get("exec", "")
                    break
            paths = []
            if exec_line:
                tokens = exec_line.split()
                for tok in tokens:
                    if tok.startswith("/") and os.path.isfile(tok):
                        paths.append(tok)
                        break
                else:
                    for tok in tokens:
                        if tok and not tok.startswith("%"):
                            for p in os.environ.get(
                                "PATH", "/usr/local/bin:/usr/bin"
                            ).split(":"):
                                cand = os.path.join(p, tok)
                                if os.path.isfile(cand):
                                    paths.append(cand)
                                    break
                            if paths:
                                break
            if not paths and app_id:
                for p in ("/usr/bin", "/usr/local/bin"):
                    cand = os.path.join(p, app_id)
                    if os.path.isfile(cand):
                        paths.append(cand)
                        break
            for binary in paths:
                if budget <= 0:
                    break
                budget -= self._warm_file(binary, budget)
                # Warm shared libraries of the binary from its ELF deps.
                for lib in self._ldd_libs(binary):
                    if budget <= 0 or self.monitor["bg_limit"] <= 0:
                        break
                    budget -= self._warm_file(lib, budget)
        self.launch_history.append(
            {
                "app_id": "bg:prewarm",
                "duration_ms": int((time.time() - started) * 1000),
                "ts": time.time(),
            }
        )
        self._prewarm_done = True

    def _ldd_libs(self, binary):
        cache_path = os.path.join(CACHE_DIR, "ldd.json")
        try:
            with open(cache_path) as f:
                cache = json.load(f)
        except Exception:
            cache = {}
        st_key = "%s:%d:%d" % (binary, os.stat(binary).st_mtime_ns, os.stat(binary).st_size)
        if st_key in cache:
            return cache[st_key]
        libs = []
        try:
            out = subprocess.run(
                ["ldd", binary],
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                timeout=10,
                check=False,
            ).stdout.decode("utf-8", "ignore")
            for line in out.splitlines():
                if "=>" in line:
                    p = line.split("=>", 1)[1].strip().split(" ", 1)[0]
                    if p.startswith("/") and os.path.isfile(p):
                        libs.append(p)
                elif line.strip().startswith("/"):
                    p = line.strip().split(" ", 1)[0]
                    if os.path.isfile(p):
                        libs.append(p)
        except Exception:
            pass
        cache[st_key] = libs
        try:
            os.makedirs(CACHE_DIR, exist_ok=True)
            tmp = cache_path + ".tmp"
            with open(tmp, "w") as f:
                json.dump(cache, f)
            os.replace(tmp, cache_path)
        except Exception:
            pass
        return libs

    def _warm_file(self, path, budget):
        """Read a file into page cache in bounded chunks; return bytes read."""
        try:
            st = os.stat(path)
            if not os.path.isfile(path) or st.st_size <= 0:
                return 0
            want = min(st.st_size, budget)
            fd = os.open(path, os.O_RDONLY)
            read_bytes = 0
            try:
                while read_bytes < want:
                    if self.stop_event.is_set():
                        break
                    chunk = os.read(fd, min(1024 * 1024, want - read_bytes))
                    if not chunk:
                        break
                    read_bytes += len(chunk)
                    if (read_bytes % (4 * 1024 * 1024)) < (1024 * 1024):
                        # Cheap cooperative pause: no sleep process, just a
                        # short release of the GIL.
                        time.sleep(0.002)
            finally:
                os.close(fd)
            return read_bytes
        except OSError:
            return 0

    # ---- request handling ------------------------------------------------
    def handle_request(self, req):
        op = str(req.get("op", ""))
        if op == "launch":
            return self.enqueue_launch(req)
        if op == "desktop_ready":
            with self.lock:
                if not self.desktop_ready:
                    self.desktop_ready = True
                    self.desktop_ready_at = time.time()
            self._wake.set()
            return {"ok": True, "desktop_ready": True}
        if op == "status":
            return {"ok": True, "status": self.snapshot()}
        if op == "foreground":
            self.monitor["last_interactive_launch"] = time.monotonic()
            return {"ok": True}
        if op == "stop":
            pid = int(req.get("pid", 0) or 0)
            if pid > 0:
                try:
                    os.killpg(os.getpgid(pid), signal.SIGTERM)
                except OSError:
                    try:
                        os.kill(pid, signal.SIGTERM)
                    except OSError:
                        pass
            return {"ok": True}
        if op == "ping":
            return {"ok": True, "pid": os.getpid()}
        return {"ok": False, "error": "unknown op"}

    def snapshot(self):
        snap = dict(self.monitor)
        snap["desktop_ready"] = self.desktop_ready
        snap["uptime_s"] = round(time.time() - self.started_at, 1)
        snap["queue_len"] = self._waiting_launches
        snap["active_workers"] = self._active_inter + self._active_bg
        snap["prewarm_done"] = self._prewarm_done
        snap["prep_done"] = sorted(self._prep_done)
        snap["launch_history"] = list(self.launch_history)[-20:]
        return snap

    def client_thread(self, conn):
        try:
            conn.settimeout(5.0)
            buf = b""
            while not self.stop_event.is_set():
                chunk = conn.recv(65536)
                if not chunk:
                    break
                buf += chunk
                while b"\n" in buf:
                    line, buf = buf.split(b"\n", 1)
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        req = json.loads(line.decode("utf-8", "replace"))
                        if not isinstance(req, dict):
                            raise ValueError("not an object")
                        resp = self.handle_request(req)
                    except Exception as exc:
                        resp = {"ok": False, "error": str(exc)}
                    try:
                        conn.sendall((json.dumps(resp, separators=(",", ":")) + "\n").encode())
                    except OSError:
                        return
        except Exception:
            pass
        finally:
            try:
                conn.close()
            except Exception:
                pass

    def serve(self):
        try:
            os.makedirs(RUNTIME_DIR, exist_ok=True)
        except OSError:
            pass
        try:
            os.unlink(SOCKET_PATH)
        except OSError:
            pass
        srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        srv.bind(SOCKET_PATH)
        try:
            os.chmod(SOCKET_PATH, 0o600)
        except OSError:
            pass
        srv.listen(16)
        srv.settimeout(0.5)
        log_always("TPEM ready pid=%d socket=%s" % (os.getpid(), SOCKET_PATH))
        while not self.stop_event.is_set():
            try:
                conn, _ = srv.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            t = threading.Thread(target=self.client_thread, args=(conn,), daemon=True)
            t.start()
        try:
            srv.close()
        except OSError:
            pass
        try:
            os.unlink(SOCKET_PATH)
        except OSError:
            pass


def main():
    _load_conf()
    os.makedirs(CACHE_DIR, exist_ok=True)
    try:
        for name in os.listdir(RUNTIME_DIR):
            if name.startswith(EXIT_PREFIX):
                try:
                    os.unlink(os.path.join(RUNTIME_DIR, name))
                except OSError:
                    pass
    except OSError:
        pass
    tpem = Tpem()

    def _shutdown(*_args):
        tpem.stop_event.set()
        tpem._wake.set()
        # Do not leave launched applications orphaned on session exit; the
        # session script's cleanup / proot --kill-on-exit covers them too.
        with tpem.lock:
            pids = list(tpem.records.keys())
        for pid in pids:
            try:
                os.killpg(os.getpgid(pid), signal.SIGTERM)
            except OSError:
                pass

    signal.signal(signal.SIGTERM, _shutdown)
    signal.signal(signal.SIGINT, _shutdown)

    mon = threading.Thread(target=tpem.monitor_loop, name="tpem-monitor", daemon=True)
    mon.start()
    if BACKGROUND_ENABLED and PREWARM_ENABLED:
        pass
    bg = threading.Thread(target=tpem._bg_thread, name="tpem-bg", daemon=True)
    bg.start()
    try:
        tpem.serve()
    finally:
        tpem.stop_event.set()
        tpem._wake.set()
        try:
            tpem._save_frequency()
        except Exception:
            pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
