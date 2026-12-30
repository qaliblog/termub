#!/bin/bash
# provision-desktop.sh - Install Lomiri + Mir into the Ubuntu ARM64 rootfs at build time
#
# Installs the Lomiri desktop (shell + desktop session), the Mir compositor and
# its demo tools, and builds the TermUB Mir display bridge for ARM64, all inside
# the Ubuntu 26.04 LTS rootfs that ships in the APK. Uses Docker with QEMU user-mode
# emulation (binfmt_misc) to run the ARM64 toolchain and apt on the build host.
#
# Usage: ./provision-desktop.sh <rootfs-dir> [bridge-source-dir]
#   <rootfs-dir>        Extracted Ubuntu 26.04 LTS ARM64 rootfs (already base-provisioned)
#   <bridge-source-dir> Directory holding termub-mir-bridge.c (default: script dir/mir-bridge)
#
# Besides the Lomiri/Mir payload this installs:
#   * the Mir display/rendering platform modules (mir-platform-graphics-virtual,
#     mir-platform-rendering-egl-generic) - mir-demos/mir_demo_server does not
#     depend on them, and without them Mir exits before creating a socket;
#   * a stub Mir input platform (prebuilt/mir-input-stub), because Ubuntu's only
#     input platform (evdev) needs udev and /dev/input, which the Android guest
#     has neither of - input arrives over Wayland instead;
#   * it then starts Mir with the same options the guest session uses and fails
#     the build when no Wayland socket appears, so a rootfs that cannot bring the
#     desktop up is never packaged.
#
# Requirements:
#   - Docker with ARM64 QEMU emulation (see provision-rootfs.sh)
#   - Internet access inside the container
#
# Copyright (c) TermUB Contributors
# SPDX-License-Identifier: MIT

set -euo pipefail

ROOTFS_DIR="${1:?Usage: $0 <rootfs-dir> [bridge-source-dir]}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BRIDGE_SRC_DIR="${2:-${SCRIPT_DIR}/mir-bridge}"

if [ ! -f "${ROOTFS_DIR}/etc/os-release" ]; then
  echo "Error: ${ROOTFS_DIR} does not look like a Ubuntu rootfs" >&2
  exit 1
fi
if [ ! -f "${BRIDGE_SRC_DIR}/termub-mir-bridge.c" ]; then
  echo "Error: bridge source not found at ${BRIDGE_SRC_DIR}/termub-mir-bridge.c" >&2
  exit 1
fi

echo "============================================"
echo "  Provisioning Lomiri desktop (ARM64)"
echo "============================================"
echo "  Rootfs:      ${ROOTFS_DIR}"
echo "  Bridge src:  ${BRIDGE_SRC_DIR}"

# ---- Docker + QEMU ----------------------------------------------------------
if ! command -v docker &>/dev/null; then
  echo "Error: docker not found (required for ARM64 provisioning)." >&2
  exit 1
fi
if ! docker info >/dev/null 2>&1; then
  echo "Error: docker is installed but not accessible." >&2
  exit 1
fi
if [ ! -f /proc/sys/fs/binfmt_misc/qemu-aarch64 ] 2>/dev/null; then
  echo "  Registering QEMU ARM64 emulation..."
  docker run --privileged --rm --pull=always tonistiigi/binfmt --install arm64
fi

# ---- Stage the bridge source + guest provisioning script --------------------
# The guest script runs inside `chroot` as a real file (not a double-quoted -c
# argument) so that its own loops and variables are never expanded by the outer
# shell.
STAGE_DIR="$(mktemp -d /tmp/termub-desktop-provision-XXXXXX)"
cp "${BRIDGE_SRC_DIR}/termub-mir-bridge.c" "${STAGE_DIR}/"

# Mir input platform stub (built inside the guest) and the linker version-script
# template it needs; see prebuilt/mir-input-stub/.
INPUT_STUB_SRC_DIR="${SCRIPT_DIR}/mir-input-stub"
if [ ! -f "${INPUT_STUB_SRC_DIR}/termub-mir-input-stub.cpp" ] || \
   [ ! -f "${INPUT_STUB_SRC_DIR}/version-script.map.in" ]; then
  echo "Error: Mir input platform stub sources not found in ${INPUT_STUB_SRC_DIR}" >&2
  exit 1
fi
cp "${INPUT_STUB_SRC_DIR}/termub-mir-input-stub.cpp" "${STAGE_DIR}/"
cp "${INPUT_STUB_SRC_DIR}/version-script.map.in" "${STAGE_DIR}/"

# Mir nested-Wayland EINTR shim (built inside the guest); see
# prebuilt/mir-eintr-shim/.
EINTR_SHIM_SRC_DIR="${SCRIPT_DIR}/mir-eintr-shim"
if [ ! -f "${EINTR_SHIM_SRC_DIR}/termub-mir-eintr-shim.c" ]; then
  echo "Error: Mir EINTR shim source not found in ${EINTR_SHIM_SRC_DIR}" >&2
  exit 1
fi
cp "${EINTR_SHIM_SRC_DIR}/termub-mir-eintr-shim.c" "${STAGE_DIR}/termub-mir-eintr-shim.c"

# Guest EGL renderer probe: compiled inside the guest so the session can choose
# hardware EGL when the guest actually has a GPU driver, or log llvmpipe.
GPU_PROBE_SRC="${SCRIPT_DIR}/gpu-probe/termub-egl-probe.c"
if [ ! -f "${GPU_PROBE_SRC}" ]; then
  echo "Error: EGL probe source not found at ${GPU_PROBE_SRC}" >&2
  exit 1
fi
cp "${GPU_PROBE_SRC}" "${STAGE_DIR}/termub-egl-probe.c"

# Checked-in Wayland protocol XMLs: staged into the chroot so the build is
# reproducible and does not depend on upstream raw.githubusercontent.com access.
for _xml in wlr-screencopy-unstable-v1.xml wlr-virtual-pointer-unstable-v1.xml virtual-keyboard-unstable-v1.xml; do
  if [ -f "${SCRIPT_DIR}/${_xml}" ]; then
    cp "${SCRIPT_DIR}/${_xml}" "${STAGE_DIR}/";
  fi
done

# The guest session script is shipped in the APK and extracted to
# /usr/local/bin/termub-desktop-session at install time. Stage it here as well
# so (a) the smoke test below can run the *real* session instead of a copy of
# its options that drifts, and (b) the packaged rootfs is self-contained.
SESSION_SCRIPT="${SCRIPT_DIR}/../config/termub-desktop-session"
if [ ! -f "${SESSION_SCRIPT}" ]; then
  echo "Error: guest session script not found at ${SESSION_SCRIPT}" >&2
  exit 1
fi
cp "${SESSION_SCRIPT}" "${STAGE_DIR}/termub-desktop-session"

