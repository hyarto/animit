package com.hyarto.animit.remote;

import android.content.Context;
import android.os.Build;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.HapticFeedbackConstants;
import android.view.View;

/**
 * Precision X-axis linear resonant actuator (LRA) haptic engine.
 * Uses Android 11+ VibrationEffect.Composition primitives with clean API 29-30 fallbacks:
 *  - openDetail(): crisp two-stage mechanical "ka-da" shutter/latch click
 *  - markSwitch(on): instant tactile toggle switch (crisp snap-in ON vs light release OFF)
 *  - paperFriction(progress): micro-grain dry friction tick while sliding a photo card away
 *  - paperDetent(): subtle threshold notch when crossing the dismiss boundary
 *  - paperDismiss(): soft 3-tap decaying card/paper flick-away swoosh
 *  - paperSnapBack(): gentle settle thud when returning to center
 */
final class Haptics {
    private final Vibrator vibrator;
    private final boolean hasClick;
    private final boolean hasTick;
    private final boolean hasLowTick;
    private final boolean hasQuickFall;
    private volatile int level = 1; // 0 = light, 1 = normal, 2 = strong
    private volatile float strength = 1.0f;

    void setLevel(int lvl) {
        int c = Math.max(0, Math.min(2, lvl));
        this.level = c;
        this.strength = (c == 0) ? 0.62f : (c == 2 ? 1.32f : 1.0f);
    }

    int getLevel() {
        return level;
    }

    private float sc(float base) {
        return Math.max(0.08f, Math.min(1.0f, base * strength));
    }

