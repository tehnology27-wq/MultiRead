package com.opencode.pdfreader;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;

import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.rendering.PDFRenderer;

import java.io.ByteArrayInputStream;
import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Pure-Java EMF/WMF interpreter. It plays the GDI records of Windows
 * metafiles (as produced by Word/PowerPoint spoolers) onto a Bitmap so the
 * converted document can embed them like ordinary pictures.
 *
 * Supported: mapping modes with window/viewport extents, pens, brushes,
 * fonts, move/line/polyline/polygon/bezier, ellipse/rectangle/round-rect,
 * arc/chord/pie, text output (W and A, with per-character advances),
 * embedded DIBs (StretchDIBits / SetDIBitsToDevice style records) and
 * SaveDC/RestoreDC. Everything else is skipped by record size.
 */
final class EmfWmfRenderer {
    private static final int MAX_TARGET_W = 3200;
    private static final int MAX_TARGET_PX = 16_000_000;
    private static final Charset CP1251 = Charset.forName("windows-1251");

    private EmfWmfRenderer() {
    }

    static boolean isEmfOrWmf(byte[] data) {
        return data != null && (isEmf(data, 0, data.length) || isWmf(data, 0, data.length));
    }

    static boolean isEmf(byte[] d, int off, int len) {
        return len >= 44 && u32(d, off) == 1 && u32(d, off + 40) == 0x464D4520L;
    }

    static boolean isWmf(byte[] d, int off, int len) {
        if (len < 18) return false;
        if (u32(d, off) == 0x9AC6CDD7L) return true; // placeable key
        int hdr = off;
        return u16(d, hdr) == 1 && u16(d, hdr + 2) == 9
                && u16(d, hdr + 4) == 0x300;
    }

    static Bitmap decode(byte[] data) {
        return decode(data, 0, data.length, MAX_TARGET_W);
    }

    static Bitmap decode(byte[] data, int maxWidthPx) {
        return decode(data, 0, data.length, maxWidthPx);
    }

    static Bitmap decode(byte[] data, int off, int len) {
        return decode(data, off, len, MAX_TARGET_W);
    }

