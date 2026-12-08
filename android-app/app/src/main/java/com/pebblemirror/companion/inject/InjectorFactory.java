package com.pebblemirror.companion.inject;

import android.content.Context;

import com.pebblemirror.companion.MirrorSettings;
import com.pebblemirror.companion.R;

/** Chooses the best available input injector for the current settings. */
public final class InjectorFactory {
    private InjectorFactory() {
    }

    public static GestureInjector create(int mode) {
        switch (mode) {
            case MirrorSettings.INJECTOR_ACCESSIBILITY:
                return new AccessibilityInjector();
            case MirrorSettings.INJECTOR_SHIZUKU:
                return new ShellInjector(ShellInjector.Mode.SHIZUKU);
            case MirrorSettings.INJECTOR_ROOT:
                return new ShellInjector(ShellInjector.Mode.ROOT);
            case MirrorSettings.INJECTOR_AUTO:
            default:
                if (AccessibilityInjector.isServiceAvailable()) {
                    return new AccessibilityInjector();
                }
                if (ShizukuCompat.isAvailable()) {
                    return new ShellInjector(ShellInjector.Mode.SHIZUKU);
                }
                if (ShellInjector.isRootAvailable()) {
                    return new ShellInjector(ShellInjector.Mode.ROOT);
                }
                return new NoopInjector();
        }
    }

    /** Localized description of the current (or auto-selected) injector. */
    public static String describe(Context context, int mode) {
        switch (mode) {
            case MirrorSettings.INJECTOR_ACCESSIBILITY:
                return context.getString(AccessibilityInjector.isServiceAvailable()
                        ? R.string.injector_desc_accessibility_on
                        : R.string.injector_desc_accessibility_off);
            case MirrorSettings.INJECTOR_SHIZUKU:
                if (!ShizukuCompat.isBinderAlive()) {
                    return context.getString(R.string.injector_desc_shizuku_not_running);
                }
                return context.getString(ShizukuCompat.hasPermission()
                        ? R.string.injector_desc_shizuku_granted
                        : R.string.injector_desc_shizuku_denied);
            case MirrorSettings.INJECTOR_ROOT:
                if (ShellInjector.isRootCheckPending()) {
                    return context.getString(R.string.injector_desc_root_checking);
                }
                return context.getString(ShellInjector.isRootAvailable()
                        ? R.string.injector_desc_root_available
                        : R.string.injector_desc_root_unavailable);
            case MirrorSettings.INJECTOR_AUTO:
            default:
                if (AccessibilityInjector.isServiceAvailable()) {
                    return context.getString(R.string.injector_desc_auto_accessibility);
                }
                if (ShizukuCompat.isAvailable()) {
                    return context.getString(R.string.injector_desc_auto_shizuku);
                }
                if (ShellInjector.isRootAvailable()) {
                    return context.getString(R.string.injector_desc_auto_root);
                }
                return context.getString(R.string.injector_desc_auto_none);
        }
    }

    private static final class NoopInjector implements GestureInjector {
        @Override
        public boolean tap(int x, int y) {
            return false;
        }

        @Override
        public boolean longPress(int x, int y) {
            return false;
        }

        @Override
        public boolean swipe(int x1, int y1, int x2, int y2, long durationMs) {
            return false;
        }

        @Override
        public boolean key(int key) {
            return false;
        }

        @Override
        public String describe() {
            return "Unavailable";
        }

        @Override
        public boolean isAvailable() {
            return false;
        }
    }
}
