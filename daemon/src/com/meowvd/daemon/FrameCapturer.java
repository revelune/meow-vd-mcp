package com.meowvd.daemon;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.view.Surface;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ImageReader-based virtual display frame capturer with rowStride padding fix.
 */
public final class FrameCapturer {
    private ImageReader reader;
    private int width;
    private int height;
    private int lastCapturedWidth;
    private int lastCapturedHeight;
    private byte[] lastFrameBytes;
    private Bitmap reusableFullBmp;
    private int reusableFullWidth;
    private int reusableFullHeight;
    private final ByteArrayOutputStream reusableBaos = new ByteArrayOutputStream(65536);
    private final AtomicLong frameCount = new AtomicLong(0);

    public synchronized Surface prepare(int w, int h) {
        if (reader != null && w == width && h == height) {
            return reader.getSurface();
        }
        close();
        this.width = w;
        this.height = h;
        this.lastFrameBytes = null;
        this.lastCapturedWidth = w;
        this.lastCapturedHeight = h;
        this.reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
        return reader.getSurface();
    }

    public synchronized byte[] capture(String fmt, int quality, int maxDim) {
        if (reader == null) return new byte[0];
        Image image = reader.acquireLatestImage();
        if (image == null) {
            return lastFrameBytes != null ? lastFrameBytes : renderBlankFrame(fmt, quality);
        }
        try {
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            int pixelStride = plane.getPixelStride();
            int rowStride = plane.getRowStride();
            int rowPadding = rowStride - pixelStride * width;
            int bmpWidth = width + (pixelStride > 0 ? rowPadding / pixelStride : 0);

            Bitmap full = reusableFullBmp;
            if (full == null || full.isRecycled() || reusableFullWidth != bmpWidth || reusableFullHeight != height) {
                if (full != null && !full.isRecycled()) full.recycle();
                full = Bitmap.createBitmap(bmpWidth, height, Bitmap.Config.ARGB_8888);
                reusableFullBmp = full;
                reusableFullWidth = bmpWidth;
                reusableFullHeight = height;
            }
            buffer.rewind();
            full.copyPixelsFromBuffer(buffer);
            Bitmap cropped = (bmpWidth != width)
                ? Bitmap.createBitmap(full, 0, 0, width, height)
                : full;

            Bitmap outBmp = cropped;
            int maxSide = Math.max(cropped.getWidth(), cropped.getHeight());
            if (maxDim > 0 && maxSide > maxDim) {
                float scale = (float) maxDim / (float) maxSide;
                int nw = Math.max(1, Math.round(cropped.getWidth() * scale));
                int nh = Math.max(1, Math.round(cropped.getHeight() * scale));
                outBmp = Bitmap.createScaledBitmap(cropped, nw, nh, true);
                if (cropped != full) cropped.recycle();
            }

            reusableBaos.reset();
            Bitmap.CompressFormat cf = resolveCompressFormat(fmt);
            outBmp.compress(cf, Math.max(10, Math.min(100, quality)), reusableBaos);
            lastCapturedWidth = outBmp.getWidth();
            lastCapturedHeight = outBmp.getHeight();
            if (outBmp != full) outBmp.recycle();

            byte[] encoded = reusableBaos.toByteArray();
            lastFrameBytes = encoded;
            frameCount.incrementAndGet();
            return encoded;
        } finally {
            image.close();
        }
    }

    private Bitmap.CompressFormat resolveCompressFormat(String fmt) {
        if ("png".equalsIgnoreCase(fmt)) return Bitmap.CompressFormat.PNG;
        if ("webp".equalsIgnoreCase(fmt)) return Bitmap.CompressFormat.WEBP;
        return Bitmap.CompressFormat.JPEG;
    }

    private byte[] renderBlankFrame(String fmt, int quality) {
        int bw = Math.max(1, width);
        int bh = Math.max(1, height);
        Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(0xFF0F1420);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
        bmp.compress(resolveCompressFormat(fmt), Math.max(10, Math.min(100, quality)), baos);
        lastCapturedWidth = bw;
        lastCapturedHeight = bh;
        bmp.recycle();
        return baos.toByteArray();
    }

    public synchronized int getLastCapturedWidth() { return lastCapturedWidth > 0 ? lastCapturedWidth : width; }
    public synchronized int getLastCapturedHeight() { return lastCapturedHeight > 0 ? lastCapturedHeight : height; }
    public long getFrameCount() { return frameCount.get(); }

    public synchronized void close() {
        if (reusableFullBmp != null) {
            if (!reusableFullBmp.isRecycled()) reusableFullBmp.recycle();
            reusableFullBmp = null;
            reusableFullWidth = 0;
            reusableFullHeight = 0;
        }
        if (reader != null) {
            try { reader.close(); } catch (Throwable ignored) {}
            reader = null;
        }
    }
}
