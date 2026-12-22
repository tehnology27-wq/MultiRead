package com.opencode.pdfreader;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RectF;
import android.graphics.Typeface;

import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Text DXF reader: LINE/CIRCLE/ARC/ELLIPSE/LWPOLYLINE/POLYLINE/SPLINE,
 * POINT, TEXT/MTEXT, INSERT with BLOCKS expansion, SOLID/TRACE/3DFACE
 * and HATCH boundaries. Strokes are taken from the entity/layer colour
 * (BYLAYER/BYBLOCK/true colour) and linetype dashes where present.
 * Binary DXF is not supported.
 */
final class DxfParser {
    private static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final int MAX_DIM = 3200;

    private static final class Pair {
        final int code;
        final String value;

        Pair(int code, String value) {
            this.code = code;
            this.value = value;
        }
    }

    private static final class Raw {
        String type;
        final List<Pair> pairs = new ArrayList<>();
    }

    private static final class Layer {
        int color = 7;
        float[] dash;
        String linetype;
    }

    private static final class BlockDef {
        float baseX, baseY;
        final List<Raw> entities = new ArrayList<>();
    }

    private static final class Style {
        int color = 0xFF000000;
        float width = 0f; // drawing units; 0 = hairline
        boolean fill;
        boolean stroke = true;
        float[] dash;

        Style copy() {
            Style s = new Style();
            s.color = color;
            s.width = width;
            s.fill = fill;
            s.stroke = stroke;
            s.dash = dash;
            return s;
        }
    }

    private static final class Item {
        Path path;
        Style style;
    }

    private static final class TextItem {
        String text;
        float x, y;
        float height = 10f;
        float rotation;
        float widthFactor = 1f;
        int hAlign; // 0 left, 1 center, 2 right
        int vAlign; // 0 baseline, 1 bottom, 2 middle, 3 top
        int color = 0xFF000000;
        boolean bold;
    }

    private static final class PointItem {
        float x, y;
        int color;
    }

    private final Map<String, Layer> layers = new HashMap<>();
    private final Map<String, float[]> linetypes = new HashMap<>();
    private final Map<String, BlockDef> blocks = new HashMap<>();
    private final List<Item> items = new ArrayList<>();
    private final List<TextItem> texts = new ArrayList<>();
    private final List<PointItem> points = new ArrayList<>();
    private float extMinX = Float.NaN, extMinY = Float.NaN;
    private float extMaxX = Float.NaN, extMaxY = Float.NaN;
    /** Draw all text in black regardless of entity/layer color (DWG). */
    private boolean forceBlackText;
    private DocumentConverter.ProgressCallback progress;

    private DxfParser() {
    }

    static DocContent parse(File file) throws IOException {
        return parse(file, false);
    }

    static DocContent parse(File file, boolean forceBlackText)
            throws IOException {
        return parse(file, forceBlackText, null);
    }

    static DocContent parse(File file, boolean forceBlackText,
                            DocumentConverter.ProgressCallback progress)
            throws IOException {
        long len = file.length();
        if (len <= 0 || len > MAX_BYTES) throw new IOException("DXF is too large");
        String content = readText(file);
        if (content.startsWith("AutoCAD Binary DXF")) {
            throw new DocumentConverter.UnsupportedFormatException(
                    "Binary DXF is not supported");
        }
        DxfParser parser = new DxfParser();
        parser.forceBlackText = forceBlackText;
        parser.progress = progress;
        parser.parseSections(content);
        Bitmap bmp = parser.render();
        DocContent doc = new DocContent();
        if (bmp != null) {
            DocContent.Block block = doc.newBlock();
            DocContent.Run run = block.addRun();
            run.image = bmp;
        }
        return doc;
    }

    private static String readText(File file) throws IOException {
        byte[] data = new byte[(int) file.length()];
        java.io.InputStream in = new java.io.FileInputStream(file);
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
        if (data.length >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xFE) {
            return new String(data, 2, data.length - 2,
                    java.nio.charset.StandardCharsets.UTF_16LE);
        }
        return DocumentConverter.decode(data);
    }

    // --------------------------------------------------------------- parsing

    private void parseSections(String content) throws IOException {
        List<Pair> all = groupPairs(content);
        String section = "";
        int i = 0;
        int n = all.size();
        int tick = 0;
        List<Raw> currentBlockEntities = null;
        BlockDef currentBlock = null;
        while (i < n) {
            if (progress != null && (++tick & 1023) == 0) {
                if (progress.isCancelled()) {
                    throw new DocumentConverter.ConversionCancelledException();
                }
                progress.onProgress(i, n);
            }
            Pair p = all.get(i);
            if (p.code == 0 && "SECTION".equals(p.value.trim())) {
                // name follows at code 2
                String name = i + 1 < n && all.get(i + 1).code == 2
                        ? all.get(i + 1).value.trim() : "";
                section = name;
                i += 2;
                continue;
            }
            if (p.code == 0 && "ENDSEC".equals(p.value.trim())) {
                section = "";
                i++;
                continue;
            }
            if (p.code == 0 && "EOF".equals(p.value.trim())) break;
            if ("HEADER".equals(section)) {
                i = parseHeader(all, i);
                continue;
            }
            if (p.code != 0) {
                i++;
                continue;
            }
            // Entity/table entry start.
            String type = p.value.trim();
            Raw raw = new Raw();
            raw.type = type;
            i++;
            while (i < n && all.get(i).code != 0) {
                raw.pairs.add(all.get(i));
                i++;
            }
            if (i < n && all.get(i).code == 0
                    && "ENDBLK".equals(all.get(i).value.trim())) {
                // ENDBLK handled by caller loop iteration below
            }
            if ("TABLES".equals(section)) {
                handleTableEntry(raw);
            } else if ("BLOCKS".equals(section)) {
                if ("BLOCK".equals(type)) {
                    currentBlock = new BlockDef();
                    currentBlock.baseX = firstFloat(raw, 10, 0);
                    currentBlock.baseY = firstFloat(raw, 20, 0);
                    String bname = firstString(raw, 2, "");
                    if (!bname.isEmpty()) blocks.put(bname, currentBlock);
                    currentBlockEntities = currentBlock.entities;
                } else if ("ENDBLK".equals(type)) {
                    currentBlock = null;
                    currentBlockEntities = null;
                } else if (currentBlockEntities != null) {
                    currentBlockEntities.add(raw);
                }
            } else if ("ENTITIES".equals(section)) {
                addEntity(raw, new Matrix(), 0xFFFF00FF, 0);
            }
        }
    }

