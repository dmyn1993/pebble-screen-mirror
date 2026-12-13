package com.pebblemirror.companion.shizuku;

import android.graphics.Rect;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;

import java.io.BufferedOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;

/**
 * Runs as the shell user through {@code app_process} (started by the companion app
 * via Shizuku) and streams the phone screen as a raw H.264 Annex-B elementary
 * stream on stdout.
 *
 * <p>This is the high-frame-rate capture path: a virtual display mirrors the
 * physical display directly into a hardware MediaCodec H.264 encoder input
 * Surface (the same approach as scrcpy's server). There is no screenshot
 * round-trip, no PNG encoding and no 3-minute {@code screenrecord} limit; the
 * encoder runs continuously until the app closes the pipe.</p>
 *
 * <p>Usage: {@code ScreenCaptureMain <maxWidth> <bitRate> <fpsHint>}. All
 * arguments are optional. Diagnostics go to stderr only; stdout is reserved
 * for the H.264 stream.</p>
 *
 * <p>The display-projection / encoder setup is adapted from scrcpy (Apache
 * License 2.0), see {@code docs/THIRD_PARTY_NOTICES.md}.</p>
 */
public final class ScreenCaptureMain {
    private static final String TAG = "PebbleMirrorVideoHelper";
    private static final String DISPLAY_NAME = "PebbleMirrorVideo";
    private static final int DISPLAY_ID = 0;
    private static final int MAX_SESSION_ERRORS = 4;
    private static final int MAX_TOTAL_ERRORS = 10;

    private ScreenCaptureMain() {
    }

    public static void main(String[] args) {
        int maxWidth = 480;
        int bitRate = 2_500_000;
        int fpsHint = 60;
        if (args.length >= 1) {
            maxWidth = Math.max(160, parseInt(args[0], maxWidth));
        }
        if (args.length >= 2) {
            bitRate = Math.max(200_000, parseInt(args[1], bitRate));
        }
        if (args.length >= 3) {
            fpsHint = Math.max(5, Math.min(120, parseInt(args[2], fpsHint)));
        }
        log("starting maxWidth=" + maxWidth + " bitRate=" + bitRate + " fpsHint=" + fpsHint);
        OutputStream out = new BufferedOutputStream(
                new FileOutputStream(FileDescriptor.out), 64 * 1024);
        try {
            captureLoop(out, maxWidth, bitRate, fpsHint);
            log("capture loop finished");
        } catch (Throwable t) {
            log("fatal: " + t);
            t.printStackTrace();
        } finally {
            try {
                out.flush();
            } catch (Throwable ignored) {
            }
            try {
                out.close();
            } catch (Throwable ignored) {
            }
        }
        System.exit(0);
    }

    private static void captureLoop(OutputStream out, int maxWidth, int bitRate, int fpsHint)
            throws Exception {
        int widthBudget = maxWidth;
        int consecutiveErrors = 0;
        int totalErrors = 0;
        while (true) {
            DisplayCaptureCompat.DisplayData info;
            try {
                info = DisplayCaptureCompat.getDisplayInfo(DISPLAY_ID);
            } catch (Throwable t) {
                log("display info failed: " + t);
                if (++totalErrors > MAX_TOTAL_ERRORS) {
                    throw t;
                }
                SystemClock.sleep(400);
                continue;
            }
            try {
                encodeUntilDisplayChanged(out, info, widthBudget, bitRate, fpsHint);
                consecutiveErrors = 0;
            } catch (IOException e) {
                // The app closed the pipe (or the process is being killed).
                log("pipe closed: " + e.getMessage());
                return;
            } catch (Throwable t) {
                consecutiveErrors++;
                totalErrors++;
                log("encoder session failed (" + consecutiveErrors + "/"
                        + totalErrors + "): " + t);
                if (totalErrors > MAX_TOTAL_ERRORS) {
                    throw t;
                }
                if (consecutiveErrors >= MAX_SESSION_ERRORS) {
                    consecutiveErrors = 0;
                    int smaller = Math.round(widthBudget * 0.7f);
                    if (smaller < 240) {
                        log("giving up after repeated failures");
                        throw t;
                    }
                    widthBudget = smaller;
                    log("retrying with smaller width budget " + widthBudget);
                }
                SystemClock.sleep(300);
            }
        }
    }

