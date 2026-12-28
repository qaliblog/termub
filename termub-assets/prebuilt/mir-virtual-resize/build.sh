#!/bin/sh
# Build the TermUB live-resize Mir virtual display platform plugin inside the
# guest rootfs (needs libmirplatform-dev/libmircommon-dev and g++).
set -eu

cd "$(dirname "$0")"
OUT="${1:-server-virtual.so.23}"
VERSION_NODE="${MIR_GRAPHICS_PLATFORM_VERSION:-MIR_GRAPHICS_PLATFORM_2.24}"

sed "s/@MIR_SERVER_GRAPHICS_PLATFORM_VERSION@/${VERSION_NODE}/" symbols.map.in > symbols.map

g++ -O2 -pipe -fPIC -shared -std=c++20 -Wall -Wextra \
    -DMIR_LOG_COMPONENT='"mir:virtual"' \
    -DMIR_VERSION_MAJOR=2 -DMIR_VERSION_MINOR=25 -DMIR_VERSION_MICRO=2 \
    -I. $(pkg-config --cflags mirplatform mircommon mircore) \
    graphics.cpp platform.cpp display.cpp display_configuration.cpp options_parsing_helpers.cpp \
    -Wl,--exclude-libs,ALL -Wl,--version-script,symbols.map \
    -o "${OUT}" \
    $(pkg-config --libs mirplatform mircommon mircore) -lboost_program_options
