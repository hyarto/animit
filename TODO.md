# TODO — UI / animation polish (`remote-generate`)

Status: `[ ]` todo · `[~]` in progress · `[x]` done (compiles; "device" = still needs on-phone feel check)

## 0. Setup
- [x] AGENTS.md / TODO.md / tools/check.sh
- [x] Off-device screenshot harness (`tools/snapshot/run.sh`)

## 1. Foundations
- [x] pressable: no shrink flicker while scrolling, never stuck
- [x] GradientBar / PulseDot: stop needless per-frame redraws; 0% draws nothing
- [x] Shared bottom sheet: slide, grabber, drag-to-dismiss, reversible

## 2. Feed
- [x] Shimmer placeholder per cell (shared drawable = wrong bounds)
- [x] Rebind cells whose file arrives later / decode fails
- [x] Heart burst invisible (overshoot drives alpha < 0)
- [x] List swap transition, empty state, chip bar

## 3. Viewer
- [x] Image stuck translucent when page-swipe animation is interrupted
- [x] Hero-close lands off target after drag (scale not accounted for)
- [x] Children keep pressed state when drag takes over (send CANCEL)
- [x] Fling velocity for swipe/dismiss; sticky startDelay

## 4. Story / Wishlist / SR
- [x] Theater: full rebuild on each store change flickers
- [x] Reader: panel transitions, subtitle/finale motion
- [x] Activity open/close transitions
- [x] Wishlist / SR Lab list motion and consistency

## UI step 2 (bottom nav)
- [x] Fix: new content only pulled while MainActivity resumed (ticker now in `AnimitApp.ForegroundTracker`)
- [x] Bottom navigation shell (`BottomNav`, `Page`, `Icons`): Theater + SR Lab are pages; feed list stashed while 收藏 is open; back → 图流
- [x] Settings as its own tab (`SettingsPage` + `SettingsKit` + `Toggle`), one accent; confirm before destructive clears
- [x] One selected-chip look (`UiKit.chipState`) on feed, filter sheet, salon, wishlist, SR lab; snapshot harness covers tabs + settings

## UI step 3 (v2.13.0): one style, quieter mark
- [x] Mark: removed full-screen heart; grid = small corner badge pop, viewer = button + icon pop,
      reader star = header button pop (device: judge strength + haptic pairing)
- [x] Line icons everywhere instead of emoji / text glyphs; same titles, header buttons, chips, CTA
- [x] Salon / reader / wishlist use `UiKit` tokens (dropped gold, lavender, pink→violet gradients)
- [x] `ActionSheet` for episode + wish menus; server delete now needs a second tap; themed dialogs
- [x] `tools/ui_lint.sh`, `tools/snapshot/compare.sh`, tests for quiet mark + action sheet

## Next: needs a real phone (ideally the Fold6)
- [ ] Step 2 feel check: tab switch motion, settings switches / segmented control, IME hiding the nav bar (API 30+)
- [ ] `bash app/build_apk.sh` with NDK + QAIRT (only javac/aapt2/d8 verified in the sandbox)
- [ ] Feel check: hero open/close, stagger entrances, sheet drag vs. ScrollView, predictive-back / activity transitions
- [ ] v2.13.0: ActionSheet (status/nav bar colours, predictive back), dialog background, chip row width
- [ ] Gesture thresholds (600dp/s flick, 72dp page, 90dp dismiss)
- [ ] Fold/unfold with viewer or reader open

## Ideas not done
- Header collapses while scrolling the feed
- Viewer: neighbour image follows the finger (real pager) instead of exit/enter
- Move remaining confirm / input AlertDialogs (settings clears, new series) into sheets
- Wishlist as an in-shell sub-page of 沙龙

## Log
- Polish pass: foundations, feed, viewer, story/reader/wishlist/SR, gesture regressions in `tools/snapshot`.
- UI step 2 (v2.12.0): bottom nav, pull-on-any-screen fix, settings page, unified chip style,
  `tools/setup_env.sh`, `tools/build_slim_apk.sh`. Snapshot harness: 3 tests, all passing.
- UI step 3 (v2.13.0): style unification + calmer mark animation. ui_lint 0 issues, 4 snapshot tests pass.