# Runtime overlay verified on the reference device: input/pointer shims, the
# fake systemd user manager, the Lomiri QML visibility/placement fixes and the
# root terminal config seed. Staged here so a freshly provisioned rootfs already
# carries them, independent of the APK-side overlay install.
DESKTOP_OVERLAY_DIR="${SCRIPT_DIR}/desktop-overlay"
if [ -d "${DESKTOP_OVERLAY_DIR}" ]; then
  for _ov in termub-fake-systemd.py termub-cursor-shim.so termub-udev-input-shim.so \
             OrientedShell.qml Shell.qml Launcher.qml Stage.qml Panel.qml PanelMenu.qml PanelBar.qml terminal.ubports.conf \
             libqmltermwidget.so \
             server-virtual.so.23 graphics-wayland.so.23 termub-input-state \
             termub-clipboard termub-clipboard-shim.so; do
    if [ -f "${DESKTOP_OVERLAY_DIR}/${_ov}" ]; then
      cp "${DESKTOP_OVERLAY_DIR}/${_ov}" "${STAGE_DIR}/"
    fi
  done
  if [ -f "${DESKTOP_OVERLAY_DIR}/termub-mir-bridge" ]; then
    cp "${DESKTOP_OVERLAY_DIR}/termub-mir-bridge" "${STAGE_DIR}/termub-mir-bridge.prebuilt"
  fi
fi

cat > "${STAGE_DIR}/guest-provision.sh" << 'GUEST_EOF'
#!/bin/bash
# Runs INSIDE the Ubuntu ARM64 rootfs (chroot) under QEMU emulation.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

# Protocol sources are deliberately on raw.githubusercontent.com. The
# gitlab.freedesktop.org /-/raw/ endpoint is NOT usable from CI: for anonymous
# automated fetches it answers with an HTML sign-in page and HTTP 200, so
# `curl -f` succeeds and leaves a non-XML file behind.
SCREENCCOPY_XML="https://raw.githubusercontent.com/swaywm/wlr-protocols/master/unstable/wlr-screencopy-unstable-v1.xml"
VIRTUAL_POINTER_XML="https://raw.githubusercontent.com/swaywm/wlr-protocols/master/unstable/wlr-virtual-pointer-unstable-v1.xml"
# virtual-keyboard-unstable-v1 is NOT shipped by wayland-protocols (verified
# across tags 1.31..1.49 and main); it is maintained by wlroots.
VIRTUAL_KEYBOARD_XML="https://raw.githubusercontent.com/swaywm/wlroots/master/protocol/virtual-keyboard-unstable-v1.xml"

# Do not start services during package installation under this chroot.
if [ ! -e /usr/sbin/policy-rc.d ]; then
  printf '#!/bin/sh\nexit 101\n' > /usr/sbin/policy-rc.d
  chmod 755 /usr/sbin/policy-rc.d
fi

# Android/CI networks commonly return IPv6 records while only IPv4 works; prefer
# IPv4 and retry to avoid long timeouts.
if ! grep -Rqs '^Acquire::ForceIPv4' /etc/apt/apt.conf.d 2>/dev/null; then
  printf 'Acquire::ForceIPv4 "true";\nAcquire::Retries "2";\nAcquire::http::Timeout "30";\nAcquire::https::Timeout "30";\n' \
    > /etc/apt/apt.conf.d/99termub-network
fi

mkdir -p /var/lib/apt/lists/partial /var/cache/apt/archives/partial /usr/share/man/man1

echo '  [apt] Updating package lists...'
if ! apt-get update -qq; then
  echo '  [apt] ERROR: apt-get update failed (DNS/network); cannot provision Lomiri.' >&2
  cat /etc/resolv.conf >&2 || true
  exit 1
fi

echo '  [apt] Installing the Lomiri desktop (ARM64)...'
# Required: the Lomiri shell and its session integration, which pull in the Mir
# server libraries the compositor is built on.
if ! apt-get install -y --no-install-recommends lomiri lomiri-desktop-session; then
  echo '  [apt] WARNING: the Lomiri shell package set could not be installed.'
fi

# The shell's panel has no built-in content: the clock and every other panel entry
# is an indicator *service* it loads over D-Bus. Ubuntu ships the panel clock
# indicator as a systemd user unit, which never starts in this guest (no systemd
# user session), so the shipped session script starts it directly - installing it
# is what makes the panel non-empty. The terminal app is small (deps are already
# pulled in by lomiri) and is the one application the session script launches onto
# the desktop so it is not a wallpaper. Both are best-effort: a desktop without
# them still renders, and the session script reports their absence.
for app_pkg in lomiri-indicator-datetime lomiri-terminal-app lomiri-filemanager-app; do
  if ! apt-get install -y --no-install-recommends "${app_pkg}"; then
    echo "  [apt] note: desktop package '${app_pkg}' unavailable; the desktop loses its panel clock or its application"
  fi
done

# Required: the Mir platform modules. Ubuntu 26.04 ships Mir 2.25 in versioned
# platform packages (mir-platform-*) behind metapackages, and neither lomiri nor
# mir-demos/mir_demo_server depends on any of them. Without them Mir
# finds no display platform and dies before it ever creates the Wayland socket:
#
#   mir:virtual      -> mir-platform-graphics-virtual
#   mir:egl-generic  -> mir-platform-rendering-egl-generic
#   mir:wayland      -> mir-platform-graphics-wayland (nested server on the
#                       guest's own Wayland socket; used by the shell when it
#                       runs nested)
for required_pkg in mir-platform-graphics-virtual mir-platform-rendering-egl-generic mir-platform-graphics-wayland; do
  if ! apt-get install -y --no-install-recommends "${required_pkg}"; then
    echo "  [apt] ERROR: required Mir platform package '${required_pkg}' could not be installed" >&2
    exit 1
  fi
done

# Optional: Mir tooling/binaries. Install each name independently because
# apt-get installs nothing at all when any requested name is unknown.
# The old libmirserver2/libmirplatform2 names do not exist in 26.04 (they are
# libmirserver63/libmirplatform30 and are pulled in as dependencies anyway).
for extra_pkg in mir-test-tools mir-demos; do
  if ! apt-get install -y --no-install-recommends "${extra_pkg}"; then
    echo "  [apt] note: optional package '${extra_pkg}' unavailable; continuing"
  fi
done

echo '  [apt] Installing build tooling for the display bridge...'
apt-get install -y --no-install-recommends \
  build-essential pkg-config \
  libwayland-dev libwayland-client0 wayland-protocols \
  libxkbcommon-dev libxkbcommon0 \
  libegl1 libgles2 libegl-dev libgles-dev \
  curl ca-certificates

# Mir development headers for the TermUB input platform stub. Mir resolves the
# platform entry points with dlvsym(), so the stub must be compiled against the
# same headers/ABI as the installed server; the headers are build-time only.
echo '  [apt] Installing Mir development headers for the input platform stub...'
if ! apt-get install -y --no-install-recommends \
  g++ libmirserver-dev libmirplatform-dev libmircommon-dev; then
  echo '  [apt] ERROR: Mir development headers are required to build the input platform stub' >&2
  exit 1
fi

for extra_pkg in qtwayland5 fonts-dejavu-core fontconfig dbus-x11 python3-dbus python3-gi; do
  apt-get install -y --no-install-recommends "${extra_pkg}" || true
done

# wayland-scanner is NOT shipped as a binary by libwayland-dev or any separate Ubuntu
# package in 26.04 (or any currently-releasing suite). Build it from source inside the
# chroot: the scanner is a small C program (wayland.git/src/scanner.c) that only needs
# build-essential + libxml2-dev; wayland.dtd comes from libwayland-dev which is already
# installed above.
echo '  [build] Building wayland-scanner from source...'
# wayland-scanner (wayland.git/src/scanner.c) needs: build-essential + libxml2-dev
# (for libexpat). xml2-config gives cflags/libs for libxml2; we also link -lexpat
# directly because scanner.c #include <expat.h> and uses the expat API.
WS_SRC_DIR="/tmp/wayland-scanner-src"
mkdir -p "${WS_SRC_DIR}"
curl -fsSL --retry 3 --retry-delay 2 \
  "https://gitlab.freedesktop.org/wayland/wayland/-/raw/master/src/scanner.c" \
  -o "${WS_SRC_DIR}/scanner.c"
