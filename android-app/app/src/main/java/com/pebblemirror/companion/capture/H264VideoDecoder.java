package com.pebblemirror.companion.capture;

import android.content.Context;
import android.graphics.ImageFormat;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import com.pebblemirror.companion.R;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Decodes the raw H.264 stream produced by {@code shizuku.ScreenCaptureMain}
 * with a hardware MediaCodec decoder and delivers ARGB frames.
 *
 * <p>The decoder renders into an {@link ImageReader} (YUV_420_888) Surface.
 * Frames are only converted to ARGB at the configured delivery interval, so a
 * 60 fps stream costs little CPU when the watch only needs 1-5 fps. Only the
 * latest frame is ever kept; there is no frame queue and no unbounded memory
 * growth.</p>
 */
public final class H264VideoDecoder {
    private static final String TAG = "PebbleMirrorVideoDecode";
    private static final long FRAME_TIMEOUT_US = 100_000;

    public interface Listener {
        /** Called on the decoder thread. The array is reused after the callback returns. */
        void onFrame(int[] argb, int width, int height);

        void onError(String message);
    }

    private final Context context;
    private final Listener listener;
    private final HandlerThread thread;
    private final Handler handler;
    private final AtomicInteger pendingInputs = new AtomicInteger();

    private MediaCodec codec;
    private ImageReader imageReader;
    /** Visible (cropped) picture size from SPS; used for conversion/delivery. */
    private int width;
    private int height;
    /** Surface size: visible size rounded up to cover decoder alignment padding. */
    private int surfaceWidth;
    private int surfaceHeight;
    private byte[] codecConfig;
    private int[] argbBuffer;
    private long frameIndex;
    private long lastFrameMs;
    private boolean firstFrameLogged;
    private volatile long minFrameIntervalMs = 100;
    private volatile boolean released;
    private boolean errorReported;

    public H264VideoDecoder(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.thread = new HandlerThread("pebble-h264-decode");
        this.thread.start();
        this.handler = new Handler(thread.getLooper());
    }

