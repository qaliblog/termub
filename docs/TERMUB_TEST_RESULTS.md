# TermUB Test Results

Date: 2026-12-27
Host: Linux x86_64, Android SDK at `/home/qali/Android/Sdk` (platforms 34/36, build-tools 30.0.3/36.0.0, NDK 24.0.8215888). Docker is not installed on this machine.

## Checks performed

| Check | Result | Details |
| --- | --- | --- |
| Manifest/version JSON parse | PASS | `termub-assets/manifest.json`, `termub-assets/config/termub-version.json` parse; Ubuntu URL pinned to the official 26.04.1 tarball with SHA-256 `5a1906794ced63a71a8119c3f211ef5f0bbe0a243001b4bbd41fdf80c5b219fd`. |
| Shell syntax | PASS (`bash -n`) | `termub-desktop-session`, `termub-desktop`, `termub-ubuntu`, `termub-ubuntu.sh`, `termub-provision`, `termub-shell-wrapper`, `provision-rootfs.sh`, `provision-desktop.sh`. |
| Workflow YAML parse | PASS | `debug_build.yml`, `lomiri_desktop_build.yml`, `attach_debug_apks_to_release.yml`. |
| Box64 layer rebuild from source | PASS | Built `termub-x86_64-launcher`, `termub-scan64`, `termub-wrapd` with NDK 24.0.8215888. No `com.qali.termdeb`, `com.qali.termbox`, or `debian-root` strings remain; wrappers use `com.qali.termub` / `files/ubuntu-root`. |
| Guest adb client rebuild | PASS | Built ARM64 static `adb` from `app/src/main/cpp/adb/adb_client.c` with NDK; APK ships ARM64 binary. |
| Ubuntu rootfs download and SHA-256 | PASS | Downloaded `ubuntu-base-26.04.1-base-arm64.tar.gz` (35,092,106 bytes) from `cdimage.ubuntu.com`; SHA-256 matched the manifest. |
| Gradle debug APK build | PASS | `./gradlew :termub-assets:prepareTermUBAssets :app:assembleDebug -PprovisionRootfs=false -PndkVersion=24.0.8215888`. Build used installed build-tools 36.0.0 and NDK override because local SDK has no NDK 29 and no accepted SDK licenses directory. |
| APK package identity | PASS | `com.qali.termub`, application label `TermUB`, versionName `0.118.0`. |
| APK signature check | PASS (debug cert) | `apksigner verify` succeeds with the project debug/test certificate. |
| Rootfs entry in APK | PASS | APK contains `assets/termub-runtime/ubuntu/ubuntu-2604-arm64.tar` (AGP decompresses `.tar.gz` assets to `.tar`). Decompressed SHA-256 `86071b226856ed1f1dbff8620adcf92b9bf1f1c87149a5085705a62c682c95df`; matches `gunzip -c ubuntu-base-26.04.1-base-arm64.tar.gz`. |
| APK runtime assets | PASS (with notes) | Contains `proot`, `box64`, rebuilt Box64 layer helpers, `box64-libs.tar.gz`, guest `adb`, TermUB config scripts, and the Ubuntu 26.04.1 rootfs. Rootfs tar hard links are rewritten as relative symlinks at asset preparation (`termub-assets/prebuilt/normalize-ubuntu-tar.py`) because Android app-data filesystems reject `link(2)` (`EACCES`), which previously left `/usr/bin/env` and the coreutils applets dangling. This terminal-only debug APK contains no `assets/termub-desktop` overlay; the overlay is staged only when the bundled rootfs carries `/etc/termub-desktop-provisioned`. |
| Unit tests | PARTIAL / BLOCKED (network) | First attempt failed resolving `org.robolectric:nativeruntime-dist-compat:1.0.0` (Maven Central timeout, then HTTP 429). After supplying that jar from a local mirror, `com.termux.app.TermuxActivityTest.testExtractUrls` ran and PASSED (1 test, 0 failures). `DeviceListWirelessTest` was skipped because Robolectric's runtime download of `android-all-instrumented-9-robolectric-4913185-2-i4.jar` stalled (partial 24 MB file); the remaining test classes did not run before the 280 s limit. No test assertion failed in any run; this is an environment network failure. |

## Produced APK

- Path: `app/build/outputs/apk/debug/termub_apt-android-7-debug_universal.apk`
- Size: 244,329,840 bytes (about 233 MiB; universal; includes all ABIs and runtime assets)
- SHA-256: `abdc6338ebc2690acddbc5134384f03236390069b8b1ef58f1da9bdca992ff70`
- Other split debug APKs are in `app/build/outputs/apk/debug/`.

This debug APK is installable and contains the real Ubuntu 26.04.1 ARM64 rootfs, proot, Box64, and TermUB scripts. It does not contain the Lomiri/Mir desktop payload because desktop provisioning and base rootfs provisioning need Docker with ARM64 QEMU emulation, which is not installed here. The base rootfs in this APK is the un-provisioned Ubuntu Base image; `termub-provision` installs systemd/dbus/ca-certificates/locales on first start when online, or CI can build a pre-provisioned rootfs.