if [ ! -s "${WS_SRC_DIR}/scanner.c" ]; then
  echo "  [build] ERROR: failed to download wayland-scanner source" >&2
  exit 1
fi
if ! apt-get install -y --no-install-recommends libxml2-dev >/dev/null 2>&1; then
  echo "  [build] ERROR: failed to install libxml2-dev" >&2
  exit 1
fi
# scanner.c uses the expat API directly (#include <expat.h>); install libexpat-dev so
# the compiler can find expat.h and link against libexpat.
if ! apt-get install -y --no-install-recommends libexpat-dev >/dev/null 2>&1; then
  echo "  [build] ERROR: failed to install libexpat-dev" >&2
  exit 1
fi
SCAN_CD="$(cd "${WS_SRC_DIR}" && pwd)"
cc -O2 -pipe -o /usr/local/bin/wayland-scanner \
  "${SCAN_CD}/scanner.c" \
  $(xml2-config --cflags --libs) \
  -D_GNU_SOURCE -lexpat -lwayland-client -lwayland-server -lwayland-cursor -lwayland-egl
if [ ! -x /usr/local/bin/wayland-scanner ]; then
  echo "  [build] ERROR: wayland-scanner build failed" >&2
  exit 1
fi
strip /usr/local/bin/wayland-scanner 2>/dev/null || true
rm -rf "${WS_SRC_DIR}"
echo "  [build] wayland-scanner built: $(/usr/local/bin/wayland-scanner --version 2>&1 || true)"

# ---- Build the TermUB Mir display bridge ----
echo '  [build] Fetching Wayland protocol definitions...'
mkdir -p /tmp/bridge
cd /tmp/bridge

# Prefer a checked-in copy of each protocol XML so the build stays reproducible
# even when upstream raw.githubusercontent.com / gitlab endpoints are flaky from
# the CI network. Use the downloaded URL as a fallback only when the local copy
# is absent or empty.
fetch_xml() {
  local url="$1" local_file="$2" label="$3"
  if [ -s "${local_file}" ] && grep -q '<interface' "${local_file}" 2>/dev/null; then
    cp "${local_file}" "${url##*/}"
    echo "  [build] Using local ${label} protocol: ${local_file}"
  else
    curl -fsSL --retry 3 --retry-delay 2 "${url}" -o "${url##*/}" || true
    if [ ! -s "${url##*/}" ] || ! grep -q '<interface' "${url##*/}" 2>/dev/null; then
      echo "  [build] ERROR: ${label} protocol XML is missing or invalid" >&2
      exit 1
    fi
    echo "  [build] Downloaded ${label} protocol from ${url}"
  fi
}

# Local fallback copies of the three protocol XML files so this build stays
# reproducible even when the upstream raw.githubusercontent.com endpoints are
# unavailable from the CI network. These are the exact XML documents this build
# has already used successfully; keep them in sync with the URL variables above
# if the upstream protocol versions change.
SCREENCCOPY_XML_LOCAL="/tmp/wlr-screencopy-unstable-v1.xml"
VIRTUAL_POINTER_XML_LOCAL="/tmp/wlr-virtual-pointer-unstable-v1.xml"
VIRTUAL_KEYBOARD_XML_LOCAL="/tmp/virtual-keyboard-unstable-v1.xml"

fetch_xml "${SCREENCCOPY_XML}" "${SCREENCCOPY_XML_LOCAL}" "wlr-screencopy"
fetch_xml "${VIRTUAL_POINTER_XML}" "${VIRTUAL_POINTER_XML_LOCAL}" "wlr-virtual-pointer"
fetch_xml "${VIRTUAL_KEYBOARD_XML}" "${VIRTUAL_KEYBOARD_XML_LOCAL}" "virtual-keyboard"

for xml in wlr-screencopy-unstable-v1.xml wlr-virtual-pointer-unstable-v1.xml virtual-keyboard-unstable-v1.xml; do
  if [ ! -s "${xml}" ] || ! grep -q '<interface' "${xml}"; then
    echo "  [build] ERROR: protocol definition ${xml} is missing or invalid" >&2
    ls -l "${xml}" 2>&1 || true
    exit 1
  fi
done

echo '  [build] Generating protocol code...'
wayland-scanner client-header wlr-screencopy-unstable-v1.xml wlr-screencopy.h
wayland-scanner private-code  wlr-screencopy-unstable-v1.xml wlr-screencopy.c
wayland-scanner client-header wlr-virtual-pointer-unstable-v1.xml wlr-virtual-pointer.h
wayland-scanner private-code  wlr-virtual-pointer-unstable-v1.xml wlr-virtual-pointer.c
wayland-scanner client-header virtual-keyboard-unstable-v1.xml virtual-keyboard.h
wayland-scanner private-code  virtual-keyboard-unstable-v1.xml virtual-keyboard.c

