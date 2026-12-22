package com.opencode.pdfreader;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.Base64;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Subset SVG renderer: paths, basic shapes, groups/transforms, solid and
 * gradient fills, strokes with dashes, markers (arrowheads), basic text
 * and embedded raster images. Unsupported features (filters, patterns,
 * external references) are skipped gracefully.
 */
final class SvgParser {
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_DIM = 3200;

    private static final class Node {
        String name;
        final Map<String, String> attrs = new HashMap<>();
        final List<Node> children = new ArrayList<>();
        String text;
    }

    private static final class Style {
        Integer fill = 0xFF000000; // null = none; special encoded gradient via fillUrl
        String fillUrl;
        Integer stroke;
        float strokeWidth = 1f;
        float opacity = 1f;
        float fillOpacity = 1f;
        float strokeOpacity = 1f;
        float[] dash;
        float fontSize = 16f;
        boolean bold;
        boolean italic;
        String anchor = "start";
        boolean hasStroke;

        Style copy() {
            Style s = new Style();
            s.fill = fill;
            s.fillUrl = fillUrl;
            s.stroke = stroke;
            s.strokeWidth = strokeWidth;
            s.opacity = opacity;
            s.fillOpacity = fillOpacity;
            s.strokeOpacity = strokeOpacity;
            s.dash = dash;
            s.fontSize = fontSize;
            s.bold = bold;
            s.italic = italic;
            s.anchor = anchor;
            s.hasStroke = hasStroke;
            return s;
        }
    }

    private final Map<String, Node> byId = new HashMap<>();
    private Bitmap bitmap;
    private Canvas canvas;

    private SvgParser() {
    }

    static DocContent parse(File file) throws IOException {
        long len = file.length();
        if (len <= 0 || len > MAX_BYTES) throw new IOException("SVG is too large");
        byte[] data = new byte[(int) len];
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
        SvgParser parser = new SvgParser();
        Node root = parser.parseXml(data);
        if (root == null || !"svg".equals(root.name)) {
            throw new IOException("Not an SVG document");
        }
        Bitmap bmp = parser.render(root);
        DocContent content = new DocContent();
        if (bmp != null) {
            DocContent.Block block = content.newBlock();
            DocContent.Run run = block.addRun();
            run.image = bmp;
        }
        return content;
    }

