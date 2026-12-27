#!/bin/bash
# TermUB Environment Configuration
# Sets up the runtime environment variables for TermUB
#
# Copyright (c) TermUB Contributors
# SPDX-License-Identifier: MIT

# TermUB paths
export TERMUB_APP_DATA_DIR="/data/data/com.qali.termub"
export TERMUB_PREFIX="${TERMUB_APP_DATA_DIR}/files/usr"
export TERMUB_HOME="${TERMUB_APP_DATA_DIR}/files/home"
export TERMUB_UROOT="${TERMUB_APP_DATA_DIR}/files/ubuntu-root"

# TermUB version info
export TERMUB_VERSION="0.1.0"
export TERMUB_ENV_VERSION="1"

# Termux compatibility - many tools expect these
export PREFIX="${TERMUB_PREFIX}"
export HOME="${TERMUB_HOME}"
export TMPDIR="${TERMUB_PREFIX}/tmp"
export TEMP="${TMPDIR}"
export TMP="${TMPDIR}"

# TLS certificates: the bootstrap binaries were compiled with the official
# "com.termux" prefix hardcoded, so their compiled-in CA bundle path
# (/data/data/com.termux/files/usr/etc/tls/cert.pem) is not readable by this
# fork. Point curl/openssl at this fork's own CA bundle, otherwise HTTPS fails
# with "error adding trust anchors" (curl exit 77).
export CURL_CA_BUNDLE="${TERMUB_PREFIX}/etc/tls/cert.pem"
export SSL_CERT_FILE="${TERMUB_PREFIX}/etc/tls/cert.pem"

# Box64 configuration
export BOX64_PATH="${TERMUB_PREFIX}/bin/box64"
export BOX64_DYNAREC=1
export BOX64_DYNAREC_BIGBLOCK=1
export BOX64_DYNAREC_SAFEFLAGS=1
export BOX64_ENV=0
export BOX64_LOG=0

# Box86 configuration (optional)
export BOX86_PATH="${TERMUB_PREFIX}/bin/box86"
export BOX86_DYNAREC=1
export BOX86_DYNAREC_STRONGMEM=1
export BOX86_DYNAREC_BIGBLOCK=1

# Android-specific environment
export ANDROID_DATA="${TERMUB_APP_DATA_DIR}"
export ANDROID_ROOT="/system"
export ANDROID_DNS="1"

# Locale
export LANG="en_US.UTF-8"
export LC_ALL="en_US.UTF-8"

# Standard paths
export PATH="${TERMUB_PREFIX}/bin:${TERMUB_PREFIX}/bin/applets:${PATH}"
export LD_LIBRARY_PATH="${TERMUB_PREFIX}/lib:${LD_LIBRARY_PATH:-}"

# Man pages
export MANPATH="${TERMUB_PREFIX}/share/man:${MANPATH:-}"

# Build tools (if Android SDK is bundled)
if [[ -d "${TERMUB_PREFIX}/share/android-sdk" ]]; then
    export ANDROID_HOME="${TERMUB_PREFIX}/share/android-sdk"
    export ANDROID_SDK_ROOT="${ANDROID_HOME}"
    export PATH="${ANDROID_HOME}/build-tools/$(ls "${ANDROID_HOME}/build-tools" 2>/dev/null | sort -V | tail -1):${PATH}"
fi
