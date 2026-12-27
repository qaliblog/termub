# Ubuntu 26.04.1 LTS (Resolute Raccoon) in TermUB

## Image

TermUB uses the latest official Ubuntu Base point release for the Resolute cycle:

| Item | Value |
| --- | --- |
| Release | Ubuntu 26.04.1 LTS (Resolute Raccoon) |
| Codename | `resolute` |
| Architecture | `arm64` |
| URL | `https://cdimage.ubuntu.com/ubuntu-base/releases/resolute/release/ubuntu-base-26.04.1-base-arm64.tar.gz` |
| SHA-256 | `5a1906794ced63a71a8119c3f211ef5f0bbe0a243001b4bbd41fdf80c5b219fd` |
| Release index | `https://cdimage.ubuntu.com/ubuntu-base/releases/resolute/release/` |
| APK asset name | `ubuntu/ubuntu-2604-arm64.tar.gz` |

The URL, size and SHA-256 were checked against the official release index before pinning. The manifest keeps the SHA-256 fixed, so a changed upstream file fails the download check instead of silently changing the image.

## Official Ubuntu repositories

`termub-assets/prebuilt/provision-rootfs.sh` writes this deb822 source into the guest before any package install:

```text
Types: deb
URIs: http://ports.ubuntu.com/ubuntu-ports
Suites: resolute resolute-updates resolute-security
Components: main restricted universe multiverse
Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
```

Any old `/etc/apt/sources.list` is moved to `/etc/apt/sources.list.termub-disabled`. The guest thus uses only the official Ubuntu ARM64 ports archive for its own packages. The ARM64 guest is never pointed at Debian mirrors.

## Build-time base provisioning

`provision-rootfs.sh` runs inside Docker (`ubuntu:26.04`, ARM64) and installs, using Ubuntu packages only:

- `systemd`, `dbus`, `ca-certificates`, `locales`
- `curl`, `wget`, `git`, `unzip`
- `build-essential`, `software-properties-common`, `apt-transport-https`
- JDK runtime dependencies (the JDK itself is installed on demand by the user)
- `gnupg` / `gpgv` bootstrapped first, with GPG-verified installs after that

The step writes `/etc/termub-provisioned` and keeps APT lists so users can install more packages later.

## Lomiri and Mir from native Ubuntu packages

`provision-desktop.sh` runs inside the same ARM64 Ubuntu container and installs native Ubuntu 26.04 packages:

- `lomiri` (0.5.0-10 in resolute universe)
- `lomiri-desktop-session`
- `lomiri-indicator-datetime`, `lomiri-terminal-app` (best effort)
- `mir-demos`, `mir-test-tools`
- `mir-platform-graphics-virtual`, `mir-platform-rendering-egl-generic`, `mir-platform-graphics-wayland`
- `qtwayland5`, fonts, D-Bus helpers
- build tooling for the small TermUB helpers: Wayland/XKB/EGL/GLES headers and Mir server/platform/common development headers

Installed Mir is 2.25.2 (`libmirserver66` on resolute). The desktop build compiles these helpers from source inside the rootfs:

- `termub-mir-bridge` (display capture + input bridge)
- `input-termub-stub.so` (Mir input platform that needs no udev)
- `termub-mir-eintr-shim.so` (keeps nested Mir alive on EINTR)
- `termub-egl-probe` (reports the guest EGL/GLES renderer; used for hardware-vs-software selection)

The workflow smoke-tests the provisioned rootfs by starting the real `termub-desktop-session` and requiring a non-black frame in the shared framebuffer.

## GPU selection in the guest

Stock Android does not give a proot guest the Mali device nodes. The session still probes first:

1. Run `/usr/local/bin/termub-egl-probe`.
2. If it reports a non-software renderer and `/dev/dri` has a node, use hardware EGL (`GALLIUM_DRIVER` unset, threaded QtQuick loop).
3. Otherwise log the fallback and use Mesa `llvmpipe` (`LP_NUM_THREADS`, basic QtQuick loop).

The Android side runs `GpuProbe` at desktop start. It creates an EGL/GLES pbuffer context in the app process and records the real Android renderer, vendor, GLES version, extension hints and Vulkan feature level to logcat and app storage (`android-gpu.txt`).

See `docs/TERMUB_ARCHITECTURE_AUDIT.md` for the GPU bridge options and limits.

## Update and hold policy

The guest session pins the installed Lomiri/Mir package set with an APT preferences file and `dpkg` hold entries so a later `apt upgrade` cannot swap the known-good desktop stack for a different build. This is recorded under the guest home and runs in the background. Other packages remain updatable from the official Ubuntu repository.
