# TermUB Architecture Audit

Date: 2026-12-27

## Scope

TermUB is the renamed and migrated form of the old TermDeb codebase. It targets Android ARM64, runs a real Ubuntu 26.04.1 LTS (Resolute Raccoon) ARM64 userspace via proot, keeps the Termux mini-keyboard, preserves Box64, and offers a Lomiri/Mir desktop presented on a native Android surface. There is no VNC and no X11 desktop.

## What exists in the repository

| Piece | Location | Notes |
| --- | --- | --- |
| Android app | `app/`, `terminal-emulator/`, `terminal-view/`, `termux-shared/` | Java namespace stays `com.termux` for source compatibility; application ID is `com.qali.termub`. |
| Asset pipeline | `termub-assets/build.gradle`, `termub-assets/manifest.json` | Downloads and pins Termux bootstrap, proot packages, Ubuntu Base 26.04.1, Box64, Box64 x86_64 libs, and prebuilt helpers. |
| Ubuntu base provisioning | `termub-assets/prebuilt/provision-rootfs.sh` | Docker/ARM64 build step; writes official `ports.ubuntu.com` sources and installs base packages. |
| Desktop provisioning | `termub-assets/prebuilt/provision-desktop.sh` | Installs Lomiri and Mir from Ubuntu native packages and builds the guest helpers. |
| Desktop guest session | `termub-assets/config/termub-desktop-session` | Starts Mir, the Mir bridge, the Lomiri shell, indicators, and one app; handles rotation, cleanup, package hold, GPU probe. |
| Mir display/input bridge | `termub-assets/prebuilt/mir-bridge/termub-mir-bridge.c` | Wayland client using `wlr-screencopy` and virtual input protocols; writes to a memory-mapped framebuffer and input socket. |
| Mir input platform | `termub-assets/prebuilt/mir-input-stub/` | Stub platform that lets Mir start without udev/`/dev/input`. |
| Mir EINTR shim | `termub-assets/prebuilt/mir-eintr-shim/` | Preload shim for the nested-Wayland platform event loop. |
| EGL probe | `termub-assets/prebuilt/gpu-probe/termub-egl-probe.c` | Reports guest EGL/GLES renderer and DMA-BUF/EGL-image hints. |
| Android desktop UI | `app/src/main/java/com/termux/app/desktop/` | `LomiriDesktopActivity`, `LomiriDesktopDisplay`, `LomiriDesktopView`, `LomiriDesktopExtraKeys`, and `GpuProbe`. |
| Box64 layer | `termub-assets/prebuilt/box64/` | `box64`, launcher, scanner, watcher daemon, and x86_64 glibc runtime library tarball. |
| Guest ADB client | `termub-assets/prebuilt/adb/` | Static ARM64 binary built from `app/src/main/cpp/adb/adb_client.c`. |
| CI | `.github/workflows/debug_build.yml`, `lomiri_desktop_build.yml`, `attach_debug_apks_to_release.yml` | Build, verify asset identity, smoke-test desktop rootfs, and upload artifacts. |

## Identity migration

- Application ID: `com.qali.termub` (`gradle.properties` `TERMUB_PACKAGE_ID`, `app/build.gradle`).
- Guest Linux root: `files/ubuntu-root` (old `files/debian-root` gone).
- Guest launchers and tools: `termub-ubuntu`, `termub-desktop`, `termub-desktop-session`, `termub-provision`, `termub-mir-bridge`, `termub-egl-probe`.
- Asset files: `termub-assets`, APK asset directory `termub-runtime`, desktop overlay `termub-desktop`.
- Box64 helper binaries were rebuilt from source with the Android NDK after the rename and contain `com.qali.termub` / `files/ubuntu-root`, not the old identities. CI rejects stale strings.
- Remaining `DEBIAN_FRONTEND` uses are standard APT syntax and are intentionally unchanged.

## Display path

1. `termub-desktop-session` starts an outer Mir server with the `mir:virtual` display platform and the `mir:egl-generic` rendering platform on an offscreen output.
2. The Lomiri shell starts its own Mir server through qtmir's `mirserver` QPA and nests on the outer server through `mir:wayland`.
3. `termub-mir-bridge` attaches to the outer server, captures frames with `wlr-screencopy-unstable-v1`, and writes ARGB frames into `/run/termub/fb.buf`, a shared memory-mapped file.
4. The bridge also listens on the abstract Unix input socket and injects touch/key events through virtual keyboard/pointer Wayland protocols.
5. `LomiriDesktopDisplay` maps the framebuffer and reads the shared header (dimensions, sequence, producer state). `LomiriDesktopView` draws the frame on the Android surface using the hardware-accelerated Canvas path. The existing Termux mini-keyboard stays in the layout.

This design avoids VNC, remote desktop protocols, and X11. It is local to the app and works with proot.

## GPU investigation and status

### What is reachable

Android exposes the GPU to the app process through supported APIs:

- EGL/GLES (`EGL14`, GLES20/30) — used by `GpuProbe` today to read the real renderer and driver.
- Vulkan — feature level/version are readable through `PackageManager` features; a native Vulkan probe can be added without changing the desktop layout.
- `Surface` / `SurfaceView` / `TextureView` — the app already renders frames on an Android surface through hardware-accelerated drawing.
- `AHardwareBuffer` and `EGLImage` (`EGL_ANDROID_image_native_buffer`, `EGL_EXT_image_dma_buf_import`) — available to native Android code and the intended zero-copy GPU buffer path.

A proot guest is an ordinary Android app process with path remapping. On stock devices, including the POCO X6 Pro (MediaTek Dimensity 8300 Ultra, Mali GPU), Android does not expose `/dev/dri` or Mali device nodes to that process. Without a device node or a shared GPU driver interface, the guest Linux stack (Mesa/Mir) cannot create a hardware EGL context and falls back to `llvmpipe`. Installing proprietary Adreno drivers on Mali is not valid and is not done.

### Current behavior (honest)

- Android presentation: hardware-accelerated Canvas via HWUI. This is GPU-backed by Android, but it is not guest-side GPU composition.
- Android GPU reporting: `GpuProbe` runs on every desktop activity start and writes the real renderer, EGL version, GLES version and Vulkan features to logcat and `files/android-gpu.txt`.
- Guest rendering: `termub-desktop-session` runs `termub-egl-probe`. Hardware EGL is used only if the guest reports a non-software EGL renderer and a DRM node exists. Otherwise the session logs the fallback and uses Mesa `llvmpipe` with a bounded thread count.
- No FPS, frame-time, or GPU-utilization numbers are claimed here because no device measurements were taken during this migration.

### Modular path to a native Android rendering bridge

The display transport and renderer selection are isolated so GPU work does not require rebuilding the desktop stack:

1. **Guest probe and renderer selection** (implemented): `termub-egl-probe` plus session branching. Any guest that later exposes a usable EGL driver automatically uses hardware EGL.
2. **Android GPU capability probe** (implemented): `GpuProbe` records EGL/GLES/Vulkan support to guide bridge selection.
3. **Android-side GPU compositor** (next step): replace or extend the Canvas blit with a GLES presenter that uploads frame data to a texture and draws to an EGL surface, keeping `LomiriDesktopDisplay` as the frame source.
4. **Hardware-buffer transport** (next step, needs a small native helper in the guest or app): allocate `AHardwareBuffer` with `USAGE_GPU_SAMPLED_IMAGE | USAGE_CPU_WRITE_OFTEN`, import it as an `EGLImage` for sampling, and share it with the guest or a helper through an app-private file descriptor. This avoids the CPU-to-GPU copy on the Android side.
5. **Guest hardware compositing** (longer term): possible only if Android exposes a GPU driver or a GPU command/buffer bridge to the guest (for example on rooted devices with device-node access, or through a dedicated rendering service). It cannot be done reliably inside an unprivileged proot guest on stock Android.

The current APK keeps the working software guest path as the fallback while making the GPU path selectable and measurable once a real device-side EGL path is available.

## Box64 layer

- `box64` is a local patched build (`0.4.5-local-patched`) in `termub-assets/prebuilt/box64/`.
- `termub-x86_64-launcher`, `termub-scan64`, and `termub-wrapd` are built from source with the NDK for Android ARM64. They wrap x86_64 ELF executables to run through box64 without `LD_PRELOAD` and leave ARM64 binaries untouched.
- x86_64 glibc runtime libraries stay on Ubuntu 24.04 amd64 because they are independent of the ARM64 guest rootfs and are pinned by package hashes in the manifest. This is documented in `termub-assets/manifest.json`.
- `termub-assets/prebuilt/adb/adb` is rebuilt from `adb_client.c` with the NDK and installed as `/usr/bin/adb` in the guest.

## Asset pipeline and offline behavior

- `termub-assets/build.gradle` accepts only the canonical rootfs asset names (`ubuntu/ubuntu-2604-arm64.tar.gz` and its build copy `ubuntu-2604-arm64-provisioned.tar.gz`).
- The APK rootfs asset is treated as authoritative once it contains `/etc/termub-provisioned` or `/etc/termub-desktop-provisioned`; a later Gradle run cannot overwrite a desktop-provisioned rootfs with the raw download.
- `manifest.json` pins the Ubuntu Base 26.04.1 URL and SHA-256.
- Desktop provisioning still needs Docker with ARM64 QEMU emulation on the build machine (or CI). The base debug build downloads the rootfs directly.

## Risks and limits

- Stock Android proot cannot expose the Mali GPU to guest EGL; llvmpipe remains the real fallback until a supported Android/guest GPU bridge exists.
- Local migration testing had no Docker daemon, so the full Lomiri/Mir provisioning and CI smoke test could not be run here. CI runs that path with QEMU and verifies the packaged rootfs contents.
- Physical-device behavior (touch, rotation, frame rate, thermal limits, GPU renderer string) must be measured on the POCO X6 Pro after installing the built APK; it is not fabricated in this audit.
- The Lomiri build workflow installs NDK 27 if none is present, while the local SDK used NDK 24; both are build-time only and the guest payload is independent of the NDK version.