echo '  [build] Generated protocol files:' $(ls -1 *.h *.c 2>/dev/null | tr '
' ' ')

if [ ! -s wlr-screencopy.h ] || [ ! -s wlr-screencopy.c ] ||    [ ! -s wlr-virtual-pointer.h ] || [ ! -s wlr-virtual-pointer.c ] ||    [ ! -s virtual-keyboard.h ] || [ ! -s virtual-keyboard.c ]; then
  echo "  [build] ERROR: wayland-scanner did not generate all protocol files" >&2
  ls -l *.xml *.h *.c 2>&1
  exit 1
fi

# Build the bridge from a self-contained directory: the generated headers and
# sources live beside termub-mir-bridge.c so the compiler does not need to rely
# on the current working directory being correct.
BRIDGE_DIR=$(mktemp -d /tmp/termub-mir-bridge-build-XXXXXX)
cp -f wlr-screencopy.h wlr-screencopy.c    wlr-virtual-pointer.h wlr-virtual-pointer.c    virtual-keyboard.h virtual-keyboard.c    "${BRIDGE_DIR}/"
cp -f /tmp/termub-mir-bridge.c "${BRIDGE_DIR}/termub-mir-bridge.c"

echo "  [build] bridge build dir: ${BRIDGE_DIR}"
echo "  [build] protocol files next to bridge source:"
ls -1 "${BRIDGE_DIR}/"wlr-screencopy.h "${BRIDGE_DIR}/"wlr-screencopy.c       "${BRIDGE_DIR}/"wlr-virtual-pointer.h "${BRIDGE_DIR}/"wlr-virtual-pointer.c       "${BRIDGE_DIR}/"virtual-keyboard.h "${BRIDGE_DIR}/"virtual-keyboard.c 2>&1

echo '  [build] Compiling termub-mir-bridge...'
cc -O2 -pipe -o "${BRIDGE_DIR}/termub-mir-bridge"    "${BRIDGE_DIR}/termub-mir-bridge.c"    "${BRIDGE_DIR}/"wlr-screencopy.c    "${BRIDGE_DIR}/"wlr-virtual-pointer.c    "${BRIDGE_DIR}/"virtual-keyboard.c    -I"${BRIDGE_DIR}"    $(pkg-config --cflags --libs wayland-client xkbcommon)
strip "${BRIDGE_DIR}/termub-mir-bridge" 2>/dev/null || true

install -D -m 0755 "${BRIDGE_DIR}/termub-mir-bridge" /usr/local/bin/termub-mir-bridge
echo '  [build] Installed /usr/local/bin/termub-mir-bridge'

rm -rf "${BRIDGE_DIR}"

# ---- Guest EGL renderer probe ------------------------------------------------
# Reports the actual EGL/GLES renderer exposed to the guest. The desktop session
# uses hardware EGL only when this probe reports a non-software renderer.
echo '  [build] Compiling termub-egl-probe...'
if cc -O2 -pipe -o /usr/local/bin/termub-egl-probe /tmp/termub-egl-probe.c -lEGL -lGLESv2 2>/dev/null; then
  strip /usr/local/bin/termub-egl-probe 2>/dev/null || true
  chmod 0755 /usr/local/bin/termub-egl-probe
  echo "  [build] Installed /usr/local/bin/termub-egl-probe ($(/usr/local/bin/termub-egl-probe 2>/dev/null | head -n 1 || true))"
else
  echo '  [build] note: termub-egl-probe could not be built; the session will use the llvmpipe fallback'
fi

# ---- Mir input platform stub -------------------------------------------------
# Mir aborts at startup when no input platform is usable:
#
#   ERROR: input_probe.cpp(183): No appropriate input platform module found
#
# Ubuntu's only input platform (mir-platform-input-evdev10) needs udev and
# /dev/input, neither of which exists in the Android guest, and the TermUB bridge
# injects all input over Wayland (virtual keyboard/pointer). So build a stub
# platform and install it next to the stock platform modules.
echo '  [build] Building the TermUB Mir input platform stub...'
MIR_PLATFORM_DIR=/usr/lib/aarch64-linux-gnu/mir/server-platform
mkdir -p "${MIR_PLATFORM_DIR}"

# Mir resolves platform entry points with dlvsym(handle, name, version), where
# version is Mir's input-platform ABI symbol (e.g. MIR_INPUT_PLATFORM_0.27). That
# name is not exposed by any installed header, so read it out of the server
# library that is already installed and stamp it with a linker version script.
MIR_SERVER_LIB="$(ls /usr/lib/aarch64-linux-gnu/libmirserver.so.* 2>/dev/null | head -1)"
MIR_INPUT_VERSION_SYMBOL="$(strings -a "${MIR_SERVER_LIB}" 2>/dev/null | grep -xE 'MIR_INPUT_PLATFORM_[0-9.]+' | head -1)"
if [ -z "${MIR_SERVER_LIB}" ] || [ -z "${MIR_INPUT_VERSION_SYMBOL}" ]; then
  echo "  [build] ERROR: could not determine Mir's input platform ABI symbol from '${MIR_SERVER_LIB}'" >&2
  exit 1
fi
echo "  [build] Mir input platform ABI symbol: ${MIR_INPUT_VERSION_SYMBOL}"

INPUT_STUB_DIR="$(mktemp -d /tmp/termub-mir-input-stub-XXXXXX)"
cp -f /tmp/termub-mir-input-stub.cpp "${INPUT_STUB_DIR}/termub-mir-input-stub.cpp"
sed "s/@PLATFORM_VERSION_SYMBOL@/${MIR_INPUT_VERSION_SYMBOL}/" /tmp/version-script.map.in \
  > "${INPUT_STUB_DIR}/version-script.map"
if ! grep -q "^${MIR_INPUT_VERSION_SYMBOL} {" "${INPUT_STUB_DIR}/version-script.map"; then
  echo '  [build] ERROR: the generated version script is malformed:' >&2
  cat "${INPUT_STUB_DIR}/version-script.map" >&2
  exit 1
fi

g++ -O2 -fPIC -shared -std=c++20 -Wall \
  -o "${INPUT_STUB_DIR}/input-termub-stub.so" \
  "${INPUT_STUB_DIR}/termub-mir-input-stub.cpp" \
  -I/usr/include/mirplatform -I/usr/include/mircommon -I/usr/include/mirserver -I/usr/include/mircore \
  -Wl,--version-script="${INPUT_STUB_DIR}/version-script.map"

# The server only detects a module that exports its entry points under the ABI
# version symbol; a module without them loads but is never listed.
if ! nm -D --defined-only "${INPUT_STUB_DIR}/input-termub-stub.so" \
     | grep -q "create_input_platform@@${MIR_INPUT_VERSION_SYMBOL}"; then
  echo '  [build] ERROR: the input platform stub is missing its versioned entry points:' >&2
  nm -D --defined-only "${INPUT_STUB_DIR}/input-termub-stub.so" >&2
  exit 1
fi

install -D -m 0755 "${INPUT_STUB_DIR}/input-termub-stub.so" "${MIR_PLATFORM_DIR}/input-termub-stub.so"
rm -rf "${INPUT_STUB_DIR}"
echo '  [build] Installed the Mir input platform stub (termub:input-stub)'

# ---- Mir nested-Wayland EINTR shim -------------------------------------------
# The Lomiri shell runs its own Mir server nested on the outer one through Mir's
# nested-Wayland platform (mir:wayland). That platform's event loop treats a
# poll(2) interrupted by a signal (EINTR) as fatal, and the shell spawns helper
# children, so a child exiting kills the whole desktop:
#
#   ERROR: ./src/platforms/wayland/display.cpp(245): Failed to wait for event:
#          Interrupted system call
#
# The shim retries those polls; see prebuilt/mir-eintr-shim/.
echo '  [build] Building the Mir nested-Wayland EINTR shim...'
EINTR_DIR="$(mktemp -d /tmp/termub-mir-eintr-shim-XXXXXX)"
cp -f /tmp/termub-mir-eintr-shim.c "${EINTR_DIR}/termub-mir-eintr-shim.c"
cc -O2 -fPIC -shared -Wall \
  -o "${EINTR_DIR}/termub-mir-eintr-shim.so" \
  "${EINTR_DIR}/termub-mir-eintr-shim.c" -ldl
if ! nm -D --defined-only "${EINTR_DIR}/termub-mir-eintr-shim.so" 2>/dev/null | grep -q ' T poll'; then
  echo '  [build] ERROR: the EINTR shim does not interpose poll()' >&2
  nm -D --defined-only "${EINTR_DIR}/termub-mir-eintr-shim.so" >&2 || true
  exit 1
fi
install -D -m 0755 "${EINTR_DIR}/termub-mir-eintr-shim.so" /usr/local/lib/termub-mir-eintr-shim.so
rm -rf "${EINTR_DIR}"
echo '  [build] Installed /usr/local/lib/termub-mir-eintr-shim.so'

# ---- Keep the bundled desktop stack out of apt upgrades ---------------------
# The desktop is built and tested against these exact Lomiri/Mir versions. A later
# `apt upgrade` in the guest was able to replace them with builds that expect
# GPU/DRM features this guest does not have, which leaves a black desktop. Hold the
# stack here (the session script applies the same holds to rootfs installs that
# predate this block) and pin the installed versions as well.
# A single dpkg-query for the whole database and a single dpkg call: the earlier
# version asked dpkg about each package separately (hundreds of processes) and
# relied on `apt-mark hold`, whose dpkg selection write did not survive into the
# shipped rootfs. `dpkg --set-selections` writes the hold state directly, which is
# what `apt upgrade` and the Software app both honour.
STACK_PKG_RE='^(lomiri|qtmir|mir-|miral|liblomiri|libmir|libqt5mir|qml-module-lomiri|lomiri-ui-toolkit|ayatana|ubuntu-app-launch)'
DESKTOP_SEL="$(dpkg-query -W -f='${Package} ${Version}\n' 2>/dev/null \
  | awk -v re="${STACK_PKG_RE}" '$1 ~ re' || true)"
if [ -n "${DESKTOP_SEL}" ]; then
  mkdir -p /etc/apt/preferences.d
  # apt's preferences parser rejects comment lines; write only the Package blocks.
  printf '%s\n' "${DESKTOP_SEL}" \
    | awk '{ printf "Package: %s\nPin: version %s\nPin-Priority: 1001\n\n", $1, $2 }' \
    > /etc/apt/preferences.d/termub-desktop-hold
  printf '%s\n' "${DESKTOP_SEL}" | awk '{ print $1 " hold" }' \
    | dpkg --set-selections >/dev/null 2>&1 || true
  echo "  [build] Pinned and held $(printf '%s\n' "${DESKTOP_SEL}" | wc -l) Lomiri/Mir packages against apt upgrades"
  # The rootfs must ship the state, not just compute it: prove the hold landed.
  if ! dpkg --get-selections 2>/dev/null | grep -qE '^(lomiri|qtmir)([[:space:]]+hold)?'; then
    echo '  [build] WARNING: the Lomiri/Mir dpkg hold did not persist' >&2
  elif dpkg --get-selections 2>/dev/null | grep -cE '[[:space:]]hold$' | grep -qv '^0$'; then
    echo "  [build] $(dpkg --get-selections 2>/dev/null | grep -cE '[[:space:]]hold$') packages are on hold in the rootfs"
  fi
fi

# Fast-desktop defaults at the dconf system level: no blur, no animated effects and
# short minimise animations. llvmpipe (software OpenGL) makes every animated frame
# cost real CPU, and this guest has no GPU. The session script also applies these
# through gsettings for rootfs installs that predate this file.
mkdir -p /etc/dconf/db/local.d /etc/dconf/profile
cat > /etc/dconf/db/local.d/00-termub-desktop <<'DCONF'
[com/lomiri/shell]
lowgfx=true
enable-blur=false
minimize-fast-duration=100
minimize-slow-duration=150
minimize-speed-threshold=1

[org/gnome/desktop/interface]
enable-animations=false
DCONF
printf 'user-db:user\nsystem-db:local\n' > /etc/dconf/profile/user
if command -v dconf >/dev/null 2>&1; then
  dconf update || true
fi
echo '  [build] Installed fast-desktop dconf defaults'

# Marker so the runtime can detect a desktop-provisioned rootfs.
touch /etc/termub-desktop-provisioned

# ---- Desktop smoke test ------------------------------------------------------
# Run the guest session exactly as the app does: /usr/local/bin/termub-desktop-session
# is the same script the APK ships. The previous version of this test only
# started Mir by hand and checked that a socket appeared, so a desktop whose
# shell never attached and whose capture path never asked the compositor for a
# frame passed the build and showed a black screen on the device. Nothing short
# of real (non-black) desktop pixels in the shared framebuffer is accepted now.
echo ''
echo '  [smoke] Starting the guest desktop session (Mir + Lomiri + bridge)...'
SMOKE_DIR="$(mktemp -d /tmp/termub-desktop-smoke-XXXXXX)"
export XDG_RUNTIME_DIR="${SMOKE_DIR}/runtime"
mkdir -p "${XDG_RUNTIME_DIR}"
SMOKE_WIDTH=1280
SMOKE_HEIGHT=800
SMOKE_STATUS=0
SMOKE_FB="${SMOKE_DIR}/fb.buf"

# The Android app preallocates the framebuffer and publishes the geometry in its
# header (little-endian): magic "TDFB", version, width, height, stride, format,
# seq, flags. Write the same header here so the session sizes the desktop from it.
printf 'TDFB\x01\x00\x00\x00\x00\x05\x00\x00\x20\x03\x00\x00\x00\x14\x00\x00\x01\x00\x00\x00\x00\x00\x00\x00\x01\x00\x00\x00' > "${SMOKE_FB}"
truncate -s $((32 + SMOKE_WIDTH * 4 * SMOKE_HEIGHT)) "${SMOKE_FB}"

TERMUB_DESKTOP_FB="${SMOKE_FB}" \
TERMUB_DESKTOP_INPUT_SOCKET=termub-desktop-input \
  /usr/local/bin/termub-desktop-session >"${SMOKE_DIR}/session.log" 2>&1 &
SMOKE_SESSION=$!

# Give the session time to bring up Mir, nest the shell and render. The container
# runs under QEMU emulation, so this is deliberately generous; it stops as soon as
# real content appears in the framebuffer.
#
# Little-endian uint32 at word index $1 of the framebuffer header.
smoke_word() {
  local value
  value="$(dd if="${SMOKE_FB}" bs=4 skip="$1" count=1 2>/dev/null | od -An -tu4 2>/dev/null | tr -d ' \n')"
  case "${value:-x}" in ''|*[!0-9]*) printf '0' ;; *) printf '%s' "${value}" ;; esac
}
# Frames copied so far: byte offset 24 of the framebuffer header.
smoke_frames() { smoke_word 6; }
# Is the captured frame anything other than a black screen?
#
# Counts *whole pixels*: the bridge forces alpha to 0xFF for every pixel it
# writes, so a byte-wise count would report an entirely black frame as ~25%
# non-black. A pixel word is A<<24 | B<<16 | G<<8 | R (little-endian), so its low
# 24 bits are the colour. Sampled from three bands across the frame (1/4, 1/2 and
# the bottom), because the top rows are the shell's panel - black by design - and
# sampling only those would call a wallpaper-only desktop black.
smoke_nonblack() {
  local w h band skip
  w="$(smoke_word 2)"
  h="$(smoke_word 3)"
  if [ "${w}" -le 0 ] || [ "${h}" -le 0 ]; then
    w=2480
    h=1232
  fi
  for band in 4 2 1; do
    skip=$(( 8 + (w * h / band) / 4 ))
    dd if="${SMOKE_FB}" bs=4 skip="${skip}" count=5000 2>/dev/null
  done | od -An -tu4 -v 2>/dev/null \
       | tr -s ' ' '\n' \
       | awk '/^[0-9]+$/ && ($1 % 16777216) != 0 { n++ } END { print n + 0 }'
}

