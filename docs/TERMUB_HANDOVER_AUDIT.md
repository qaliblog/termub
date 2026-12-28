# TermUB Handover Audit

**Commit audited:** `504cce113c8674e7a58e6cca8a69eec329938b4e` (`master`)
**Target device:** POCO X6 Pro 5G (`2311DRK48G` / `duchamp_global`, Dimensity 8300 Ultra, ARM64)
**Guest stack:** Ubuntu 26.04.1 LTS (Resolute) ARM64 under `proot`, Mir 2.25.2 (`mir:virtual` + `mir:egl-generic` / `llvmpipe LLVM 22.1.2`), Lomiri Shell (nested via `mir:wayland`), `termub-mir-bridge` (`wlr-screencopy` + `wlr-virtual-pointer` + `zwp_virtual_keyboard_v1`).
**Audit date:** 2026-12-27

---

## 1. Current Architecture

```
Android (LomiriDesktopActivity / LomiriDesktopView / LomiriDesktopDisplay)
  ├─ Shared mmap framebuffer: files/termub-desktop/fb.buf (32-byte header + ARGB_8888)
  │    Bound into guest as /run/termub/fb.buf
  ├─ Abstract AF_UNIX input socket: @termub-desktop-input (24-byte LE records)
  └─ TermuxService -> bash $PREFIX/bin/termub-desktop -> proot -> /usr/local/bin/termub-desktop-session
        ├─ session D-Bus (/run/termub/runtime/bus)
        ├─ system D-Bus  (/run/dbus/system_bus_socket, proot-safe config)
        ├─ outer Mir: mir_demo_server --platform-display-libs mir:virtual
        │             --platform-rendering-libs mir:egl-generic
        │             --platform-input-lib termub:input-stub
        │             --virtual-output WxH --console-provider none --screen-rotation
        │             -> /run/termub/runtime/wayland-0
        ├─ termub-mir-bridge (Wayland client of wayland-0)
        │    ├─ wlr-screencopy -> pixel swizzle BGRA->RGBA + diff -> fb.buf
        │    └─ input socket -> zwlr_virtual_pointer_v1 + zwp_virtual_keyboard_v1
        └─ lomiri --mode=full-shell (nested on wayland-0 via mir:wayland)
             ├─ MIR_SERVER_PLATFORM_INPUT_LIB=mir:wayland
             ├─ QT_QPA_PLATFORM=mirserver
             └─ -> /run/termub/runtime/wayland-1
```

## 2. Verified Existing Functionality (Preserved)

- APK builds cleanly and installs on POCO X6 Pro (`com.qali.termub`).
- Ubuntu 26.04 ARM64 rootfs extracts once and persists across launches (`files/ubuntu-root`, `.termub-runtime-ready-v2`).
- Mir 2.25.2 outer compositor starts in ~0.6s (`wayland-0`).
- Lomiri Shell nested server starts in ~0.75s (`wayland-1`).
- `termub-mir-bridge` connects to `@termub-desktop-input`, creates virtual pointer on the outer seat, and captures non-black frames (wallpaper + top panel clock `21:18`).
- `termub-desktop` / `termub-desktop-session` overlay versioning via SHA-256 fingerprint works.
- Mini-keyboard (`ExtraKeysView`) and `TERMINAL` switcher button work.

## 3. Reproduced Defects & Exact Root Causes

### Problem A: Slow Desktop Startup (and Double-Start on Rotation)

Measured on device (`files/termub-desktop/host.log`, `pid=31002`, warm start):

| Stage | Elapsed |
|---|---:|
| Host script start -> entering Ubuntu (`proot`) | +0.093s |
| Session D-Bus ready | +0.260s |
| Desktop geometry read (`340x600`) | +0.408s |
| System D-Bus launched | +0.532s |
| Leftover process cleanup | +0.660s |
| **`termub-egl-probe` (runs every start)** | **+1.084s (+0.42s wasted)** |
| `mir_demo_server` started | +1.290s |
| `wayland-0` accepting connections | +1.899s (0.61s) |
| `termub-mir-bridge` started | +1.983s |
| `lomiri` started | +2.262s |
| `wayland-1` accepting connections | +3.016s (0.75s) |
| First non-black frame in `fb.buf` | +9.715s (6.70s after `wayland-1`) |

