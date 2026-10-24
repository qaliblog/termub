#!/data/data/com.qali.termdeb/files/usr/bin/bash
# Host-side wrapper: enters the packaged Debian rootfs with proot and runs the
# guest script given as the first argument (diagnostics only).
set -e
APP=/data/data/com.qali.termdeb/files
PREFIX="$APP/usr"
export LD_LIBRARY_PATH="$PREFIX/lib"
export PROOT_TMP_DIR="$PREFIX/tmp"
export PROOT_LOADER="$PREFIX/libexec/proot/loader"
export PROOT_LOADER_32="$PREFIX/libexec/proot/loader32"
mkdir -p "$PROOT_TMP_DIR"

exec "$PREFIX/bin/proot" \
  --link2symlink --kill-on-exit --root-id --cwd=/root \
  -b /dev -b /proc -b /sys \
  -b "$APP/termdeb-desktop/bridge-src:/bridge-src" \
  -b "$APP/termdeb-desktop/bridge-build:/bridge-build" \
  -b "$APP/termdeb-desktop/runtime:/run/termdeb/runtime" \
  -b "$PREFIX/tmp:/tmp" \
  -r "$APP/debian-root" \
  /usr/bin/env -i HOME=/root PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
  /usr/bin/bash "$@"