SMOKE_SEQ=0
SMOKE_SEQ_HOLD=0
SMOKE_NONBLACK=0
for _ in $(seq 1 60); do
  sleep 5
  SMOKE_SEQ="$(smoke_frames)"
  if [ "${SMOKE_SEQ}" -gt 0 ]; then
    SMOKE_NONBLACK="$(smoke_nonblack)"
    if [ "${SMOKE_NONBLACK}" -gt 0 ]; then
      # Hold the desktop open for a few more seconds. The shell must still be
      # rendering content then, not merely have produced one frame before dying:
      # Mir's nested-Wayland platform used to abort on a signal a few seconds
      # after the screen appeared, which left the app with a frozen picture.
      SMOKE_SEQ_HOLD="${SMOKE_SEQ}"
      for _ in 1 2 3; do
        sleep 5
        SMOKE_SEQ_HOLD="$(smoke_frames)"
        kill -0 "${SMOKE_SESSION}" 2>/dev/null || break
      done
      SMOKE_NONBLACK="$(smoke_nonblack)"
      break
    fi
  fi
  kill -0 "${SMOKE_SESSION}" 2>/dev/null || break
done

SMOKE_MIR_LOG="${XDG_RUNTIME_DIR}/mir.log"
SMOKE_LOMIRI_LOG="${XDG_RUNTIME_DIR}/lomiri.log"
SMOKE_BRIDGE_LOG="${XDG_RUNTIME_DIR}/bridge.log"

