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
    private byte[] lastFrameBytes;
    private final AtomicLong frameCount = new AtomicLong(0);

    public synchronized Surface prepare(int w, int h) {
        if (reader != null && w == width && h == height) {
            return reader.getSurface();
        }
        close();
        this.width = w;
        this.height = h;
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

            Bitmap full = Bitmap.createBitmap(bmpWidth, height, Bitmap.Config.ARGB_8888);
            full.copyPixelsFromBuffer(buffer);
            Bitmap cropped = (bmpWidth != width)
                ? Bitmap.createBitmap(full, 0, 0, width, height)
                : full;
            if (cropped != full) full.recycle();

            Bitmap outBmp = cropped;
            int maxSide = Math.max(cropped.getWidth(), cropped.getHeight());
            if (maxDim > 0 && maxSide > maxDim) {
                float scale = (float) maxDim / (float) maxSide;
                int nw = Math.max(1, Math.round(cropped.getWidth() * scale));
                int nh = Math.max(1, Math.round(cropped.getHeight() * scale));
                outBmp = Bitmap.createScaledBitmap(cropped, nw, nh, true);
                cropped.recycle();
            }

            ByteArrayOutputStream baos = new ByteArrayOutputStream(65536);
            Bitmap.CompressFormat cf = Bitmap.CompressFormat.JPEG;
            if ("png".equalsIgnoreCase(fmt)) cf = Bitmap.CompressFormat.PNG;
            else if ("webp".equalsIgnoreCase(fmt)) cf = Bitmap.CompressFormat.WEBP;
            outBmp.compress(cf, Math.max(10, Math.min(100, quality)), baos);
            outBmp.recycle();

            byte[] encoded = baos.toByteArray();
            lastFrameBytes = encoded;
            frameCount.incrementAndGet();
            return encoded;
        } finally {
            image.close();
        }
    }

    private byte[] renderBlankFrame(String fmt, int quality) {
        Bitmap bmp = Bitmap.createBitmap(Math.max(1, width), Math.max(1, height), Bitmap.Config.ARGB_8888);
        bmp.eraseColor(0xFF0F1420);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(8192);
        Bitmap.CompressFormat cf = "png".equalsIgnoreCase(fmt) ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
        bmp.compress(cf, Math.max(10, Math.min(100, quality)), baos);
        bmp.recycle();
        return baos.toByteArray();
    }

    public long getFrameCount() { return frameCount.get(); }

    public synchronized void close() {
        if (reader != null) {
            try { reader.close(); } catch (Throwable ignored) {}
            reader = null;
        }
    }
}
