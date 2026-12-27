package com.opencode.pdfreader;

import android.graphics.Bitmap;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Baseline TIFF reader: uncompressed, PackBits and LZW strips/tiles,
 * gray/RGB/palette/CMYK, 1/2/4/8/16-bit samples, chunky and planar,
 * horizontal predictor, multi-frame files. CCITT fax compression
 * (2/3/4) is decoded through PDFBox's decoder; strip-based CCITT
 * frames are streamed straight into the output bitmap with
 * min-pooling downsampling so even huge scans keep thin lines and
 * stay within a bounded memory budget.
 */
final class TiffParser {
    private static final int MAX_FILE = 512 * 1024 * 1024;
    private static final int MAX_FRAMES = 64;
    private static final int MAX_DIM = 3600;
    /** Long-edge cap for streamed CCITT decoding (huge fax scans). */
    private static final int MAX_DIM_CCITT = 8000;
    private static final long MAX_PIXELS_CCITT = 36_000_000L;

    private final byte[] data;
    private final boolean le;

    private TiffParser(byte[] data, boolean le) {
        this.data = data;
        this.le = le;
    }

    static DocContent parse(File file) throws IOException {
        long len = file.length();
        if (len <= 0 || len > MAX_FILE) {
            throw new IOException("TIFF file is too large");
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
        if (data.length < 8) throw new IOException("Bad TIFF");
        boolean le;
        if (data[0] == 'I' && data[1] == 'I') le = true;
        else if (data[0] == 'M' && data[1] == 'M') le = false;
        else throw new IOException("Bad TIFF byte order");
        TiffParser parser = new TiffParser(data, le);
        int magic = parser.u16(2);
        if (magic != 42) {
            throw new DocumentConverter.UnsupportedFormatException(
                    "Only classic TIFF is supported");
        }
        List<Bitmap> frames = parser.decodeAll();
        if (frames.isEmpty()) {
            throw new DocumentConverter.UnsupportedFormatException(
                    "TIFF compression is not supported");
        }
        DocContent content = new DocContent();
        for (Bitmap bmp : frames) {
            DocContent.Block block = content.newBlock();
            DocContent.Run run = block.addRun();
            run.image = bmp;
        }
        return content;
    }

    private List<Bitmap> decodeAll() {
        List<Bitmap> frames = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        long ifdOff = u32(4);
        while (ifdOff > 0 && frames.size() < MAX_FRAMES && seen.add(ifdOff)) {
            if (ifdOff + 2 > data.length) break;
            int count = u16((int) ifdOff);
            Map<Integer, long[]> tags = new HashMap<>();
            for (int i = 0; i < count; i++) {
                long entryOff = ifdOff + 2 + (long) i * 12;
                if (entryOff + 12 > data.length) break;
                int tag = u16((int) entryOff);
                int type = u16((int) entryOff + 2);
                long cnt = u32((int) entryOff + 4);
                tags.put(tag, readValues(type, cnt, (int) entryOff + 8));
            }
            if (!tags.containsKey(256) || !tags.containsKey(257)) break;
            try {
                Bitmap bmp = decodeFrame(tags);
                if (bmp != null) frames.add(bmp);
            } catch (RuntimeException ignored) {
            }
            long nextOff = ifdOff + 2 + (long) count * 12;
            ifdOff = nextOff + 4 <= data.length ? u32((int) nextOff) : 0;
        }
        return frames;
    }

    private long[] readValues(int type, long count, int valueOff) {
        int typeSize = typeSize(type);
        if (typeSize <= 0 || count < 0 || count > 100000) return new long[0];
        long totalBytes = typeSize * count;
        int src;
        if (totalBytes <= 4) {
            src = valueOff;
        } else {
            long off = u32(valueOff);
            if (off < 0 || off >= data.length) return new long[0];
            src = (int) off;
        }
        long[] out = new long[(int) Math.min(count, 100000)];
        for (int i = 0; i < out.length; i++) {
            int o = src + i * typeSize;
            switch (type) {
                case 1: case 6: case 7:
                    out[i] = data[o] & 0xFFL;
                    break;
                case 2:
                    out[i] = data[o] & 0xFFL;
                    break;
                case 3:
                    out[i] = u16(o);
                    break;
                case 4:
                    out[i] = u32(o);
                    break;
                case 8:
                    out[i] = (short) u16(o);
                    break;
                case 9:
                    out[i] = i32(o);
                    break;
                case 11: {
                    float f = Float.intBitsToFloat(i32(o));
                    out[i] = (long) f;
                    break;
                }
                case 12: {
                    long bits = ((long) u32(o) & 0xFFFFFFFFL)
                            | ((long) u32(o + 4) << 32);
                    out[i] = (long) Double.longBitsToDouble(bits);
                    break;
                }
                case 5: case 10:
                    out[i] = u32(o);
                    break;
                default:
                    out[i] = data[o] & 0xFFL;
                    break;
            }
        }
        return out;
    }

    private static int typeSize(int type) {
        switch (type) {
            case 1: case 2: case 6: case 7: return 1;
            case 3: case 8: return 2;
            case 4: case 9: case 11: return 4;
            case 5: case 10: case 12: return 8;
            default: return 0;
        }
    }

    private Bitmap decodeFrame(Map<Integer, long[]> tags) {
        long wLong = value(tags, 256, 0);
        long hLong = value(tags, 257, 0);
        if (wLong <= 0 || hLong <= 0 || wLong > 100000 || hLong > 100000) return null;
        int w = (int) wLong;
        int h = (int) hLong;
        int compression = (int) value(tags, 259, 1);
        boolean ccitt = compression == 2 || compression == 3 || compression == 4;
        if (!ccitt && compression != 1 && compression != 5 && compression != 32773) {
            return null; // JPEG-in-TIFF etc. not supported
        }
        int photometric = (int) value(tags, 262, -1);
        int spp = (int) value(tags, 277, 1);
        if (spp <= 0 || spp > 4) spp = 1;
        if (photometric < 0) photometric = spp >= 3 ? 2 : 1;
        int planar = (int) value(tags, 284, 1);
        int predictor = (int) value(tags, 317, 1);
        long[] bpsArr = tags.get(258);
        int[] bps = new int[spp];
        for (int i = 0; i < spp; i++) {
            bps[i] = bpsArr == null || bpsArr.length == 0 ? 1
                    : (int) (i < bpsArr.length ? bpsArr[i] : bpsArr[0]);
            if (bps[i] <= 0) bps[i] = 8;
        }
        long[] colorMap = tags.get(320);
        boolean tiledEarly = tags.containsKey(322) && tags.containsKey(324);
        if (ccitt && !tiledEarly) {
            int fillOrder = (int) value(tags, 266, 1);
            int pdfType = compression == 4 ? 4 : (compression == 2 ? 2 : 3);
            return decodeCcittStripsStreaming(tags, w, h, pdfType, photometric, fillOrder);
        }
        int strideX = 1;
        int strideY = 1;
        while (w / strideX > MAX_DIM || h / strideY > MAX_DIM) {
            strideX *= 2;
            strideY *= 2;
        }
        int outW = (w + strideX - 1) / strideX;
        int outH = (h + strideY - 1) / strideY;
        poolGray = spp == 1 && photometric != 3 && bps.length > 0 && bps[0] == 1;
        int[] pixels = new int[outW * outH];
        java.util.Arrays.fill(pixels, poolGray ? 0xFFFFFFFF : 0xFF000000);

        boolean tiled = tags.containsKey(322) && tags.containsKey(324);
        if (ccitt) {
            int fillOrder = (int) value(tags, 266, 1);
            int pdfType = compression == 4 ? 4 : (compression == 2 ? 2 : 3);
            if (tiled) {
                decodeCcittTiles(tags, w, h, pdfType, photometric, fillOrder,
                        pixels, outW, strideX, strideY);
            } else {
                decodeCcittStrips(tags, w, h, pdfType, photometric, fillOrder,
                        pixels, outW, strideX, strideY);
            }
        } else if (tiled) {
            decodeTiles(tags, w, h, compression, photometric, spp, planar,
                    predictor, bps, colorMap, pixels, outW, strideX, strideY);
        } else {
            decodeStrips(tags, w, h, compression, photometric, spp, planar,
                    predictor, bps, colorMap, pixels, outW, strideX, strideY);
        }
        Bitmap bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        bmp.setPixels(pixels, 0, outW, 0, 0, outW, outH);
        return bmp;
    }

    /**
     * Strip-based CCITT decoding streamed row by row into a Bitmap.
     * Downsampling min-pools each stride-sized block (a pixel is black
     * when any source pixel in its block is black), so thin lines
     * survive instead of being point-sampled away, and no full-frame
     * int[]/packed strip copies are held at once, which keeps memory
     * bounded even for A0-sized 600dpi scans.
     */
    private Bitmap decodeCcittStripsStreaming(Map<Integer, long[]> tags, int w, int h,
                                              int pdfType, int photometric, int fillOrder) {
        long[] offsets = tags.get(273);
        if (offsets == null || offsets.length == 0) return null;
        long[] counts = tags.get(279);
        int rowsPerStrip = (int) value(tags, 278, h);
        if (rowsPerStrip <= 0) rowsPerStrip = h;
        int rowBytes = (w + 7) / 8;
        int whiteByte = photometric == 1 ? 0xFF : 0x00;

        int stride = 1;
        while (stride < (1 << 20)) {
            long ow = (w + stride - 1L) / stride;
            long oh = (h + stride - 1L) / stride;
            if (ow <= MAX_DIM_CCITT && oh <= MAX_DIM_CCITT
                    && ow * oh <= MAX_PIXELS_CCITT) break;
            stride *= 2;
        }
        while (true) {
            int outW = (w + stride - 1) / stride;
            int outH = (h + stride - 1) / stride;
            Bitmap bmp;
            try {
                bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            } catch (Throwable t) {
                if (stride >= (1 << 20)) return null;
                stride *= 2;
                continue;
            }
            bmp.eraseColor(0xFFFFFFFF);
            decodeCcittIntoBitmap(bmp, tags, offsets, counts, w, h, rowsPerStrip,
                    pdfType, photometric, fillOrder, whiteByte, stride, outW, rowBytes);
            return bmp;
        }
    }

    private void decodeCcittIntoBitmap(Bitmap bmp, Map<Integer, long[]> tags,
                                       long[] offsets, long[] counts, int w, int h,
                                       int rowsPerStrip, int pdfType, int photometric,
                                       int fillOrder, int whiteByte, int stride,
                                       int outW, int rowBytes) {
        byte[] rowBuf = new byte[rowBytes];
        int[] outRow = new int[outW];
        boolean[] black = new boolean[outW];
        int curOy = -1;
        int stripsTotal = (h + rowsPerStrip - 1) / rowsPerStrip;
        int[] candTypes = pdfType == 2 ? new int[]{2, 3}
                : pdfType == 3 ? new int[]{3, 2} : new int[]{pdfType};
        for (int s = 0; s < stripsTotal; s++) {
            if (s >= offsets.length) break;
            int row0 = s * rowsPerStrip;
            int rows = Math.min(rowsPerStrip, h - row0);
            byte[] src = sliceStrip(offsets[s], counts, s, fillOrder);
            if (src == null) {
                java.util.Arrays.fill(rowBuf, (byte) whiteByte);
                for (int ry = 0; ry < rows; ry++) {
                    curOy = poolCcittRow(bmp, rowBuf, w, row0 + ry, photometric,
                            stride, outW, black, outRow, curOy);
                }
                continue;
            }
            java.io.InputStream in = null;
            int firstGot = 0;
            for (int t : candTypes) {
                in = openCcitt(src, w, rows, t);
                if (in == null) continue;
                try {
                    firstGot = readRow(in, rowBuf);
                } catch (IOException e) {
                    firstGot = 0;
                }
                if (firstRow(rows, firstGot)) break;
                try { in.close(); } catch (IOException ignored) {}
                in = null;
            }
            if (in == null) {
                java.util.Arrays.fill(rowBuf, (byte) whiteByte);
                for (int ry = 0; ry < rows; ry++) {
                    curOy = poolCcittRow(bmp, rowBuf, w, row0 + ry, photometric,
                            stride, outW, black, outRow, curOy);
                }
                continue;
            }
            try {
                for (int ry = 0; ry < rows; ry++) {
                    int got;
                    if (ry == 0) {
                        got = firstGot;
                    } else {
                        got = readRow(in, rowBuf);
                    }
                    if (got < rowBytes) {
                        java.util.Arrays.fill(rowBuf, Math.max(0, got), rowBytes,
                                (byte) whiteByte);
                    }
                    curOy = poolCcittRow(bmp, rowBuf, w, row0 + ry, photometric,
                            stride, outW, black, outRow, curOy);
                }
            } catch (IOException ignored) {
            } finally {
                try { in.close(); } catch (IOException ignored) {}
            }
        }
        if (curOy >= 0) flushCcittRow(bmp, outRow, black, outW, curOy);
    }

    private static boolean firstRow(int rows, int got) {
        return rows > 0 && got > 0;
    }

    private int poolCcittRow(Bitmap bmp, byte[] rowBuf, int w, int y, int photometric,
                             int stride, int outW, boolean[] black, int[] outRow,
                             int curOy) {
        int oy = y / stride;
        if (oy != curOy) {
            if (curOy >= 0) flushCcittRow(bmp, outRow, black, outW, curOy);
            java.util.Arrays.fill(black, false);
            curOy = oy;
        }
        for (int x = 0; x < w; x++) {
            int sample = (rowBuf[x >> 3] >> (7 - (x & 7))) & 1;
            boolean isBlack = photometric == 1 ? sample == 0 : sample == 1;
            if (isBlack) black[x / stride] = true;
        }
        return curOy;
    }

    private static void flushCcittRow(Bitmap bmp, int[] outRow, boolean[] black,
                                      int outW, int oy) {
        for (int i = 0; i < outW; i++) {
            outRow[i] = black[i] ? 0xFF000000 : 0xFFFFFFFF;
        }
        bmp.setPixels(outRow, 0, outW, 0, oy, outW, 1);
    }

    private byte[] sliceStrip(long offLong, long[] counts, int stripIdx, int fillOrder) {
        if (offLong < 0 || offLong >= data.length) return null;
        int off = (int) offLong;
        long cnt = counts != null && stripIdx < counts.length
                ? counts[stripIdx] : data.length - off;
        int len = (int) Math.min(cnt, data.length - off);
        if (len <= 0) return null;
        byte[] src = new byte[len];
        System.arraycopy(data, off, src, 0, len);
        if (fillOrder == 2) {
            for (int i = 0; i < src.length; i++) {
                src[i] = (byte) (Integer.reverse(src[i] & 0xFF) >>> 24);
            }
        }
        return src;
    }

    private java.io.InputStream openCcitt(byte[] src, int cols, int rows, int type) {
        try {
            if (ccittConstructor == null) {
                Class<?> cls = Class.forName(
                        "com.tom_roush.pdfbox.filter.CCITTFaxDecoderStream");
                ccittConstructor = cls.getConstructor(java.io.InputStream.class,
                        int.class, int.class, long.class, boolean.class);
                ccittConstructor.setAccessible(true);
            }
            long expected = (long) ((cols + 7) / 8) * rows;
            Object decoder = ccittConstructor.newInstance(
                    new java.io.ByteArrayInputStream(src), cols, type, expected, false);
            return (java.io.InputStream) decoder;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int readRow(java.io.InputStream in, byte[] buf) throws IOException {
        int got = 0;
        while (got < buf.length) {
            int r = in.read(buf, got, buf.length - got);
            if (r < 0) break;
            got += r;
        }
        return got;
    }

    // ------------------------------------------------------------- CCITT fax

    private void decodeCcittStrips(Map<Integer, long[]> tags, int w, int h,
                                   int pdfType, int photometric, int fillOrder,
                                   int[] pixels, int outW, int strideX, int strideY) {
        long[] offsets = tags.get(273);
        long[] counts = tags.get(279);
        if (offsets == null || offsets.length == 0) return;
        int rowsPerStrip = (int) value(tags, 278, h);
        if (rowsPerStrip <= 0) rowsPerStrip = h;
        int stripsTotal = (h + rowsPerStrip - 1) / rowsPerStrip;
        for (int s = 0; s < stripsTotal; s++) {
            if (s >= offsets.length) return;
            int row0 = s * rowsPerStrip;
            int rows = Math.min(rowsPerStrip, h - row0);
            byte[] packed = ccittDecode(offsets[s], counts, s, w, rows,
                    pdfType, fillOrder);
            if (packed == null) return;
            fillFromPacked(packed, w, rows, 0, row0, photometric,
                    pixels, outW, strideX, strideY);
        }
    }

    private void decodeCcittTiles(Map<Integer, long[]> tags, int w, int h,
                                  int pdfType, int photometric, int fillOrder,
                                  int[] pixels, int outW, int strideX, int strideY) {
        int tileW = (int) value(tags, 322, w);
        int tileH = (int) value(tags, 323, h);
        if (tileW <= 0 || tileH <= 0) return;
        long[] offsets = tags.get(324);
        long[] counts = tags.get(325);
        if (offsets == null) return;
        int tilesX = (w + tileW - 1) / tileW;
        int tilesY = (h + tileH - 1) / tileH;
        int idx = 0;
        for (int ty = 0; ty < tilesY; ty++) {
            for (int tx = 0; tx < tilesX; tx++) {
                if (idx >= offsets.length) return;
                int x0 = tx * tileW;
                int y0 = ty * tileH;
                byte[] packed = ccittDecode(offsets[idx], counts, idx,
                        tileW, tileH, pdfType, fillOrder);
                idx++;
                if (packed == null) return;
                fillFromPacked(packed, tileW, tileH, x0, y0, photometric,
                        pixels, outW, strideX, strideY);
            }
        }
    }

    private void fillFromPacked(byte[] packed, int cols, int rows, int x0, int y0,
                                int photometric, int[] pixels, int outW,
                                int strideX, int strideY) {
        int rowBytes = (cols + 7) / 8;
        if (strideX == 1 && strideY == 1) {
            int whiteSample = photometric == 1 ? 1 : 0;
            for (int ry = 0; ry < rows; ry++) {
                int y = y0 + ry;
                int oy = y / strideY;
                int base = oy * outW;
                int rowOff = ry * rowBytes;
                for (int x = 0; x < cols; x++) {
                    int ox = (x0 + x) / strideX;
                    int sample;
                    int byteIdx = rowOff + x / 8;
                    if (byteIdx < packed.length) {
                        sample = (packed[byteIdx] >> (7 - (x % 8))) & 1;
                    } else {
                        sample = whiteSample;
                    }
                    int gray = sample == whiteSample ? 255 : 0;
                    pixels[base + ox] = 0xFF000000 | (gray << 16) | (gray << 8) | gray;
                }
            }
            return;
        }
        // Min-pool: an output pixel is black when any source pixel in
        // its stride-sized block is black, preserving thin lines.
        int oy0 = y0 / strideY;
        int oy1 = (y0 + rows - 1) / strideY;
        int ox0 = x0 / strideX;
        int ox1 = (x0 + cols - 1) / strideX;
        for (int oy = oy0; oy <= oy1; oy++) {
            int base = oy * outW;
            int sy0 = Math.max(y0, oy * strideY);
            int sy1 = Math.min(y0 + rows, (oy + 1) * strideY);
            for (int ox = ox0; ox <= ox1; ox++) {
                int sx0 = Math.max(x0, ox * strideX);
                int sx1 = Math.min(x0 + cols, (ox + 1) * strideX);
                boolean anyBlack = false;
                outer:
                for (int sy = sy0; sy < sy1; sy++) {
                    int rowOff = (sy - y0) * rowBytes;
                    for (int sx = sx0; sx < sx1; sx++) {
                        int lx = sx - x0;
                        int byteIdx = rowOff + lx / 8;
                        int sample;
                        if (byteIdx < packed.length) {
                            sample = (packed[byteIdx] >> (7 - (lx % 8))) & 1;
                        } else {
                            sample = photometric == 1 ? 1 : 0;
                        }
                        boolean isBlack = photometric == 1 ? sample == 0 : sample == 1;
                        if (isBlack) {
                            anyBlack = true;
                            break outer;
                        }
                    }
                }
                pixels[base + ox] = anyBlack ? 0xFF000000 : 0xFFFFFFFF;
            }
        }
    }

    /** Min-pool (darkest sample wins) instead of point sampling. */
    private boolean poolGray;

    private static java.lang.reflect.Constructor<?> ccittConstructor;

    private byte[] ccittDecode(long offLong, long[] counts, int stripIdx,
                               int cols, int rows, int pdfType, int fillOrder) {
        if (offLong < 0 || offLong >= data.length) return null;
        int off = (int) offLong;
        long cnt = counts != null && stripIdx < counts.length
                ? counts[stripIdx] : data.length - off;
        int len = (int) Math.min(cnt, data.length - off);
        if (len <= 0) return null;
        byte[] src = new byte[len];
        System.arraycopy(data, off, src, 0, len);
        if (fillOrder == 2) {
            for (int i = 0; i < src.length; i++) {
                src[i] = (byte) (Integer.reverse(src[i] & 0xFF) >>> 24);
            }
        }
        int rowBytes = (cols + 7) / 8;
        long expected = (long) rowBytes * rows;
        byte[] result = tryCcitt(src, cols, rows, pdfType, expected);
        if (result == null && pdfType == 2) {
            result = tryCcitt(src, cols, rows, 3, expected);
        }
        if (result == null && pdfType == 3) {
            result = tryCcitt(src, cols, rows, 2, expected);
        }
        return result;
    }

    private byte[] tryCcitt(byte[] src, int cols, int rows, int pdfType,
                            long expected) {
        try {
            if (ccittConstructor == null) {
                Class<?> cls = Class.forName(
                        "com.tom_roush.pdfbox.filter.CCITTFaxDecoderStream");
                ccittConstructor = cls.getConstructor(java.io.InputStream.class,
                        int.class, int.class, long.class, boolean.class);
                ccittConstructor.setAccessible(true);
            }
            Object decoder = ccittConstructor.newInstance(
                    new java.io.ByteArrayInputStream(src), cols, pdfType,
                    expected, false);
            java.io.InputStream in = (java.io.InputStream) decoder;
            try {
                byte[] out = new byte[(int) Math.min(expected, 64L * 1024 * 1024)];
                int got = 0;
                while (got < out.length) {
                    int r = in.read(out, got, out.length - got);
                    if (r < 0) break;
                    got += r;
                }
                if (got == 0) return null;
                if (got < out.length) {
                    byte[] trimmed = new byte[got];
                    System.arraycopy(out, 0, trimmed, 0, got);
                    return trimmed;
                }
                return out;
            } finally {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private void decodeStrips(Map<Integer, long[]> tags, int w, int h, int compression,
                              int photometric, int spp, int planar, int predictor,
                              int[] bps, long[] colorMap, int[] pixels, int outW,
                              int strideX, int strideY) {
        long[] offsets = tags.get(273);
        long[] counts = tags.get(279);
        if (offsets == null || offsets.length == 0) return;
        int rowsPerStrip = (int) value(tags, 278, h);
        if (rowsPerStrip <= 0) rowsPerStrip = h;
        int stripsTotal = (h + rowsPerStrip - 1) / rowsPerStrip;
        int planes = planar == 2 ? spp : 1;
        for (int s = 0; s < stripsTotal; s++) {
            int row0 = s * rowsPerStrip;
            int rows = Math.min(rowsPerStrip, h - row0);
            for (int pl = 0; pl < planes; pl++) {
                int stripIdx = planar == 2 ? s * planes + pl : s;
                if (stripIdx >= offsets.length) return;
                long off = offsets[stripIdx];
                long cnt = counts != null && stripIdx < counts.length
                        ? counts[stripIdx] : data.length - off;
                if (off < 0 || off >= data.length) return;
                int len = (int) Math.min(cnt, data.length - off);
                byte[] raw = decompress(data, (int) off, len, compression);
                if (raw == null) return;
                scatter(raw, 0, w, rows, row0, pl, planar == 2 ? spp : spp,
                        (planar == 2 ? bps[pl] : bps[0]),
                        bps, photometric, spp, planar, predictor, colorMap,
                        pixels, outW, strideX, strideY, w);
            }
        }
    }

    private void decodeTiles(Map<Integer, long[]> tags, int w, int h, int compression,
                             int photometric, int spp, int planar, int predictor,
                             int[] bps, long[] colorMap, int[] pixels, int outW,
                             int strideX, int strideY) {
        int tileW = (int) value(tags, 322, w);
        int tileH = (int) value(tags, 323, h);
        if (tileW <= 0 || tileH <= 0) return;
        long[] offsets = tags.get(324);
        long[] counts = tags.get(325);
        if (offsets == null) return;
        int tilesX = (w + tileW - 1) / tileW;
        int tilesY = (h + tileH - 1) / tileH;
        int planes = planar == 2 ? spp : 1;
        int idx = 0;
        for (int ty = 0; ty < tilesY; ty++) {
            for (int tx = 0; tx < tilesX; tx++) {
                int x0 = tx * tileW;
                int y0 = ty * tileH;
                int cols = Math.min(tileW, w - x0);
                int rows = Math.min(tileH, h - y0);
                for (int pl = 0; pl < planes; pl++) {
                    if (idx >= offsets.length) return;
                    long off = offsets[idx];
                    long cnt = counts != null && idx < counts.length
                            ? counts[idx] : data.length - off;
                    idx++;
                    if (off < 0 || off >= data.length) return;
                    int len = (int) Math.min(cnt, data.length - off);
                    byte[] raw = decompress(data, (int) off, len, compression);
                    if (raw == null) return;
                    scatter(raw, 0, cols, rows, y0, pl, spp,
                            (planar == 2 ? bps[pl] : bps[0]),
                            bps, photometric, spp, planar, predictor, colorMap,
                            pixels, outW, strideX, strideY, cols, x0, widthOf(tags, w));
                }
            }
        }
    }

    private static int widthOf(Map<Integer, long[]> tags, int w) {
        return w;
    }

    /**
     * Unpacks one strip/tile worth of samples into the output pixels.
     * For planar data only one channel plane is passed per call.
     */
    private void scatter(byte[] raw, int rawOff, int cols, int rows, int y0,
                         int plane, int spp, int planeBps, int[] bps,
                         int photometric, int sppAll, int planar, int predictor,
                         long[] colorMap, int[] pixels, int outW,
                         int strideX, int strideY, int rowWidth) {
        scatter(raw, rawOff, cols, rows, y0, plane, sppAll, planeBps, bps,
                photometric, sppAll, planar, predictor, colorMap, pixels,
                outW, strideX, strideY, rowWidth, 0, -1);
    }

    private void scatter(byte[] raw, int rawOff, int cols, int rows, int y0,
                         int plane, int spp, int planeBps, int[] bps,
                         int photometric, int sppAll, int planar, int predictor,
                         long[] colorMap, int[] pixels, int outW,
                         int strideX, int strideY, int rowWidth, int x0, int fullW) {
        int channels = planar == 2 ? 1 : spp;
        // Gather raw sample values per pixel/channel for this strip.
        int samplesPerRow = cols * channels;
        int[] rowVals = new int[Math.max(1, cols * spp)];
        BitReader br = new BitReader(raw, rawOff);
        for (int ry = 0; ry < rows; ry++) {
            int y = y0 + ry;
            // Read one row of samples for this strip/plane stride.
            int[] vals = new int[samplesPerRow];
            for (int sIdx = 0; sIdx < samplesPerRow; sIdx++) {
                int bp = planar == 2 ? planeBps : bps[sIdx % spp];
                vals[sIdx] = br.read(bp);
            }
            if (predictor == 2) {
                for (int x = 1; x < cols; x++) {
                    for (int ch = 0; ch < channels; ch++) {
                        int bp = planar == 2 ? planeBps : bps[ch];
                        int mask = bp >= 32 ? -1 : (1 << bp) - 1;
                        int idx = x * channels + ch;
                        int prev = vals[idx - channels];
                        vals[idx] = (prev + vals[idx]) & mask;
                    }
                }
            }
            if (!poolGray && y % strideY != 0) continue;
            int oy = y / strideY;
            int base = oy * outW;
            for (int x = 0; x < cols; x++) {
                if (!poolGray && x % strideX != 0) continue;
                int ox = (x0 + x) / strideX;
                int dest = base + ox;
                if (planar == 2) {
                    int v = vals[x];
                    int bp = planeBps;
                    int scaled = scaleSample(v, bp);
                    int cur = pixels[dest];
                    int r = (cur >> 16) & 0xFF, g = (cur >> 8) & 0xFF;
                    int b = cur & 0xFF, a = (cur >>> 24) & 0xFF;
                    if (plane == 0) r = scaled;
                    else if (plane == 1) g = scaled;
                    else if (plane == 2) b = scaled;
                    else a = scaled;
                    int mergedPx = composePixel(photometric, sppAll, r, g, b, a,
                            vals, x, bps, colorMap, plane, scaled);
                    if (poolGray) {
                        int ng = mergedPx & 0xFF;
                        int og = pixels[dest] & 0xFF;
                        int mg = Math.min(og, ng);
                        mergedPx = 0xFF000000 | (mg << 16) | (mg << 8) | mg;
                    }
                    pixels[dest] = mergedPx;
                } else {
                    int mergedPx = composePixel(photometric, sppAll,
                            scaleSample(vals[x * channels], bps[0]),
                            spp > 1 ? scaleSample(vals[x * channels + 1], bps[1]) : 0,
                            spp > 2 ? scaleSample(vals[x * channels + 2], bps[2]) : 0,
                            spp > 3 ? scaleSample(vals[x * channels + 3], bps[3]) : 255,
                            vals, x * channels, bps, colorMap, -1, 0);
                    if (poolGray) {
                        int ng = mergedPx & 0xFF;
                        int og = pixels[dest] & 0xFF;
                        int mg = Math.min(og, ng);
                        mergedPx = 0xFF000000 | (mg << 16) | (mg << 8) | mg;
                    }
                    pixels[dest] = mergedPx;
                }
            }
        }
    }

    private int composePixel(int photometric, int spp, int r, int g, int b, int a,
                             int[] vals, int valOff, int[] bps, long[] colorMap,
                             int plane, int scaledPlaneVal) {
        if (photometric == 3) {
            int index;
            if (plane == 0) {
                index = scaledPlaneVal;
                // scaledPlaneVal is 8-bit scaled; palette needs raw index.
                index = rawIndex(vals, valOff, bps);
            } else {
                index = rawIndex(vals, valOff, bps);
            }
            if (colorMap != null && index >= 0) {
                int entries = colorMap.length / 3;
                if (index < entries) {
                    int rr = (int) (colorMap[index] >> 8);
                    int gg = (int) (colorMap[entries + index] >> 8);
                    int bb = (int) (colorMap[2 * entries + index] >> 8);
                    return 0xFF000000 | (rr << 16) | (gg << 8) | bb;
                }
            }
            int gray = index & 0xFF;
            return 0xFF000000 | (gray << 16) | (gray << 8) | gray;
        }
        switch (photometric) {
            case 0: { // WhiteIsZero
                int gray = 255 - r;
                return 0xFF000000 | (gray << 16) | (gray << 8) | gray;
            }
            case 5: { // CMYK
                int cc = r, mm = g, yy = b, kk = a;
                int rr = (255 - cc) * (255 - kk) / 255;
                int gg = (255 - mm) * (255 - kk) / 255;
                int bb = (255 - yy) * (255 - kk) / 255;
                return 0xFF000000 | (rr << 16) | (gg << 8) | bb;
            }
            case 1:
            default:
                if (spp == 1) {
                    int gray = r;
                    return 0xFF000000 | (gray << 16) | (gray << 8) | gray;
                }
                if (spp == 2) {
                    int gray = r;
                    int alpha = g;
                    return (alpha << 24) | (gray << 16) | (gray << 8) | gray;
                }
                return (a << 24) | (r << 16) | (g << 8) | b;
        }
    }

    private int rawIndex(int[] vals, int valOff, int[] bps) {
        if (valOff < 0 || valOff >= vals.length) return 0;
        return vals[valOff];
    }

    private static int scaleSample(int v, int bp) {
        if (bp == 8) return v & 0xFF;
        if (bp == 16) return (v >> 8) & 0xFF;
        if (bp >= 16) return (v >> (bp - 8)) & 0xFF;
        int max = (1 << bp) - 1;
        if (max <= 0) return 0;
        return (v * 255) / max;
    }

    private byte[] decompress(byte[] src, int off, int len, int compression) {
        if (off < 0 || off + len > src.length) len = Math.max(0, src.length - off);
        if (compression == 1) {
            byte[] out = new byte[len];
            System.arraycopy(src, off, out, 0, len);
            return out;
        }
        if (compression == 32773) return packBits(src, off, len);
        if (compression == 5) return lzwDecode(src, off, len);
        return null;
    }

    private static byte[] packBits(byte[] src, int off, int len) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(len * 2);
        int i = off;
        int end = off + len;
        while (i < end) {
            int n = src[i++] & 0xFF;
            if (n <= 127) {
                int cnt = n + 1;
                for (int k = 0; k < cnt && i < end; k++) out.write(src[i++]);
            } else if (n >= 129) {
                int cnt = 257 - n;
                if (i >= end) break;
                int b = src[i++];
                for (int k = 0; k < cnt; k++) out.write(b);
            }
        }
        return out.toByteArray();
    }

    private static byte[] lzwDecode(byte[] src, int off, int len) {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(Math.max(1024, len * 2));
        int[] prefix = new int[4096];
        byte[] suffix = new byte[4096];
        byte[] stack = new byte[4096];
        int freeEnt = 258;
        int codeBits = 9;
        int oldCode = -1;
        int firstChar = 0;
        BitReader br = new BitReader(src, off, off + len);
        while (true) {
            int code = br.read(codeBits);
            if (code < 0) break;
            if (code == 256) {
                freeEnt = 258;
                codeBits = 9;
                oldCode = -1;
                continue;
            }
            if (code == 257) break;
            int inCode = code;
            int sp = 0;
            if (code >= freeEnt) {
                if (code > freeEnt || oldCode < 0) break;
                stack[sp++] = (byte) firstChar;
                code = oldCode;
            }
            while (code > 257) {
                stack[sp++] = suffix[code];
                code = prefix[code];
            }
            firstChar = code & 0xFF;
            stack[sp++] = (byte) firstChar;
            while (sp > 0) out.write(stack[--sp]);
            if (oldCode >= 0 && freeEnt < 4096) {
                prefix[freeEnt] = oldCode;
                suffix[freeEnt] = (byte) firstChar;
                freeEnt++;
                if (freeEnt >= (1 << codeBits) - 1 && codeBits < 12) {
                    codeBits++;
                }
            }
            oldCode = inCode;
        }
        return out.toByteArray();
    }

    private static final class BitReader {
        private final byte[] d;
        private int pos;
        private final int end;
        private int bitBuf;
        private int bitCnt;

        BitReader(byte[] d, int off) {
            this(d, off, d.length);
        }

        BitReader(byte[] d, int off, int end) {
            this.d = d;
            this.pos = off;
            this.end = Math.min(end, d.length);
        }

        int read(int bits) {
            if (bits <= 0) return 0;
            while (bitCnt < bits) {
                if (pos >= end) return -1;
                bitBuf = (bitBuf << 8) | (d[pos++] & 0xFF);
                bitCnt += 8;
            }
            int shift = bitCnt - bits;
            int value = (bitBuf >> shift) & ((1 << bits) - 1);
            bitCnt = shift;
            bitBuf &= (bitCnt == 0 ? 0 : (1 << bitCnt) - 1);
            return value;
        }
    }

    private long value(Map<Integer, long[]> tags, int tag, long def) {
        long[] v = tags.get(tag);
        return v == null || v.length == 0 ? def : v[0];
    }

    private int u16(int off) {
        if (off < 0 || off + 2 > data.length) return 0;
        if (le) return (data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8);
        return ((data[off] & 0xFF) << 8) | (data[off + 1] & 0xFF);
    }

    private long u32(int off) {
        if (off < 0 || off + 4 > data.length) return 0;
        if (le) {
            return (data[off] & 0xFFL) | ((data[off + 1] & 0xFFL) << 8)
                    | ((data[off + 2] & 0xFFL) << 16) | ((data[off + 3] & 0xFFL) << 24);
        }
        return ((data[off] & 0xFFL) << 24) | ((data[off + 1] & 0xFFL) << 16)
                | ((data[off + 2] & 0xFFL) << 8) | (data[off + 3] & 0xFFL);
    }

    private int i32(int off) {
        return (int) u32(off);
    }
}
