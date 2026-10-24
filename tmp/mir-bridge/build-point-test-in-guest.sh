#!/bin/bash
# Builds termdeb-point-test inside the Debian guest (diagnostic helper only).
# Runs INSIDE proot; /bridge-src and /bridge-build are host binds.
set -e
mkdir -p /bridge-build
cd /bridge-build
cp -f /bridge-src/point-test.c .
if [ ! -f wlr-virtual-pointer.h ]; then
  wayland-scanner client-header /bridge-src/wlr-virtual-pointer-unstable-v1.xml wlr-virtual-pointer.h
  wayland-scanner private-code  /bridge-src/wlr-virtual-pointer-unstable-v1.xml wlr-virtual-pointer.c
fi
cc -O2 -pipe -o termdeb-point-test point-test.c wlr-virtual-pointer.c \
  $(pkg-config --cflags --libs wayland-client)
install -m 0755 termdeb-point-test /usr/local/bin/termdeb-point-test
echo TEST_OK
