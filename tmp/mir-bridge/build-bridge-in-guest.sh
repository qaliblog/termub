#!/bin/bash
# Rebuilds termdeb-mir-bridge inside the Debian guest and installs it.
# Runs INSIDE proot (guest rootfs); /bridge-src and /bridge-build are host binds.
set -e
mkdir -p /bridge-build
cd /bridge-build
cp -f /bridge-src/termdeb-mir-bridge.c .
cp -f /bridge-src/*.xml .

wayland-scanner client-header wlr-screencopy-unstable-v1.xml wlr-screencopy.h
wayland-scanner private-code  wlr-screencopy-unstable-v1.xml wlr-screencopy.c
wayland-scanner client-header wlr-virtual-pointer-unstable-v1.xml wlr-virtual-pointer.h
wayland-scanner private-code  wlr-virtual-pointer-unstable-v1.xml wlr-virtual-pointer.c
wayland-scanner client-header virtual-keyboard-unstable-v1.xml virtual-keyboard.h
wayland-scanner private-code  virtual-keyboard-unstable-v1.xml virtual-keyboard.c

cc -O2 -pipe -o termdeb-mir-bridge.new \
    termdeb-mir-bridge.c wlr-screencopy.c wlr-virtual-pointer.c virtual-keyboard.c \
    -I. $(pkg-config --cflags --libs wayland-client xkbcommon)
strip termdeb-mir-bridge.new 2>/dev/null || true
install -m 0755 termdeb-mir-bridge.new /usr/local/bin/termdeb-mir-bridge
echo BUILD_OK