    Haptics(Context ctx) {
        Vibrator v = null;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = (VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (vm != null) v = vm.getDefaultVibrator();
            } else {
                v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (v != null && !v.hasVibrator()) v = null;
        } catch (Throwable ignored) {
            v = null;
        }
        this.vibrator = v;

        boolean pClick = false, pTick = false, pLowTick = false, pFall = false;
        if (v != null && Build.VERSION.SDK_INT >= 30) {
            try {
                pClick = v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK);
                pTick = v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK);
                if (Build.VERSION.SDK_INT >= 31) {
                    pLowTick = v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK);
                }
                pFall = v.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_QUICK_FALL);
            } catch (Throwable ignored) {
            }
        }
        this.hasClick = pClick;
        this.hasTick = pTick;
        this.hasLowTick = pLowTick;
        this.hasQuickFall = pFall;
    }

    /** Crisp mechanical "咔哒" click when opening an image into detail viewer. */
    void openDetail(View fallbackView) {
        if (vibrator != null && Build.VERSION.SDK_INT >= 30 && hasClick && hasTick) {
            VibrationEffect eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, sc(0.40f), 0)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, sc(0.78f), 12)
                    .compose();
            play(eff);
            return;
        }
        if (vibrator != null) {
            play(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK));
        } else if (fallbackView != null) {
            fallbackView.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
        }
    }

    /** Instant crisp mechanical switch feel for Mark ON / OFF. */
    void markSwitch(View fallbackView, boolean markedOn) {
        if (vibrator != null && Build.VERSION.SDK_INT >= 30 && hasClick && hasTick) {
            VibrationEffect.Composition comp = VibrationEffect.startComposition();
            if (markedOn) {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, sc(0.88f), 0);
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, sc(0.45f), 24);
            } else {
                comp.addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, sc(0.52f), 0);
                int second = hasLowTick
                        ? VibrationEffect.Composition.PRIMITIVE_LOW_TICK
                        : VibrationEffect.Composition.PRIMITIVE_TICK;
                comp.addPrimitive(second, sc(0.30f), 16);
            }
            play(comp.compose());
            return;
        }
        if (vibrator != null) {
            play(VibrationEffect.createPredefined(
                    markedOn ? VibrationEffect.EFFECT_HEAVY_CLICK : VibrationEffect.EFFECT_TICK));
        } else if (fallbackView != null) {
            fallbackView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        }
    }

    /** Ultra-fine micro-grain friction tick while sliding the photo card away like paper. */
    void paperFriction(float progress01) {
        if (vibrator == null) return;
        float p = Math.max(0f, Math.min(1f, progress01));
        if (Build.VERSION.SDK_INT >= 31 && hasLowTick) {
            float amp = sc(0.14f + 0.12f * (1f - p * 0.4f));
            VibrationEffect eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, amp, 0)
                    .compose();
            play(eff);
            return;
        }
        if (Build.VERSION.SDK_INT >= 30 && hasTick) {
            float amp = sc(0.15f + 0.08f * (1f - p * 0.4f));
            VibrationEffect eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, amp, 0)
                    .compose();
            play(eff);
            return;
        }
        if (vibrator.hasAmplitudeControl()) {
            play(VibrationEffect.createOneShot(6, Math.max(15, Math.min(255, Math.round(28 * strength)))));
        }
    }

    /** Crisp detent notch when drag crosses the dismiss release threshold. */
    void paperDetent() {
        if (vibrator == null) return;
        if (Build.VERSION.SDK_INT >= 30 && hasTick) {
            VibrationEffect eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, sc(0.50f), 0)
                    .compose();
            play(eff);
            return;
        }
        play(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK));
    }

    /** Crisp card-turn haptic when swiping left/right to next/prev photo in viewer. */
    void pageFlip() {
        if (vibrator == null) return;
        if (Build.VERSION.SDK_INT >= 31 && hasTick && hasLowTick) {
            VibrationEffect eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, sc(0.38f), 0)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, sc(0.22f), 10)
                    .compose();
            play(eff);
            return;
        }
        if (Build.VERSION.SDK_INT >= 30 && hasTick) {
            play(VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, sc(0.36f), 0).compose());
            return;
        }
        play(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK));
    }

    /** Decaying 3-grain paper-flick swoosh when dismissing the photo. */
    void paperDismiss() {
        if (vibrator == null) return;
        if (Build.VERSION.SDK_INT >= 31 && hasLowTick && hasTick) {
            VibrationEffect eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, sc(0.36f), 0)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, sc(0.28f), 11)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, sc(0.15f), 13)
                    .compose();
            play(eff);
            return;
        }
        if (Build.VERSION.SDK_INT >= 30 && hasQuickFall) {
            VibrationEffect eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_QUICK_FALL, sc(0.45f), 0)
                    .compose();
            play(eff);
            return;
        }
        if (Build.VERSION.SDK_INT >= 30 && hasTick) {
            VibrationEffect eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, sc(0.34f), 0)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, sc(0.18f), 14)
                    .compose();
            play(eff);
            return;
        }
        play(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK));
    }

    /** Soft settle when drag releases before threshold and springs back. */
    void paperSnapBack() {
        if (vibrator == null) return;
        if (Build.VERSION.SDK_INT >= 31 && hasLowTick) {
            VibrationEffect eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, sc(0.28f), 0)
                    .compose();
            play(eff);
        } else if (Build.VERSION.SDK_INT >= 30 && hasTick) {
            VibrationEffect eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, sc(0.25f), 0)
                    .compose();
            play(eff);
        }
    }

    /** Warm double confirmation pulse (e.g. batch HQ export completed). */
    void confirmDone() {
        if (vibrator == null) return;
        if (Build.VERSION.SDK_INT >= 30 && hasClick && hasTick) {
            VibrationEffect eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, sc(0.42f), 0)
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_CLICK, sc(0.75f), 55)
                    .compose();
            play(eff);
            return;
        }
        play(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK));
    }

    /** Light crisp UI tick for chips, zoom double-tap, Save, Close. */
    void tick(View fallbackView) {
        if (vibrator != null && Build.VERSION.SDK_INT >= 30 && hasTick) {
            VibrationEffect eff = VibrationEffect.startComposition()
                    .addPrimitive(VibrationEffect.Composition.PRIMITIVE_TICK, sc(0.34f), 0)
                    .compose();
            play(eff);
            return;
        }
        if (vibrator != null) {
            play(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK));
        } else if (fallbackView != null) {
            fallbackView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        }
    }

    private void play(VibrationEffect eff) {
        if (vibrator == null || eff == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                VibrationAttributes attrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH);
                vibrator.vibrate(eff, attrs);
            } else {
                vibrator.vibrate(eff);
            }
        } catch (Throwable ignored) {
        }
    }
}