    /**
     * Runs one encoder session. Returns normally when the display properties
     * (rotation/size) changed and the pipeline must be re-created with the new
     * dimensions; throws on encoder errors or when stdout is closed.
     */
    private static void encodeUntilDisplayChanged(OutputStream out,
                                                  DisplayCaptureCompat.DisplayData info,
                                                  int maxWidth, int bitRate, int fpsHint)
            throws Exception {
        MediaCodec codec = null;
        Surface inputSurface = null;
        VirtualDisplay virtualDisplay = null;
        IBinder surfaceControlDisplay = null;
        try {
            // Some OEM encoders deadlock if the encoding thread has no Looper.
            if (Looper.myLooper() == null) {
                Looper.prepare();
            }

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            int alignment = 2;
            try {
                MediaCodecInfo.VideoCapabilities caps = codec.getCodecInfo()
                        .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        .getVideoCapabilities();
                alignment = Math.max(2,
                        Math.max(caps.getWidthAlignment(), caps.getHeightAlignment()));
            } catch (Throwable t) {
                log("encoder capabilities unavailable, using alignment 2: " + t);
            }

            int[] size = chooseSize(info.width, info.height, maxWidth, alignment);
            int width = size[0];
            int height = size[1];

            MediaFormat format = createFormat(width, height, bitRate, fpsHint);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            inputSurface = codec.createInputSurface();

            try {
                virtualDisplay = DisplayCaptureCompat.createMirrorVirtualDisplay(
                        DISPLAY_NAME, width, height, DISPLAY_ID, inputSurface);
                log("display via DisplayManager " + width + "x" + height);
            } catch (Throwable displayManagerError) {
                log("DisplayManager virtual display failed, falling back to "
                        + "SurfaceControl: " + displayManagerError);
                surfaceControlDisplay = DisplayCaptureCompat.createSurfaceControlDisplay(
                        DISPLAY_NAME);
                DisplayCaptureCompat.setDisplaySurface(
                        surfaceControlDisplay, inputSurface,
                        new Rect(0, 0, info.width, info.height),
                        new Rect(0, 0, width, height),
                        info.layerStack);
                log("display via SurfaceControl " + width + "x" + height);
            }

            codec.start();
            log("encoder started: " + width + "x" + height + " bitRate=" + bitRate
                    + " fpsHint=" + fpsHint + " rotation=" + info.rotation);

            MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
            byte[] copyBuffer = new byte[256 * 1024];
            long lastDisplayCheck = 0;
            boolean firstFrameWritten = false;
            while (true) {
                int index = codec.dequeueOutputBuffer(bufferInfo, 200_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    writeCodecConfig(out, codec.getOutputFormat());
                    continue;
                }
                if (index >= 0) {
                    try {
                        if (bufferInfo.size > 0) {
                            ByteBuffer buffer = codec.getOutputBuffer(index);
                            if (buffer != null) {
                                buffer.position(bufferInfo.offset);
                                buffer.limit(bufferInfo.offset + bufferInfo.size);
                                int packetSize = bufferInfo.size;
                                if (copyBuffer.length < packetSize) {
                                    copyBuffer = new byte[packetSize];
                                }
                                buffer.get(copyBuffer, 0, packetSize);
                                out.write(copyBuffer, 0, packetSize);
                                out.flush();
                                if (!firstFrameWritten) {
                                    firstFrameWritten = true;
                                    log("first H.264 packet written (" + packetSize + " bytes)");
                                }
                            }
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false);
                    }
                }

                long now = SystemClock.uptimeMillis();
                if (now - lastDisplayCheck >= 500) {
                    lastDisplayCheck = now;
                    DisplayCaptureCompat.DisplayData current =
                            DisplayCaptureCompat.getDisplayInfo(DISPLAY_ID);
                    if (current.width != info.width || current.height != info.height
                            || current.rotation != info.rotation) {
                        log("display changed " + info.width + "x" + info.height
                                + "/r" + info.rotation + " -> " + current.width + "x"
                                + current.height + "/r" + current.rotation
                                + ", restarting encoder");
                        return;
                    }
                }
            }
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
            }
            if (inputSurface != null) {
                try {
                    inputSurface.release();
                } catch (Throwable ignored) {
                }
            }
            if (virtualDisplay != null) {
                try {
                    virtualDisplay.release();
                } catch (Throwable ignored) {
                }
            }
            DisplayCaptureCompat.destroyDisplay(surfaceControlDisplay);
        }
    }

    private static MediaFormat createFormat(int width, int height, int bitRate, int fpsHint) {
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, MediaFormat.MIMETYPE_VIDEO_AVC);
        format.setInteger(MediaFormat.KEY_WIDTH, width);
        format.setInteger(MediaFormat.KEY_HEIGHT, height);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        // Hint only: the actual frame rate is driven by the display.
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        }
        // Frequent keyframes keep the decoder able to join/recover quickly (the
        // app decodes in a separate process and may need to restart the decoder
        // after a resolution change).
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        // Emit the first frame immediately and keep refreshing on idle screens.
        format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L);
        format.setInteger(MediaFormat.KEY_PRIORITY, 0);
        format.setInteger(MediaFormat.KEY_LATENCY, 1);
        try {
            // Kept as a string key on purpose: not present in the public SDK on
            // older versions (works on Android 10+).
            format.setFloat("max-fps-to-encoder", (float) fpsHint);
        } catch (Throwable ignored) {
        }
        return format;
    }

    private static int[] chooseSize(int displayWidth, int displayHeight,
                                    int maxWidth, int alignment) {
        double scale = Math.min(1.0, maxWidth / (double) displayWidth);
        int width = (int) Math.round(displayWidth * scale);
        int height = (int) Math.round(displayHeight * scale);
        width = Math.max(alignment, (width / alignment) * alignment);
        height = Math.max(alignment, (height / alignment) * alignment);
        return new int[]{width, height};
    }

    private static void writeCodecConfig(OutputStream out, MediaFormat format) {
        if (format == null) {
            return;
        }
        try {
            ByteBuffer csd0 = format.getByteBuffer("csd-0");
            ByteBuffer csd1 = format.getByteBuffer("csd-1");
            byte[] data = merge(csd0, csd1);
            if (data.length > 0) {
                out.write(data);
                out.flush();
                log("wrote codec config (" + data.length + " bytes)");
            }
        } catch (Throwable t) {
            log("could not write codec config: " + t);
        }
    }

    private static byte[] merge(ByteBuffer a, ByteBuffer b) {
        int length = (a == null ? 0 : a.remaining()) + (b == null ? 0 : b.remaining());
        byte[] data = new byte[length];
        int offset = 0;
        if (a != null) {
            offset = copy(a, data, offset);
        }
        if (b != null) {
            copy(b, data, offset);
        }
        return data;
    }

    private static int copy(ByteBuffer source, byte[] target, int offset) {
        ByteBuffer buffer = source.duplicate();
        buffer.rewind();
        int length = buffer.remaining();
        buffer.get(target, offset, length);
        return offset + length;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    private static void log(String message) {
        System.err.println(TAG + ": " + message);
    }
}
