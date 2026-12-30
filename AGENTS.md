# AGENTS.md — animit / `remote-generate`

Cross-session memory. Read this and `TODO.md` first; update both as you go.

## Project
- Pure-Java Android client, **no Gradle, no AndroidX, no XML layouts** (all UI built in code).
- Sources: `app/src/com/hyarto/animit/remote/`. Build: `app/build_apk.sh` (aapt2 + javac + d8).
- `build_apk.sh` also compiles `app/jni` with NDK + QAIRT (not available in cloud sandboxes).

## Verify without NDK/QAIRT
- `tools/check.sh` — aapt2 + javac + d8. Must pass before every commit.
  Needs JDK 17 and `$ANDROID_HOME` with `platforms/android-34`, `build-tools/34.0.0`.
- `tools/snapshot/run.sh` renders every screen with seeded fake data to `/tmp/snaps/*.png`
  (Robolectric native graphics, ~20 s after first run). Look at them after visual changes.
  It also runs touch-gesture assertions (viewer paging/dismiss, sheet drag, reader swipe).
  Software canvas: outline clipping / elevation are not rendered.
- No emulator in the sandbox (no KVM). Gesture/haptic feel needs a real device.

## Rules
- Small commits, push after each one to `origin/remote-generate`.
- Never commit tokens/credentials or put them in the remote URL.
- Keep user-facing language as it is (mixed 中文/English).
- Don't change sync/store/network behaviour in UI polish passes.

## UI conventions
- Palette, easing curves, factories: `UiKit`. Use them; don't add new one-off curves.
- Press feedback: `UiKit.pressable(v)` (StateListAnimator; don't use touch listeners).
- Bottom sheets: wrap content in `SheetLayer` (drag-to-dismiss, scrim, `setScroller`).
- Activity transitions / window background: `res/values/styles.xml` (aapt2 needs `--auto-add-overlay`).
