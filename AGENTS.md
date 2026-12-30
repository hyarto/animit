# AGENTS.md — animit / `remote-generate`

Cross-session memory. Read this and `TODO.md` first; update both as you go.

## Project
- Pure-Java Android client, **no Gradle, no AndroidX, no XML layouts** (all UI built in code).
- Sources: `app/src/com/hyarto/animit/remote/`. Build: `app/build_apk.sh` (aapt2 + javac + d8).
- `build_apk.sh` also compiles `app/jni` with NDK + QAIRT (not available in cloud sandboxes).

## Verify without NDK/QAIRT
- Fresh sandbox: `bash tools/setup_env.sh && . ~/.animit-env`.
- `tools/build_slim_apk.sh` — installable APK without native libs (UI feel-checks on a phone).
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

## Navigation
- `MainActivity` is the shell: `BottomNav` with 图流 / 收藏 / 沙龙 / 实验室 / 设置.
  图流+收藏 share one `ListView` (unseen feed is stashed while 收藏 is open); the rest are `Page`s,
  built lazily, `onShow/onHide` = tab selected and Activity started. Still Activities: Reader, Wishlist.
- Periodic sync lives in `AnimitApp.ForegroundTracker` (any screen visible). Don't add per-Activity tickers.
- Seen-marking must stay gated on "feed tab on screen" (`onScroll` in MainActivity).

## UI conventions
Run `bash tools/ui_lint.sh` before committing UI work (emoji-as-icon, gradients, stray accents).
- One accent, always solid: `UiKit.ACCENT` with `ON_ACCENT` text. No gradients, no second brand colour.
  `OK_GREEN` / `WARN_AMBER` are status text/dots only; `DANGER` is destructive/failed only.
- No emoji or text glyphs (↻ ✕ ‹ ★) as icons: add a glyph to `Icons`, attach with `uiKit.icon(textView, …)`.
- Screen title `uiKit.title()`; header buttons `uiKit.iconButton()`; CTA `uiKit.primary()`;
  chips `uiKit.pill()` + `uiKit.chipState()`; cards `SURFACE` + `CARD_RADIUS`, no coloured borders.
- Feedback for marking/starring stays on the control (badge pop, `Icons.pop`). **Never animate anything
  over the photo** — the user found the old big heart distracting.
- Settings rows: `SettingsKit`. Palette, curves, factories: `UiKit`; don't add one-off curves/colours.
- Press feedback: `UiKit.pressable(v)` (StateListAnimator; don't use touch listeners).
- Menus: `ActionSheet` (not AlertDialog lists; `addDestructive` asks twice). Custom sheets: `SheetLayer`.
  AlertDialog only for confirms / text input; themed by `AppDialog` in `res/values/styles.xml`.
- Activity transitions / window background: `res/values/styles.xml` (aapt2 needs `--auto-add-overlay`).

## Tools
- `tools/snapshot/compare.sh [ref]` — before/after PNGs of every changed screen (ImageMagick).
  `montage` crashes in the cloud sandbox; use `convert … +append`.
- Snapshot tests find buttons by text or `contentDescription`; keep descriptions stable.
- Set `git config user.name hyarto-bot; git config user.email bot@users.noreply.github.com` in a fresh clone.