if grep -q 'Mir is up (' "${SMOKE_DIR}/session.log"; then
  echo '  [smoke] OK  the guest session started the Mir compositor'
else
  echo '  [smoke] FAIL the guest session did not start the Mir compositor' >&2
  SMOKE_STATUS=1
fi

if grep -q 'Lomiri is up (' "${SMOKE_DIR}/session.log"; then
  echo '  [smoke] OK  the Lomiri shell started and created its own Wayland socket'
else
  echo '  [smoke] FAIL the Lomiri shell did not come up' >&2
  SMOKE_STATUS=1
fi

if grep -q 'Starting display bridge' "${SMOKE_DIR}/session.log"; then
  echo '  [smoke] OK  the display bridge was started on the compositor output'
else
  echo '  [smoke] FAIL the display bridge was not started' >&2
  SMOKE_STATUS=1
fi

if grep -q 'Selected input driver: termub:input-stub' "${SMOKE_MIR_LOG}"; then
  echo '  [smoke] OK  Mir selected the TermUB input platform stub'
else
  echo '  [smoke] FAIL Mir did not use termub:input-stub' >&2
  SMOKE_STATUS=1
fi

if grep -q 'Initial display configuration' "${SMOKE_MIR_LOG}"; then
  echo '  [smoke] OK  Mir configured the virtual display'
else
  echo '  [smoke] FAIL Mir did not configure the virtual display' >&2
  SMOKE_STATUS=1
fi

# The shell has to nest on the outer compositor: Mir's virtual platform exposes no
# display sync groups, so qtmir cannot render on it directly and the shell dies in
# Screen::makeCurrent().
if grep -q 'Selected display driver: mir:wayland' "${SMOKE_LOMIRI_LOG}"; then
  echo '  [smoke] OK  the Lomiri Mir server nested on the compositor output'
else
  echo '  [smoke] FAIL the Lomiri Mir server did not use the nested Wayland platform' >&2
  SMOKE_STATUS=1
fi

if grep -q 'Failed to wait for event' "${SMOKE_LOMIRI_LOG}"; then
  echo "  [smoke] FAIL Mir's nested-Wayland platform aborted on a signal (EINTR)" >&2
  SMOKE_STATUS=1
fi

if grep -qE 'SIGSEGV|Fatal signal' "${SMOKE_LOMIRI_LOG}"; then
  echo '  [smoke] FAIL the Lomiri shell crashed while bringing the desktop up' >&2
  SMOKE_STATUS=1
fi

if grep -q 'bridge running' "${SMOKE_BRIDGE_LOG}"; then
  echo '  [smoke] OK  termub-mir-bridge connected to the compositor'
else
  echo '  [smoke] FAIL termub-mir-bridge could not run against the compositor' >&2
  SMOKE_STATUS=1
fi

# A bridge that runs but cannot capture is exactly the failure the device saw as a
# black desktop, so a fatal capture condition fails the build. Slow captures are
# not failures: under emulation the first composition can take a while, which is
# what the stalled-warning is for (the framebuffer checks below are the real gate).
if grep -q 'ERROR' "${SMOKE_BRIDGE_LOG}"; then
  echo '  [smoke] FAIL the display bridge reported a capture error:' >&2
  grep -E 'ERROR' "${SMOKE_BRIDGE_LOG}" >&2
  SMOKE_STATUS=1
else
  echo '  [smoke] OK  the display bridge reported no capture errors'
fi
if grep -q 'WARNING: still no frame' "${SMOKE_BRIDGE_LOG}"; then
  echo '  [smoke] note: the bridge stalled before the first frame'
fi

if grep -q 'Desktop frames are flowing (frame ' "${SMOKE_DIR}/session.log"; then
  echo '  [smoke] OK  the session reported desktop frames reaching the framebuffer'
else
  echo '  [smoke] FAIL the session never reported a frame in the shared framebuffer' >&2
  SMOKE_STATUS=1
fi

# Informational: a frame is not the same as a desktop with visible content. The
# panel clock comes from an indicator service the session starts by hand, and the
# window comes from the one app it starts - the shell only accepts a client whose
# /proc/<pid>/cmdline it can read, so whether the app appears is worth knowing here.
if grep -q 'Started the .* indicator for the panel' "${SMOKE_DIR}/session.log"; then
  echo '  [smoke] note: the session started the panel indicator (clock)'
else
  echo '  [smoke] note: the panel indicator did not start here'
fi
if grep -q 'Starting the desktop application' "${SMOKE_DIR}/session.log"; then
  if grep -q 'WARNING: the desktop application .* exited' "${SMOKE_DIR}/session.log"; then
    echo '  [smoke] note: the desktop application started but the shell refused/dropped it (no window)'
  else
    echo '  [smoke] note: the desktop application was accepted by the shell (window on the desktop)'
  fi
else
  echo '  [smoke] note: no desktop application was started'
fi

if [ "${SMOKE_SEQ}" -gt 0 ] && [ "${SMOKE_NONBLACK}" -gt 0 ]; then
  echo "  [smoke] OK  the compositor rendered into the shared framebuffer (${SMOKE_NONBLACK} of 15000 sampled pixels non-black)"
else
  echo "  [smoke] FAIL no compositor content reached the shared framebuffer (frames: ${SMOKE_SEQ}, non-black pixels: ${SMOKE_NONBLACK})" >&2
  SMOKE_STATUS=1
fi

if [ "${SMOKE_SEQ_HOLD}" -gt "${SMOKE_SEQ}" ]; then
  echo "  [smoke] OK  the desktop kept rendering after the first frame (${SMOKE_SEQ} -> ${SMOKE_SEQ_HOLD} frames)"
else
  echo "  [smoke] FAIL the desktop stopped rendering after the first frame (${SMOKE_SEQ} -> ${SMOKE_SEQ_HOLD} frames)" >&2
  SMOKE_STATUS=1
fi

# Tear the session down. The session script traps TERM and stops the compositor,
# the shell and the bridge itself; pkill below is only a backstop.
kill -TERM "${SMOKE_SESSION}" 2>/dev/null || true
sleep 3
pkill -f termub-mir-bridge 2>/dev/null || true
pkill -f lomiri 2>/dev/null || true
pkill -f mir_demo_server 2>/dev/null || true
sleep 1

if [ "${SMOKE_STATUS}" -ne 0 ]; then
  echo ''
  for log in session.log mir.log lomiri.log bridge.log; do
    echo "  [smoke] --- ${log} ---" >&2
    tail -n 25 "${SMOKE_DIR}/${log}" >&2 2>/dev/null || true
  done
  rm -rf "${SMOKE_DIR}"
  echo '  [smoke] FAILED: the provisioned rootfs cannot bring the Lomiri desktop up.' >&2
  exit 1
