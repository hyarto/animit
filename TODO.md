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
- [ ] Theater: full rebuild on each store change flickers
- [ ] Reader: panel transitions, subtitle/finale motion
- [x] Activity open/close transitions
- [ ] Wishlist / SR Lab list motion and consistency

## Log