    private Node parseXml(byte[] data) throws IOException {
        try {
            XmlPullParserFactory f = XmlPullParserFactory.newInstance();
            f.setNamespaceAware(true);
            XmlPullParser p = f.newPullParser();
            p.setInput(new ByteArrayInputStream(data), "UTF-8");
            Node root = null;
            List<Node> stack = new ArrayList<>();
            int event = p.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    Node node = new Node();
                    node.name = p.getName();
                    int ac = p.getAttributeCount();
                    for (int i = 0; i < ac; i++) {
                        String an = p.getAttributeName(i);
                        String av = p.getAttributeValue(i);
                        if (an != null && av != null) node.attrs.put(an, av);
                    }
                    String href = p.getAttributeValue(
                            "http://www.w3.org/1999/xlink", "href");
                    if (href != null) node.attrs.put("href", href);
                    if (!stack.isEmpty()) {
                        stack.get(stack.size() - 1).children.add(node);
                    } else if (root == null) {
                        root = node;
                    }
                    stack.add(node);
                    String id = node.attrs.get("id");
                    if (id != null) byId.put(id, node);
                } else if (event == XmlPullParser.TEXT) {
                    if (!stack.isEmpty()) {
                        Node t = new Node();
                        t.name = "#text";
                        t.text = p.getText();
                        stack.get(stack.size() - 1).children.add(t);
                    }
                } else if (event == XmlPullParser.END_TAG) {
                    if (!stack.isEmpty()) stack.remove(stack.size() - 1);
                }
                event = p.next();
            }
            return root;
        } catch (Exception e) {
            throw new IOException("Cannot parse SVG", e);
        }
    }

    private Bitmap render(Node root) {
        float[] vb = parseViewBox(root.attrs.get("viewBox"));
        float iw, ih, minX = 0, minY = 0;
        if (vb != null) {
            minX = vb[0];
            minY = vb[1];
            iw = vb[2];
            ih = vb[3];
        } else {
            iw = parseLength(root.attrs.get("width"), 800f);
            ih = parseLength(root.attrs.get("height"), 600f);
        }
        if (iw <= 0 || ih <= 0) return null;
        float scale = Math.min((float) MAX_DIM / iw, (float) MAX_DIM / ih);
        if (scale <= 0) scale = 1;
        int bw = Math.max(1, Math.round(iw * scale));
        int bh = Math.max(1, Math.round(ih * scale));
        bitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
        canvas = new Canvas(bitmap);
        canvas.drawColor(Color.WHITE);
        canvas.scale(scale, scale);
        canvas.translate(-minX, -minY);
        Style style = new Style();
        applyStyleAttrs(style, root);
        renderNode(root, style);
        return bitmap;
    }

    // ------------------------------------------------------------ rendering

    private void renderNode(Node node, Style inherited) {
        String name = node.name;
        if ("defs".equals(name) || "title".equals(name) || "desc".equals(name)
                || "metadata".equals(name) || "style".equals(name)
                || "script".equals(name)) {
            return;
        }
        Style style = inherited.copy();
        applyStyleAttrs(style, node);
        canvas.save();
        try {
            String tr = node.attrs.get("transform");
            if (tr != null) {
                Matrix m = parseTransform(tr);
                if (m != null) canvas.concat(m);
            }
            String clip = node.attrs.get("clip-path");
            if (clip != null) applyClip(clip);
            float savedAlpha = 1f;
            switch (name) {
                case "g":
                case "svg":
                case "a":
                case "switch":
                    for (Node child : node.children) renderNode(child, style);
                    break;
                case "rect":
                    drawRect(node, style);
                    break;
                case "circle":
                    drawEllipse(node, style,
                            attrF(node, "cx", 0), attrF(node, "cy", 0),
                            attrF(node, "r", 0), attrF(node, "r", 0));
                    break;
                case "ellipse":
                    drawEllipse(node, style,
                            attrF(node, "cx", 0), attrF(node, "cy", 0),
                            attrF(node, "rx", 0), attrF(node, "ry", 0));
                    break;
                case "line": {
                    Path path = new Path();
                    path.moveTo(attrF(node, "x1", 0), attrF(node, "y1", 0));
                    path.lineTo(attrF(node, "x2", 0), attrF(node, "y2", 0));
                    fillStroke(path, style, false, node);
                    break;
                }
                case "polyline":
                case "polygon": {
                    Path path = pathFromPoints(node.attrs.get("points"),
                            "polygon".equals(name));
                    if (path != null) {
                        fillStroke(path, style, "polygon".equals(name), node);
                    }
                    break;
                }
                case "path": {
                    Path path = parsePathData(node.attrs.get("d"));
                    if (path != null) fillStroke(path, style, true, node);
                    break;
                }
                case "text":
                    drawText(node, style);
                    break;
                case "image":
                    drawImageNode(node, style);
                    break;
                case "use":
                    drawUse(node, style);
                    break;
                default:
                    for (Node child : node.children) renderNode(child, style);
                    break;
            }
        } finally {
            canvas.restore();
        }
    }

    private void drawRect(Node node, Style style) {
        float x = attrF(node, "x", 0), y = attrF(node, "y", 0);
        float w = attrF(node, "width", 0), h = attrF(node, "height", 0);
        if (w <= 0 || h <= 0) return;
        float rx = attrF(node, "rx", -1), ry = attrF(node, "ry", -1);
        if (rx < 0) rx = ry < 0 ? 0 : ry;
        if (ry < 0) ry = rx;
        rx = Math.min(rx, w / 2f);
        ry = Math.min(ry, h / 2f);
        Path path = new Path();
        if (rx > 0 || ry > 0) {
            path.addRoundRect(new RectF(x, y, x + w, y + h), rx, ry, Path.Direction.CW);
        } else {
            path.addRect(x, y, x + w, y + h, Path.Direction.CW);
        }
        fillStroke(path, style, true, node);
    }

    private void drawEllipse(Node node, Style style, float cx, float cy,
                             float rx, float ry) {
        if (rx <= 0 || ry <= 0) return;
        Path path = new Path();
        path.addOval(new RectF(cx - rx, cy - ry, cx + rx, cy + ry), Path.Direction.CCW);
        fillStroke(path, style, true, node);
    }

    private void fillStroke(Path path, Style style, boolean fillable, Node node) {
        if (fillable && (style.fill != null || style.fillUrl != null)) {
            Paint p = fillPaint(style, path);
            if (p != null) canvas.drawPath(path, p);
        }
        if (style.hasStroke && style.stroke != null) {
            canvas.drawPath(path, strokePaint(style));
            drawMarkers(path, style, node);
        }
    }

    private Paint fillPaint(Style style, Path path) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.FILL);
        if (style.fillUrl != null) {
            Shader shader = gradientShader(style.fillUrl, path, style);
            if (shader != null) {
                p.setShader(shader);
                p.setAlpha(alphaOf(style.opacity * style.fillOpacity));
                return p;
            }
        }
        if (style.fill == null) return null;
        p.setColor(style.fill);
        p.setAlpha(alphaOf(style.opacity * style.fillOpacity));
        return p;
    }

    private Paint strokePaint(Style style) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setColor(style.stroke);
        p.setAlpha(alphaOf(style.opacity * style.strokeOpacity));
        p.setStrokeWidth(Math.max(0.01f, style.strokeWidth));
        if (style.dash != null && style.dash.length >= 2) {
            p.setPathEffect(new DashPathEffect(style.dash, 0f));
        }
        return p;
    }

    private static int alphaOf(float v) {
        int a = Math.round(Math.max(0f, Math.min(1f, v)) * 255f);
        return a;
    }

    // --------------------------------------------------------------- markers

    private void drawMarkers(Path path, Style style, Node node) {
        String mStart = node.attrs.get("marker-start");
        String mMid = node.attrs.get("marker-mid");
        String mEnd = node.attrs.get("marker-end");
        String mAll = node.attrs.get("marker");
        if (mAll == null && mStart == null && mMid == null && mEnd == null) return;
        if (mAll != null) {
            if (mStart == null) mStart = mAll;
            if (mMid == null) mMid = mAll;
            if (mEnd == null) mEnd = mAll;
        }
        float[] pts = pathPoints(path);
        if (pts == null || pts.length < 4) return;
        int count = pts.length / 2;
        if (mStart != null) {
            float ang = angleBetween(pts[0], pts[1], pts[2], pts[3]);
            drawMarker(mStart, pts[0], pts[1], ang, style, true);
        }
        if (mMid != null) {
            for (int i = 1; i < count - 1; i++) {
                float a1 = angleBetween(pts[(i - 1) * 2], pts[(i - 1) * 2 + 1],
                        pts[i * 2], pts[i * 2 + 1]);
                float a2 = angleBetween(pts[i * 2], pts[i * 2 + 1],
                        pts[(i + 1) * 2], pts[(i + 1) * 2 + 1]);
                drawMarker(mMid, pts[i * 2], pts[i * 2 + 1],
                        (a1 + a2) / 2f, style, false);
            }
        }
        if (mEnd != null) {
            int li = (count - 1) * 2;
            float ang = angleBetween(pts[li - 2], pts[li - 1], pts[li], pts[li + 1]);
            drawMarker(mEnd, pts[li], pts[li + 1], ang, style, false);
        }
    }

    private float[] pathPoints(Path path) {
        // Approximate vertices from the path segments (lines/curves flattened
        // by sampling is overkill: markers mostly sit on lines/polylines).
        PathMeasureShim shim = new PathMeasureShim(path);
        return shim.points;
    }

    // Minimal point extraction: use PathMeasure via reflection-free approach:
    // we re-derive points by walking ops through a fake PathIterator.
    private static final class PathMeasureShim {
        final float[] points;

        PathMeasureShim(Path path) {
            // Use android PathMeasure to sample start/end of each contour.
            android.graphics.PathMeasure pm = new android.graphics.PathMeasure(path, false);
            float[] arr = new float[256];
            int n = 0;
            float[] pos = new float[2];
            float len = pm.getLength();
            if (len <= 0) {
                points = new float[0];
                return;
            }
            // Sample densely enough to find segment endpoints is complex;
            // use many samples and let marker angle use neighbouring samples.
            int samples = Math.max(2, Math.min(64, (int) (len / 4) + 2));
            arr = new float[samples * 2];
            for (int i = 0; i < samples; i++) {
                float d = len * i / (samples - 1);
                if (pm.getPosTan(d, pos, null)) {
                    arr[n++] = pos[0];
                    arr[n++] = pos[1];
                }
            }
            points = java.util.Arrays.copyOf(arr, n);
            pm = null;
        }
    }

    private static float angleBetween(float x1, float y1, float x2, float y2) {
        return (float) Math.toDegrees(Math.atan2(y2 - y1, x2 - x1));
    }

    private void drawMarker(String ref, float x, float y, float angleDeg,
                            Style style, boolean isStart) {
        String id = urlId(ref);
        if (id == null) return;
        Node marker = byId.get(id);
        if (marker == null) return;
        float refX = attrF(marker, "refX", 0);
        float refY = attrF(marker, "refY", 0);
        float mw = attrF(marker, "markerWidth", 3);
        float mh = attrF(marker, "markerHeight", 3);
        String orient = marker.attrs.get("orient");
        boolean reverse = false;
        float angle = angleDeg;
        if (orient != null) {
            String o = orient.trim().toLowerCase(Locale.ROOT);
            if ("auto".equals(o)) {
                // keep segment angle
            } else if ("auto-start-reverse".equals(o)) {
                if (isStart) angle += 180f;
            } else {
                try {
                    angle = Float.parseFloat(o);
                } catch (NumberFormatException ignored) {
                }
            }
            reverse = false;
        }
        float[] vb = parseViewBox(marker.attrs.get("viewBox"));
        float sx, sy;
        String units = marker.attrs.get("markerUnits");
        float unitScale = "userSpaceOnUse".equals(units) ? 1f
                : style.strokeWidth;
        if (vb != null && vb[2] > 0 && vb[3] > 0) {
            sx = unitScale * mw / vb[2];
            sy = unitScale * mh / vb[3];
        } else {
            sx = unitScale;
            sy = unitScale;
        }
        canvas.save();
        canvas.translate(x, y);
        canvas.rotate(angle);
        canvas.scale(sx, sy);
        if (vb != null) canvas.translate(-vb[0], -vb[1]);
        canvas.translate(-refX, -refY);
        Style ms = style.copy();
        applyStyleAttrs(ms, marker);
        for (Node child : marker.children) {
            renderNode(child, ms);
        }
        canvas.restore();
    }

    private static String urlId(String ref) {
        if (ref == null) return null;
        String t = ref.trim();
        if (!t.startsWith("url(#") || !t.endsWith(")")) return null;
        return t.substring(5, t.length() - 1);
    }

    // -------------------------------------------------------------- gradients

    private Shader gradientShader(String url, Path path, Style style) {
        String id = urlId(url);
        if (id == null) return null;
        Node grad = byId.get(id);
        if (grad == null) return null;
        // Collect stops (resolving xlink:href inheritance one level).
        List<float[]> stops = new ArrayList<>(); // offset, argb
        collectStops(grad, stops, 0);
        if (stops.size() < 2) {
            if (stops.size() == 1) {
                Paint p = new Paint();
                p.setColor((int) stops.get(0)[1]);
                return p.getShader();
            }
            return null;
        }
        int[] colors = new int[stops.size()];
        float[] offsets = new float[stops.size()];
        for (int i = 0; i < stops.size(); i++) {
            offsets[i] = Math.max(0f, Math.min(1f, stops.get(i)[0]));
            colors[i] = (int) stops.get(i)[1];
        }
        RectF bounds = new RectF();
        path.computeBounds(bounds, true);
        String units = grad.attrs.get("gradientUnits");
        boolean userSpace = "userSpaceOnUse".equals(units);
        try {
            Shader shader;
            if ("radialGradient".equals(grad.name)) {
                float cx = attrF(grad, "cx", userSpace ? bounds.centerX() : 0.5f);
                float cy = attrF(grad, "cy", userSpace ? bounds.centerY() : 0.5f);
                float r = attrF(grad, "r", userSpace ? bounds.width() / 2f : 0.5f);
                if (!userSpace) {
                    shader = new RadialGradient(0.5f, 0.5f, 0.5f, colors, offsets,
                            Shader.TileMode.CLAMP);
                    Matrix m = new Matrix();
                    m.setScale(bounds.width(), bounds.height());
                    m.postTranslate(bounds.left, bounds.top);
                    shader.setLocalMatrix(m);
                } else {
                    shader = new RadialGradient(cx, cy, Math.max(0.01f, r),
                            colors, offsets, Shader.TileMode.CLAMP);
                }
            } else {
                float x1 = attrF(grad, "x1", userSpace ? bounds.left : 0f);
                float y1 = attrF(grad, "y1", userSpace ? bounds.top : 0f);
                float x2 = attrF(grad, "x2", userSpace ? bounds.right : 1f);
                float y2 = attrF(grad, "y2", userSpace ? bounds.bottom : 0f);
                if (!userSpace) {
                    shader = new LinearGradient(0f, 0f, 1f, 0f, colors, offsets,
                            Shader.TileMode.CLAMP);
                    Matrix m = new Matrix();
                    m.setScale(bounds.width(), bounds.height());
                    m.postTranslate(bounds.left, bounds.top);
                    // Map unit gradient direction (x1,y1)->(x2,y2) in OBB space:
                    // rebuild with actual endpoints in unit space.
                    shader = new LinearGradient(
                            x1 * bounds.width(), y1 * bounds.height(),
                            x2 * bounds.width(), y2 * bounds.height(),
                            colors, offsets, Shader.TileMode.CLAMP);
                    Matrix m2 = new Matrix();
                    m2.postTranslate(bounds.left, bounds.top);
                    shader.setLocalMatrix(m2);
                } else {
                    shader = new LinearGradient(x1, y1, x2, y2, colors, offsets,
                            Shader.TileMode.CLAMP);
                }
            }
            return shader;
        } catch (Throwable t) {
            return null;
        }
    }

    private void collectStops(Node grad, List<float[]> out, int depth) {
        if (depth > 3) return;
        for (Node child : grad.children) {
            if ("stop".equals(child.name)) {
                float off = parseOffset(child.attrs.get("offset"));
                Style ss = new Style();
                applyStyleAttrs(ss, child);
                int color = ss.fill != null ? ss.fill : 0xFF000000;
                color = (color & 0x00FFFFFF)
                        | (alphaOf(ss.opacity * ss.fillOpacity) << 24);
                out.add(new float[]{off, color});
            }
        }
        if (out.isEmpty()) {
            String href = grad.attrs.get("href");
            if (href != null && href.startsWith("#")) {
                Node parent = byId.get(href.substring(1));
                if (parent != null) collectStops(parent, out, depth + 1);
            }
        }
    }

    private static float parseOffset(String v) {
        if (v == null) return 0f;
        v = v.trim();
        try {
            if (v.endsWith("%")) return Float.parseFloat(v.substring(0, v.length() - 1)) / 100f;
            return Float.parseFloat(v);
        } catch (NumberFormatException e) {
            return 0f;
        }
    }

    // ------------------------------------------------------------------ clip

    private void applyClip(String clipRef) {
        String id = urlId(clipRef);
        if (id == null) return;
        Node clip = byId.get(id);
        if (clip == null) return;
        Path combined = new Path();
        for (Node child : clip.children) {
            Path p = nodeToPath(child);
            if (p != null) combined.addPath(p);
        }
        if (!combined.isEmpty()) {
            canvas.clipPath(combined);
        }
    }

    private Path nodeToPath(Node node) {
        switch (node.name) {
            case "path":
                return parsePathData(node.attrs.get("d"));
            case "rect": {
                Path p = new Path();
                p.addRect(attrF(node, "x", 0), attrF(node, "y", 0),
                        attrF(node, "x", 0) + attrF(node, "width", 0),
                        attrF(node, "y", 0) + attrF(node, "height", 0),
                        Path.Direction.CW);
                return p;
            }
            case "circle": {
                Path p = new Path();
                float cx = attrF(node, "cx", 0), cy = attrF(node, "cy", 0);
                float r = attrF(node, "r", 0);
                p.addOval(new RectF(cx - r, cy - r, cx + r, cy + r), Path.Direction.CCW);
                return p;
            }
            case "ellipse": {
                Path p = new Path();
                float cx = attrF(node, "cx", 0), cy = attrF(node, "cy", 0);
                float rx = attrF(node, "rx", 0), ry = attrF(node, "ry", 0);
                p.addOval(new RectF(cx - rx, cy - ry, cx + rx, cy + ry), Path.Direction.CCW);
                return p;
            }
            case "polygon":
            case "polyline":
                return pathFromPoints(node.attrs.get("points"), true);
            case "line": {
                Path p = new Path();
                p.moveTo(attrF(node, "x1", 0), attrF(node, "y1", 0));
                p.lineTo(attrF(node, "x2", 0), attrF(node, "y2", 0));
                return p;
            }
            default:
                return null;
        }
    }

    // ------------------------------------------------------------------ text

    private void drawText(Node node, Style style) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(style.fill != null ? style.fill : 0xFF000000);
        paint.setAlpha(alphaOf(style.opacity * style.fillOpacity));
        paint.setTextSize(style.fontSize);
        int tfStyle = (style.bold ? Typeface.BOLD : Typeface.NORMAL)
                | (style.italic ? Typeface.ITALIC : 0);
        try {
            paint.setTypeface(Typeface.create(Typeface.SANS_SERIF, tfStyle));
        } catch (Throwable ignored) {
        }
        float x = attrF(node, "x", 0);
        float y = attrF(node, "y", 0);
        float cursorX = x;
        float cursorY = y;
        String anchor = style.anchor;
        int startChild = 0;
        for (Node child : node.children) {
            if ("#text".equals(child.name)) {
                cursorX = drawTextRun(paint, child.text, cursorX, cursorY, anchor);
            } else if ("tspan".equals(child.name)) {
                Style ts = style.copy();
                applyStyleAttrs(ts, child);
                paint.setColor(ts.fill != null ? ts.fill : 0xFF000000);
                paint.setAlpha(alphaOf(ts.opacity * ts.fillOpacity));
                paint.setTextSize(ts.fontSize);
                try {
                    paint.setTypeface(Typeface.create(Typeface.SANS_SERIF,
                            (ts.bold ? Typeface.BOLD : Typeface.NORMAL)
                                    | (ts.italic ? Typeface.ITALIC : 0)));
                } catch (Throwable ignored) {
                }
                if (child.attrs.containsKey("x")) cursorX = attrF(child, "x", cursorX);
                if (child.attrs.containsKey("y")) cursorY = attrF(child, "y", cursorY);
                if (child.attrs.containsKey("dx")) {
                    cursorX += parseLength(child.attrs.get("dx"), 0);
                }
                if (child.attrs.containsKey("dy")) {
                    cursorY += parseLength(child.attrs.get("dy"), 0);
                }
                anchor = ts.anchor;
                for (Node sub : child.children) {
                    if ("#text".equals(sub.name)) {
                        cursorX = drawTextRun(paint, sub.text, cursorX, cursorY, anchor);
                    }
                }
            }
            startChild++;
        }
    }

    private float drawTextRun(Paint paint, String raw, float x, float y, String anchor) {
        if (raw == null) return x;
        String text = raw.replaceAll("\\s+", " ");
        if (text.trim().isEmpty()) return x;
        float w = paint.measureText(text);
        float startX = x;
        if ("middle".equals(anchor)) startX -= w / 2f;
        else if ("end".equals(anchor)) startX -= w;
        canvas.drawText(text, startX, y, paint);
        return x + w;
    }

    // ------------------------------------------------------------------ image

    private void drawImageNode(Node node, Style style) {
        String href = node.attrs.get("href");
        if (href == null) return;
        Bitmap bmp = null;
        if (href.startsWith("data:")) {
            int comma = href.indexOf(',');
            if (comma > 0) {
                try {
                    byte[] bytes = Base64.decode(href.substring(comma + 1),
                            Base64.DEFAULT);
                    bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                } catch (Throwable ignored) {
                }
            }
        }
        if (bmp == null) return;
        float x = attrF(node, "x", 0), y = attrF(node, "y", 0);
        float w = attrF(node, "width", bmp.getWidth());
        float h = attrF(node, "height", bmp.getHeight());
        if (w <= 0 || h <= 0) return;
        RectF dst = new RectF(x, y, x + w, y + h);
        Rect src = new Rect(0, 0, bmp.getWidth(), bmp.getHeight());
        String par = node.attrs.get("preserveAspectRatio");
        if (par == null || par.contains("meet")) {
            float s = Math.min(w / bmp.getWidth(), h / bmp.getHeight());
            float dw = bmp.getWidth() * s, dh = bmp.getHeight() * s;
            float dx = x + (w - dw) / 2f, dy = y + (h - dh) / 2f;
            dst.set(dx, dy, dx + dw, dy + dh);
        }
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        p.setAlpha(alphaOf(style.opacity));
        canvas.drawBitmap(bmp, src, dst, p);
    }

    private void drawUse(Node node, Style style) {
        String href = node.attrs.get("href");
        if (href == null) href = node.attrs.get("xlink:href");
        if (href == null || !href.startsWith("#")) return;
        Node target = byId.get(href.substring(1));
        if (target == null || target == node) return;
        float x = attrF(node, "x", 0), y = attrF(node, "y", 0);
        canvas.save();
        canvas.translate(x, y);
        renderNode(target, style);
        canvas.restore();
    }

    // ------------------------------------------------------------------ paths

    private static Path pathFromPoints(String points, boolean close) {
        if (points == null) return null;
        List<Float> nums = numberList(points);
        if (nums.size() < 4) return null;
        Path p = new Path();
        p.moveTo(nums.get(0), nums.get(1));
        for (int i = 2; i + 1 < nums.size(); i += 2) {
            p.lineTo(nums.get(i), nums.get(i + 1));
        }
        if (close) p.close();
        return p;
    }

    private static List<Float> numberList(String s) {
        List<Float> out = new ArrayList<>();
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || c == '.' || c == '-' || c == '+') {
                int start = i;
                if (c == '-' || c == '+') i++;
                boolean dot = false;
                while (i < n) {
                    char d = s.charAt(i);
                    if (d >= '0' && d <= '9') i++;
                    else if (d == '.' && !dot) {
                        dot = true;
                        i++;
                    } else if (d == 'e' || d == 'E') {
                        i++;
                        if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
                    } else break;
                }
                try {
                    out.add(Float.parseFloat(s.substring(start, i)));
                } catch (NumberFormatException ignored) {
                }
            } else {
                i++;
            }
        }
        return out;
    }

    private static Path parsePathData(String d) {
        if (d == null) return null;
        Path path = new Path();
        int n = d.length();
        int i = 0;
        char cmd = 0;
        boolean hasCmd = false;
        float cx = 0, cy = 0, sx = 0, sy = 0;
        float pcx = Float.NaN, pcy = Float.NaN;
        float pqx = Float.NaN, pqy = Float.NaN;
        boolean cubicPrev = false, quadPrev = false;
        while (i < n) {
            while (i < n && (Character.isWhitespace(d.charAt(i)) || d.charAt(i) == ',')) i++;
            if (i >= n) break;
            char ch = d.charAt(i);
            if (Character.isLetter(ch)) {
                cmd = ch;
                hasCmd = true;
                i++;
                if (cmd == 'Z' || cmd == 'z') {
                    path.close();
                    cx = sx;
                    cy = sy;
                    hasCmd = false;
                    cubicPrev = quadPrev = false;
                    continue;
                }
            }
            if (!hasCmd) break;
            boolean rel = Character.isLowerCase(cmd);
            char up = Character.toUpperCase(cmd);
            List<Float> a = readNumbers(d, i);
            if (a.isEmpty()) break;
            i = skipNumbers(d, i, a.size());
            switch (up) {
                case 'M': {
                    float x = rel ? cx + a.get(0) : a.get(0);
                    float y = rel ? cy + a.get(1) : a.get(1);
                    path.moveTo(x, y);
                    cx = sx = x;
                    cy = sy = y;
                    cubicPrev = quadPrev = false;
                    cmd = rel ? 'l' : 'L';
                    if (a.size() > 2) {
                        // remaining pairs are implicit linetos
                        for (int k = 2; k + 1 < a.size(); k += 2) {
                            float lx = rel ? cx + a.get(k) : a.get(k);
                            float ly = rel ? cy + a.get(k + 1) : a.get(k + 1);
                            path.lineTo(lx, ly);
                            cx = lx;
                            cy = ly;
                        }
                    }
                    break;
                }
                case 'L': {
                    float x = rel ? cx + a.get(0) : a.get(0);
                    float y = rel ? cy + a.get(1) : a.get(1);
                    path.lineTo(x, y);
                    cx = x;
                    cy = y;
                    cubicPrev = quadPrev = false;
                    break;
                }
                case 'H': {
                    float x = rel ? cx + a.get(0) : a.get(0);
                    path.lineTo(x, cy);
                    cx = x;
                    cubicPrev = quadPrev = false;
                    break;
                }
                case 'V': {
                    float y = rel ? cy + a.get(0) : a.get(0);
                    path.lineTo(cx, y);
                    cy = y;
                    cubicPrev = quadPrev = false;
                    break;
                }
                case 'C': {
                    float x1 = rel ? cx + a.get(0) : a.get(0);
                    float y1 = rel ? cy + a.get(1) : a.get(1);
                    float x2 = rel ? cx + a.get(2) : a.get(2);
                    float y2 = rel ? cy + a.get(3) : a.get(3);
                    float x = rel ? cx + a.get(4) : a.get(4);
                    float y = rel ? cy + a.get(5) : a.get(5);
                    path.cubicTo(x1, y1, x2, y2, x, y);
                    pcx = x2;
                    pcy = y2;
                    cx = x;
                    cy = y;
                    cubicPrev = true;
                    quadPrev = false;
                    break;
                }
                case 'S': {
                    float x1 = cubicPrev ? 2 * cx - pcx : cx;
                    float y1 = cubicPrev ? 2 * cy - pcy : cy;
                    float x2 = rel ? cx + a.get(0) : a.get(0);
                    float y2 = rel ? cy + a.get(1) : a.get(1);
                    float x = rel ? cx + a.get(2) : a.get(2);
                    float y = rel ? cy + a.get(3) : a.get(3);
                    path.cubicTo(x1, y1, x2, y2, x, y);
                    pcx = x2;
                    pcy = y2;
                    cx = x;
                    cy = y;
                    cubicPrev = true;
                    quadPrev = false;
                    break;
                }
                case 'Q': {
                    float x1 = rel ? cx + a.get(0) : a.get(0);
                    float y1 = rel ? cy + a.get(1) : a.get(1);
                    float x = rel ? cx + a.get(2) : a.get(2);
                    float y = rel ? cy + a.get(3) : a.get(3);
                    path.quadTo(x1, y1, x, y);
                    pqx = x1;
                    pqy = y1;
                    cx = x;
                    cy = y;
                    quadPrev = true;
                    cubicPrev = false;
                    break;
                }
                case 'T': {
                    float x1 = quadPrev ? 2 * cx - pqx : cx;
                    float y1 = quadPrev ? 2 * cy - pqy : cy;
                    float x = rel ? cx + a.get(0) : a.get(0);
                    float y = rel ? cy + a.get(1) : a.get(1);
                    path.quadTo(x1, y1, x, y);
                    pqx = x1;
                    pqy = y1;
                    cx = x;
                    cy = y;
                    quadPrev = true;
                    cubicPrev = false;
                    break;
                }
                case 'A': {
                    float rx = Math.abs(a.get(0)), ry = Math.abs(a.get(1));
                    float rot = a.get(2);
                    int large = a.get(3) > 0.5 ? 1 : 0;
                    int sweep = a.get(4) > 0.5 ? 1 : 0;
                    float x = rel ? cx + a.get(5) : a.get(5);
                    float y = rel ? cy + a.get(6) : a.get(6);
                    addArc(path, cx, cy, rx, ry, rot, large == 1, sweep == 1, x, y);
                    cx = x;
                    cy = y;
                    cubicPrev = quadPrev = false;
                    break;
                }
                default:
                    cubicPrev = quadPrev = false;
                    break;
            }
        }
        return path;
    }

    private static List<Float> readNumbers(String d, int from) {
        List<Float> out = new ArrayList<>();
        int i = from;
        int n = d.length();
        int need = -1;
        while (i < n) {
            char c = d.charAt(i);
            if (Character.isLetter(c)) break;
            if ((c >= '0' && c <= '9') || c == '.' || c == '-' || c == '+') {
                int start = i;
                if (c == '-' || c == '+') i++;
                boolean dot = false;
                while (i < n) {
                    char e = d.charAt(i);
                    if (e >= '0' && e <= '9') i++;
                    else if (e == '.' && !dot) {
                        dot = true;
                        i++;
                    } else if (e == 'e' || e == 'E') {
                        i++;
                        if (i < n && (d.charAt(i) == '+' || d.charAt(i) == '-')) i++;
                    } else break;
                }
                try {
                    out.add(Float.parseFloat(d.substring(start, i)));
                } catch (NumberFormatException ignored) {
                }
            } else {
                i++;
            }
        }
        return out;
    }

    private static int skipNumbers(String d, int from, int count) {
        int i = from;
        int n = d.length();
        int read = 0;
        while (i < n && read < count) {
            char c = d.charAt(i);
            if ((c >= '0' && c <= '9') || c == '.' || c == '-' || c == '+') {
                if (c == '-' || c == '+') i++;
                boolean dot = false;
                while (i < n) {
                    char e = d.charAt(i);
                    if (e >= '0' && e <= '9') i++;
                    else if (e == '.' && !dot) {
                        dot = true;
                        i++;
                    } else if (e == 'e' || e == 'E') {
                        i++;
                        if (i < n && (d.charAt(i) == '+' || d.charAt(i) == '-')) i++;
                    } else break;
                }
                read++;
            } else {
                i++;
            }
        }
        return i;
    }

    private static void addArc(Path path, float x1, float y1, float rx, float ry,
                               float xAxisRotation, boolean largeArc, boolean sweep,
                               float x2, float y2) {
        if (rx <= 0 || ry <= 0) {
            path.lineTo(x2, y2);
            return;
        }
        double phi = Math.toRadians(xAxisRotation % 360);
        double cosPhi = Math.cos(phi), sinPhi = Math.sin(phi);
        double dx = (x1 - x2) / 2.0, dy = (y1 - y2) / 2.0;
        double x1p = cosPhi * dx + sinPhi * dy;
        double y1p = -sinPhi * dx + cosPhi * dy;
        double lambda = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry);
        if (lambda > 1) {
            double s = Math.sqrt(lambda);
            rx *= s;
            ry *= s;
        }
        double num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p;
        double den = rx * rx * y1p * y1p + ry * ry * x1p * x1p;
        double co = den == 0 ? 0 : Math.sqrt(Math.max(0, num / den));
        if (largeArc == sweep) co = -co;
        double cxp = co * rx * y1p / ry;
        double cyp = co * -ry * x1p / rx;
        double cx = cosPhi * cxp - sinPhi * cyp + (x1 + x2) / 2.0;
        double cy = sinPhi * cxp + cosPhi * cyp + (y1 + y2) / 2.0;
        double theta1 = angleOf(1, 0, (x1p - cxp) / rx, (y1p - cyp) / ry);
        double dTheta = angleOf((x1p - cxp) / rx, (y1p - cyp) / ry,
                (-x1p - cxp) / rx, (-y1p - cyp) / ry);
        if (!sweep && dTheta > 0) dTheta -= 2 * Math.PI;
        if (sweep && dTheta < 0) dTheta += 2 * Math.PI;
        // Approximate with lines (fine at document scale).
        int steps = Math.max(2, (int) (Math.abs(dTheta) / (Math.PI / 24)));
        for (int i = 1; i <= steps; i++) {
            double t = theta1 + dTheta * i / steps;
            double ex = cx + rx * Math.cos(t) * cosPhi - ry * Math.sin(t) * sinPhi;
            double ey = cy + rx * Math.cos(t) * sinPhi + ry * Math.sin(t) * cosPhi;
            path.lineTo((float) ex, (float) ey);
        }
    }

    private static double angleOf(double ux, double uy, double vx, double vy) {
        double dot = ux * vx + uy * vy;
        double len = Math.sqrt((ux * ux + uy * uy) * (vx * vx + vy * vy));
        double ang = Math.acos(len == 0 ? 1 : Math.max(-1, Math.min(1, dot / len)));
        if (ux * vy - uy * vx < 0) ang = -ang;
        return ang;
    }

    // ------------------------------------------------------------ transforms

    private static Matrix parseTransform(String s) {
        Matrix matrix = new Matrix();
        String lower = s.toLowerCase(Locale.ROOT);
        int i = 0;
        int n = s.length();
        while (i < n) {
            while (i < n && !Character.isLetter(s.charAt(i))) i++;
            if (i >= n) break;
            int start = i;
            while (i < n && Character.isLetter(s.charAt(i))) i++;
            String fn = lower.substring(start, i);
            int open = s.indexOf('(', i);
            if (open < 0) break;
            int close = s.indexOf(')', open);
            if (close < 0) break;
            List<Float> a = numberList(s.substring(open + 1, close));
            applyTransformFn(matrix, fn, a);
            i = close + 1;
        }
        return matrix;
    }

    private static void applyTransformFn(Matrix m, String fn, List<Float> a) {
        switch (fn) {
            case "translate":
                if (a.size() >= 1) m.postTranslate(a.get(0), a.size() > 1 ? a.get(1) : 0);
                break;
            case "scale":
                if (a.size() >= 1) m.postScale(a.get(0), a.size() > 1 ? a.get(1) : a.get(0));
                break;
            case "rotate":
                if (a.size() >= 3) {
                    m.postTranslate(a.get(1), a.get(2));
                    m.postRotate(a.get(0));
                    m.postTranslate(-a.get(1), -a.get(2));
                } else if (a.size() >= 1) {
                    m.postRotate(a.get(0));
                }
                break;
            case "skewx":
                if (!a.isEmpty()) {
                    Matrix sk = new Matrix();
                    sk.setSkew((float) Math.tan(Math.toRadians(a.get(0))), 0);
                    m.postConcat(sk);
                }
                break;
            case "skewy":
                if (!a.isEmpty()) {
                    Matrix sk = new Matrix();
                    sk.setSkew(0, (float) Math.tan(Math.toRadians(a.get(0))));
                    m.postConcat(sk);
                }
                break;
            case "matrix":
                if (a.size() >= 6) {
                    Matrix mm = new Matrix();
                    mm.setValues(new float[]{a.get(0), a.get(2), a.get(4),
                            a.get(1), a.get(3), a.get(5), 0, 0, 1});
                    m.postConcat(mm);
                }
                break;
            default:
                break;
        }
    }

    // ----------------------------------------------------------------- style

    private void applyStyleAttrs(Style style, Node node) {
        Map<String, String> at = node.attrs;
        String v;
        if ((v = at.get("fill")) != null) setFill(style, v);
        if ((v = at.get("stroke")) != null) {
            if ("none".equalsIgnoreCase(v.trim())) {
                style.hasStroke = false;
                style.stroke = null;
            } else {
                style.stroke = parseColor(v);
                style.hasStroke = style.stroke != null;
            }
        }
        if ((v = at.get("stroke-width")) != null) {
            style.strokeWidth = parseLength(v, style.strokeWidth);
        }
        if ((v = at.get("opacity")) != null) style.opacity = parseOpacity(v, 1f);
        if ((v = at.get("fill-opacity")) != null) {
            style.fillOpacity = parseOpacity(v, style.fillOpacity);
        }
        if ((v = at.get("stroke-opacity")) != null) {
            style.strokeOpacity = parseOpacity(v, style.strokeOpacity);
        }
        if ((v = at.get("stroke-dasharray")) != null) {
            style.dash = parseDash(v);
        }
        if ((v = at.get("font-size")) != null) {
            style.fontSize = parseLength(v, style.fontSize);
        }
        if ((v = at.get("font-weight")) != null) {
            String w = v.trim().toLowerCase(Locale.ROOT);
            if (w.equals("bold") || w.equals("bolder")) style.bold = true;
            else {
                try {
                    style.bold = Float.parseFloat(w) >= 600;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if ((v = at.get("font-style")) != null) {
            style.italic = v.trim().toLowerCase(Locale.ROOT).contains("italic");
        }
        if ((v = at.get("text-anchor")) != null) style.anchor = v.trim();
        String css = at.get("style");
        if (css != null) applyCss(style, css);
    }

    private void applyCss(Style style, String css) {
        for (String decl : css.split(";")) {
            int colon = decl.indexOf(':');
            if (colon < 0) continue;
            String key = decl.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String val = decl.substring(colon + 1).trim();
            switch (key) {
                case "fill":
                    setFill(style, val);
                    break;
                case "stroke":
                    if ("none".equalsIgnoreCase(val)) {
                        style.hasStroke = false;
                        style.stroke = null;
                    } else {
                        style.stroke = parseColor(val);
                        style.hasStroke = style.stroke != null;
                    }
                    break;
                case "stroke-width":
                    style.strokeWidth = parseLength(val, style.strokeWidth);
                    break;
                case "opacity":
                    style.opacity = parseOpacity(val, 1f);
                    break;
                case "fill-opacity":
                    style.fillOpacity = parseOpacity(val, style.fillOpacity);
                    break;
                case "stroke-opacity":
                    style.strokeOpacity = parseOpacity(val, style.strokeOpacity);
                    break;
                case "stroke-dasharray":
                    style.dash = parseDash(val);
                    break;
                case "font-size":
                    style.fontSize = parseLength(val, style.fontSize);
                    break;
                case "font-weight":
                    style.bold = val.equalsIgnoreCase("bold")
                            || val.equalsIgnoreCase("bolder");
                    break;
                case "font-style":
                    style.italic = val.toLowerCase(Locale.ROOT).contains("italic");
                    break;
                case "text-anchor":
                    style.anchor = val;
                    break;
                case "stop-color": {
                    Integer c = parseColor(val);
                    if (c != null) style.fill = c;
                    break;
                }
                case "stop-opacity":
                    style.fillOpacity = parseOpacity(val, style.fillOpacity);
                    break;
                default:
                    break;
            }
        }
    }

    private void setFill(Style style, String v) {
        String t = v.trim();
        if ("none".equalsIgnoreCase(t)) {
            style.fill = null;
            style.fillUrl = null;
            return;
        }
        String id = urlId(t);
        if (id != null) {
            style.fillUrl = t;
            return;
        }
        Integer c = parseColor(t);
        if (c != null) {
            style.fill = c;
            style.fillUrl = null;
        }
    }

    private static float parseOpacity(String v, float def) {
        try {
            v = v.trim();
            if (v.endsWith("%")) {
                return Float.parseFloat(v.substring(0, v.length() - 1)) / 100f;
            }
            return Float.parseFloat(v);
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static float[] parseDash(String v) {
        if (v == null || "none".equalsIgnoreCase(v.trim())) return null;
        List<Float> nums = numberList(v);
        if (nums.size() < 2) return null;
        if ((nums.size() % 2) == 1) nums.addAll(new ArrayList<>(nums));
        float[] out = new float[nums.size()];
        for (int i = 0; i < nums.size(); i++) out[i] = Math.max(0.01f, nums.get(i));
        return out;
    }

    static Integer parseColor(String v) {
        if (v == null) return null;
        String t = v.trim().toLowerCase(Locale.ROOT);
        if (t.isEmpty() || "none".equals(t) || "transparent".equals(t)) {
            return "transparent".equals(t) ? 0x00000000 : null;
        }
        if (t.startsWith("#")) {
            try {
                if (t.length() == 4) {
                    int r = Integer.parseInt(t.substring(1, 2), 16) * 17;
                    int g = Integer.parseInt(t.substring(2, 3), 16) * 17;
                    int b = Integer.parseInt(t.substring(3, 4), 16) * 17;
                    return 0xFF000000 | (r << 16) | (g << 8) | b;
                }
                if (t.length() == 7) {
                    int r = Integer.parseInt(t.substring(1, 3), 16);
                    int g = Integer.parseInt(t.substring(3, 5), 16);
                    int b = Integer.parseInt(t.substring(5, 7), 16);
                    return 0xFF000000 | (r << 16) | (g << 8) | b;
                }
                if (t.length() == 9) {
                    int a = Integer.parseInt(t.substring(1, 3), 16);
                    int r = Integer.parseInt(t.substring(3, 5), 16);
                    int g = Integer.parseInt(t.substring(5, 7), 16);
                    int b = Integer.parseInt(t.substring(7, 9), 16);
                    return (a << 24) | (r << 16) | (g << 8) | b;
                }
            } catch (NumberFormatException ignored) {
            }
            return null;
        }
        if (t.startsWith("rgb")) {
            try {
                int open = t.indexOf('(');
                int close = t.indexOf(')');
                String inside = t.substring(open + 1, close);
                String[] parts = inside.split("[,\\s/]+");
                int[] vals = new int[parts.length];
                for (int i = 0; i < parts.length; i++) {
                    String part = parts[i].trim();
                    if (part.endsWith("%")) {
                        vals[i] = Math.round(Float.parseFloat(
                                part.substring(0, part.length() - 1)) * 2.55f);
                    } else {
                        vals[i] = (int) Math.round(Float.parseFloat(part));
                    }
                }
                if (vals.length >= 3) {
                    int a = vals.length > 3
                            ? Math.round(Math.max(0f, Math.min(1f,
                                    vals[3] > 1 ? vals[3] / 255f : vals[3])) * 255)
                            : 255;
                    // rgba() fractional alpha arrives as float-ish int part;
                    // recompute properly when possible:
                    if (t.startsWith("rgba")) {
                        try {
                            float af = Float.parseFloat(parts[3]);
                            a = Math.round(Math.max(0f, Math.min(1f, af)) * 255);
                        } catch (RuntimeException ignored) {
                        }
                    }
                    return (a << 24) | (clamp255(vals[0]) << 16)
                            | (clamp255(vals[1]) << 8) | clamp255(vals[2]);
                }
            } catch (RuntimeException ignored) {
            }
            return null;
        }
        Integer named = NAMED_COLORS.get(t);
        return named;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : Math.min(255, v);
    }

    private static final Map<String, Integer> NAMED_COLORS = new HashMap<>();

    static {
        Object[][] table = {
                {"black", 0xFF000000}, {"white", 0xFFFFFFFF}, {"red", 0xFFFF0000},
                {"green", 0xFF008000}, {"lime", 0xFF00FF00}, {"blue", 0xFF0000FF},
                {"yellow", 0xFFFFFF00}, {"orange", 0xFFFFA500}, {"purple", 0xFF800080},
                {"pink", 0xFFFFC0CB}, {"brown", 0xFFA52A2A}, {"gray", 0xFF808080},
                {"grey", 0xFF808080}, {"silver", 0xFFC0C0C0}, {"maroon", 0xFF800000},
                {"olive", 0xFF808000}, {"aqua", 0xFF00FFFF}, {"teal", 0xFF008080},
                {"navy", 0xFF000080}, {"fuchsia", 0xFFFF00FF}, {"magenta", 0xFFFF00FF},
                {"cyan", 0xFF00FFFF}, {"gold", 0xFFFFD700}, {"violet", 0xFFEE82EE},
                {"indigo", 0xFF4B0082}, {"coral", 0xFFFF7F50}, {"salmon", 0xFFFA8072},
                {"khaki", 0xFFF0E68C}, {"beige", 0xFFF5F5DC}, {"ivory", 0xFFFFFFF0},
                {"turquoise", 0xFF40E0D0}, {"tan", 0xFFD2B48C}, {"skyblue", 0xFF87CEEB},
                {"steelblue", 0xFF4682B4}, {"seagreen", 0xFF2E8B57},
                {"darkred", 0xFF8B0000}, {"darkgreen", 0xFF006400},
                {"darkblue", 0xFF00008B}, {"darkgray", 0xFFA9A9A9},
                {"darkgrey", 0xFFA9A9A9}, {"lightgray", 0xFFD3D3D3},
                {"lightgrey", 0xFFD3D3D3}, {"lightblue", 0xFFADD8E6},
                {"lightgreen", 0xFF90EE90}, {"crimson", 0xFFDC143C},
                {"tomato", 0xFFFF6347}, {"orchid", 0xFFDA70D6},
                {"plum", 0xFFDDA0DD}, {"slateblue", 0xFF6A5ACD},
                {"royalblue", 0xFF4169E1}, {"forestgreen", 0xFF228B22},
                {"firebrick", 0xFFB22222}, {"chocolate", 0xFFD2691E},
                {"peru", 0xFFCD853F}, {"sienna", 0xFFA0522D},
                {"dimgray", 0xFF696969}, {"dimgrey", 0xFF696969},
                {"slategray", 0xFF708090}, {"slategrey", 0xFF708090},
        };
        for (Object[] e : table) {
            NAMED_COLORS.put((String) e[0], (Integer) e[1]);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static float[] parseViewBox(String v) {
        if (v == null) return null;
        List<Float> nums = numberList(v);
        if (nums.size() < 4) return null;
        float w = nums.get(2), h = nums.get(3);
        if (w <= 0 || h <= 0) return null;
        return new float[]{nums.get(0), nums.get(1), w, h};
    }

    private static float parseLength(String v, float def) {
        if (v == null) return def;
        String t = v.trim().toLowerCase(Locale.ROOT);
        try {
            float mult = 1f;
            if (t.endsWith("px")) t = t.substring(0, t.length() - 2);
            else if (t.endsWith("pt")) {
                mult = 96f / 72f;
                t = t.substring(0, t.length() - 2);
            } else if (t.endsWith("mm")) {
                mult = 96f / 25.4f;
                t = t.substring(0, t.length() - 2);
            } else if (t.endsWith("cm")) {
                mult = 96f / 2.54f;
                t = t.substring(0, t.length() - 2);
            } else if (t.endsWith("in")) {
                mult = 96f;
                t = t.substring(0, t.length() - 2);
            } else if (t.endsWith("%")) {
                return Float.parseFloat(t.substring(0, t.length() - 1));
            }
            return Float.parseFloat(t.trim()) * mult;
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static float attrF(Node node, String name) {
        return parseLength(node.attrs.get(name), 0f);
    }

    private static float attrF(Node node, String name, float def) {
        String v = node.attrs.get(name);
        return v == null ? def : parseLength(v, def);
    }
}