fi
rm -rf "${SMOKE_DIR}"
echo '  [smoke] Desktop smoke test passed'

echo '  [apt] Installed desktop packages:'
dpkg-query -W -f='    - %{Package} (%{Version})\n' lomiri mir-demos mir-test-tools mir-platform-graphics-virtual mir-platform-rendering-egl-generic 2>/dev/null || true

rm -f /tmp/termub-mir-bridge.c /tmp/termub-mir-input-stub.cpp /tmp/version-script.map.in \
  /tmp/termub-mir-eintr-shim.c /tmp/termub-egl-probe.c
rm -rf /tmp/bridge
GUEST_EOF

cat > "${STAGE_DIR}/outer.sh" << 'OUTER_EOF'
#!/bin/bash
# Runs in the container; sets up the rootfs then chroots into it.
set -euo pipefail

# Resolver: the CI host's /etc/resolv.conf often points at a systemd-resolved
# stub (127.0.0.53) unreachable inside the container. docker run --dns supplies a
# working container resolver; fall back to a public resolver if it still looks
# wrong.
cp /etc/resolv.conf /rootfs/etc/resolv.conf
if ! grep -qE '^nameserver ' /rootfs/etc/resolv.conf 2>/dev/null \
   || grep -q '127.0.0.53' /rootfs/etc/resolv.conf 2>/dev/null; then
  printf 'nameserver 8.8.8.8\nnameserver 1.1.1.1\n' > /rootfs/etc/resolv.conf
fi
echo "  [docker] resolver: $(tr '\n' ' ' < /rootfs/etc/resolv.conf)"

mkdir -p /rootfs/dev /rootfs/proc /rootfs/tmp /rootfs/sys /rootfs/run
chmod 1777 /rootfs/tmp
mount --bind /dev /rootfs/dev 2>/dev/null || true
mount -t proc proc /rootfs/proc 2>/dev/null || true
mount -t sysfs sysfs /rootfs/sys 2>/dev/null || true

for _xml in wlr-screencopy-unstable-v1.xml wlr-virtual-pointer-unstable-v1.xml virtual-keyboard-unstable-v1.xml; do
  if [ -f "/bridge/${_xml}" ]; then cp "/bridge/${_xml}" "/rootfs/tmp/${_xml}"; fi
done
cp /bridge/termub-mir-bridge.c /rootfs/tmp/termub-mir-bridge.c
cp /bridge/termub-mir-input-stub.cpp /rootfs/tmp/termub-mir-input-stub.cpp
cp /bridge/version-script.map.in /rootfs/tmp/version-script.map.in
cp /bridge/termub-mir-eintr-shim.c /rootfs/tmp/termub-mir-eintr-shim.c
cp /bridge/termub-egl-probe.c /rootfs/tmp/termub-egl-probe.c
cp /bridge/guest-provision.sh /rootfs/tmp/termub-guest-provision.sh
chmod 755 /rootfs/tmp/termub-guest-provision.sh

# The desktop session entry point belongs in the rootfs too; the APK installer
# extracts the same script from the desktop assets over it.
mkdir -p /rootfs/usr/local/bin /rootfs/usr/local/lib \
  /rootfs/usr/share/lomiri/Launcher /rootfs/usr/share/lomiri/Stage \
  /rootfs/usr/share/lomiri/Panel /rootfs/root/.config/terminal.ubports
cp /bridge/termub-desktop-session /rootfs/usr/local/bin/termub-desktop-session
chmod 755 /rootfs/usr/local/bin/termub-desktop-session

chroot /rootfs /bin/bash /tmp/termub-guest-provision.sh

# Desktop runtime overlay (shims, fake systemd user manager, Lomiri QML fixes,
# terminal config seed). Installed AFTER the chroot because apt installs of
# lomiri / lomiri-terminal-app overwrite the packaged QML files. The prebuilt
# bridge wins over the in-guest compile, matching the verified device binary.
mkdir -p /rootfs/usr/local/bin /rootfs/usr/local/lib /rootfs/usr/bin \
  /rootfs/usr/share/lomiri/Launcher /rootfs/usr/share/lomiri/Stage \
  /rootfs/usr/share/lomiri/Panel /rootfs/root/.config/terminal.ubports
for _ov in termub-fake-systemd.py termub-cursor-shim.so; do
  if [ -f "/bridge/${_ov}" ]; then
    install -m 0755 "/bridge/${_ov}" "/rootfs/usr/local/bin/${_ov}"
  fi
done
# Text-input focus helper at the path QtMir authorizes as an input method.
if [ -f /bridge/termub-input-state ]; then
  install -m 0755 /bridge/termub-input-state /rootfs/usr/bin/maliit6-server
fi
if [ -f /bridge/termub-clipboard ]; then
  install -m 0755 /bridge/termub-clipboard /rootfs/usr/local/bin/termub-clipboard
fi
if [ -f /bridge/termub-clipboard-shim.so ]; then
  install -m 0755 /bridge/termub-clipboard-shim.so /rootfs/usr/local/lib/termub-clipboard-shim.so
fi
if [ -f /bridge/termub-udev-input-shim.so ]; then
  install -m 0755 /bridge/termub-udev-input-shim.so /rootfs/usr/local/lib/termub-udev-input-shim.so
fi
# Patched Mir virtual display platform (live output resize for rotation).
if [ -f /bridge/server-virtual.so.23 ]; then
  mkdir -p /rootfs/usr/lib/aarch64-linux-gnu/mir/server-platform
  install -m 0755 /bridge/server-virtual.so.23 /rootfs/usr/lib/aarch64-linux-gnu/mir/server-platform/server-virtual.so.23
fi
# Patched Mir Wayland display platform (live nested output resize).
if [ -f /bridge/graphics-wayland.so.23 ]; then
  mkdir -p /rootfs/usr/lib/aarch64-linux-gnu/mir/server-platform
  install -m 0755 /bridge/graphics-wayland.so.23 /rootfs/usr/lib/aarch64-linux-gnu/mir/server-platform/graphics-wayland.so.23
fi
[ -f /bridge/OrientedShell.qml ] && cp /bridge/OrientedShell.qml /rootfs/usr/share/lomiri/OrientedShell.qml
[ -f /bridge/Shell.qml ] && cp /bridge/Shell.qml /rootfs/usr/share/lomiri/Shell.qml
[ -f /bridge/Launcher.qml ] && cp /bridge/Launcher.qml /rootfs/usr/share/lomiri/Launcher/Launcher.qml
[ -f /bridge/Stage.qml ] && cp /bridge/Stage.qml /rootfs/usr/share/lomiri/Stage/Stage.qml
[ -f /bridge/Panel.qml ] && cp /bridge/Panel.qml /rootfs/usr/share/lomiri/Panel/Panel.qml
[ -f /bridge/PanelMenu.qml ] && cp /bridge/PanelMenu.qml /rootfs/usr/share/lomiri/Panel/PanelMenu.qml
[ -f /bridge/PanelBar.qml ] && cp /bridge/PanelBar.qml /rootfs/usr/share/lomiri/Panel/PanelBar.qml
[ -f /bridge/terminal.ubports.conf ] && cp /bridge/terminal.ubports.conf /rootfs/root/.config/terminal.ubports/terminal.ubports.conf
# Reflow-capable QMLTermWidget plugin (re-wraps on rotation).
if [ -f /bridge/libqmltermwidget.so ]; then
  mkdir -p /rootfs/usr/lib/aarch64-linux-gnu/qt5/qml/QMLTermWidget
  install -m 0644 /bridge/libqmltermwidget.so /rootfs/usr/lib/aarch64-linux-gnu/qt5/qml/QMLTermWidget/libqmltermwidget.so
