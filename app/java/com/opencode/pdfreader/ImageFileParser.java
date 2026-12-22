package com.opencode.pdfreader;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Raster image files (JPEG/PNG/BMP) via BitmapFactory, downsampled. */
final class ImageFileParser {
    private static final int MAX_LONG_EDGE = 3600;
    private static final long MAX_PIXELS = 40_000_000L;

    private ImageFileParser() {
    }

    static DocContent parseRaster(File file) throws IOException {
        byte[] data = readAll(file);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw new DocumentConverter.UnsupportedFormatException(
                    "Cannot decode image");
        }
        int sample = 1;
        while ((bounds.outWidth / sample > MAX_LONG_EDGE
                || bounds.outHeight / sample > MAX_LONG_EDGE)
                && (bounds.outWidth / (sample * 2) > 16
                && bounds.outHeight / (sample * 2) > 16)) {
            sample *= 2;
        }
        while ((long) (bounds.outWidth / sample) * (bounds.outHeight / sample)
                > MAX_PIXELS && sample < 64) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (bmp == null) {
            // Retry without sampling (some decoders dislike odd samples).
            options.inSampleSize = 1;
            bmp = BitmapFactory.decodeByteArray(data, 0, data.length, options);
        }
        if (bmp == null) {
            throw new DocumentConverter.UnsupportedFormatException(
                    "Cannot decode image");
        }
        DocContent content = new DocContent();
        DocContent.Block block = content.newBlock();
        DocContent.Run run = block.addRun();
        run.image = bmp;
        run.imageWidth = 700f;
        run.imageHeight = 700f * bmp.getHeight() / Math.max(1, bmp.getWidth());
        return content;
    }

    private static byte[] readAll(File file) throws IOException {
        long len = file.length();
        if (len <= 0 || len > 256L * 1024 * 1024) {
            throw new IOException("Image file is too large");
        }
        byte[] data = new byte[(int) len];
        InputStream in = new FileInputStream(file);
        try {
            int off = 0;
            while (off < data.length) {
                int r = in.read(data, off, data.length - off);
                if (r < 0) break;
                off += r;
            }
        } finally {
            in.close();
        }
        return data;
    }
}
