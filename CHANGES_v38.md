# v38: Screen Orientation Controller

A new tool that forces the screen orientation in every app, and keeps it until you turn it off.

## What it does
- Modes (one at a time): Portrait (up), Reverse portrait (down), Landscape left, Landscape right (reverse landscape),
  Both portraits, Both landscapes, All four directions (these three follow the sensor inside the directions you picked).
- ON stays on until you switch it off. Tap the lit mode again, or press Off, to go back to the phone's normal auto-rotate.
- The saved choice comes back after the sidebar restarts, after the accessibility service reconnects and after a reboot.
- The phone's own auto-rotate switch is never touched.

## How
Android has no lock-rotation API for normal apps, so `OrientationLock.kt` adds a 1x1 invisible, untouchable overlay window
whose `screenOrientation` the system obeys for whatever app is in front. Removing the window = auto-rotate again.
Window type: accessibility overlay when Pragon's accessibility service is on, otherwise "Display over other apps".

## Where
- Smart Sidebar, Control tab: new block SCREEN ORIENTATION (a Lock ON/OFF button plus the mode buttons), and an "Orientation"
  tile beside "All tools". It is a normal block, so Edit sections can move or hide it.
- Tools hub (tools.html): new tile "Screen orientation" with a switch and the mode buttons; one screen of its own (`OrientScreen`).

## Files
New: `OrientationLock.kt`. Changed: `Sidebar.kt`, `ToolsActivity.kt` (Bridge: orientState / orientSet / orientOff),
`FeatureScreens.kt`, `AndroidManifest.xml`, `tools.html`, `PragonAccessibilityService.kt`, `BatteryReminder.kt` (boot).

## Not tested
Not compiled or run (no Android SDK in the sandbox). On the phone, check:
1. Sidebar > Control > SCREEN ORIENTATION: tap Landscape left, open another app -> it stays landscape; rotate the phone -> it does not change.
2. Tap Reverse portrait -> the screen turns upside down (some phones refuse it; that is a phone setting, not the app).
3. Tap the lit mode again, or Off -> normal auto-rotate returns.
4. Tools > Screen orientation: the switch and buttons show the same state as the sidebar.
5. Without the accessibility service and without "Display over other apps": it says what to allow and opens that screen.
6. Restart the phone with a lock on: the lock returns (the accessibility service or sidebar must start).

## Mirror (added to v38)
Two buttons below Off, in the sidebar block and the Tools screen: Mirror left-right and Mirror up-down (either or both).
For a DIY projector. VIEW ONLY: touches land on the real, unflipped screen.

- `MirrorService.kt` captures the screen into a TextureView (no bitmap copies), flips it with scaleX/scaleY = -1 and shows it
  in a full-screen, untouchable overlay. Works on top of any orientation lock.
- Android asks for screen-capture permission every time Mirror starts. It is never restored by itself after a reboot.
- IMPORTANT: choose "A single app" in Android's prompt (Android 14+) and pick the app to project. If "Entire screen" is
  captured, the capture contains the mirror overlay itself and the picture freezes (feedback). On Android 13 or older only
  "Entire screen" exists, so Mirror will not work there.
- Protected video (Netflix and similar) shows black. Capturing and redrawing is warm: watch the phone's temperature in the projector box.
- New: `MirrorService.kt` (service + `MirrorConsentActivity`). Changed: `Sidebar.kt`, `ToolsActivity.kt`, `tools.html`, `AndroidManifest.xml`.

Not compiled or run. Check on the phone: Mirror left-right -> prompt -> "A single app" -> pick a video app -> its picture shows flipped;
second button flips up-down live; pressing a lit button until both are off stops it; rotate the phone (or use the orientation lock) and the picture follows.