fi
if [ -f /bridge/termub-mir-bridge.prebuilt ]; then
  install -m 0755 /bridge/termub-mir-bridge.prebuilt /rootfs/usr/local/bin/termub-mir-bridge
fi

umount /rootfs/sys 2>/dev/null || true
umount /rootfs/proc 2>/dev/null || true
umount /rootfs/dev 2>/dev/null || true
rm -f /rootfs/etc/resolv.conf /rootfs/tmp/termub-guest-provision.sh \
  /rootfs/tmp/termub-mir-input-stub.cpp /rootfs/tmp/version-script.map.in \
  /rootfs/tmp/termub-mir-eintr-shim.c /rootfs/tmp/termub-egl-probe.c \
  /rootfs/tmp/termub-mir-bridge.c /rootfs/tmp/termub-mir-bridge.prebuilt \
  /rootfs/tmp/wlr-screencopy-unstable-v1.xml \
  /rootfs/tmp/wlr-virtual-pointer-unstable-v1.xml \
  /rootfs/tmp/virtual-keyboard-unstable-v1.xml
# Make the tree readable for the unprivileged host user that repacks it.
chmod -R a+rX /rootfs 2>/dev/null || true
chmod 1777 /rootfs/tmp 2>/dev/null || true
echo "  [docker] Desktop provisioning complete."
OUTER_EOF

chmod +x "${STAGE_DIR}/outer.sh" "${STAGE_DIR}/guest-provision.sh"

# --dns gives the container a working resolver; do NOT bind-mount the host
# resolv.conf, which on CI points at a systemd-resolved stub.
docker run --rm --privileged --platform linux/arm64 \
  --dns 8.8.8.8 --dns 1.1.1.1 \
  -v "${ROOTFS_DIR}:/rootfs" \
  -v "${STAGE_DIR}:/bridge:ro" \
  ubuntu:26.04 \
  /bin/bash /bridge/outer.sh

rm -rf "${STAGE_DIR}"

# ---- Fix permissions --------------------------------------------------------
echo "  Fixing rootfs permissions..."
# Many paths are still root-owned and/or mode 000 after provisioning from the
# Docker container. The workflow host runs unprivileged and must be able to read
# and later remove the staged tree, so chmod recursively first. Ignore failures
# here; a later step will force-walk the tree if needed.
chmod -R u+rwX "${ROOTFS_DIR}" 2>/dev/null || true
find "${ROOTFS_DIR}" -type d -exec chmod a+rx {} + 2>/dev/null || true
chmod 1777 "${ROOTFS_DIR}/tmp" 2>/dev/null || true
# Make the whole tree deletable by the unprivileged workflow user: force mode
# changes and (if they exist) any directory-owner mismatches.
chmod -R u+rwX "${ROOTFS_DIR}" 2>/dev/null || true
find "${ROOTFS_DIR}" -type d -exec chmod a+rx {} + 2>/dev/null || true
chmod 1777 "${ROOTFS_DIR}/tmp" 2>/dev/null || true

# ---- Verify -----------------------------------------------------------------
echo ""
echo "  Verifying desktop provisioning..."
STATUS=0
if [ -x "${ROOTFS_DIR}/usr/local/bin/termub-mir-bridge" ]; then
  FILE_TYPE=$(file "${ROOTFS_DIR}/usr/local/bin/termub-mir-bridge" 2>/dev/null || echo unknown)
  echo "  OK  termub-mir-bridge: ${FILE_TYPE}"
  case "${FILE_TYPE}" in
    *aarch64*|*"ARM aarch64"*) ;;
    *) echo "  FAIL termub-mir-bridge is not ARM64" >&2; STATUS=1 ;;
  esac
else
  echo "  FAIL termub-mir-bridge missing" >&2; STATUS=1
fi

if [ -x "${ROOTFS_DIR}/usr/local/bin/termub-egl-probe" ]; then
  echo "  OK  termub-egl-probe present"
else
  echo "  note: termub-egl-probe missing (session uses llvmpipe fallback)"
fi

if [ -f "${ROOTFS_DIR}/etc/termub-desktop-provisioned" ]; then
  echo "  OK  desktop provisioned marker present"
else
  echo "  FAIL desktop provisioned marker missing" >&2; STATUS=1
fi

LOMIRI_FOUND=0
for p in usr/bin/lomiri usr/bin/lomiri-system-compositor usr/bin/mir_demo_server usr/bin/miral-shell; do
  if [ -e "${ROOTFS_DIR}/${p}" ]; then echo "  OK  ${p}"; LOMIRI_FOUND=1; fi
done
if [ "${LOMIRI_FOUND}" -eq 0 ]; then
  echo "  FAIL no Lomiri/Mir binaries found in the rootfs" >&2
  STATUS=1
fi

# Mir platform modules and the TermUB input platform stub. Mir resolves the
# module names below from these files at startup; a rootfs without them starts
# no compositor ("Failed to load platform" / "No appropriate input platform
# module found") and the guest session aborts before the Wayland socket exists.
MIR_PLATFORM_DIR="${ROOTFS_DIR}/usr/lib/aarch64-linux-gnu/mir/server-platform"
check_glob() {
  local pattern="$1" label="$2"
  # shellcheck disable=SC2086
  if compgen -G "${pattern}" >/dev/null 2>&1; then
    echo "  OK  ${label}: $(basename "$(compgen -G "${pattern}" | head -1)")"
  else
    echo "  FAIL ${label} missing (expected ${pattern})" >&2
    STATUS=1
  fi
}
check_glob "${MIR_PLATFORM_DIR}/server-virtual.so.*" "Mir virtual display platform (mir:virtual)"
check_glob "${MIR_PLATFORM_DIR}/renderer-egl-generic.so.*" "Mir egl-generic rendering platform (mir:egl-generic)"
check_glob "${MIR_PLATFORM_DIR}/input-termub-stub.so" "TermUB Mir input platform stub (termub:input-stub)"

if [ -e "${MIR_PLATFORM_DIR}/input-termub-stub.so" ]; then
  if command -v nm >/dev/null 2>&1; then
    if nm -D --defined-only "${MIR_PLATFORM_DIR}/input-termub-stub.so" 2>/dev/null \
       | grep -q 'create_input_platform@@MIR_INPUT_PLATFORM_'; then
      echo '  OK  input stub exports its ABI-versioned entry points'
    else
      echo '  FAIL input stub does not export versioned entry points (Mir would ignore it)' >&2
      STATUS=1
    fi
  else
    echo '  note: nm unavailable; skipping the input stub symbol check'
  fi
fi

if [ "${STATUS}" -ne 0 ]; then
  echo ""
  echo "  Desktop provisioning FAILED." >&2
  exit 1
fi

echo ""
echo "============================================"
echo "  Lomiri desktop provisioning succeeded"
echo "============================================"
