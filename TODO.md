# TODO — UI / animation polish (`remote-generate`)

Status: `[ ]` todo · `[~]` in progress · `[x]` done (compiles; "device" = still needs on-phone feel check)

## 0. Setup
- [x] AGENTS.md / TODO.md / tools/check.sh
- [x] Off-device screenshot harness (`tools/snapshot/run.sh`)

## 1. Foundations
- [ ] pressable: no shrink flicker while scrolling, never stuck
- [ ] GradientBar / PulseDot: stop needless per-frame redraws; 0% draws nothing
- [ ] Shared bottom sheet: slide, grabber, drag-to-dismiss, reversible

## 2. Feed
- [ ] Shimmer placeholder per cell (shared drawable = wrong bounds)
- [ ] Rebind cells whose file arrives later / decode fails
- [ ] Heart burst invisible (overshoot drives alpha < 0)
- [ ] List swap transition, empty state, chip bar

## 3. Viewer
- [ ] Image stuck translucent when page-swipe animation is interrupted
- [ ] Hero-close lands off target after drag (scale not accounted for)
- [ ] Children keep pressed state when drag takes over (send CANCEL)
- [ ] Fling velocity for swipe/dismiss; sticky startDelay

## 4. Story / Wishlist / SR
- [ ] Theater: full rebuild on each store change flickers
- [ ] Reader: panel transitions, subtitle/finale motion
- [ ] Activity open/close transitions
- [ ] Wishlist / SR Lab list motion and consistency

## Log
