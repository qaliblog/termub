#!/bin/bash
# Build termub-clipboard inside the Ubuntu ARM64 guest. Requires libwayland-dev
# and gcc (installed by provision-desktop.sh).
set -euo pipefail

cd "$(dirname "$0")"

export PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

cc -O2 -Wall -Wextra -o termub-clipboard \
    termub-clipboard.c \
    $(pkg-config --cflags --libs wayland-client)

strip termub-clipboard 2>/dev/null || true
echo "BUILD_OK $(wc -c < termub-clipboard) bytes"
