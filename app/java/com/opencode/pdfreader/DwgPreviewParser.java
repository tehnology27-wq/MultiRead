package com.opencode.pdfreader;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Extracts the preview image embedded in a DWG file (AutoCAD stores a
 * PNG/JPEG/BMP thumbnail of the drawing). Full DWG entity decoding is
 * not attempted; for a readable drawing export DXF from AutoCAD.
 */
final class DwgPreviewParser {
    private static final int MAX_FILE = 128 * 1024 * 1024;

    private DwgPreviewParser() {
    }

    static DocContent parse(File file) throws IOException {
        byte[] data = readAll(file);
        Bitmap best = extractBestImage(data);
        DocContent content = new DocContent();
        if (best != null) {
            DocContent.Block block = content.newBlock();
            DocContent.Run run = block.addRun();
            run.image = best;
            run.imageWidth = 700f;
            run.imageHeight = 700f * best.getHeight() / Math.max(1, best.getWidth());
        }
        return content;
    }

    private static Bitmap extractBestImage(byte[] data) {
        Bitmap bestBmp = null;
        long bestPixels = 0;
        // PNG previews.
        int from = 0;
        while (true) {
            int idx = indexOf(data, new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A}, from);
            if (idx < 0) break;
            int end = pngEnd(data, idx);
            if (end > idx) {
                Bitmap bmp = decodeRegion(data, idx, end - idx);
                if (bmp != null) {
                    long px = (long) bmp.getWidth() * bmp.getHeight();
                    if (px > bestPixels) {
                        if (bestBmp != null) bestBmp.recycle();
                        bestBmp = bmp;
                        bestPixels = px;
                    } else {
                        bmp.recycle();
                    }
                }
            }
            from = idx + 4;
        }
        // JPEG previews.
        from = 0;
        while (true) {
            int idx = indexOf(data, new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF}, from);
            if (idx < 0) break;
            int end = jpegEnd(data, idx);
            if (end > idx) {
                Bitmap bmp = decodeRegion(data, idx, end - idx);
                if (bmp != null) {
                    long px = (long) bmp.getWidth() * bmp.getHeight();
                    if (px > bestPixels) {
                        if (bestBmp != null) bestBmp.recycle();
                        bestBmp = bmp;
                        bestPixels = px;
                    } else {
                        bmp.recycle();
                    }
                }
                from = end;
            } else {
                from = idx + 4;
            }
        }
        // BMP previews (BITMAPFILEHEADER + DIB).
        from = 0;
        while (true) {
            int idx = indexOf(data, new byte[]{'B', 'M'}, from);
            if (idx < 0 || idx + 54 > data.length) break;
            from = idx + 2;
            long bfSize = u32(data, idx + 2);
            int dibSize = i32(data, idx + 14);
            int w = i32(data, idx + 18);
            int h = i32(data, idx + 22);
            if (dibSize < 40 || w <= 0 || h == 0 || Math.abs(h) > 20000 || w > 20000) {
                continue;
            }
            long px = (long) w * Math.abs(h);
            if (px <= bestPixels) continue;
            int total = bfSize > 54 && bfSize <= data.length - idx
                    ? (int) bfSize : Math.min(data.length - idx, 64 * 1024 * 1024);
            Bitmap bmp = decodeRegion(data, idx, total);
            if (bmp != null) {
                if (bestBmp != null) bestBmp.recycle();
                bestBmp = bmp;
                bestPixels = px;
            }
        }
        // Raw DIB previews (no BITMAPFILEHEADER) used by older DWGs.
        from = 0;
        while (true) {
            int idx = indexOf(data, new byte[]{40, 0, 0, 0}, from);
            if (idx < 0 || idx + 40 > data.length) break;
            from = idx + 1;
            int w = i32(data, idx + 4);
            int h = i32(data, idx + 8);
            int planes = u16(data, idx + 12);
            int bc = u16(data, idx + 14);
            int compression = i32(data, idx + 16);
            long clrUsed = u32(data, idx + 32);
            if (planes != 1 || compression != 0) continue;
            if (bc != 1 && bc != 4 && bc != 8 && bc != 24 && bc != 32) continue;
            if (w <= 0 || w > 20000 || h == 0 || Math.abs(h) > 20000) continue;
            long px = (long) w * Math.abs(h);
            if (px <= bestPixels || px < 32L * 16) continue;
            int paletteColors = bc <= 8
                    ? (int) (clrUsed > 0 ? clrUsed : (1 << bc)) : 0;
            long rowBytes = (((long) w * bc + 31) / 32) * 4;
            long imageBytes = rowBytes * Math.abs(h);
            long dibTotal = 40L + (long) paletteColors * 4 + imageBytes;
            if (idx + dibTotal > data.length) continue;
            int offBits = 14 + 40 + paletteColors * 4;
            byte[] synth = new byte[(int) (14 + dibTotal)];
            synth[0] = 'B';
            synth[1] = 'M';
            putU32(synth, 2, synth.length);
            putU32(synth, 10, offBits);
            System.arraycopy(data, idx, synth, 14, (int) dibTotal);
            Bitmap bmp = decodeRegion(synth, 0, synth.length);
            if (bmp != null) {
                if (bestBmp != null) bestBmp.recycle();
                bestBmp = bmp;
                bestPixels = px;
            }
        }
        return bestBmp;
    }

    private static void putU32(byte[] d, int off, int v) {
        d[off] = (byte) v;
        d[off + 1] = (byte) (v >> 8);
        d[off + 2] = (byte) (v >> 16);
        d[off + 3] = (byte) (v >> 24);
    }

    private static int u16(byte[] d, int off) {
        if (off < 0 || off + 2 > d.length) return 0;
        return (d[off] & 0xFF) | ((d[off + 1] & 0xFF) << 8);
    }

    private static Bitmap decodeRegion(byte[] data, int off, int len) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, off, len, bounds);
            if (bounds.outWidth < 32 || bounds.outHeight < 16) return null;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(data, off, len, options);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int indexOf(byte[] data, byte[] needle, int from) {
        int limit = data.length - needle.length;
        outer:
        for (int i = Math.max(0, from); i <= limit; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static int pngEnd(byte[] data, int start) {
        int idx = indexOf(data, new byte[]{'I', 'E', 'N', 'D'}, start + 8);
        if (idx < 0 || idx + 8 > data.length) return -1;
        return idx + 8;
    }

    private static int jpegEnd(byte[] data, int start) {
        for (int i = start + 3; i + 1 < data.length; i++) {
            if ((data[i] & 0xFF) == 0xFF && (data[i + 1] & 0xFF) == 0xD9) {
                return i + 2;
            }
        }
        return -1;
    }

    private static byte[] readAll(File file) throws IOException {
        long len = file.length();
        if (len <= 0 || len > MAX_FILE) throw new IOException("DWG file is too large");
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

    private static long u32(byte[] d, int off) {
        if (off < 0 || off + 4 > d.length) return 0;
        return (d[off] & 0xFFL) | ((d[off + 1] & 0xFFL) << 8)
                | ((d[off + 2] & 0xFFL) << 16) | ((d[off + 3] & 0xFFL) << 24);
    }

    private static int i32(byte[] d, int off) {
        return (int) u32(d, off);
    }

    @SuppressWarnings("unused")
    private static List<String> unused() {
        return new ArrayList<>();
    }
}