## On-device test (POCO X6 Pro, 2026-12-27)

Device: Xiaomi 2311DRK48G (POCO X6 Pro), Android SDK 36, adb serial `BEVOWCOVNFWW95YX`, package `com.qali.termub` 0.118.0.

| Check | Result | Details |
| --- | --- | --- |
| Initial failure diagnosis | CONFIRMED | Ubuntu 26.04.1 Base rootfs contains 115 hard-link entries (114 coreutils applets -> `usr/bin/coreutils`, 1 `usr/bin/perl5.40.1` -> `usr/bin/perl`). Android app-data `link(2)` returns `EACCES`, so toybox tar left `/usr/lib/cargo/bin/coreutils/` empty and `/usr/bin/env` dangling. Proot aborted with `proot error: '/usr/bin/env' not found`. Separately, desktop overlay scripts were staged for every variant, so `TermuxActivity` routed this terminal-only APK into `LomiriDesktopActivity`, which looped reinstalling the raw rootfs; no terminal session was reachable. |
| Hard-link normalization + runtime validation | PASS | Rebuilt APK with hard links rewritten as relative symlinks. On-device extraction populated 114 coreutils entries, `/usr/bin/env` resolves, `validateTermUBRuntime` logged all checks PASS, and `files/.termub-runtime-ready-v2` was written. |
| Terminal launch inside Ubuntu | PASS | Process chain observed: `termub-shell-wrapper` -> `termub-ubuntu` -> `proot` -> `bash --login`. Screenshot shows the `root@localhost:~#` prompt and the `Welcome to TermUB Ubuntu!` banner with `Ubuntu 26.04 LTS (Resolute Raccoon) - ARM64`. `/etc/termub-provisioned` exists. |
| First-start provisioning | PARTIAL (fixed, not re-run from empty rootfs) | The first online apt run installed systemd/dbus but `apt-get install` stopped in process state `T` because GNU `timeout` moved it to a background process group. `termub-provision` now uses `timeout --foreground` and `</dev/null` for apt. On the device test the installed systemd/dbus made the bundled-packages branch finish immediately; a fresh full apt install with the fixed timeout was not re-run from an empty rootfs. |
| GPU probe | INFO | `files/android-gpu.txt` and logcat: `DEVICE=Xiaomi 2311DRK48G`, `ANDROID_GL_RENDERER=Mali-G615 MC6`, OpenGL ES 3.2, EGL 1.5, `VULKAN_LEVEL=unavailable`. |
| Desktop on this APK | NOT PRESENT | This terminal-only APK has no Lomiri/Mir binaries in the rootfs. A direct `LomiriDesktopActivity` launch logs that the APK does not include the desktop payload and no longer wipes the rootfs. A desktop APK must come from the `lomiri_desktop_build.yml` workflow (Docker + QEMU ARM64 provisioning). |

## Build warnings seen

- `box64-libs` asset preparation skipped 9 x86_64 runtime .deb downloads because the pinned Ubuntu 24.04 URLs return HTTP 404 (upstream pool revision drift): `libssl3t64`, `libcurl4t64`, `libbz2-1.0`, `libexpat1`, `libsqlite3-0`, `libxml2`, `libpng16-16t64`, `libfreetype6`, `libglib2.0-0t64`. The remaining 44 packages were packed. These libraries are for x86_64 Box64 apps only and are independent of the ARM64 Ubuntu 26.04.1 rootfs.
- The Gradle asset task called `build-adb-client.sh` without `ANDROID_HOME` set in the Gradle process, so the script produced a host x86-64 test binary, the asset verification rejected it, and the pipeline used the committed ARM64 prebuilt at `termub-assets/prebuilt/adb/adb` (rebuilt with NDK) as designed. CI sets the NDK environment.
- The Box64 layer Gradle asset step logged "No Android NDK found" for the same reason and used the freshly rebuilt committed helpers.

## Checks not run here

- Docker/QEMU ARM64 provisioning (`provision-rootfs.sh`) and Lomiri/Mir desktop provisioning plus guest smoke test (`provision-desktop.sh`): blocked because Docker is not installed on this host. CI workflow `lomiri_desktop_build.yml` runs these steps and verifies the packaged rootfs.
- Desktop APK on-device test (Lomiri/Mir compositor, framebuffer, input): not done; no desktop-provisioned rootfs or desktop APK could be built without Docker/QEMU here. Terminal launch and Ubuntu shell on the device were verified; no desktop FPS, frame time, touch, or rotation measurement is available.
- Real hardware GPU rendering inside the proot guest: not available on stock Android (no `/dev/dri` or Mali nodes exposed); the session logs the llvmpipe fallback. The GPU probe/renderer selection and Android-side capability probe are included so a native GPU bridge can be added without changing the desktop layout.