Additional startup issues found:
1. **Double-session spawn on rotation (`host.log`):** `pid=30823` was started at `21:13:53`, then killed and restarted as `pid=31002` at `21:13:56` (+3s wasted). Same happened in landscape at `21:05:50` -> `21:05:53`.
2. **`termub-egl-probe` runs on every start (~420ms)** even though the guest renderer (`llvmpipe`) and `/dev/dri` state are unchanged across desktop restarts.
3. **`termub-desktop-session` spawns `sleep` / polling overhead and prints `No leftover compositor processes remain` after running `pkill` + `ps` on cold starts**; also `start_desktop_services` has no way to skip unneeded checks.
4. **Android UI shows only a spinner with no real stage names** while waiting 9–10s for the first frame.

### Problem B: Missing Lomiri Left-Side Launcher

Reproduced on device screenshot (`/tmp/opencode/termub-diag/current.png`): only the dark top panel with clock (`21:18`) and aubergine wallpaper appear; the left-side launcher bar is completely absent.

**Verified root causes (from device `dconf dump` and `/usr/share/lomiri/OrientedShell.qml`):**
1. **`OrientedShell.qml` lines 123–142 overwrites `usage-mode` back to `'Staged'` on every start:**
   - `dconf dump /com/lomiri/shell/` on the device proves commit `504cce1`'s `gsettings` writes *did* persist `form-factor='Desktop'`, `autohide-launcher=false`, `lowgfx=true`, `enable-blur=false`, etc.
   - **However**, `usage-mode` was reset to `'Staged'`!
   - Why? `OrientedShell.qml` enforces:
     ```qml
     if (Math.min(root.width, root.height) > units.gu(60)) {
         if (pointerInputDevices === 0) {
             lomiriSettings.usageMode = "Staged";
         }
     } else {
         lomiriSettings.usageMode = "Staged";
     }
     ```
   - With default `GRID_UNIT_PX=8`, `units.gu(60) = 480px`. Both `340x600` (`min=340`) and `906x300` (`min=300`) are strictly below `480px`.
   - And `lomiri.log` explicitly records:
     `qml: Calculating new usage mode. Pointer devices: 0 current mode: Staged old device count 0 root width: 340 height: 600`
   - As `com.lomiri.Shell.gschema.xml` states: *"This will only be applied in windowed mode. In staged mode, the launcher will always hide."*
2. **Default launcher items point to uninstalled phone apps:**
   - `com.lomiri.Shell.Launcher items` defaults to dialer, messaging, addressbook, system-settings, openstore, camera, gallery, morph-browser.
   - On the device, only `lomiri-system-settings.desktop` and `lomiri-terminal-app.desktop` are installed (plus `org.gnome.Zenity.desktop`). Even when the launcher shows, 7 of 8 icons are invalid!

### Problem C: Slow Screen Rotation & Double Restart

Reproduced in device `logcat`:
- `00:43:50.590`: `Sending Ctrl-Alt-Right to the compositor to rotate its output to 340x600`
- `00:43:53.606`: `The compositor did not rotate its output within 3000ms; restarting the desktop instead`
- `00:43:53.656`: **Calls `requestRotation()` a SECOND time** (Broken pipe writing into dead input socket!)
- `00:43:53.844`: Starts `pid=30823`
- `00:43:56.682`: **3000ms timeout fires AGAIN**, kills `pid=30823`, starts `pid=31002`!
- Total rotation latency: **16.3 seconds** (`00:43:50.5` -> first frame `00:44:06.9`).

**Verified root causes:**
1. **`termub-mir-bridge.c` `inject_modifiers()` never calls `zwp_virtual_keyboard_v1_modifiers()`!**
   - Under Wayland `zwp_virtual_keyboard_v1`, sending `KEY_LEFTCTRL` / `KEY_LEFTALT` via `key()` alone does NOT update XKB modifier state (`depressed`/`latched`/`locked`/`group`).
   - So `mir_demo_server --screen-rotation` only received plain `Right Arrow`, never `Ctrl+Alt+Right`!
   - Also, `zwp_virtual_keyboard_v1_key()` expects XKB keycodes (`evdev + 8`) depending on keymap, or raw evdev; we must verify on-device whether `mir_demo_server --screen-rotation` rotates immediately once `modifiers()` is sent (and check `mir_demo_server` logs).
2. **`LomiriDesktopActivity.restartSession()` does not prevent `syncSessionToSurface()` from re-entering `requestRotation()` while the restart is in progress!**
   - `restartSession()` sets `mFastRotationPending = false` and starts killing processes on a background thread, leaving `mSessionGeometryWidth` at the old orientation.
   - `syncSessionToSurface()` does not check `if (mRestartInProgress) return;`, so 50ms later it triggers `requestRotation()` again — causing a **double 3s timeout and double guest restart**.

### Problem D: Cursor Visible, But Clicking/Dragging/Scrolling Incomplete