    static Bitmap decode(byte[] data, int off, int len, int maxWidthPx) {
        try {
            if (maxWidthPx <= 0) maxWidthPx = MAX_TARGET_W;
            if (isEmf(data, off, len)) return decodeEmf(data, off, len, maxWidthPx);
            if (isWmf(data, off, len)) return decodeWmf(data, off, len, maxWidthPx);
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------ EMF

    private static Bitmap decodeEmf(byte[] d, int off, int len, int maxWidthPx) {
        int end = off + len;
        int headerSize = (int) u32(d, off + 4);
        if (headerSize < 88) headerSize = 88;
        int bLeft = i32(d, off + 8), bTop = i32(d, off + 12);
        int bRight = i32(d, off + 16), bBottom = i32(d, off + 20);
        int fLeft = i32(d, off + 24), fTop = i32(d, off + 28);
        int fRight = i32(d, off + 32), fBottom = i32(d, off + 36);

        // Pre-scan the initial mapping to size the bitmap.
        float initWinCx = 0, initWinCy = 0, initVpCx = 0, initVpCy = 0;
        float initWinOx = 0, initWinOy = 0, initVpOx = 0, initVpOy = 0;
        int p = off + headerSize;
        for (int i = 0; i < 64 && p + 8 <= end; i++) {
            int type = i32(d, p);
            int size = i32(d, p + 4);
            if (size < 8 || p + size > end) break;
            if (type == 11 && size >= 16) {
                initWinCx = i32(d, p + 8);
                initWinCy = i32(d, p + 12);
            } else if (type == 9 && size >= 16) {
                initVpCx = i32(d, p + 8);
                initVpCy = i32(d, p + 12);
            } else if (type == 10 && size >= 16) {
                initWinOx = i32(d, p + 8);
                initWinOy = i32(d, p + 12);
            } else if (type == 12 && size >= 16) {
                initVpOx = i32(d, p + 8);
                initVpOy = i32(d, p + 12);
            }
            if (type == 14) break;
            p += size;
        }
        float sx = initWinCx != 0 && initVpCx != 0 ? initVpCx / initWinCx : 1f;
        float sy = initWinCy != 0 && initVpCy != 0 ? initVpCy / initWinCy : 1f;
        float devMinX = initVpOx + (bLeft - initWinOx) * sx;
        float devMinY = initVpOy + (bTop - initWinOy) * sy;
        float devW = Math.abs((bRight - bLeft) * sx);
        float devH = Math.abs((bBottom - bTop) * sy);
        if (devW <= 0) devW = 1;
        if (devH <= 0) devH = 1;

        Engine engine = new Engine();
        engine.maxW = maxWidthPx;
        engine.fit(devMinX, devMinY, devW, devH, fRight - fLeft, fBottom - fTop);
        engine.winOrgX = initWinOx;
        engine.winOrgY = initWinOy;
        engine.vpOrgX = initVpOx;
        engine.vpOrgY = initVpOy;
        if (initWinCx != 0) engine.winExtX = initWinCx;
        if (initWinCy != 0) engine.winExtY = initWinCy;
        if (initVpCx != 0) engine.vpExtX = initVpCx;
        if (initVpCy != 0) engine.vpExtY = initVpCy;
        engine.applyTransform();

        byte[] gdic = null;
        p = off + headerSize;
        while (p + 8 <= end) {
            int type = i32(d, p);
            int size = i32(d, p + 4);
            if (size < 8 || p + size > end) break;
            engine.recordEmf(d, p, type, size);
            if (type == 70 && size > 24) {
                // GDICOMMENT: keep the embedded WMF as a fallback.
                int cb = i32(d, p + 8);
                if (cb > 0 && p + 12 + cb <= p + size) {
                    gdic = java.util.Arrays.copyOfRange(d, p + 12, p + 12 + cb);
                }
            }
            p += size;
            if (type == 14) break;
        }
        if (engine.drawn == 0 && gdic != null) {
            Bitmap alt = renderEmbeddedPdfInGdic(gdic, maxWidthPx);
            if (alt != null) return alt;
            alt = decodeWmfPayload(gdic);
            if (alt != null) return alt;
        }
        return engine.finish();
    }

    /**
     * Some spoolers (PowerPoint) store the drawing inside GDICOMMENT as a
     * complete PDF document instead of WMF records. Render its first page.
     */
    private static Bitmap renderEmbeddedPdfInGdic(byte[] gdic, int maxWidthPx) {
        int start = -1;
        for (int i = 0; i + 4 <= gdic.length; i++) {
            if (gdic[i] == '%' && gdic[i + 1] == 'P' && gdic[i + 2] == 'D'
                    && gdic[i + 3] == 'F') {
                start = i;
                break;
            }
        }
        if (start < 0) return null;
        int end = gdic.length;
        for (int i = gdic.length - 5; i >= start; i--) {
            if (gdic[i] == '%' && gdic[i + 1] == '%' && gdic[i + 2] == 'E'
                    && gdic[i + 3] == 'O' && gdic[i + 4] == 'F') {
                end = Math.min(gdic.length, i + 5);
                break;
            }
        }
        PDDocument doc = null;
        try {
            doc = PDDocument.load(new ByteArrayInputStream(gdic, start, end - start));
            if (doc.getNumberOfPages() <= 0) return null;
            PDPage page = doc.getPage(0);
            PDRectangle box = page.getCropBox();
            float w = Math.max(1f, box.getWidth());
            float h = Math.max(1f, box.getHeight());
            int rotation = ((page.getRotation() % 360) + 360) % 360;
            if (rotation == 90 || rotation == 270) {
                float t = w;
                w = h;
                h = t;
            }
            int targetW = (int) Math.min(maxWidthPx,
                    Math.max(800, Math.round(w * 5f)));
            int targetH = Math.max(1, Math.round(targetW * h / w));
            long px = (long) targetW * targetH;
            if (px > MAX_TARGET_PX) {
                float s = (float) Math.sqrt((double) MAX_TARGET_PX / px);
                targetW = Math.max(1, Math.round(targetW * s));
                targetH = Math.max(1, Math.round(targetH * s));
            }
            Bitmap bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            paint.setColor(Color.WHITE);
            paint.setStyle(Paint.Style.FILL);
            PDFRenderer renderer = new PDFRenderer(doc);
            renderer.renderPageToGraphics(0, paint, new Canvas(bitmap),
                    targetW / w, targetH / h);
            return bitmap;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (doc != null) {
                try {
                    doc.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** Decodes a bare spool WMF record stream (GDICOMMENT payload). */
    private static Bitmap decodeWmfPayload(byte[] payload) {
        int start = findSpoolStart(payload, 0, payload.length);
        if (start < 0) return null;
        // Pre-scan window extents for sizing.
        float winCx = 0, winCy = 0;
        int orgX = 0, orgY = 0;
        int pos = start;
        for (int i = 0; i < 64 && pos + 6 <= payload.length; i++) {
            int sz = u16(payload, pos);
            int fn = u16(payload, pos + 4);
            if (sz < 3) break;
            if (fn == 0x20C && pos + 10 <= payload.length) {
                winCy = i16(payload, pos + 6);
                winCx = i16(payload, pos + 8);
            } else if (fn == 0x20B && pos + 10 <= payload.length) {
                orgY = i16(payload, pos + 6);
                orgX = i16(payload, pos + 8);
            }
            pos += sz * 2;
            if (pos > payload.length) break;
        }
        if (winCx <= 0 || winCy <= 0) return null;
        Engine engine = new Engine();
        engine.fit(orgX, orgY, winCx, winCy, (int) winCx, (int) winCy);
        engine.winExtX = winCx;
        engine.winExtY = winCy;
        engine.vpExtX = winCx;
        engine.vpExtY = winCy;
        engine.winOrgX = orgX;
        engine.winOrgY = orgY;
        engine.applyTransform();
        runWmfPayload(engine, payload, start, payload.length - start, true);
        return engine.finish();
    }

    private static int findSpoolStart(byte[] d, int off, int len) {
        int end = off + len;
        int bestStart = -1;
        int bestLen = 0;
        for (int cand = off; cand < Math.min(off + 256, end - 6); cand += 2) {
            int count = 0;
            int q = cand;
            while (q + 6 <= end && count < 400) {
                int sz = u16(d, q);
                int zz = u16(d, q + 2);
                if (sz < 3 || sz > 60000 || zz != 0) break;
                count++;
                q += sz * 2;
            }
            if (count > bestLen) {
                bestLen = count;
                bestStart = cand;
            }
        }
        return bestLen >= 3 ? bestStart : -1;
    }

    // ------------------------------------------------------------------ WMF

    private static Bitmap decodeWmf(byte[] d, int off, int len, int maxWidthPx) {
        int end = off + len;
        int pos = off;
        int bboxL = 0, bboxT = 0, bboxR = 0, bboxB = 0;
        int inch = 1440;
        if (u32(d, pos) == 0x9AC6CDD7L && pos + 22 <= end) {
            bboxL = i32(d, pos + 6);
            bboxT = i32(d, pos + 8);
            bboxR = i32(d, pos + 10);
            bboxB = i32(d, pos + 12);
            inch = u16(d, pos + 14);
            if (inch == 0) inch = 1440;
            pos += 22;
        }
        boolean stdHeader = pos + 18 <= end && u16(d, pos) == 1 && u16(d, pos + 2) == 9;
        int recordsStart = stdHeader ? pos + 18 : pos;

        // Pre-scan for the window extents (for bitmap sizing).
        float winCx = 0, winCy = 0;
        int probe = recordsStart;
        boolean spool = isSpoolWmf(d, recordsStart, end);
        for (int i = 0; i < 128 && probe + 4 <= end; i++) {
            int[] hdr = wmfHeader(d, probe, end, spool);
            if (hdr == null) break;
            int func = hdr[1];
            int recEnd = hdr[2];
            if (func == 0x20C && recEnd - probe >= 10) {
                // parameters are (y,x) in this dialect
                winCy = i16(d, probe + hdr[3]);
                winCx = i16(d, probe + hdr[3] + 2);
                break;
            }
            if (recEnd <= probe) break;
            probe = recEnd;
        }
        float logicalW = bboxR - bboxL;
        float logicalH = bboxB - bboxT;
        if (logicalW <= 0) logicalW = winCx;
        if (logicalH <= 0) logicalH = winCy;
        if (logicalW <= 0) logicalW = bboxR > 0 ? bboxR : 800;
        if (logicalH <= 0) logicalH = bboxB > 0 ? bboxB : 600;
        int frameW = (bboxR - bboxL) > 0 ? (int) ((bboxR - bboxL) * 2540f / inch) : 0;
        int frameH = (bboxB - bboxT) > 0 ? (int) ((bboxB - bboxT) * 2540f / inch) : 0;

        Engine engine = new Engine();
        engine.maxW = maxWidthPx;
        engine.fit(bboxL, bboxT, logicalW, logicalH, frameW, frameH);
        engine.winExtX = winCx != 0 ? winCx : logicalW;
        engine.winExtY = winCy != 0 ? winCy : logicalH;
        engine.vpExtX = engine.winExtX;
        engine.vpExtY = engine.winExtY;
        engine.applyTransform();
        runWmfPayload(engine, d, recordsStart, end - recordsStart, spool);
        return engine.finish();
    }

    private static boolean isSpoolWmf(byte[] d, int pos, int end) {
        if (pos + 6 > end) return false;
        int size = u16(d, pos);
        int zero = u16(d, pos + 2);
        int func = u16(d, pos + 4);
        return zero == 0 && size >= 3 && func != 0 && (func & 0xFF00) != 0;
    }

    /** Returns {paramOffsetFromRecordStart... } packed as header info. */
    private static int[] wmfHeader(byte[] d, int pos, int end, boolean spool) {
        if (spool) {
            if (pos + 6 > end) return null;
            int size = u16(d, pos);
            int func = u16(d, pos + 4);
            int recEnd = pos + size * 2;
            if (recEnd > end) recEnd = end;
            return new int[]{size, func, recEnd, 6};
        }
        if (pos + 4 > end) return null;
        int size = u16(d, pos);
        int func = u16(d, pos + 2);
        if (size < 3) return null;
        int recEnd = pos + size * 2;
        if (recEnd > end) recEnd = end;
        return new int[]{size, func, recEnd, 4};
    }

    private static void runWmfPayload(Engine engine, byte[] d, int off, int len) {
        int start = findSpoolStart(d, off, len);
        if (start < 0) return;
        runWmfPayload(engine, d, start, off + len - start, true);
    }

    private static void runWmfPayload(Engine engine, byte[] d, int start, int len,
                                      boolean spool) {
        int end = start + len;
        int pos = start;
        while (pos + 4 <= end) {
            int[] hdr = wmfHeader(d, pos, end, spool);
            if (hdr == null) break;
            int sizeWords = hdr[0];
            int func = hdr[1];
            int recEnd = hdr[2];
            int paramOff = hdr[3];
            if (func == 0) break;
            int consumed = engine.recordWmf(d, pos, func, paramOff, recEnd);
            int next = consumed > pos ? consumed : recEnd;
            if (next <= pos) break;
            if (sizeWords < 3) break;
            pos = next;
        }
    }

    // --------------------------------------------------------------- DIB help

    static final class Dib {
        int width;
        int height;
        int bitCount;
        int headerOffset; // within record
        int bitsOffset;   // within record
        int bitsSize;
        int clrUsed;
        boolean topDown;
    }

    /** Finds a BITMAPINFOHEADER inside a record, if present. */
    private static Dib findDib(byte[] d, int recStart, int recEnd) {
        for (int i = recStart; i + 40 <= recEnd; i++) {
            if (u32(d, i) != 40) continue;
            int w = i32(d, i + 4);
            int h = i32(d, i + 8);
            int planes = u16(d, i + 12);
            int bc = u16(d, i + 14);
            int compression = i32(d, i + 16);
            if (planes != 1 || compression != 0) continue;
            if (bc != 24 && bc != 32 && bc != 8 && bc != 4 && bc != 1) continue;
            if (w <= 0 || w > 20000 || h == 0 || Math.abs(h) > 20000) continue;
            Dib dib = new Dib();
            dib.width = w;
            dib.height = Math.abs(h);
            dib.topDown = h < 0;
            dib.bitCount = bc;
            dib.headerOffset = i - recStart;
            int colors = i32(d, i + 32);
            dib.clrUsed = colors;
            int paletteColors = bc <= 8
                    ? (colors > 0 ? colors : (1 << bc)) : 0;
            dib.bitsOffset = (i - recStart) + 40 + paletteColors * 4;
            int row = ((w * bc + 31) / 32) * 4;
            dib.bitsSize = row * dib.height;
            if (recStart + dib.bitsOffset + dib.bitsSize > recEnd
                    && (bc == 24 || bc == 32)) {
                // Bits may extend to the end of the enclosing blob (spool
                // DIB records declare a smaller size than they contain).
                if (recStart + dib.bitsOffset + Math.min(row * dib.height,
                        recEnd - recStart - dib.bitsOffset) < recStart) continue;
            }
            return dib;
        }
        return null;
    }

    private static Bitmap decodeDibPixels(byte[] d, int recStart, Dib dib, int limitEnd) {
        int w = dib.width, h = dib.height;
        if (w <= 0 || h <= 0) return null;
        int bitsStart = recStart + dib.bitsOffset;
        int bc = dib.bitCount;
        int rowBytes = ((w * bc + 31) / 32) * 4;
        if (bitsStart + rowBytes > limitEnd && bc > 8) {
            // truncated rows in the middle are fatal, at the end we pad
            if (bitsStart >= limitEnd) return null;
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        int[] pixels = new int[w * h];
        int paletteOff = recStart + dib.headerOffset + 40;
        for (int yy = 0; yy < h; yy++) {
            int srcRow = dib.topDown ? yy : (h - 1 - yy);
            int rowOff = bitsStart + srcRow * rowBytes;
            int dstRow = yy * w;
            for (int xx = 0; xx < w; xx++) {
                int color;
                if (bc == 32) {
                    int o = rowOff + xx * 4;
                    if (o + 4 > limitEnd) {
                        color = 0xFFFFFFFF;
                    } else {
                        int b = d[o] & 0xFF, g = d[o + 1] & 0xFF;
                        int r = d[o + 2] & 0xFF, a = d[o + 3] & 0xFF;
                        if (a == 0) a = 255;
                        color = (a << 24) | (r << 16) | (g << 8) | b;
                    }
                } else if (bc == 24) {
                    int o = rowOff + xx * 3;
                    if (o + 3 > limitEnd) {
                        color = 0xFFFFFFFF;
                    } else {
                        int b = d[o] & 0xFF, g = d[o + 1] & 0xFF, r = d[o + 2] & 0xFF;
                        color = 0xFF000000 | (r << 16) | (g << 8) | b;
                    }
                } else {
                    int index;
                    if (bc == 8) {
                        int o = rowOff + xx;
                        index = o < limitEnd ? d[o] & 0xFF : 0;
                    } else if (bc == 4) {
                        int o = rowOff + xx / 2;
                        int v = o < limitEnd ? d[o] & 0xFF : 0;
                        index = (xx & 1) == 0 ? (v >> 4) : (v & 0xF);
                    } else {
                        int o = rowOff + xx / 8;
                        int v = o < limitEnd ? d[o] & 0xFF : 0;
                        index = (v >> (7 - (xx & 7))) & 1;
                    }
                    int po = paletteOff + index * 4;
                    if (po + 4 <= limitEnd) {
                        int b = d[po] & 0xFF, g = d[po + 1] & 0xFF, r = d[po + 2] & 0xFF;
                        color = 0xFF000000 | (r << 16) | (g << 8) | b;
                    } else {
                        color = 0xFFFFFFFF;
                    }
                }
                pixels[dstRow + xx] = color;
            }
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h);
        return bmp;
    }

    // ------------------------------------------------------------- utilities

    private static int u16(byte[] d, int off) {
        if (off < 0 || off + 2 > d.length) return 0;
        return (d[off] & 0xFF) | ((d[off + 1] & 0xFF) << 8);
    }

    private static int i16(byte[] d, int off) {
        return (short) u16(d, off);
    }

    private static long u32(byte[] d, int off) {
        if (off < 0 || off + 4 > d.length) return 0;
        return (d[off] & 0xFFL) | ((d[off + 1] & 0xFFL) << 8)
                | ((d[off + 2] & 0xFFL) << 16) | ((d[off + 3] & 0xFFL) << 24);
    }

    private static int i32(byte[] d, int off) {
        return (int) u32(d, off);
    }

    private static float f32(byte[] d, int off) {
        return Float.intBitsToFloat(i32(d, off));
    }

    private static int colorRef(long v) {
        int r = (int) (v & 0xFF);
        int g = (int) ((v >> 8) & 0xFF);
        int b = (int) ((v >> 16) & 0xFF);
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    // ---------------------------------------------------------------- engine

    private static final class GdiObject {
        int kind; // 1 pen, 2 brush, 3 font, 0 other
        int penStyle;
        float penWidth = 1f;
        boolean hairline;
        int color;
        int brushStyle;
        int hatch;
        float fontHeight;
        float fontWidth;
        int escapement;
        int weight;
        boolean italic;
        int charset;
        String faceName = "";
    }

    private static final class Engine {
        Bitmap bitmap;
        Canvas canvas;
        int maxW = MAX_TARGET_W;
        float fitTx, fitTy, fitSx = 1f, fitSy = 1f;
        float winExtX, winExtY, winOrgX, winOrgY;
        float vpExtX, vpExtY, vpOrgX, vpOrgY;
        int mapMode = 1;
        int bkMode = 2;
        int bkColor = 0xFFFFFFFF;
        int textColor = 0xFF000000;
        int textAlign;
        int polyFillMode = 2;
        float curX, curY;
        boolean hasCur;
        int drawn;

        final Map<Integer, GdiObject> objects = new HashMap<>();
        GdiObject pen = defaultPen();
        GdiObject brush = defaultBrush();
        GdiObject font = defaultFont();
        int nextWmfHandle;
        final Deque<Snapshot> dcStack = new ArrayDeque<>();

        static GdiObject defaultPen() {
            GdiObject o = new GdiObject();
            o.kind = 1;
            o.penStyle = 0;
            o.penWidth = 1f;
            o.color = 0xFF000000;
            return o;
        }

        static GdiObject defaultBrush() {
            GdiObject o = new GdiObject();
            o.kind = 2;
            o.brushStyle = 0;
            o.color = 0xFFFFFFFF;
            return o;
        }

        static GdiObject defaultFont() {
            GdiObject o = new GdiObject();
            o.kind = 3;
            o.fontHeight = 12f;
            o.faceName = "Arial";
            return o;
        }

        static final class Snapshot {
            float winExtX, winExtY, winOrgX, winOrgY, vpExtX, vpExtY, vpOrgX, vpOrgY;
            int mapMode, bkMode, bkColor, textColor, textAlign, polyFillMode;
            GdiObject pen, brush, font;
            float curX, curY;
            boolean hasCur;
        }

        Snapshot snapshot() {
            Snapshot s = new Snapshot();
            s.winExtX = winExtX; s.winExtY = winExtY;
            s.winOrgX = winOrgX; s.winOrgY = winOrgY;
            s.vpExtX = vpExtX; s.vpExtY = vpExtY;
            s.vpOrgX = vpOrgX; s.vpOrgY = vpOrgY;
            s.mapMode = mapMode; s.bkMode = bkMode; s.bkColor = bkColor;
            s.textColor = textColor; s.textAlign = textAlign;
            s.polyFillMode = polyFillMode;
            s.pen = pen; s.brush = brush; s.font = font;
            s.curX = curX; s.curY = curY; s.hasCur = hasCur;
            return s;
        }

        void restore(Snapshot s) {
            winExtX = s.winExtX; winExtY = s.winExtY;
            winOrgX = s.winOrgX; winOrgY = s.winOrgY;
            vpExtX = s.vpExtX; vpExtY = s.vpExtY;
            vpOrgX = s.vpOrgX; vpOrgY = s.vpOrgY;
            mapMode = s.mapMode; bkMode = s.bkMode; bkColor = s.bkColor;
            textColor = s.textColor; textAlign = s.textAlign;
            polyFillMode = s.polyFillMode;
            pen = s.pen; brush = s.brush; font = s.font;
            curX = s.curX; curY = s.curY; hasCur = s.hasCur;
            applyTransform();
        }

        void fit(float devMinX, float devMinY, float devW, float devH,
                 int frameW, int frameH) {
            float aspect = devH > 0 ? devW / devH : 1f;
            int targetW;
            int frameWpx = 0;
            if (frameW > 0 && frameH > 0) {
                aspect = (float) frameW / frameH;
                frameWpx = Math.max(200, Math.round(frameW / 100f / 25.4f * 200f));
            }
            // Small physical frames (logo elements) would otherwise stay
            // tiny; also allow up to 4x the logical device resolution.
            int devWpx = Math.max(200, Math.round(devW * 4f));
            targetW = Math.max(frameWpx, devWpx);
            if (targetW <= 0) {
                targetW = (int) Math.min(maxW, Math.max(200, devW));
            }
            targetW = Math.min(targetW, maxW);
            int targetH = Math.max(1, Math.round(targetW / aspect));
            long px = (long) targetW * targetH;
            if (px > MAX_TARGET_PX) {
                float scale = (float) Math.sqrt((double) MAX_TARGET_PX / px);
                targetW = Math.max(1, Math.round(targetW * scale));
                targetH = Math.max(1, Math.round(targetH * scale));
            }
            bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888);
            canvas = new Canvas(bitmap);
            canvas.drawColor(Color.WHITE);
            fitSx = devW > 0 ? targetW / devW : 1f;
            fitSy = devH > 0 ? targetH / devH : fitSx;
            fitTx = -fitSx * devMinX;
            fitTy = -fitSy * devMinY;
        }

        void applyTransform() {
            if (canvas == null) return;
            float sx = scaleX();
            float sy = scaleY();
            float tx = vpOrgX - winOrgX * sx;
            float ty = vpOrgY - winOrgY * sy;
            canvas.setMatrix(new Matrix());
            canvas.translate(fitTx, fitTy);
            canvas.scale(fitSx, fitSy);
            canvas.translate(tx, ty);
            canvas.scale(sx, sy);
        }

        float scaleX() {
            if (mapMode == 7 || mapMode == 8) {
                if (winExtX != 0 && vpExtX != 0) return vpExtX / winExtX;
                return 1f;
            }
            if (winExtX != 0 && vpExtX != 0) return vpExtX / winExtX;
            return 1f;
        }

        float scaleY() {
            if (mapMode == 7) {
                float s = scaleX();
                if (winExtY != 0 && vpExtY != 0) {
                    float sy = vpExtY / winExtY;
                    return Math.abs(sy) > Math.abs(s) ? (sy < 0 ? -Math.abs(s) : Math.abs(s))
                            : (s < 0 ? -Math.abs(s) : Math.abs(s));
                }
                return s;
            }
            if (winExtY != 0 && vpExtY != 0) return vpExtY / winExtY;
            return 1f;
        }

        Bitmap finish() {
            // Nothing was drawn: report failure so callers can show their
            // "no supported content" notice instead of a blank page.
            return drawn > 0 ? bitmap : null;
        }

        // ------------------------------------------------------------ paints

        private float hairlineWidth() {
            float total = Math.abs(scaleX() * fitSx);
            if (total <= 0.0001f) total = 1f;
            // Slightly above one device pixel so hairlines survive being
            // downscaled to screen width.
            return 1.6f / total;
        }

        private Paint penPaint() {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setStyle(Paint.Style.STROKE);
            p.setColor(pen.color);
            float width = pen.hairline ? hairlineWidth() : Math.max(0.01f, pen.penWidth);
            p.setStrokeWidth(width);
            float[] intervals = dashIntervals(pen.penStyle,
                    pen.hairline ? hairlineWidth() * 6f : Math.max(1f, pen.penWidth));
            if (intervals != null) {
                p.setPathEffect(new android.graphics.DashPathEffect(intervals, 0f));
            }
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            return p;
        }

        private Paint brushPaint() {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setStyle(Paint.Style.FILL);
            p.setColor(brush.color);
            return p;
        }

        private Paint textPaint() {
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(textColor);
            float size = Math.abs(font.fontHeight);
            if (size <= 0) size = 12f;
            p.setTextSize(size);
            boolean bold = font.weight >= 600;
            Typeface base = typefaceFor(font.faceName);
            int style = (bold ? Typeface.BOLD : Typeface.NORMAL)
                    | (font.italic ? Typeface.ITALIC : 0);
            try {
                p.setTypeface(Typeface.create(base, style));
            } catch (Throwable ignored) {
                p.setTypeface(base);
            }
            return p;
        }

        private static Typeface typefaceFor(String name) {
            String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
            if (n.contains("courier") || n.contains("mono") || n.contains("consol")) {
                return Typeface.MONOSPACE;
            }
            if (n.contains("times") || n.contains("serif") || n.contains("roman")) {
                return Typeface.SERIF;
            }
            return Typeface.SANS_SERIF;
        }

        private static float[] dashIntervals(int style, float unit) {
            float u = Math.max(0.01f, unit);
            switch (style) {
                case 1: // PS_DASH
                    return new float[]{u * 3f, u * 2f};
                case 2: // PS_DOT
                    return new float[]{Math.max(u * 0.3f, 0.01f), u * 0.8f};
                case 3: // PS_DASHDOT
                    return new float[]{u * 3f, u * 1.2f, Math.max(u * 0.3f, 0.01f), u * 1.2f};
                case 4: // PS_DASHDOTDOT
                    return new float[]{u * 3f, u * 1.2f, Math.max(u * 0.3f, 0.01f), u * 1.2f,
                            Math.max(u * 0.3f, 0.01f), u * 1.2f};
                default:
                    return null;
            }
        }

        private boolean penVisible() {
            return pen != null && pen.penStyle != 5;
        }

        private boolean brushVisible() {
            return brush != null && brush.brushStyle == 0;
        }

        // ------------------------------------------------------------ drawing

        private void pathFromPoints(float[] pts, int count, boolean close) {
            Path path = new Path();
            if (count <= 0) return;
            path.moveTo(pts[0], pts[1]);
            for (int i = 1; i < count; i++) {
                path.lineTo(pts[i * 2], pts[i * 2 + 1]);
            }
            if (close) path.close();
            if (brushVisible()) {
                canvas.drawPath(path, brushPaint());
                drawn++;
            }
            if (penVisible()) {
                canvas.drawPath(path, penPaint());
                drawn++;
            }
        }

        private void strokePolyline(float[] pts, int count) {
            if (count < 2 || !penVisible()) return;
            Path path = new Path();
            path.moveTo(pts[0], pts[1]);
            for (int i = 1; i < count; i++) path.lineTo(pts[i * 2], pts[i * 2 + 1]);
            canvas.drawPath(path, penPaint());
            drawn++;
        }

        private void bezier(float[] pts, int count) {
            if (count < 2) return;
            Path path = new Path();
            path.moveTo(pts[0], pts[1]);
            int i = 1;
            while (i + 2 < count) {
                path.cubicTo(pts[i * 2], pts[i * 2 + 1], pts[(i + 1) * 2],
                        pts[(i + 1) * 2 + 1], pts[(i + 2) * 2], pts[(i + 2) * 2 + 1]);
                i += 3;
            }
            if (brushVisible()) {
                canvas.drawPath(path, brushPaint());
                drawn++;
            }
            if (penVisible()) {
                canvas.drawPath(path, penPaint());
                drawn++;
            }
        }

        private void shapeRect(float l, float t, float r, float b, int kind) {
            RectF rect = new RectF(Math.min(l, r), Math.min(t, b),
                    Math.max(l, r), Math.max(t, b));
            if (brushVisible()) {
                if (kind == 0) canvas.drawOval(rect, brushPaint());
                else canvas.drawRect(rect, brushPaint());
                drawn++;
            }
            if (penVisible()) {
                if (kind == 0) canvas.drawOval(rect, penPaint());
                else canvas.drawRect(rect, penPaint());
                drawn++;
            }
        }

        private float angleOf(float cx, float cy, float x, float y) {
            return (float) Math.toDegrees(Math.atan2(y - cy, x - cx));
        }

        private void arcShape(float l, float t, float r, float b,
                              float sx, float sy, float ex, float ey, int kind) {
            // kind: 0 arc, 1 chord, 2 pie
            RectF rect = new RectF(Math.min(l, r), Math.min(t, b),
                    Math.max(l, r), Math.max(t, b));
            float cx = (l + r) / 2f, cy = (t + b) / 2f;
            float start = angleOf(cx, cy, sx, sy);
            float end = angleOf(cx, cy, ex, ey);
            float sweep = end - start;
            while (sweep < 0) sweep += 360f;
            if (kind == 2 && brushVisible()) {
                canvas.drawArc(rect, start, sweep, true, brushPaint());
                drawn++;
            }
            if (kind == 1 && brushVisible()) {
                canvas.drawArc(rect, start, sweep, false, brushPaint());
                drawn++;
            }
            if (penVisible()) {
                canvas.drawArc(rect, start, sweep, kind == 2, penPaint());
                drawn++;
            }
        }

        private void drawTextRecord(String text, float x, float y, float[] dx,
                                    float bx1, float by1, float bx2, float by2,
                                    boolean opaqueRect) {
            if (text == null || text.isEmpty()) return;
            Paint paint = textPaint();
            Paint.FontMetrics fm = paint.getFontMetrics();
            float ascent = -fm.ascent;
            int halign = textAlign & 6;
            int valign = textAlign & 24;
            float total = 0f;
            boolean hasDx = dx != null && dx.length >= text.length();
            if (hasDx) {
                for (float v : dx) if (v > 0) total += v;
                if (total <= 0) hasDx = false;
            }
            if (!hasDx) {
                // Honor the requested average character width (condensed or
                // extended fonts) when no per-character advances are given.
                if (font.fontWidth > 0) {
                    float natural = paint.measureText("x");
                    if (natural > 0) {
                        float sc = font.fontWidth / natural;
                        if (sc < 0.35f) sc = 0.35f;
                        if (sc > 2.5f) sc = 2.5f;
                        if (Math.abs(sc - 1f) > 0.08f) paint.setTextScaleX(sc);
                    }
                }
                total = paint.measureText(text);
            }
            float startX = x;
            if (halign == 6) startX -= total / 2f;
            else if (halign == 2) startX -= total;
            float baseline;
            if (valign == 8) baseline = y;
            else if (valign == 24) baseline = y;
            else baseline = y + ascent;

            if (bkMode == 2 || opaqueRect) {
                Paint bg = new Paint();
                bg.setStyle(Paint.Style.FILL);
                bg.setColor(bkColor);
                float rx1 = bx2 > bx1 ? bx1 : startX;
                float ry1 = by2 > by1 ? by1 : baseline - ascent;
                float rx2 = bx2 > bx1 ? bx2 : startX + total;
                float ry2 = by2 > by1 ? by2 : baseline - fm.descent;
                if (rx2 > rx1 && ry2 > ry1) {
                    canvas.drawRect(rx1, ry1, rx2, ry2, bg);
                }
            }

            int escapement = font.escapement;
            if (escapement != 0) {
                canvas.save();
                canvas.translate(x, y);
                canvas.rotate(-escapement / 10f);
                canvas.translate(-x, -y);
            }
            if (hasDx) {
                // Draw the whole string once, uniformly squeezed/stretched
                // so its total width matches the recorded advances. (Per-
                // character scaling with measured widths compounds errors
                // and makes glyphs overlap.)
                float natural = paint.measureText(text);
                if (natural > 0 && total > 0) {
                    float sc = total / natural;
                    if (sc < 0.3f) sc = 0.3f;
                    if (sc > 3f) sc = 3f;
                    paint.setTextScaleX(sc);
                }
                canvas.drawText(text, startX, baseline, paint);
                drawn++;
            } else {
                canvas.drawText(text, startX, baseline, paint);
                drawn++;
            }
            if (escapement != 0) canvas.restore();
            curX = startX + total;
            curY = baseline;
            hasCur = true;
        }

        // ------------------------------------------------------------- finish

        private void drawDib(byte[] d, int recStart, int recEnd,
                             float destL, float destT, float destR, float destB) {
            Dib dib = findDib(d, recStart, recEnd);
            if (dib == null) return;
            // Bits may extend past the declared record end in spool files;
            // decoding is bounded by the DIB dimensions themselves.
            Bitmap src = decodeDibPixels(d, recStart, dib, d.length);
            if (src == null) return;
            RectF dst = new RectF(destL, destT, destR, destB);
            if (dst.width() <= 0 || dst.height() <= 0) {
                dst.set(destL, destT, destL + dib.width, destT + dib.height);
            }
            Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
            canvas.drawBitmap(src, null, dst, p);
            drawn++;
            src.recycle();
        }

        // ------------------------------------------------------------ EMF side

        int recordEmf(byte[] d, int p, int type, int size) {
            int end = p + size;
            switch (type) {
                case 1:
                case 14:
                case 70:
                    return end;
                case 9: // SetViewportExtEx
                    if (size >= 16) {
                        vpExtX = i32(d, p + 8);
                        vpExtY = i32(d, p + 12);
                        applyTransform();
                    }
                    return end;
                case 10: // SetWindowOrgEx
                    if (size >= 16) {
                        winOrgX = i32(d, p + 8);
                        winOrgY = i32(d, p + 12);
                        applyTransform();
                    }
                    return end;
                case 11: // SetWindowExtEx
                    if (size >= 16) {
                        winExtX = i32(d, p + 8);
                        winExtY = i32(d, p + 12);
                        applyTransform();
                    }
                    return end;
                case 12: // SetViewportOrgEx
                    if (size >= 16) {
                        vpOrgX = i32(d, p + 8);
                        vpOrgY = i32(d, p + 12);
                        applyTransform();
                    }
                    return end;
                case 17: // SetMapMode
                    if (size >= 12) mapMode = i32(d, p + 8);
                    return end;
                case 18: // SetBkMode
                    if (size >= 12) bkMode = i32(d, p + 8);
                    return end;
                case 20: // SetBkColor
                    if (size >= 12) bkColor = colorRef(u32(d, p + 8));
                    return end;
                case 21: // SetTextAlign (spool dialect tail records)
                    if (size >= 12) textAlign = i32(d, p + 8);
                    return end;
                case 24: // SetTextColor / SetTextAlign (value 0 in corpus)
                    if (size >= 12) {
                        int v = i32(d, p + 8);
                        if (v == 0) {
                            textColor = 0xFF000000;
                            textAlign = 0;
                        } else if (v > 0 && v < 64 && (v & 0xFFFFFF00) == 0) {
                            textAlign = v;
                        } else {
                            textColor = colorRef(u32(d, p + 8));
                        }
                    }
                    return end;
                case 77: // SetTextColor (alternate numbering guard)
                    if (size >= 12) textColor = colorRef(u32(d, p + 8));
                    return end;
                case 27: // MoveToEx
                    if (size >= 16) {
                        curX = i32(d, p + 8);
                        curY = i32(d, p + 12);
                        hasCur = true;
                    }
                    return end;
                case 54: // LineTo
                    if (size >= 16 && hasCur) {
                        float nx = i32(d, p + 8), ny = i32(d, p + 12);
                        if (penVisible()) {
                            canvas.drawLine(curX, curY, nx, ny, penPaint());
                            drawn++;
                        }
                        curX = nx;
                        curY = ny;
                    }
                    return end;
                case 37: // SelectObject
                    if (size >= 12) selectObject(i32(d, p + 8));
                    return end;
                case 38: // CreatePen
                    if (size >= 28) {
                        GdiObject o = new GdiObject();
                        o.kind = 1;
                        o.penStyle = i32(d, p + 12);
                        int w = i32(d, p + 16);
                        int h = i32(d, p + 20);
                        o.penWidth = w > 0 ? w : (h > 0 ? h : 1f);
                        o.hairline = w <= 0 && h <= 0;
                        o.color = colorRef(u32(d, p + 24));
                        objects.put(i32(d, p + 8), o);
                    }
                    return end;
                case 39: // CreateBrushIndirect
                    if (size >= 24) {
                        GdiObject o = new GdiObject();
                        o.kind = 2;
                        o.brushStyle = i32(d, p + 12);
                        o.color = colorRef(u32(d, p + 16));
                        o.hatch = i32(d, p + 20);
                        objects.put(i32(d, p + 8), o);
                    }
                    return end;
                case 40: // DeleteObject
                    if (size >= 12) objects.remove(i32(d, p + 8));
                    return end;
                case 42: // Ellipse
                    if (size >= 24) {
                        shapeRect(i32(d, p + 8), i32(d, p + 12),
                                i32(d, p + 16), i32(d, p + 20), 0);
                    }
                    return end;
                case 43: // Rectangle
                    if (size >= 24) {
                        shapeRect(i32(d, p + 8), i32(d, p + 12),
                                i32(d, p + 16), i32(d, p + 20), 1);
                    }
                    return end;
                case 44: // RoundRect
                    if (size >= 32) {
                        float l = i32(d, p + 8), t = i32(d, p + 12);
                        float r = i32(d, p + 16), b = i32(d, p + 20);
                        float rx = Math.max(0, i32(d, p + 24));
                        float ry = Math.max(0, i32(d, p + 28));
                        RectF rect = new RectF(Math.min(l, r), Math.min(t, b),
                                Math.max(l, r), Math.max(t, b));
                        if (brushVisible()) {
                            canvas.drawRoundRect(rect, rx, ry, brushPaint());
                            drawn++;
                        }
                        if (penVisible()) {
                            canvas.drawRoundRect(rect, rx, ry, penPaint());
                            drawn++;
                        }
                    }
                    return end;
                case 45: // Arc
                case 46: // Chord
                case 47: // Pie
                    if (size >= 40) {
                        int kind = type == 45 ? 0 : (type == 46 ? 1 : 2);
                        arcShape(i32(d, p + 8), i32(d, p + 12), i32(d, p + 16),
                                i32(d, p + 20), i32(d, p + 24), i32(d, p + 28),
                                i32(d, p + 32), i32(d, p + 36), kind);
                    }
                    return end;
                case 81: { // StretchDIBits-style record with embedded DIB
                    float dl = size >= 24 ? i32(d, p + 8) : 0;
                    float dt = size >= 24 ? i32(d, p + 12) : 0;
                    float dr = size >= 24 ? i32(d, p + 16) : 0;
                    float db = size >= 24 ? i32(d, p + 20) : 0;
                    drawDib(d, p, end, dl, dt, dr, db);
                    return end;
                }
                case 82: // CreateFontIndirectW
                    if (size >= 48) {
                        GdiObject o = new GdiObject();
                        o.kind = 3;
                        o.fontHeight = i32(d, p + 12);
                        o.fontWidth = i32(d, p + 16);
                        o.escapement = i32(d, p + 20);
                        o.weight = i32(d, p + 28);
                        o.italic = d[p + 32] != 0;
                        o.charset = extractCharset(d, p);
                        o.faceName = extractFaceName(d, p, size);
                        objects.put(i32(d, p + 8), o);
                    }
                    return end;
                case 83: // ExtTextOutA
                case 84: // ExtTextOutW
                    drawEmfText(d, p, size, type == 84);
                    return end;
                case 86: // Polygon16
                    drawPoly16(d, p, size, true);
                    return end;
                case 87: // Polyline16
                    drawPoly16(d, p, size, false);
                    return end;
                case 2: // PolyBezier16 (standard producers)
                    drawBezier16(d, p, size, true);
                    return end;
                case 5: // PolyBezierTo16
                    drawBezierTo16(d, p, size);
                    return end;
                case 6: // PolyLineTo16
                    drawPolyTo16(d, p, size);
                    return end;
                default:
                    return end;
            }
        }

        private void selectObject(int ih) {
            if (ih < 0) {
                applyStockObject(ih & 0x7FFFFFFF);
                return;
            }
            GdiObject o = objects.get(ih);
            if (o == null) return;
            if (o.kind == 1) pen = o;
            else if (o.kind == 2) brush = o;
            else if (o.kind == 3) font = o;
        }

        private static GdiObject solidBrush(int color) {
            GdiObject o = new GdiObject();
            o.kind = 2;
            o.brushStyle = 0;
            o.color = color;
            return o;
        }

        private static GdiObject solidPen(int color) {
            GdiObject o = new GdiObject();
            o.kind = 1;
            o.penStyle = 0;
            o.penWidth = 1f;
            o.hairline = true;
            o.color = color;
            return o;
        }

        /** Stock GDI objects referenced by handle 0x80000000+index. */
        private void applyStockObject(int idx) {
            switch (idx) {
                case 0: // WHITE_BRUSH
                    brush = solidBrush(0xFFFFFFFF);
                    break;
                case 1: // LTGRAY_BRUSH
                    brush = solidBrush(0xFFC0C0C0);
                    break;
                case 2: // GRAY_BRUSH
                    brush = solidBrush(0xFF808080);
                    break;
                case 3: // DKGRAY_BRUSH
                    brush = solidBrush(0xFF404040);
                    break;
                case 4: // BLACK_BRUSH
                    brush = solidBrush(0xFF000000);
                    break;
                case 5: { // NULL_BRUSH: hollow, no fill
                    GdiObject o = defaultBrush();
                    o.brushStyle = 1;
                    brush = o;
                    break;
                }
                case 6: // WHITE_PEN
                    pen = solidPen(0xFFFFFFFF);
                    break;
                case 7: // BLACK_PEN
                    pen = solidPen(0xFF000000);
                    break;
                case 8: { // NULL_PEN: no outline
                    GdiObject o = defaultPen();
                    o.penStyle = 5;
                    pen = o;
                    break;
                }
                case 10: // OEM_FIXED_FONT
                case 11: // ANSI_FIXED_FONT
                case 16: { // SYSTEM_FIXED_FONT
                    GdiObject o = defaultFont();
                    o.faceName = "Courier";
                    font = o;
                    break;
                }
                case 12: // ANSI_VAR_FONT
                case 13: // SYSTEM_FONT
                case 14: // DEVICE_DEFAULT_FONT
                    font = defaultFont();
                    break;
                case 18: // DC_BRUSH (default color white)
                    brush = solidBrush(0xFFFFFFFF);
                    break;
                case 19: // DC_PEN (default color black)
                    pen = solidPen(0xFF000000);
                    break;
                default:
                    break;
            }
        }

        private void drawPoly16(byte[] d, int p, int size, boolean close) {
            if (size < 28) return;
            int count = i32(d, p + 24);
            int avail = (size - 28) / 4;
            count = Math.min(count, avail);
            if (count <= 0) return;
            float[] pts = new float[count * 2];
            for (int i = 0; i < count; i++) {
                pts[i * 2] = i16(d, p + 28 + i * 4);
                pts[i * 2 + 1] = i16(d, p + 30 + i * 4);
            }
            if (close) pathFromPoints(pts, count, true);
            else strokePolyline(pts, count);
        }

        private void drawBezier16(byte[] d, int p, int size, boolean fill) {
            if (size < 28) return;
            int count = i32(d, p + 24);
            int avail = (size - 28) / 4;
            count = Math.min(count, avail);
            float[] pts = new float[count * 2];
            for (int i = 0; i < count; i++) {
                pts[i * 2] = i16(d, p + 28 + i * 4);
                pts[i * 2 + 1] = i16(d, p + 30 + i * 4);
            }
            bezier(pts, count);
        }

        private void drawBezierTo16(byte[] d, int p, int size) {
            if (size < 24 || !hasCur) return;
            int count = (size - 24) / 4;
            float[] pts = new float[(count + 1) * 2];
            pts[0] = curX;
            pts[1] = curY;
            for (int i = 0; i < count; i++) {
                pts[(i + 1) * 2] = i16(d, p + 24 + i * 4);
                pts[(i + 1) * 2 + 1] = i16(d, p + 26 + i * 4);
            }
            bezier(pts, count + 1);
            if (count > 0) {
                curX = pts[count * 2];
                curY = pts[count * 2 + 1];
            }
        }

        private void drawPolyTo16(byte[] d, int p, int size) {
            if (size < 24) return;
            int count = (size - 24) / 4;
            float[] pts = new float[(count + 1) * 2];
            int idx = 0;
            if (hasCur) {
                pts[0] = curX;
                pts[1] = curY;
                idx = 1;
            }
            for (int i = 0; i < count; i++) {
                pts[(idx + i) * 2] = i16(d, p + 24 + i * 4);
                pts[(idx + i) * 2 + 1] = i16(d, p + 26 + i * 4);
            }
            strokePolyline(pts, idx + count);
            if (count > 0) {
                curX = pts[(idx + count - 1) * 2];
                curY = pts[(idx + count - 1) * 2 + 1];
                hasCur = true;
            }
        }

        private void drawEmfText(byte[] d, int p, int size, boolean wide) {
            if (size < 60) return;
            float bx1 = i32(d, p + 8), by1 = i32(d, p + 12);
            float bx2 = i32(d, p + 16), by2 = i32(d, p + 20);
            int graphicsMode = i32(d, p + 24);
            int emr = p + 36;
            float refX = i32(d, emr);
            float refY = i32(d, emr + 4);
            int nChars = i32(d, emr + 8);
            int offString = i32(d, emr + 12);
            int options = i32(d, emr + 16);
            int offDx = i32(d, emr + 36);
            if (nChars <= 0 || nChars > 10000) return;
            String text;
            if (wide) {
                int so = p + offString;
                if (so < p || so + nChars * 2 > p + size) return;
                text = new String(d, so, nChars * 2, java.nio.charset.StandardCharsets.UTF_16LE);
            } else {
                int so = p + offString;
                if (so < p || so + nChars > p + size) return;
                text = new String(d, so, nChars, CP1251);
            }
            float[] dx = null;
            if (offDx > 0 && offDx + nChars * 4 <= size) {
                dx = new float[nChars];
                for (int i = 0; i < nChars; i++) dx[i] = i32(d, p + offDx + i * 4);
            }
            boolean opaque = (options & 2) != 0 || graphicsMode == 2;
            drawTextRecord(text, refX, refY, dx, bx1, by1, bx2, by2, opaque);
        }

        // ------------------------------------------------------------ WMF side

        int recordWmf(byte[] d, int p, int func, int paramOff, int recEnd) {
            int q = p + paramOff;
            int avail = recEnd - q;
            switch (func) {
                case 0x0000:
                    return recEnd;
                case 0x0103: // SetMapMode
                    if (avail >= 2) mapMode = i16(d, q);
                    return recEnd;
                case 0x0102: // SetBkMode
                    if (avail >= 2) bkMode = i16(d, q);
                    return recEnd;
                case 0x0201: // SetBkColor
                    if (avail >= 4) bkColor = colorRef(u32(d, q));
                    return recEnd;
                case 0x0209: { // SetTextColor / SetTextAlign
                    if (avail >= 2) {
                        int v = u16(d, q);
                        int v2 = avail >= 4 ? u16(d, q + 2) : 0;
                        int joined = v | (v2 << 16);
                        if (joined == 0) {
                            textColor = 0xFF000000;
                            textAlign = 0;
                        } else if (v2 == 0 && v < 64) {
                            textAlign = v;
                        } else if (avail >= 4) {
                            textColor = colorRef(u32(d, q));
                        }
                    }
                    return recEnd;
                }
                case 0x0108: // SetPolyFillMode (observed, value 0/1/2)
                    if (avail >= 2) polyFillMode = i16(d, q);
                    return recEnd;
                case 0x020B: // SetWindowOrg (y,x)
                    if (avail >= 4) {
                        winOrgY = i16(d, q);
                        winOrgX = i16(d, q + 2);
                        applyTransform();
                    }
                    return recEnd;
                case 0x020C: // SetWindowExt (y,x)
                    if (avail >= 4) {
                        winExtY = i16(d, q);
                        winExtX = i16(d, q + 2);
                        vpExtY = winExtY;
                        vpExtX = winExtX;
                        applyTransform();
                    }
                    return recEnd;
                case 0x020D: // SetViewportOrg (y,x)
                    if (avail >= 4) {
                        vpOrgY = i16(d, q);
                        vpOrgX = i16(d, q + 2);
                        applyTransform();
                    }
                    return recEnd;
                case 0x020E: // SetViewportExt (y,x)
                    if (avail >= 4) {
                        vpExtY = i16(d, q);
                        vpExtX = i16(d, q + 2);
                        applyTransform();
                    }
                    return recEnd;
                case 0x0214: // MoveTo (y,x)
                    if (avail >= 4) {
                        curY = i16(d, q);
                        curX = i16(d, q + 2);
                        hasCur = true;
                    }
                    return recEnd;
                case 0x0213: // LineTo (y,x)
                    if (avail >= 4 && hasCur) {
                        float ny = i16(d, q), nx = i16(d, q + 2);
                        if (penVisible()) {
                            canvas.drawLine(curX, curY, nx, ny, penPaint());
                            drawn++;
                        }
                        curX = nx;
                        curY = ny;
                    }
                    return recEnd;
                case 0x0325: // Polyline: count, (x,y)...
                    drawWmfPoly(d, q, avail, false);
                    return recEnd;
                case 0x0324: // Polygon
                    drawWmfPoly(d, q, avail, true);
                    return recEnd;
                case 0x0327: // PolyBezier
                    drawWmfBezier(d, q, avail, true);
                    return recEnd;
                case 0x0805: // PolyBezierTo
                    drawWmfBezierTo(d, q, avail);
                    return recEnd;
                case 0x0418: // Ellipse (bottom,right,top,left as yx pairs)
                    if (avail >= 8) {
                        shapeRect(i16(d, q + 2), i16(d, q), i16(d, q + 6), i16(d, q + 4), 0);
                    }
                    return recEnd;
                case 0x041B: // Rectangle
                    if (avail >= 8) {
                        shapeRect(i16(d, q + 2), i16(d, q), i16(d, q + 6), i16(d, q + 4), 1);
                    }
                    return recEnd;
                case 0x0421: // RoundRect
                    if (avail >= 12) {
                        float by = i16(d, q), rx_ = i16(d, q + 2);
                        float ty = i16(d, q + 4), lx = i16(d, q + 6);
                        float ch = i16(d, q + 8), cw = i16(d, q + 10);
                        RectF rect = new RectF(Math.min(lx, rx_), Math.min(ty, by),
                                Math.max(lx, rx_), Math.max(ty, by));
                        if (brushVisible()) {
                            canvas.drawRoundRect(rect, Math.abs(cw) / 2f,
                                    Math.abs(ch) / 2f, brushPaint());
                            drawn++;
                        }
                        if (penVisible()) {
                            canvas.drawRoundRect(rect, Math.abs(cw) / 2f,
                                    Math.abs(ch) / 2f, penPaint());
                            drawn++;
                        }
                    }
                    return recEnd;
                case 0x0417: // Arc (rect yx pairs, start yx, end yx)
                case 0x0830: // Chord
                case 0x081A: // Pie
                    if (avail >= 16) {
                        int kind = func == 0x0417 ? 0 : (func == 0x0830 ? 1 : 2);
                        arcShape(i16(d, q + 2), i16(d, q), i16(d, q + 6), i16(d, q + 4),
                                i16(d, q + 10), i16(d, q + 8), i16(d, q + 14), i16(d, q + 12),
                                kind);
                    }
                    return recEnd;
                case 0x0521: // TextOut: count, ANSI string, (y,x)
                    drawWmfText(d, q, avail);
                    return recEnd;
                case 0x041F: // SetPixel (y,x,color)
                    if (avail >= 8 && canvas != null) {
                        float py = i16(d, q), px = i16(d, q + 2);
                        Paint pp = new Paint();
                        pp.setColor(colorRef(u32(d, q + 4)));
                        pp.setStyle(Paint.Style.FILL);
                        float s = 1f;
                        float scx = Math.abs(scaleX());
                        float scy = Math.abs(scaleY());
                        if (scx > 0) s = 1f / scx;
                        float s2 = scy > 0 ? Math.max(s, 1f / scy) : s;
                        canvas.drawRect(px, py, px + s2, py + s2, pp);
                        drawn++;
                    }
                    return recEnd;
                case 0x001E: // SaveDC
                    dcStack.push(snapshot());
                    return recEnd;
                case 0x0127: { // RestoreDC
                    int count = avail >= 2 ? i16(d, q) : 1;
                    if (count <= 0) count = 1;
                    Snapshot target = null;
                    for (int i = 0; i < count && !dcStack.isEmpty(); i++) {
                        target = dcStack.pop();
                    }
                    if (target != null) restore(target);
                    return recEnd;
                }
                case 0x0029: // CreatePenIndirect is 0x02FA (below); keep guard
                    return recEnd;
                case 0x02FA: // CreatePenIndirect
                    registerWmfObject(createWmfPen(d, q, avail));
                    return recEnd;
                case 0x02FC: // CreateBrushIndirect
                    registerWmfObject(createWmfBrush(d, q, avail));
                    return recEnd;
                case 0x02FB: // CreateFontIndirect
                    registerWmfObject(createWmfFont(d, q, avail));
                    return recEnd;
                case 0x012D: // SelectObject
                    if (avail >= 2) {
                        int h = i16(d, q);
                        if (h < 0) applyStockObject(h & 0xFF);
                        else selectObject(nextWmfHandleBase() + h);
                    }
                    return recEnd;
                case 0x01F0: // DeleteObject
                    if (avail >= 2) {
                        int h = i16(d, q);
                        if (h >= 0) objects.remove(nextWmfHandleBase() + h);
                    }
                    return recEnd;
                case 0x0F43: // StretchDIBits (spool records declare wrong size)
                case 0x0D33: // SetDIBitsToDevice
                case 0x0B23: // StretchBlt
                case 0x0922: { // BitBlt
                    Dib dib = findDib(d, p, Math.min(d.length, p + Math.max(avail + paramOff, 0) + 4 + 100000));
                    if (dib != null) {
                        int bitsEnd = p + dib.bitsOffset + dib.bitsSize;
                        if ((bitsEnd & 1) != 0) bitsEnd++;
                        drawDib(d, p, Math.min(d.length, bitsEnd), 0, 0, dib.width, dib.height);
                        return Math.min(d.length, bitsEnd);
                    }
                    return recEnd;
                }
                case 0x00F7: // CreatePalette
                case 0x01F9: // CreatePatternBrush
                case 0x02F7: // CreateBitmapIndirect
                case 0x02FD: // CreateDIBitmap-ish guards
                case 0x041D: // CreatePatternBrush (alt)
                    registerWmfObject(null);
                    return recEnd;
                default:
                    return recEnd;
            }
        }

        private int nextWmfHandleBase() {
            return 1_000_000;
        }

        private void registerWmfObject(GdiObject o) {
            int handle = nextWmfHandle++;
            if (o != null) objects.put(nextWmfHandleBase() + handle, o);
        }

        private GdiObject createWmfPen(byte[] d, int q, int avail) {
            if (avail < 10) return null;
            GdiObject o = new GdiObject();
            o.kind = 1;
            o.penStyle = u16(d, q);
            int w = u16(d, q + 2);
            o.penWidth = w > 0 ? w : 1f;
            o.hairline = w == 0;
            o.color = colorRef(u32(d, q + 6));
            return o;
        }

        private GdiObject createWmfBrush(byte[] d, int q, int avail) {
            if (avail < 8) return null;
            GdiObject o = new GdiObject();
            o.kind = 2;
            o.brushStyle = u16(d, q);
            o.color = colorRef(u32(d, q + 2));
            if (avail >= 8) o.hatch = u16(d, q + 6);
            return o;
        }

        private GdiObject createWmfFont(byte[] d, int q, int avail) {
            if (avail < 18) return null;
            GdiObject o = new GdiObject();
            o.kind = 3;
            o.fontHeight = i16(d, q);
            o.fontWidth = i16(d, q + 2);
            o.escapement = i16(d, q + 4);
            o.weight = u16(d, q + 8);
            o.italic = d[q + 10] != 0;
            o.charset = d[q + 13] & 0xFF;
            StringBuilder sb = new StringBuilder();
            for (int i = q + 18; i < Math.min(q + avail, q + 50); i++) {
                int c = d[i] & 0xFF;
                if (c == 0) break;
                sb.append((char) c);
            }
            o.faceName = sb.toString();
            return o;
        }

        private void drawWmfPoly(byte[] d, int q, int avail, boolean close) {
            if (avail < 6) return;
            int count = u16(d, q);
            int maxCount = (avail - 2) / 4;
            count = Math.min(count, maxCount);
            if (count <= 0) return;
            float[] pts = new float[count * 2];
            for (int i = 0; i < count; i++) {
                pts[i * 2] = i16(d, q + 2 + i * 4);
                pts[i * 2 + 1] = i16(d, q + 4 + i * 4);
            }
            if (close) pathFromPoints(pts, count, true);
            else strokePolyline(pts, count);
        }

        private void drawWmfBezier(byte[] d, int q, int avail, boolean fill) {
            if (avail < 6) return;
            int count = u16(d, q);
            int maxCount = (avail - 2) / 4;
            count = Math.min(count, maxCount);
            float[] pts = new float[count * 2];
            for (int i = 0; i < count; i++) {
                pts[i * 2] = i16(d, q + 2 + i * 4);
                pts[i * 2 + 1] = i16(d, q + 4 + i * 4);
            }
            bezier(pts, count);
        }

        private void drawWmfBezierTo(byte[] d, int q, int avail) {
            if (!hasCur) return;
            int count = avail / 4;
            float[] pts = new float[(count + 1) * 2];
            pts[0] = curX;
            pts[1] = curY;
            for (int i = 0; i < count; i++) {
                pts[(i + 1) * 2] = i16(d, q + i * 4);
                pts[(i + 1) * 2 + 1] = i16(d, q + 2 + i * 4);
            }
            bezier(pts, count + 1);
            if (count > 0) {
                curX = pts[count * 2];
                curY = pts[count * 2 + 1];
            }
        }

        private void drawWmfText(byte[] d, int q, int avail) {
            if (avail < 6) return;
            int count = u16(d, q);
            if (count <= 0 || count > 10000) return;
            int strOff = q + 2;
            if (strOff + count > q + avail) return;
            String text = new String(d, strOff, count, CP1251);
            int ptOff = strOff + count;
            if ((count & 1) != 0) ptOff++;
            if (ptOff + 4 > q + avail) {
                drawTextRecord(text, curX, curY, null, 0, 0, -1, -1, false);
                return;
            }
            float y = i16(d, ptOff);
            float x = i16(d, ptOff + 2);
            float[] dx = null;
            int dxOff = ptOff + 4;
            if (dxOff + count * 2 <= q + avail) {
                dx = new float[count];
                boolean any = false;
                for (int i = 0; i < count; i++) {
                    dx[i] = i16(d, dxOff + i * 2);
                    if (dx[i] != 0) any = true;
                }
                if (!any) dx = null;
            }
            drawTextRecord(text, x, y, dx, 0, 0, -1, -1, false);
        }
    }

    private static String readUtf16(byte[] d, int off, int maxChars) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < maxChars; i++) {
            int c = u16(d, off + i * 2);
            if (c == 0) break;
            sb.append((char) c);
        }
        return sb.toString();
    }

    private static int extractCharset(byte[] d, int p) {
        // The charset byte sits right before the OutPrecision byte; in the
        // spool dialect there is one extra padding byte before it.
        int at36 = d[p + 36] & 0xFF;
        int at35 = d[p + 35] & 0xFF;
        return at36 != 0 ? at36 : at35;
    }

    private static String extractFaceName(byte[] d, int p, int size) {
        // Spool writers differ by one byte in where the UTF-16 face name
        // starts; accept the first candidate that looks like a font name.
        int[] starts = {41, 40, 42, 48};
        for (int s : starts) {
            if (p + s + 4 > d.length || s + 4 > size) continue;
            String name = readUtf16(d, p + s, 31);
            if (looksLikeFontName(name)) return name;
        }
        return "Arial";
    }

    private static boolean looksLikeFontName(String name) {
        if (name == null || name.length() < 3 || name.length() > 31) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == ' ' || c == '-' || c == '_')) {
                return false;
            }
        }
        return Character.isLetter(name.charAt(0));
    }
}