    private int parseHeader(List<Pair> all, int i) {
        Pair p = all.get(i);
        if (p.code == 9) {
            String var = p.value.trim();
            int j = i + 1;
            Float x = null, y = null;
            while (j < all.size() && all.get(j).code != 9
                    && all.get(j).code != 0) {
                if (all.get(j).code == 10) x = parseF(all.get(j).value);
                if (all.get(j).code == 20) y = parseF(all.get(j).value);
                j++;
            }
            if (x != null && y != null) {
                if ("$EXTMIN".equals(var)) {
                    extMinX = x;
                    extMinY = y;
                } else if ("$EXTMAX".equals(var)) {
                    extMaxX = x;
                    extMaxY = y;
                }
            }
            return j;
        }
        return i + 1;
    }

    private void handleTableEntry(Raw raw) {
        // Table entries are read as flat raws; LAYER/LTYPE entries arrive
        // as single raws because group parser stops at code 0.
        if ("LAYER".equals(raw.type)) {
            String name = firstString(raw, 2, "");
            Layer layer = new Layer();
            layer.color = firstInt(raw, 62, 7);
            layer.linetype = firstString(raw, 6, "");
            if (!name.isEmpty()) layers.put(name, layer);
        } else if ("LTYPE".equals(raw.type)) {
            String name = firstString(raw, 2, "");
            List<Float> pattern = new ArrayList<>();
            for (Pair pr : raw.pairs) {
                if (pr.code == 49) {
                    pattern.add(parseF(pr.value));
                }
            }
            float[] arr = new float[pattern.size()];
            for (int k = 0; k < arr.length; k++) {
                arr[k] = Math.abs(pattern.get(k));
            }
            if (!name.isEmpty()) linetypes.put(name, arr.length >= 2 ? arr : null);
        }
    }

    // --------------------------------------------------------------- entities

