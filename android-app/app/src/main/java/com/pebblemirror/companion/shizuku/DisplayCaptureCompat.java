package com.pebblemirror.companion.shizuku;

import android.graphics.Rect;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.IBinder;
import android.view.Surface;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Reflection helpers for mirroring the physical display into a VirtualDisplay
 * whose output Surface is a MediaCodec encoder input.
 *
 * <p>This is a trimmed, self-contained adaptation of the display wrappers from
 * <a href="https://github.com/Genymobile/scrcpy">scrcpy</a> (Apache License 2.0),
 * see {@code docs/THIRD_PARTY_NOTICES.md}. It runs inside an {@code app_process}
 * process started as shell/root (through Shizuku), where hidden APIs can be
 * used without the normal app-process restrictions.</p>
 */
final class DisplayCaptureCompat {
    private static final String TAG = "PebbleMirrorVideoHelper";

    static final class DisplayData {
        final int width;
        final int height;
        final int rotation;
        final int layerStack;
        final int densityDpi;

        DisplayData(int width, int height, int rotation, int layerStack, int densityDpi) {
            this.width = width;
            this.height = height;
            this.rotation = rotation;
            this.layerStack = layerStack;
            this.densityDpi = densityDpi;
        }
    }

    private static Object displayManagerGlobal;
    private static Method getDisplayInfoMethod;
    private static Method createVirtualDisplayMethod;
    private static Method surfaceControlCreateDisplay;
    private static Method surfaceControlOpenTransaction;
    private static Method surfaceControlCloseTransaction;
    private static Method surfaceControlSetDisplaySurface;
    private static Method surfaceControlSetDisplayProjection;
    private static Method surfaceControlSetDisplayLayerStack;
    private static Method surfaceControlDestroyDisplay;

    private DisplayCaptureCompat() {
    }

    private static synchronized Object displayManagerGlobal() throws Exception {
        if (displayManagerGlobal == null) {
            Class<?> clazz = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Method getInstance = clazz.getDeclaredMethod("getInstance");
            getInstance.setAccessible(true);
            displayManagerGlobal = getInstance.invoke(null);
        }
        return displayManagerGlobal;
    }

    static DisplayData getDisplayInfo(int displayId) throws Exception {
        Object manager = displayManagerGlobal();
        Method method = getDisplayInfoMethod;
        if (method == null) {
            method = manager.getClass().getMethod("getDisplayInfo", int.class);
            method.setAccessible(true);
            getDisplayInfoMethod = method;
        }
        Object info = method.invoke(manager, displayId);
        if (info == null) {
            throw new IllegalStateException("display info unavailable for display " + displayId);
        }
        Class<?> clazz = info.getClass();
        int width = intField(clazz, info, "logicalWidth", 0);
        int height = intField(clazz, info, "logicalHeight", 0);
        int rotation = intField(clazz, info, "rotation", 0);
        int layerStack = intField(clazz, info, "layerStack", 0);
        int density = intField(clazz, info, "logicalDensityDpi", 160);
        if (width <= 0 || height <= 0) {
            throw new IllegalStateException("invalid display size " + width + "x" + height);
        }
        return new DisplayData(width, height, rotation, layerStack, density);
    }

    private static int intField(Class<?> clazz, Object instance, String name, int fallback) {
        try {
            Field field = clazz.getDeclaredField(name);
            field.setAccessible(true);
            return field.getInt(instance);
        } catch (Throwable t) {
            return fallback;
        }
    }

    /**
     * Preferred path (used by scrcpy as well): the hidden static
     * {@code DisplayManager.createVirtualDisplay(name, width, height,
     * displayIdToMirror, surface)} method. It mirrors the physical display and
     * lets the display service scale it to width x height directly into our
     * encoder input Surface.
     */
    static VirtualDisplay createMirrorVirtualDisplay(String name, int width, int height,
                                                     int displayIdToMirror, Surface surface)
            throws Exception {
        Method method = createVirtualDisplayMethod;
        if (method == null) {
            Class<?> clazz = Class.forName("android.hardware.display.DisplayManager");
            method = clazz.getMethod("createVirtualDisplay", String.class, int.class,
                    int.class, int.class, Surface.class);
            method.setAccessible(true);
            createVirtualDisplayMethod = method;
        }
        return (VirtualDisplay) method.invoke(null, name, width, height,
                displayIdToMirror, surface);
    }

    private static synchronized void initSurfaceControl() throws Exception {
        if (surfaceControlCreateDisplay != null) {
            return;
        }
        Class<?> clazz = Class.forName("android.view.SurfaceControl");
        surfaceControlCreateDisplay = clazz.getMethod("createDisplay",
                String.class, boolean.class);
        surfaceControlOpenTransaction = clazz.getMethod("openTransaction");
        surfaceControlCloseTransaction = clazz.getMethod("closeTransaction");
        surfaceControlSetDisplaySurface = clazz.getMethod("setDisplaySurface",
                IBinder.class, Surface.class);
        surfaceControlSetDisplayProjection = clazz.getMethod("setDisplayProjection",
                IBinder.class, int.class, Rect.class, Rect.class);
        surfaceControlSetDisplayLayerStack = clazz.getMethod("setDisplayLayerStack",
                IBinder.class, int.class);
        surfaceControlDestroyDisplay = clazz.getMethod("destroyDisplay", IBinder.class);
    }

    /** Fallback path: create a display token and project the physical display into it. */
    static IBinder createSurfaceControlDisplay(String name) throws Exception {
        initSurfaceControl();
        boolean secure = Build.VERSION.SDK_INT < 30
                || (Build.VERSION.SDK_INT == 30 && !"S".equals(Build.VERSION.CODENAME));
        return (IBinder) surfaceControlCreateDisplay.invoke(null, name, secure);
    }

    static void setDisplaySurface(IBinder displayToken, Surface surface,
                                  Rect deviceRect, Rect displayRect, int layerStack)
            throws Exception {
        initSurfaceControl();
        surfaceControlOpenTransaction.invoke(null);
        try {
            surfaceControlSetDisplaySurface.invoke(null, displayToken, surface);
            surfaceControlSetDisplayProjection.invoke(null, displayToken, 0,
                    deviceRect, displayRect);
            surfaceControlSetDisplayLayerStack.invoke(null, displayToken, layerStack);
        } finally {
            surfaceControlCloseTransaction.invoke(null);
        }
    }

    static void destroyDisplay(IBinder displayToken) {
        if (displayToken == null) {
            return;
        }
        try {
            initSurfaceControl();
            surfaceControlDestroyDisplay.invoke(null, displayToken);
        } catch (Throwable ignored) {
            // Best effort; process exit releases it anyway.
        }
    }

    static void log(String message) {
        System.err.println(TAG + ": " + message);
    }
}
