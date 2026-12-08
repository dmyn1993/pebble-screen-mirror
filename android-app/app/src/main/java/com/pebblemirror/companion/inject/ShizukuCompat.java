package com.pebblemirror.companion.inject;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/** Small, defensive wrapper around the Shizuku API. */
public final class ShizukuCompat {
    private static final int BINARY_COMMAND_TIMEOUT_MS = 20000;
    private static final int BINARY_STREAM_LIMIT = 64 * 1024 * 1024;

    private ShizukuCompat() {
    }

    public static boolean isBinderAlive() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean hasPermission() {
        try {
            return Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isAvailable() {
        return isBinderAlive() && hasPermission();
    }

    public static void requestPermission(int requestCode) {
        try {
            Shizuku.requestPermission(requestCode);
        } catch (Throwable ignored) {
            // Shizuku is not running or is too old; the caller shows a hint.
        }
    }

    public static void openManager(Context context) {
        // Shizuku's manager package is moe.shizuku.privileged.api; some forks
        // and older builds use moe.shizuku.manager.
        for (String pkg : new String[]{"moe.shizuku.privileged.api", "moe.shizuku.manager"}) {
            Intent intent = context.getPackageManager().getLaunchIntentForPackage(pkg);
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                try {
                    context.startActivity(intent);
                    return;
                } catch (Throwable ignored) {
                    // Try the next known manager package.
                }
            }
        }
    }

    /**
     * Start a shell command as the Shizuku shell user and return its combined
     * stdout as a UTF-8 string. An empty string usually means success for
     * silent commands like {@code input tap}.
     */
    public static String run(String command) throws Exception {
        if (!isAvailable()) {
            throw new IllegalStateException("Shizuku is not available");
        }
        Process process = startProcess(new String[]{"sh", "-c", command});
        StringBuilder output = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.append(line).append('\n');
            }
        }
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroy();
                throw new IllegalStateException("Shell command timed out: " + command);
            }
        } catch (IllegalArgumentException e) {
            // Some Shizuku builds race between waitFor(timeout) and exitValue()
            // for very short-lived app_process helpers. The stdout reader has
            // already reached EOF at this point, so treat it as completed.
        }
        return output.toString();
    }

    /**
     * Run a shell command through Shizuku and return raw stdout bytes. Used by
     * the screenshot capture path, where the output is a binary PNG (or raw
     * PNG byte stream) rather than UTF-8 text.
     */
    public static byte[] runBinary(String command) throws Exception {
        if (!isAvailable()) {
            throw new IllegalStateException("Shizuku is not available");
        }
        Process process = startProcess(new String[]{"sh", "-c", command});
        Thread stderrDrain = new Thread(() -> drainQuietly(process.getErrorStream()),
                "pebble-shizuku-stderr");
        byte[] output;
        try {
            stderrDrain.setDaemon(true);
            stderrDrain.start();
        } catch (Throwable ignored) {
        }
        try (InputStream input = process.getInputStream()) {
            output = readAll(input, BINARY_STREAM_LIMIT);
        }
        try {
            if (!process.waitFor(BINARY_COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroy();
                throw new IllegalStateException("Shell command timed out: " + command);
            }
        } finally {
            if (process.isAlive()) {
                process.destroy();
            }
        }
        if (output == null || output.length == 0) {
            throw new IllegalStateException("Shell command returned no data: " + command);
        }
        return output;
    }

    /**
     * Start a long-running shell process as the Shizuku shell user. The caller
     * owns the returned process and must destroy it when done.
     */
    public static Process startProcess(String[] command) throws Exception {
        return invokeNewProcess(command);
    }

    private static byte[] readAll(InputStream input, int limit) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(1 << 20);
        byte[] chunk = new byte[64 * 1024];
        int total = 0;
        int read;
        while ((read = input.read(chunk)) != -1) {
            total += read;
            if (total > limit) {
                throw new IllegalStateException("Shell command output too large");
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    private static void drainQuietly(InputStream input) {
        if (input == null) {
            return;
        }
        try (InputStream stream = input) {
            byte[] buffer = new byte[4096];
            while (stream.read(buffer) != -1) {
                // Drain so the shell child never blocks on a full stderr pipe.
            }
        } catch (Throwable ignored) {
        }
    }

    private static volatile Method newProcessMethod;

    /**
     * Shizuku 13.1.5 made newProcess() private and points developers at
     * bindUserService(). For a handful of short shell commands and for the
     * screencap stream the deprecated process API is still the simplest option,
     * so call it through reflection. Revisit if a future Shizuku removes it.
     */
    private static Process invokeNewProcess(String[] command) throws Exception {
        try {
            Method method = newProcessMethod;
            if (method == null) {
                method = Shizuku.class.getDeclaredMethod(
                        "newProcess", String[].class, String[].class, String.class);
                method.setAccessible(true);
                newProcessMethod = method;
            }
            return (Process) method.invoke(null, command, null, null);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        }
    }
}