    private void addEntity(Raw raw, Matrix transform, int blockColor, int depth) {
        if (depth > 8) return;
        Style style = resolveStyle(raw, blockColor);
        switch (raw.type) {
            case "LINE": {
                Path p = new Path();
                p.moveTo(firstFloat(raw, 10, 0), firstFloat(raw, 20, 0));
                p.lineTo(firstFloat(raw, 11, 0), firstFloat(raw, 21, 0));
                addItem(p, style, transform, false);
                break;
            }
            case "CIRCLE": {
                Path p = new Path();
                float r = firstFloat(raw, 40, 0);
                p.addCircle(firstFloat(raw, 10, 0), firstFloat(raw, 20, 0), r,
                        Path.Direction.CW);
                addItem(p, style, transform, true);
                break;
            }
            case "ARC": {
                float r = firstFloat(raw, 40, 0);
                float cx = firstFloat(raw, 10, 0), cy = firstFloat(raw, 20, 0);
                float a0 = firstFloat(raw, 50, 0);
                float a1 = firstFloat(raw, 51, 360);
                float sweep = a1 - a0;
                while (sweep <= 0) sweep += 360;
                Path p = new Path();
                p.addArc(new RectF(cx - r, cy - r, cx + r, cy + r), a0, sweep);
                addItem(p, style, transform, true);
                break;
            }
            case "ELLIPSE": {
                Path p = ellipsePath(raw);
                if (p != null) addItem(p, style, transform, true);
                break;
            }
            case "LWPOLYLINE": {
                Path p = polylinePath(raw, true);
                if (p != null) {
                    if (firstFloat(raw, 43, 0) > 0) {
                        style.width = Math.max(style.width, firstFloat(raw, 43, 0));
                    }
                    addItem(p, style, transform,
                            (firstInt(raw, 70, 0) & 1) != 0);
                }
                break;
            }
            case "POLYLINE": {
                // handled with following VERTEX raws via pending state
                pendingPolyline = raw;
                pendingPolylineStyle = style;
                pendingPolylineTransform = new Matrix(transform);
                pendingPolylineBlockColor = blockColor;
                break;
            }
            case "VERTEX": {
                if (pendingPolyline != null) {
                    pendingVertices.add(new float[]{firstFloat(raw, 10, 0),
                            firstFloat(raw, 20, 0)});
                }
                break;
            }
            case "SEQEND": {
                if (pendingPolyline != null) {
                    Path p = new Path();
                    if (!pendingVertices.isEmpty()) {
                        p.moveTo(pendingVertices.get(0)[0], pendingVertices.get(0)[1]);
                        for (int k = 1; k < pendingVertices.size(); k++) {
                            p.lineTo(pendingVertices.get(k)[0],
                                    pendingVertices.get(k)[1]);
                        }
                        boolean closed = (firstInt(pendingPolyline, 70, 0) & 1) != 0;
                        if (closed) p.close();
                        addItem(p, pendingPolylineStyle, pendingPolylineTransform,
                                closed);
                    }
                    pendingPolyline = null;
                    pendingVertices.clear();
                }
                break;
            }
            case "POINT": {
                PointItem pt = new PointItem();
                float[] xy = transformPoint(transform,
                        firstFloat(raw, 10, 0), firstFloat(raw, 20, 0));
                pt.x = xy[0];
                pt.y = xy[1];
                pt.color = style.color;
                points.add(pt);
                break;
            }
            case "SOLID":
            case "TRACE":
            case "3DFACE": {
                Path p = new Path();
                float[][] pts = {
                        {firstFloat(raw, 11, 0), firstFloat(raw, 21, 0)},
                        {firstFloat(raw, 10, 0), firstFloat(raw, 20, 0)},
                        {firstFloat(raw, 12, 0), firstFloat(raw, 22, 0)},
                        {firstFloat(raw, 13, 0), firstFloat(raw, 23, 0)},
                };
                // DXF order for SOLID: 10,11,12,13 with 11/12 swapped (bowtie fix)
                p.moveTo(pts[0][0], pts[0][1]);
                p.lineTo(pts[1][0], pts[1][1]);
                p.lineTo(pts[2][0], pts[2][1]);
                p.lineTo(pts[3][0], pts[3][1]);
                p.close();
                Style fs = style.copy();
                fs.fill = true;
                fs.stroke = false;
                addItem(p, fs, transform, true);
                break;
            }
            case "TEXT":
            case "ATTRIB": {
                float[] xy = transformPoint(transform,
                        firstFloat(raw, 10, 0), firstFloat(raw, 20, 0));
                TextItem t = new TextItem();
                t.x = xy[0];
                t.y = xy[1];
                t.height = Math.abs(firstFloat(raw, 40, 10)) * scaleYOf(transform);
                t.rotation = firstFloat(raw, 50, 0) + rotationOf(transform);
                t.widthFactor = firstFloat(raw, 41, 1f);
                t.text = cleanText(firstString(raw, 1, ""));
                int ha = firstInt(raw, 72, 0);
                t.hAlign = ha == 1 || ha == 4 ? 1 : (ha == 2 || ha == 5 ? 2 : 0);
                int va = firstInt(raw, 73, 0);
                t.vAlign = va >= 1 && va <= 3 ? va : 0;
                t.color = style.color;
                texts.add(t);
                break;
            }
            case "MTEXT": {
                float[] xy = transformPoint(transform,
                        firstFloat(raw, 10, 0), firstFloat(raw, 20, 0));
                TextItem t = new TextItem();
                t.x = xy[0];
                t.y = xy[1];
                t.height = Math.abs(firstFloat(raw, 40, 10)) * scaleYOf(transform);
                float dirX = firstFloat(raw, 11, 1), dirY = firstFloat(raw, 21, 0);
                t.rotation = (float) Math.toDegrees(Math.atan2(dirY, dirX))
                        + rotationOf(transform);
                t.widthFactor = 1f;
                StringBuilder sb = new StringBuilder();
                for (Pair pr : raw.pairs) {
                    if (pr.code == 1 || pr.code == 3) sb.append(pr.value);
                }
                t.text = cleanMText(sb.toString());
                int attach = firstInt(raw, 71, 1);
                int col = (attach - 1) % 3;
                int row = (attach - 1) / 3;
                t.hAlign = col;
                t.vAlign = row == 0 ? 3 : (row == 1 ? 2 : 1);
                t.color = style.color;
                texts.add(t);
                break;
            }
            case "INSERT": {
                String bname = firstString(raw, 2, "");
                BlockDef def = blocks.get(bname);
                if (def == null) break;
                float ix = firstFloat(raw, 10, 0), iy = firstFloat(raw, 20, 0);
                float sx = firstFloat(raw, 41, 1f);
                float sy = firstFloat(raw, 42, sx);
                float rot = firstFloat(raw, 50, 0);
                Matrix m = new Matrix();
                m.postTranslate(-def.baseX, -def.baseY);
                m.postScale(sx, sy);
                m.postRotate(rot);
                m.postTranslate(ix, iy);
                m.postConcat(transform);
                int effColor = style.color;
                int cols = Math.max(1, firstInt(raw, 70, 1));
                int rows = Math.max(1, firstInt(raw, 71, 1));
                float colSpacing = firstFloat(raw, 44, 0);
                float rowSpacing = firstFloat(raw, 45, 0);
                for (int cx = 0; cx < cols; cx++) {
                    for (int cy = 0; cy < rows; cy++) {
                        Matrix mm = new Matrix(m);
                        if (cx != 0 || cy != 0) {
                            mm.postTranslate(cx * colSpacing, cy * rowSpacing);
                        }
                        for (Raw sub : def.entities) {
                            addEntity(sub, mm, effColor, depth + 1);
                        }
                    }
                }
                break;
            }
            case "SPLINE": {
                Path p = splinePath(raw);
                if (p != null) addItem(p, style, transform, true);
                break;
            }
            case "HATCH": {
                Path p = hatchBoundary(raw);
                if (p != null) {
                    Style hs = style.copy();
                    hs.fill = false;
                    addItem(p, hs, transform, false);
                }
                break;
            }
            default:
                break;
        }
    }

    private Raw pendingPolyline;
    private Style pendingPolylineStyle;
    private Matrix pendingPolylineTransform;
    private int pendingPolylineBlockColor;
    private final List<float[]> pendingVertices = new ArrayList<>();

    private void addItem(Path path, Style style, Matrix transform, boolean fillable) {
        Path copy = new Path(path);
        if (transform != null && !transform.isIdentity()) {
            copy.transform(transform);
        }
        Item item = new Item();
        item.path = copy;
        item.style = style.copy();
        item.style.fill = fillable && style.fill;
        items.add(item);
    }