    public void setMinFrameIntervalMs(long intervalMs) {
        minFrameIntervalMs = Math.max(0, intervalMs);
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public void onCodecConfig(byte[] spsPps) {
        if (released || spsPps == null || spsPps.length == 0) {
            return;
        }
        byte[] copy = spsPps.clone();
        handler.post(() -> configure(copy));
    }

    public void feedAccessUnit(byte[] accessUnit, boolean keyframe) {
        if (released || accessUnit == null || accessUnit.length == 0) {
            return;
        }
        if (pendingInputs.get() > 60 && !keyframe) {
            return;
        }
        byte[] copy = accessUnit;
        pendingInputs.incrementAndGet();
        handler.post(() -> {
            try {
                decode(copy);
            } finally {
                pendingInputs.decrementAndGet();
            }
        });
    }

    public void release() {
        if (released) {
            return;
        }
        released = true;
        handler.post(() -> {
            releaseCodec();
            thread.quitSafely();
        });
    }

    // ------------------------------------------------------------------
    // Decoder implementation (runs on the decoder thread)
    // ------------------------------------------------------------------

    private void configure(byte[] newConfig) {
        if (released) {
            return;
        }
        byte[] sps = extractNal(newConfig, 7);
        H264SpsParser.SpsInfo info = sps == null ? null : H264SpsParser.parse(sps);
        int newWidth;
        int newHeight;
        if (info != null) {
            newWidth = info.width;
            newHeight = info.height;
        } else if (width > 0 && height > 0) {
            newWidth = width;
            newHeight = height;
        } else {
            reportError(context.getString(R.string.video_decode_sps_failed));
            return;
        }

        if (codec != null && newWidth == width && newHeight == height) {
            // Same resolution: keep the running decoder (avoid a visible gap).
            codecConfig = newConfig;
            return;
        }

        releaseCodec();
        codecConfig = newConfig;
        width = newWidth;
        height = newHeight;
        // Hardware decoders pad the coded frame size (16/32 px alignment). The
        // ImageReader Surface must be at least as large as the *coded* size,
        // otherwise ImageReader's plane access can abort natively on some
        // devices (observed on Android 16). Round up generously and crop to the
        // visible SPS size during conversion.
        surfaceWidth = roundUp(width, 32);
        surfaceHeight = roundUp(height, 32);
        startDecoder();
    }

    private void startDecoder() {
        if (codecConfig == null) {
            return;
        }
        try {
            imageReader = ImageReader.newInstance(surfaceWidth, surfaceHeight,
                    ImageFormat.YUV_420_888, 3);
            imageReader.setOnImageAvailableListener(this::onImageAvailable, handler);

            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            MediaFormat format = MediaFormat.createVideoFormat(
                    MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(codecConfig));
            try {
                // Some hardware decoders only expose CPU-readable frames when
                // the flexible YUV color format is requested explicitly.
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        android.media.MediaCodecInfo.CodecCapabilities
                                .COLOR_FormatYUV420Flexible);
            } catch (Throwable ignored) {
            }
            try {
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1024 * 1024);
            } catch (Throwable ignored) {
            }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                try {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                } catch (Throwable ignored) {
                }
            }
            codec.configure(format, imageReader.getSurface(), null, 0);
            codec.start();
            Log.i(TAG, "H.264 decoder started visible=" + width + "x" + height
                    + " surface=" + surfaceWidth + "x" + surfaceHeight
                    + " csd=" + codecConfig.length + "B");
        } catch (Throwable t) {
            Log.e(TAG, "unable to start H.264 decoder", t);
            releaseCodec();
            reportError(context.getString(R.string.video_decode_start_failed,
                    String.valueOf(t.getMessage())));
        }
    }

    /**
     * Called when the decoder reports its coded (padded) output size. The
     * ImageReader Surface is created from the SPS size rounded up to 32 px; if
     * the decoder still needs a bigger Surface, recreate the pipeline once.
     */
    private void onOutputFormatChanged(int codedWidth, int codedHeight) {
        int neededWidth = roundUp(Math.max(codedWidth, width), 32);
        int neededHeight = roundUp(Math.max(codedHeight, height), 32);
        Log.i(TAG, "decoder output format " + codedWidth + "x" + codedHeight
                + " (surface " + surfaceWidth + "x" + surfaceHeight + ")");
        if (neededWidth <= surfaceWidth && neededHeight <= surfaceHeight) {
            return;
        }
        Log.w(TAG, "decoder needs a larger surface " + neededWidth + "x"
                + neededHeight + "; recreating decoder");
        releaseCodec();
        surfaceWidth = neededWidth;
        surfaceHeight = neededHeight;
        startDecoder();
    }

    private void decode(byte[] accessUnit) {
        if (released || codec == null) {
            return;
        }
        try {
            int inputIndex = codec.dequeueInputBuffer(FRAME_TIMEOUT_US);
            if (inputIndex < 0) {
                return;
            }
            ByteBuffer input = codec.getInputBuffer(inputIndex);
            if (input == null) {
                return;
            }
            input.clear();
            if (input.remaining() < accessUnit.length) {
                // Access unit larger than the input buffer: skip it.
                codec.queueInputBuffer(inputIndex, 0, 0, 0, 0);
                return;
            }
            input.put(accessUnit);
            codec.queueInputBuffer(inputIndex, 0, accessUnit.length,
                    frameIndex++ * 33_333L, 0);

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (true) {
                int outputIndex = codec.dequeueOutputBuffer(info, 0);
                if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break;
                } else if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outputFormat = codec.getOutputFormat();
                    int w = outputFormat.getInteger(MediaFormat.KEY_WIDTH);
                    int h = outputFormat.getInteger(MediaFormat.KEY_HEIGHT);
                    onOutputFormatChanged(w, h);
                } else if (outputIndex >= 0) {
                    codec.releaseOutputBuffer(outputIndex, true);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "decode failed", t);
        }
    }

    private void onImageAvailable(ImageReader reader) {
        if (released) {
            return;
        }
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) {
                return;
            }
            long now = SystemClock.uptimeMillis();
            if (lastFrameMs != 0 && now - lastFrameMs < minFrameIntervalMs) {
                return;
            }
            lastFrameMs = now;
            int imageWidth = image.getWidth();
            int imageHeight = image.getHeight();
            if (imageWidth < width || imageHeight < height) {
                Log.w(TAG, "image " + imageWidth + "x" + imageHeight
                        + " smaller than visible " + width + "x" + height);
                return;
            }
            int visibleWidth = width;
            int visibleHeight = height;
            int[] argb = argbBuffer;
            if (argb == null || argb.length < visibleWidth * visibleHeight) {
                argb = new int[visibleWidth * visibleHeight];
                argbBuffer = argb;
            }
            convert(image, argb, visibleWidth, visibleHeight,
                    imageWidth, imageHeight);
            if (!firstFrameLogged) {
                firstFrameLogged = true;
                Log.i(TAG, "first decoded frame visible=" + visibleWidth + "x"
                        + visibleHeight + " image=" + imageWidth + "x" + imageHeight);
            }
            listener.onFrame(argb, visibleWidth, visibleHeight);
        } catch (Throwable t) {
            Log.w(TAG, "frame conversion failed", t);
        } finally {
            if (image != null) {
                image.close();
            }
        }
    }

    private void releaseCodec() {
        if (codec != null) {
            try {
                codec.stop();
            } catch (Throwable ignored) {
            }
            try {
                codec.release();
            } catch (Throwable ignored) {
            }
            codec = null;
        }
        if (imageReader != null) {
            try {
                imageReader.close();
            } catch (Throwable ignored) {
            }
            imageReader = null;
        }
    }

    private void reportError(String message) {
        if (errorReported) {
            return;
        }
        errorReported = true;
        listener.onError(message);
    }

    /** Extracts the NAL unit of the given type (with start code) from a CSD blob. */
    private static byte[] extractNal(byte[] data, int wantedType) {
        for (int i = 0; i + 3 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                int header = i + 3;
                if (header < data.length && (data[header] & 0x1f) == wantedType) {
                    int end = data.length;
                    for (int j = header + 1; j + 2 < data.length; j++) {
                        if (data[j] == 0 && data[j + 1] == 0 && data[j + 2] == 1) {
                            end = j;
                            break;
                        }
                    }
                    byte[] nal = new byte[end - i];
                    System.arraycopy(data, i, nal, 0, nal.length);
                    return nal;
                }
                i = header;
            }
        }
        return null;
    }

    private static int roundUp(int value, int alignment) {
        if (value <= 0) {
            return alignment;
        }
        return ((value + alignment - 1) / alignment) * alignment;
    }

    private static void convert(Image image, int[] out, int width, int height,
                                int imageWidth, int imageHeight) {
        Image.Plane[] planes = image.getPlanes();
        ByteBuffer yBuffer = planes[0].getBuffer();
        ByteBuffer uBuffer = planes[1].getBuffer();
        ByteBuffer vBuffer = planes[2].getBuffer();
        int yRowStride = planes[0].getRowStride();
        int yPixelStride = planes[0].getPixelStride();
        int uRowStride = planes[1].getRowStride();
        int uPixelStride = planes[1].getPixelStride();
        int vRowStride = planes[2].getRowStride();
        int vPixelStride = planes[2].getPixelStride();

        for (int row = 0; row < height; row++) {
            int yRow = row * yRowStride;
            int uvRow = (row >> 1);
            int uRow = uvRow * uRowStride;
            int vRow = uvRow * vRowStride;
            int outRow = row * width;
            for (int col = 0; col < width; col++) {
                int y = yBuffer.get(yRow + col * yPixelStride) & 0xff;
                int uvCol = col >> 1;
                int u = (uBuffer.get(uRow + uvCol * uPixelStride) & 0xff) - 128;
                int v = (vBuffer.get(vRow + uvCol * vPixelStride) & 0xff) - 128;
                int r = y + ((458 * v) >> 8);
                int g = y - ((88 * u + 183 * v) >> 8);
                int b = y + ((541 * u) >> 8);
                r = r < 0 ? 0 : (r > 255 ? 255 : r);
                g = g < 0 ? 0 : (g > 255 ? 255 : g);
                b = b < 0 ? 0 : (b > 255 ? 255 : b);
                out[outRow + col] = 0xff000000 | (r << 16) | (g << 8) | b;
            }
        }
    }
}
