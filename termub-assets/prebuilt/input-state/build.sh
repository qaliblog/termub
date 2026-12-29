#!/bin/bash
# Build termub-input-state inside the Ubuntu ARM64 guest. Requires
# wayland-scanner, libwayland-dev and gcc (all installed by provision-desktop.sh).
set -euo pipefail

cd "$(dirname "$0")"

export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

wayland-scanner client-header input-method-unstable-v2.xml input-method-client-protocol.h
wayland-scanner private-code input-method-unstable-v2.xml input-method-protocol.c

cc -O2 -Wall -Wextra -o termub-input-state \
    termub-input-state.c input-method-protocol.c \
    $(pkg-config --cflags --libs wayland-client)

strip termub-input-state 2>/dev/null || true
echo "BUILD_OK $(wc -c < termub-input-state) bytes"