    private Style resolveStyle(Raw raw, int blockColor) {
        Style s = new Style();
        String layerName = firstString(raw, 8, "0");
        Layer layer = layers.get(layerName);
        int colorIdx = firstInt(raw, 62, 256);
        Integer trueColor = null;
        for (Pair pr : raw.pairs) {
            if (pr.code == 420) {
                try {
                    trueColor = Integer.parseInt(pr.value.trim()) & 0xFFFFFF;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (trueColor != null) {
            s.color = 0xFF000000 | trueColor;
        } else if (colorIdx == 0) {
            s.color = blockColor;
        } else if (colorIdx == 256) {
            s.color = aciColor(layer != null ? layer.color : 7);
        } else {
            s.color = aciColor(colorIdx);
        }
        String lt = firstString(raw, 6, "");
        float[] dash = null;
        if ("BYLAYER".equalsIgnoreCase(lt) || lt.isEmpty()) {
            if (layer != null && layer.linetype != null
                    && !layer.linetype.isEmpty()) {
                dash = linetypes.get(layer.linetype);
            }
        } else if ("BYBLOCK".equalsIgnoreCase(lt)) {
            dash = null;
        } else {
            dash = linetypes.get(lt);
        }
        s.dash = dash;
        s.width = firstFloat(raw, 39, 0);
        s.fill = false;
        return s;
    }

    private static Style copyOf(Style s) {
        Style c = new Style();
        c.color = s.color;
        c.width = s.width;
        c.fill = s.fill;
        c.stroke = s.stroke;
        c.dash = s.dash;
        return c;
    }

    // ------------------------------------------------------------ path makers

    private Path polylinePath(Raw raw, boolean lw) {
        List<float[]> pts = pointsInOrder(raw, 10, 20);
        if (pts.size() < 2) return null;
        Path p = new Path();
        p.moveTo(pts.get(0)[0], pts.get(0)[1]);
        boolean closed = fp(raw, 70, 0, lw) != 0;
        int count = pts.size();
        float bulge = 0;
        List<Float> bulges = allFloats(raw, 42);
        for (int i = 1; i < count; i++) {
            float b = i - 1 < bulges.size() ? bulges.get(i - 1) : 0;
            if (b != 0) {
                addBulgeArc(p, pts.get(i - 1), pts.get(i), b);
            } else {
                p.lineTo(pts.get(i)[0], pts.get(i)[1]);
            }
        }
        if (closed) p.close();
        return p;
    }

    private static float fp(Raw raw, int code, float def, boolean lw) {
        return firstFloat(raw, code, def);
    }

    private static void addBulgeArc(Path p, float[] a, float[] b, float bulge) {
        float mx = (a[0] + b[0]) / 2f, my = (a[1] + b[1]) / 2f;
        float dx = b[0] - a[0], dy = b[1] - a[1];
        float half = (float) (Math.sqrt(dx * dx + dy * dy) / 2);
        float sag = bulge * half;
        float len = Math.max(0.0001f, (float) Math.sqrt(dx * dx + dy * dy));
        float nx = -dy / len, ny = dx / len;
        float cx = mx + nx * sag, cy = my + ny * sag;
        // Approximate arc with quadratic through midpoint bulge point.
        float bx = mx + nx * sag * 2 * 0.5f, by = my + ny * sag * 2 * 0.5f;
        p.quadTo(bx, by, b[0], b[1]);
        // (quadratic approx is visually close for typical bulges)
        float unused = cx + cy;
    }

    private Path ellipsePath(Raw raw) {
        float cx = firstFloat(raw, 10, 0), cy = firstFloat(raw, 20, 0);
        float mx = firstFloat(raw, 11, 1), my = firstFloat(raw, 21, 0);
        float ratio = firstFloat(raw, 40, 1f);
        float majLen = (float) Math.sqrt(mx * mx + my * my);
        if (majLen <= 0) return null;
        float ang = (float) Math.atan2(my, mx);
        float a0 = firstFloat(raw, 41, 0), a1 = firstFloat(raw, 42, (float) (2 * Math.PI));
        float sweep = a1 - a0;
        while (sweep <= 0) sweep += (float) (2 * Math.PI);
        Path p = new Path();
        int steps = Math.max(8, (int) (sweep / (Math.PI / 24)));
        for (int i = 0; i <= steps; i++) {
            float t = a0 + sweep * i / steps;
            float lx = majLen * (float) Math.cos(t);
            float ly = majLen * ratio * (float) Math.sin(t);
            float x = cx + lx * (float) Math.cos(ang) - ly * (float) Math.sin(ang);
            float y = cy + lx * (float) Math.sin(ang) + ly * (float) Math.cos(ang);
            if (i == 0) p.moveTo(x, y);
            else p.lineTo(x, y);
        }
        return p;
    }

    private Path splinePath(Raw raw) {
        List<float[]> fit = pointsInOrder(raw, 11, 21);
        List<float[]> ctrl = pointsInOrder(raw, 10, 20);
        List<float[]> pts = fit.size() >= 2 ? fit : ctrl;
        if (pts.size() < 2) return null;
        Path p = new Path();
        p.moveTo(pts.get(0)[0], pts.get(0)[1]);
        if (fit.size() >= 2 && pts.size() > 2) {
            // Catmull-Rom through fit points.
            for (int i = 0; i < pts.size() - 1; i++) {
                float[] p0 = pts.get(Math.max(0, i - 1));
                float[] p1 = pts.get(i);
                float[] p2 = pts.get(i + 1);
                float[] p3 = pts.get(Math.min(pts.size() - 1, i + 2));
                float c1x = p1[0] + (p2[0] - p0[0]) / 6f;
                float c1y = p1[1] + (p2[1] - p0[1]) / 6f;
                float c2x = p2[0] - (p3[0] - p1[0]) / 6f;
                float c2y = p2[1] - (p3[1] - p1[1]) / 6f;
                p.cubicTo(c1x, c1y, c2x, c2y, p2[0], p2[1]);
            }
        } else {
            for (int i = 1; i < pts.size(); i++) p.lineTo(pts.get(i)[0], pts.get(i)[1]);
        }
        return p;
    }

    private Path hatchBoundary(Raw raw) {
        Path p = new Path();
        boolean started = false;
        float last10 = 0, last20 = 0;
        for (int i = 0; i < raw.pairs.size(); i++) {
            Pair pr = raw.pairs.get(i);
            if (pr.code == 10 || pr.code == 11) {
                float x = parseF(pr.value);
                float y = 0;
                if (i + 1 < raw.pairs.size()
                        && (raw.pairs.get(i + 1).code == 20
                        || raw.pairs.get(i + 1).code == 21)) {
                    y = parseF(raw.pairs.get(i + 1).value);
                }
                if (!started) {
                    p.moveTo(x, y);
                    started = true;
                } else {
                    p.lineTo(x, y);
                }
                last10 = x;
                last20 = y;
            }
        }
        return started ? p : null;
    }

    // --------------------------------------------------------------- rendering

    private RectF computeBounds() {
        RectF bounds = new RectF();
        boolean has = false;
        for (Item item : items) {
            RectF b = new RectF();
            item.path.computeBounds(b, true);
            if (b.isEmpty()) continue;
            if (!has) {
                bounds.set(b);
                has = true;
            } else {
                bounds.union(b);
            }
        }
        for (TextItem t : texts) {
            float w = Math.max(1, t.text.length()) * t.height * 0.62f;
            float x1 = Math.min(t.x, t.x + w), x2 = Math.max(t.x, t.x + w);
            if (!has) {
                bounds.set(x1, t.y - t.height, x2, t.y + t.height);
                has = true;
            } else {
                bounds.union(x1, t.y - t.height, x2, t.y + t.height);
            }
        }
        for (PointItem pt : points) {
            if (!has) {
                bounds.set(pt.x, pt.y, pt.x, pt.y);
                has = true;
            } else {
                bounds.union(pt.x, pt.y);
            }
        }
        if (!Float.isNaN(extMinX) && !Float.isNaN(extMaxX)
                && extMaxX > extMinX && extMaxY > extMinY) {
            if (!has) {
                bounds.set(extMinX, extMinY, extMaxX, extMaxY);
                has = true;
            } else {
                bounds.union(extMinX, extMinY);
                bounds.union(extMaxX, extMaxY);
            }
        }
        if (!has || bounds.width() <= 0 || bounds.height() <= 0) return null;
        return bounds;
    }

    private Bitmap render() {
        RectF bounds = computeBounds();
        if (bounds == null) return null;
        float marginX = bounds.width() * 0.02f + 1;
        float marginY = bounds.height() * 0.02f + 1;
        float minX = bounds.left - marginX;
        float maxY = bounds.bottom + marginY;
        float wUnits = bounds.width() + marginX * 2;
        float hUnits = bounds.height() + marginY * 2;
        float scale = Math.min((float) MAX_DIM / wUnits, (float) MAX_DIM / hUnits);
        if (scale <= 0) scale = 1;
        int bw = Math.max(16, Math.round(wUnits * scale));
        int bh = Math.max(16, Math.round(hUnits * scale));
        Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(Color.WHITE);
        Matrix map = new Matrix();
        map.setValues(new float[]{
                scale, 0, -minX * scale,
                0, -scale, maxY * scale,
                0, 0, 1});
        for (Item item : items) {
            Path mapped = new Path(item.path);
            mapped.transform(map);
            Style st = item.style;
            if (st.fill) {
                Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(st.color);
                canvas.drawPath(mapped, fill);
            }
            if (st.stroke) {
                Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
                stroke.setStyle(Paint.Style.STROKE);
                stroke.setColor(st.color);
                float widthPx = st.width > 0 ? st.width * scale : 1.2f;
                stroke.setStrokeWidth(Math.max(0.8f, widthPx));
                if (st.dash != null && st.dash.length >= 2) {
                    float[] d = new float[st.dash.length];
                    for (int i = 0; i < d.length; i++) {
                        d[i] = Math.max(0.5f, st.dash[i] * scale);
                    }
                    stroke.setPathEffect(new DashPathEffect(d, 0f));
                }
                canvas.drawPath(mapped, stroke);
            }
        }
        float pointSize = Math.max(2f, scale * (wUnits / 300f));
        for (PointItem pt : points) {
            float px = (pt.x - minX) * scale;
            float py = (maxY - pt.y) * scale;
            Paint pp = new Paint(Paint.ANTI_ALIAS_FLAG);
            pp.setColor(pt.color);
            pp.setStrokeWidth(pointSize * 0.4f);
            canvas.drawLine(px - pointSize, py, px + pointSize, py, pp);
            canvas.drawLine(px, py - pointSize, px, py + pointSize, pp);
        }
        for (TextItem t : texts) {
            drawTextItem(canvas, t, minX, maxY, scale);
        }
        return bmp;
    }

    private void drawTextItem(Canvas canvas, TextItem t, float minX, float maxY,
                              float scale) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(forceBlackText ? Color.BLACK : t.color);
        paint.setTextSize(Math.max(1f, t.height * scale));
        paint.setTextScaleX(Math.max(0.1f, t.widthFactor));
        try {
            paint.setTypeface(Typeface.create(Typeface.SANS_SERIF,
                    (t.bold ? Typeface.BOLD : Typeface.NORMAL)
                            | (t.text.contains("\\") ? 0 : 0)));
        } catch (Throwable ignored) {
        }
        float px = (t.x - minX) * scale;
        float py = (maxY - t.y) * scale;
        canvas.save();
        canvas.translate(px, py);
        canvas.rotate(-t.rotation);
        String[] lines = t.text.split("\n", -1);
        float lineH = t.height * scale * 1.35f;
        float blockH = lines.length * lineH;
        float startY = 0;
        if (t.vAlign == 3) startY = lineH * 0.8f;
        else if (t.vAlign == 2) startY = -blockH / 2f + lineH * 0.8f;
        else if (t.vAlign == 1) startY = -blockH + lineH * 0.8f;
        else startY = 0;
        for (int li = 0; li < lines.length; li++) {
            String line = lines[li];
            if (line.isEmpty()) continue;
            float w = paint.measureText(line);
            float sx = 0;
            if (t.hAlign == 1) sx = -w / 2f;
            else if (t.hAlign == 2) sx = -w;
            canvas.drawText(line, sx, startY + li * lineH, paint);
        }
        canvas.restore();
    }

    // -------------------------------------------------------- vector PDF out

    /**
     * Writes the drawing as a true vector PDF page (resolution
     * independent). Returns false when the drawing has nothing to draw.
     */
    static boolean writeVectorPdf(File file, File destination, FontSource fonts,
                                  DocumentConverter.ProgressCallback progress,
                                  boolean forceBlackText) throws IOException {
        long len = file.length();
        if (len <= 0 || len > MAX_BYTES) throw new IOException("DXF is too large");
        String content = readText(file);
        if (content.startsWith("AutoCAD Binary DXF")) {
            throw new DocumentConverter.UnsupportedFormatException(
                    "Binary DXF is not supported");
        }
        DxfParser parser = new DxfParser();
        parser.forceBlackText = forceBlackText;
        parser.progress = progress;
        parser.parseSections(content);
        RectF bounds = parser.computeBounds();
        if (bounds == null) return false;
        if (parser.items.isEmpty() && parser.texts.isEmpty()
                && parser.points.isEmpty()) return false;

        float marginX = bounds.width() * 0.02f + 1;
        float marginY = bounds.height() * 0.02f + 1;
        float minX = bounds.left - marginX;
        float minY = bounds.top - marginY;
        float wUnits = bounds.width() + marginX * 2;
        float hUnits = bounds.height() + marginY * 2;
        float scale = 2380f / Math.max(wUnits, hUnits);
        float pageW = wUnits * scale;
        float pageH = hUnits * scale;
        float maxSide = Math.max(pageW, pageH);
        if (maxSide > 14000f) {
            scale *= 14000f / maxSide;
            pageW = wUnits * scale;
            pageH = hUnits * scale;
        }

        PDDocument doc = new PDDocument();
        try {
            PDType0Font regular = loadFont(doc, fonts, "LiberationSans-Regular.ttf");
            PDType0Font bold = null;
            for (TextItem t : parser.texts) {
                if (t.bold) {
                    bold = loadFont(doc, fonts, "LiberationSans-Bold.ttf");
                    break;
                }
            }
            PDPage page = new PDPage(new PDRectangle(pageW, pageH));
            doc.addPage(page);
            PDPageContentStream cs = new PDPageContentStream(doc, page, false, true);
            try {
                cs.setNonStrokingColor(1f, 1f, 1f);
                cs.fillRect(0, 0, pageW, pageH);
                int total = parser.items.size() + parser.texts.size()
                        + parser.points.size();
                int done = 0;
                for (Item item : parser.items) {
                    if (progress != null && (done & 255) == 0) {
                        if (progress.isCancelled()) {
                            throw new DocumentConverter.ConversionCancelledException();
                        }
                        progress.onProgress(done, total);
                    }
                    parser.drawItemVector(cs, item, minX, minY, scale, wUnits);
                    done++;
                }
                float half = Math.max(1f, pageW / 300f);
                cs.setLineWidth(Math.max(0.3f, half * 0.3f));
                for (PointItem pt : parser.points) {
                    float px = (pt.x - minX) * scale;
                    float py = (pt.y - minY) * scale;
                    setPdfColor(cs, pt.color, true);
                    cs.moveTo(px - half, py);
                    cs.lineTo(px + half, py);
                    cs.moveTo(px, py - half);
                    cs.lineTo(px, py + half);
                    cs.stroke();
                }
                for (TextItem t : parser.texts) {
                    parser.drawTextVector(cs, t, regular, bold, minX, minY, scale);
                    done++;
                }
            } finally {
                cs.close();
            }
            doc.save(destination);
            return true;
        } finally {
            try {
                doc.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static PDType0Font loadFont(PDDocument doc, FontSource fonts, String name) {
        try {
            java.io.InputStream in = fonts.open(name);
            if (in == null) return null;
            try {
                return PDType0Font.load(doc, in);
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    private static void setPdfColor(PDPageContentStream cs, int argb, boolean stroke)
            throws IOException {
        float r = ((argb >> 16) & 0xFF) / 255f;
        float g = ((argb >> 8) & 0xFF) / 255f;
        float b = (argb & 0xFF) / 255f;
        if (stroke) cs.setStrokingColor(r, g, b);
        else cs.setNonStrokingColor(r, g, b);
    }

    private void drawItemVector(PDPageContentStream cs, Item item,
                                float minX, float minY, float scale, float wUnits)
            throws IOException {
        Style st = item.style;
        if (!st.fill && !st.stroke) return;
        if (st.fill) setPdfColor(cs, st.color, false);
        if (st.stroke) {
            setPdfColor(cs, st.color, true);
            float lw = st.width > 0 ? st.width * scale : 0.7f;
            cs.setLineWidth(Math.max(0.15f, lw));
            if (st.dash != null && st.dash.length >= 2) {
                float[] d = new float[st.dash.length];
                for (int i = 0; i < d.length; i++) {
                    d[i] = Math.max(0.1f, st.dash[i] * scale);
                }
                cs.setLineDashPattern(d, 0f);
            } else {
                cs.setLineDashPattern(new float[0], 0f);
            }
        }
        PathMeasure pm = new PathMeasure(item.path, false);
        float stepUnit = Math.max(wUnits / 3000f, 1e-6f);
        float[] pos = new float[2];
        boolean drew = false;
        do {
            float length = pm.getLength();
            if (length <= 0) continue;
            int steps = Math.max(2, Math.min(512, (int) Math.ceil(length / stepUnit)));
            float fx = 0, fy = 0, lx = 0, ly = 0;
            for (int s = 0; s <= steps; s++) {
                pm.getPosTan(length * s / steps, pos, null);
                float x = (pos[0] - minX) * scale;
                float y = (pos[1] - minY) * scale;
                if (s == 0) {
                    cs.moveTo(x, y);
                    fx = x;
                    fy = y;
                } else {
                    cs.lineTo(x, y);
                }
                lx = x;
                ly = y;
                drew = true;
            }
            if (Math.abs(lx - fx) < 0.05f && Math.abs(ly - fy) < 0.05f) {
                cs.closePath();
            }
        } while (pm.nextContour());
        if (!drew) return;
        if (st.fill && st.stroke) cs.fillAndStroke();
        else if (st.fill) cs.fill();
        else cs.stroke();
    }

    private void drawTextVector(PDPageContentStream cs, TextItem t,
                                PDType0Font regular, PDType0Font bold,
                                float minX, float minY, float scale)
            throws IOException {
        PDType0Font font = (t.bold && bold != null) ? bold : regular;
        if (font == null) return;
        String clean = cleanDxfText(t.text);
        if (clean.trim().isEmpty()) return;
        float size = Math.max(0.5f, t.height * scale);
        int color = forceBlackText ? 0xFF000000 : t.color;
        double rad = Math.toRadians(t.rotation);
        float cos = (float) Math.cos(rad);
        float sin = (float) Math.sin(rad);
        String[] lines = clean.split("\n", -1);
        float lineH = t.height * scale * 1.35f;
        float blockH = lines.length * lineH;
        float firstOffset = t.vAlign == 1 ? blockH - 0.8f * lineH
                : t.vAlign == 2 ? blockH * 0.5f - 0.8f * lineH
                : t.vAlign == 3 ? -0.8f * lineH : 0f;
        float baseX = (t.x - minX) * scale;
        float baseY = (t.y - minY) * scale;
        setPdfColor(cs, color, false);
        for (int li = 0; li < lines.length; li++) {
            String line = lines[li];
            if (line.isEmpty()) continue;
            float w;
            try {
                w = font.getStringWidth(line) / 1000f * size;
            } catch (Throwable ignored) {
                continue;
            }
            float wf = t.widthFactor == 0f ? 1f : t.widthFactor;
            float hShift = (t.hAlign == 1 ? -w / 2f : t.hAlign == 2 ? -w : 0f) * wf;
            float vOff = firstOffset - li * lineH;
            float e = baseX + cos * hShift - sin * vOff;
            float f = baseY + sin * hShift + cos * vOff;
            cs.beginText();
            cs.setFont(font, size);
            cs.setTextMatrix(cos * wf, sin * wf, -sin, cos, e, f);
            cs.showText(line);
            cs.endText();
        }
    }

    private static String cleanDxfText(String s) {
        if (s == null) return "";
        s = s.replace("%%d", "\u00B0").replace("%%D", "\u00B0")
                .replace("%%c", "\u00D8").replace("%%C", "\u00D8")
                .replace("%%p", "\u00B1").replace("%%P", "\u00B1");
        s = s.replace("\\P", "\n").replace("\\~", " ");
        s = s.replaceAll("\\\\[A-Za-z][^;]*;", "");
        s = s.replaceAll("\\\\[A-Za-z]", "");
        return s;
    }

    // ------------------------------------------------------------------ utils

    private static List<Pair> groupPairs(String content) {
        List<Pair> out = new ArrayList<>();
        String[] lines = content.split("\r?\n", -1);
        for (int i = 0; i + 1 < lines.length; i += 2) {
            String codeStr = lines[i].trim();
            int code;
            try {
                code = Integer.parseInt(codeStr);
            } catch (NumberFormatException e) {
                continue;
            }
            if (code == 999) continue;
            out.add(new Pair(code, lines[i + 1]));
        }
        return out;
    }

    private static float parseF(String v) {
        try {
            return Float.parseFloat(v.trim());
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static String firstString(Raw raw, int code, String def) {
        for (Pair p : raw.pairs) {
            if (p.code == code) return p.value.trim();
        }
        return def;
    }

    private static float firstFloat(Raw raw, int code, float def) {
        for (Pair p : raw.pairs) {
            if (p.code == code) return parseF(p.value);
        }
        return def;
    }

    private static int firstInt(Raw raw, int code, int def) {
        for (Pair p : raw.pairs) {
            if (p.code == code) {
                try {
                    return (int) Float.parseFloat(p.value.trim());
                } catch (RuntimeException e) {
                    return def;
                }
            }
        }
        return def;
    }

    private static List<Float> allFloats(Raw raw, int code) {
        List<Float> out = new ArrayList<>();
        for (Pair p : raw.pairs) {
            if (p.code == code) out.add(parseF(p.value));
        }
        return out;
    }

    private static List<float[]> pointsInOrder(Raw raw, int codeX, int codeY) {
        List<float[]> out = new ArrayList<>();
        Float pendingX = null;
        for (Pair p : raw.pairs) {
            if (p.code == codeX) {
                pendingX = parseF(p.value);
            } else if (p.code == codeY && pendingX != null) {
                out.add(new float[]{pendingX, parseF(p.value)});
                pendingX = null;
            }
        }
        return out;
    }

    private static float[] transformPoint(Matrix m, float x, float y) {
        float[] pts = {x, y};
        m.mapPoints(pts);
        return pts;
    }

    private static float scaleYOf(Matrix m) {
        float[] v = new float[9];
        m.getValues(v);
        float s = (float) Math.sqrt(v[3] * v[3] + v[4] * v[4]);
        return s == 0 ? 1 : s;
    }

    private static float rotationOf(Matrix m) {
        float[] v = new float[9];
        m.getValues(v);
        return (float) Math.toDegrees(Math.atan2(v[1], v[0]));
    }

    private static String cleanText(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%' && i + 1 < s.length()) {
                char n = s.charAt(i + 1);
                if (n == 'd') {
                    sb.append('\u00B0');
                    i++;
                    continue;
                }
                if (n == 'c') {
                    sb.append('\u00D8');
                    i++;
                    continue;
                }
                if (n == 'p') {
                    sb.append('\u00B1');
                    i++;
                    continue;
                }
                if (n == 'u' || n == 'o') {
                    i++;
                    continue;
                }
            }
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(i + 1);
                if (n == 'P') {
                    sb.append('\n');
                    i++;
                    continue;
                }
                if (n == 'U' && i + 5 < s.length()) {
                    try {
                        sb.append((char) Integer.parseInt(
                                s.substring(i + 2, i + 6), 16));
                        i += 5;
                        continue;
                    } catch (NumberFormatException ignored) {
                    }
                }
                if (n == '\\') {
                    sb.append('\\');
                    i++;
                    continue;
                }
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static String cleanMText(String s) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\') {
                int j = i + 1;
                if (j < s.length()) {
                    char n = s.charAt(j);
                    if (n == 'P') {
                        sb.append('\n');
                        i += 2;
                        continue;
                    }
                    // Skip formatting command: letters/digits until ; or
                    // a single terminator character.
                    if (Character.isLetter(n)) {
                        j++;
                        while (j < s.length()
                                && (Character.isLetterOrDigit(s.charAt(j))
                                || s.charAt(j) == '.' || s.charAt(j) == '-'
                                || s.charAt(j) == ',')) {
                            j++;
                        }
                        if (j < s.length() && s.charAt(j) == ';') j++;
                        i = j;
                        continue;
                    }
                    i += 2;
                    continue;
                }
                i++;
                continue;
            }
            if (c == '{' || c == '}') {
                i++;
                continue;
            }
            sb.append(c);
            i++;
        }
        return cleanText(sb.toString());
    }

    // ------------------------------------------------------------- ACI colors

    static int aciColor(int idx) {
        if (idx == 7) return 0xFF000000; // white on paper -> black
        if (idx >= 1 && idx <= 9) {
            int[] basic = {
                    0xFFFF0000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF,
                    0xFF0000FF, 0xFFFF00FF, 0xFFFFFFFF, 0xFF414141, 0xFF808080};
            return basic[idx - 1];
        }
        if (idx >= 250 && idx <= 255) {
            int[] grays = {0xFF333333, 0xFF505050, 0xFF808080, 0xFFB2B2B2,
                    0xFFCBCBCB, 0xFFE7E7E7};
            return grays[idx - 250];
        }
        if (idx >= 10 && idx <= 249) {
            int n = idx - 10;
            int hueIdx = n % 24;
            int row = n / 24;
            float hue = hueIdx * 15f;
            float[][] satVal = {
                    {1.0f, 1.0f}, {1.0f, 0.85f}, {0.85f, 0.85f}, {0.75f, 0.75f},
                    {0.6f, 0.6f}, {0.5f, 0.5f}, {0.38f, 0.38f}, {0.26f, 0.26f},
                    {0.18f, 0.18f}, {0.1f, 0.1f}};
            float sv = row < satVal.length ? satVal[row][0] : 0.1f;
            float vv = row < satVal.length ? satVal[row][1] : 0.1f;
            return hsvToRgb(hue, sv, vv);
        }
        return 0xFF000000;
    }

    private static int hsvToRgb(float h, float s, float v) {
        float c = v * s;
        float x = c * (1 - Math.abs(((h / 60f) % 2) - 1));
        float m = v - c;
        float r, g, b;
        int sector = ((int) (h / 60f)) % 6;
        switch (sector) {
            case 0: r = c; g = x; b = 0; break;
            case 1: r = x; g = c; b = 0; break;
            case 2: r = 0; g = c; b = x; break;
            case 3: r = 0; g = x; b = c; break;
            case 4: r = x; g = 0; b = c; break;
            default: r = c; g = 0; b = x; break;
        }
        return 0xFF000000
                | (Math.round((r + m) * 255f) << 16)
                | (Math.round((g + m) * 255f) << 8)
                | Math.round((b + m) * 255f);
    }

    // Style already carries colour in Style.color; keep stroke flag explicit.
    private static final class StyleHolder {
    }

    @SuppressWarnings("unused")
    private static Set<String> unused() {
        return new HashSet<>();
    }
}