**Verified root causes:**
1. **`LomiriDesktopView.java` never sends `DOWN` during `TOUCH` mode drag:**
   - `ACTION_DOWN` only calls `movePointerTo()`.
   - `ACTION_MOVE` only calls `movePointerTo()` — never `TOUCH_ACTION_DOWN`! So dragging windows, resizing, selecting text, and edge-swiping the launcher are impossible.
   - `ACTION_UP` with `!mMoved` fires `DOWN` and `UP` back-to-back in the same microsecond.
2. **No scrolling support at all:** neither two-finger scroll nor mouse wheel (`AXIS_VSCROLL`/`AXIS_HSCROLL`) is translated to `zwlr_virtual_pointer_v1_axis`.
3. **No physical mouse support:** `onGenericMotionEvent()` is not overridden; hover motion, secondary button, middle button, and scroll wheel are ignored.
4. **`drawPointerCursor()` allocates `new Path()` and two `new Paint()` objects on every `onDraw()` frame.**
5. **`updateCursorViewFromPointer()` uses `mFrameWidth`/`mFrameHeight` instead of `display.getInputWidth()`/`getInputHeight()`.**
6. **`termub-mir-bridge.c` input protocol lacks scroll (`INPUT_TYPE_SCROLL`), middle button (`BTN_MIDDLE`), and proper `zwp_virtual_keyboard_v1_modifiers()` state tracking.**
7. **On `ACTION_CANCEL` or focus loss**, no button-up guarantee is tracked if a button is held down.

## 4. Proposed Fixes (Implementation Plan)

1. **Startup & Rotation Lifecycle (`LomiriDesktopActivity.java`, `LomiriDesktopView.java`, `termub-desktop-session`):**
   - Guard `syncSessionToSurface()` with `mRestartInProgress` to eliminate the double-restart bug immediately.
   - Cache `termub-egl-probe` result in `/run/termub/runtime/gpu-probe.cache` (skipping 420ms per start when unchanged).
   - Add real stage-by-stage progress reporting on the loading UI (reading actual milestones from the session/framebuffer rather than fake percentages).
   - Ensure `LomiriDesktopActivity` avoids starting a stale remembered orientation when layout is already known within milliseconds.
2. **Live Rotation (`termub-mir-bridge.c`, `LomiriDesktopActivity.java`):**
   - Fix `zwp_virtual_keyboard_v1_modifiers()` in `termub-mir-bridge.c` (track depressed Ctrl/Alt/Shift bits and emit `modifiers` event before and after key presses).
   - Test `Ctrl+Alt+Right` live rotation on `mir_demo_server --screen-rotation` directly on the POCO X6 Pro.
   - Keep a fast, leak-free fallback if a compositor ever ignores rotation, without double-firing.
3. **Real Lomiri Launcher (`termub-desktop-session`):**
   - Set `GRID_UNIT_PX` appropriately (test `GRID_UNIT_PX=4` or `5` for crisp desktop scaling AND so `Math.min(w, h) > units.gu(60)` in both portrait and landscape!).
   - Configure `com.lomiri.Shell.Launcher items` to real installed `.desktop` entries (`lomiri-terminal-app.desktop`, `lomiri-system-settings.desktop`, etc.) so the launcher shows working icons.
   - Ensure `usage-mode=Windowed`, `autohide-launcher=false`, `form-factor=Desktop` take effect and verify via real device screenshot + tapping icons to open Terminal / Settings.
4. **Full Mouse & Pointer Implementation (`termub-mir-bridge.c`, `LomiriDesktopDisplay.java`, `LomiriDesktopView.java`):**
   - Add `INPUT_TYPE_SCROLL` (`axis` events) and `BTN_MIDDLE` support to `termub-mir-bridge.c` and `LomiriDesktopDisplay.java`.
   - Fix `TOUCH` mode in `LomiriDesktopView.java`: real `DOWN` on press, `MOVE` while held (supports dragging windows, resizing, edge-swiping, text selection), guaranteed `UP` on `ACTION_UP`/`ACTION_CANCEL`/detach.
   - Support long-press right-click (only when finger hasn't moved past slop) with visual feedback or clean tap suppression.
   - Support two-finger vertical/horizontal scroll gestures.
   - Implement `onGenericMotionEvent()` for physical USB/Bluetooth mice (hover, buttons, wheel scroll).
   - Pre-allocate cursor `Path` and `Paint` objects (zero per-frame allocations in `onDraw()`).
   - Align cursor coordinates with `display.getInputWidth()`/`getInputHeight()` and handle rotation cleanly.
5. **Rendering Optimization:**
   - Verify frame pacing and pixel copy loop in `termub-mir-bridge.c`.
   - Add lightweight optional input/render diagnostics toggle (off in production spam).