package com.opencode.pdfreader;

import android.graphics.RectF;

import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.text.PDFTextStripper;
import com.tom_roush.pdfbox.text.TextPosition;

import java.io.IOException;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Text layer of a single PDF page: plain text plus glyph boxes in the page's
 * display coordinate space (points, origin at the top-left).
 *
 * <p>Glyph geometry is computed from the text matrix and then transformed by
 * the page rotation, so selection and search highlights stay correct on pages
 * with {@code /Rotate 90}, {@code 180} and {@code 270}. Text itself is grouped
 * in the unrotated page space, which keeps the logical reading order.</p>
 */
public final class PdfPageText {
    public final int pageIndex;
    public final String text;
    public final float width;
    public final float height;

    private final List<Line> lines;

    private static final class Box {
        String text;
        float x;
        float y;
        float w;
        float h;
        int start;
        int end;

        float right() {
            return x + w;
        }

        float bottom() {
            return y + h;
        }
    }

    private static final class Line {
        final List<Box> boxes = new ArrayList<>();
        float top = Float.MAX_VALUE;
        float bottom = -Float.MAX_VALUE;
        float left = Float.MAX_VALUE;
        float right = -Float.MAX_VALUE;
        boolean vertical;
        boolean reversed;
        int start;
        int end;

        void updateBounds(Box b) {
            if (b.y < top) top = b.y;
            if (b.bottom() > bottom) bottom = b.bottom();
            if (b.x < left) left = b.x;
            if (b.right() > right) right = b.right();
        }
    }

    private static final class RawLine {
        final float baseline;
        final List<float[]> boxes = new ArrayList<>();
        final List<String> texts = new ArrayList<>();
        final List<Float> keys = new ArrayList<>();
        final List<Integer> angles = new ArrayList<>();
        float maxH;

        RawLine(float baseline, float h, int angle) {
            this.baseline = baseline;
            this.maxH = h;
            this.angles.add(angle);
        }

        boolean accepts(float baseline, float h) {
            float tol = Math.max(2.0f, Math.min(maxH, h) * 0.55f);
            return Math.abs(baseline - this.baseline) <= tol;
        }

        void add(String text, float key, float x, float y, float w, float h, int angle) {
            boxes.add(new float[]{x, y, w, h});
            texts.add(text);
            keys.add(key);
            angles.add(angle);
            if (h > maxH) maxH = h;
        }

        Line toLine() {
            if (boxes.isEmpty()) return null;
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < boxes.size(); i++) order.add(i);
            Collections.sort(order, new Comparator<Integer>() {
                @Override
                public int compare(Integer a, Integer b) {
                    return Float.compare(keys.get(a), keys.get(b));
                }
            });
            Line line = new Line();
            int first = order.get(0);
            int angle = angles.get(first);
            line.vertical = angle == 90 || angle == 270;
            line.reversed = angle == 180 || angle == 270;
            for (Integer idx : order) {
                float[] r = boxes.get(idx);
                String t = texts.get(idx);
                if (t == null) continue;
                t = t.replace('\r', ' ').replace('\n', ' ');
                if (t.isEmpty()) continue;
                Box b = new Box();
                b.text = t;
                b.x = r[0];
                b.y = r[1];
                b.w = r[2];
                b.h = r[3];
                line.boxes.add(b);
                line.updateBounds(b);
            }
            if (line.boxes.isEmpty()) return null;
            if (line.top == Float.MAX_VALUE) {
                line.top = baseline - maxH;
                line.bottom = baseline;
            }
            if (line.right <= line.left) {
                line.left = line.boxes.get(0).x;
                line.right = line.left + Math.max(1f, line.boxes.get(0).w);
            }
            if (line.bottom <= line.top) {
                line.top = line.boxes.get(0).y;
                line.bottom = line.top + Math.max(1f, line.boxes.get(0).h);
            }
            return line;
        }
    }

    private static final class Built {
        final String text;
        final List<Line> lines;

        Built(String text, List<Line> lines) {
            this.text = text;
            this.lines = lines;
        }
    }

    private PdfPageText(int pageIndex, String text, float width, float height, List<Line> lines) {
        this.pageIndex = pageIndex;
        this.text = text;
        this.width = width;
        this.height = height;
        this.lines = lines;
    }

    public boolean isEmpty() {
        return text == null || text.trim().isEmpty();
    }

    public static PdfPageText empty(int pageIndex) {
        return new PdfPageText(pageIndex, "", 1f, 1f, new ArrayList<Line>());
    }

    public interface PageTextListener {
        void onPageExtracted(int pageIndex);
    }

    public static PdfPageText extract(PDDocument doc, int pageIndex) throws IOException {
        PDPage page = doc.getPage(pageIndex);
        PDRectangle crop = page.getCropBox();
        int rotation = ((page.getRotation() % 360) + 360) % 360;
        float cropW = crop.getWidth();
        float cropH = crop.getHeight();
        float pageW;
        float pageH;
        if (rotation == 90 || rotation == 270) {
            pageW = cropH;
            pageH = cropW;
        } else {
            pageW = cropW;
            pageH = cropH;
        }

        Stripper stripper = new Stripper();
        configure(stripper);
        stripper.setStartPage(pageIndex + 1);
        stripper.setEndPage(pageIndex + 1);
        stripper.capture(1, null, true);
        stripper.writeText(doc, new StringWriter());

        Built built = stripper.builtAt(0);
        if (built == null) built = new Built("", new ArrayList<Line>());
        return new PdfPageText(pageIndex, built.text, pageW, pageH, built.lines);
    }

    /**
     * Extracts the plain text of every page in a single pass over the document.
     * The resulting strings use exactly the same layout as {@link #extract},
     * so character offsets remain valid for both search and highlight geometry.
     */
    public static String[] extractAll(PDDocument doc, int pageCount, PageTextListener listener)
            throws IOException {
        if (pageCount <= 0) return new String[0];
        Stripper stripper = new Stripper();
        configure(stripper);
        stripper.setStartPage(1);
        stripper.setEndPage(pageCount);
        stripper.capture(pageCount, listener, false);
        try {
            stripper.writeText(doc, new StringWriter());
        } catch (IOException e) {
            // Keep whatever was extracted before the broken page.
            if (stripper.capturedCount() == 0) throw e;
        }
        String[] texts = new String[pageCount];
        for (int i = 0; i < pageCount; i++) {
            Built built = stripper.builtAt(i);
            texts[i] = built == null ? "" : built.text;
        }
        return texts;
    }

    private static void configure(PDFTextStripper stripper) {
        stripper.setSortByPosition(true);
        stripper.setSuppressDuplicateOverlappingText(true);
    }

    /**
     * Converts a glyph into its bounding box in display space (top-left origin,
     * page rotation applied) and returns {x, y, width, height}. Also supplies
     * the unrotated baseline/key values used for line grouping via the
     * {@link Glyph} holder.
     */
    private static final class Glyph {
        final String text;
        final float ux;
        final float baseline;
        final float x;
        final float y;
        final float w;
        final float h;
        final int angle;

        Glyph(String text, float ux, float baseline, float x, float y, float w, float h, int angle) {
            this.text = text;
            this.ux = ux;
            this.baseline = baseline;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.angle = angle;
        }
    }

    private static Glyph glyphOf(TextPosition tp, int pageRotation, float cropW, float cropH) {
        float tx = tp.getTextMatrix().getTranslateX();
        float ty = tp.getTextMatrix().getTranslateY();
        int dir = ((int) Math.round(tp.getDir()) % 360 + 360) % 360;

        float adv = tp.getWidthDirAdj();
        if (adv <= 0f) adv = tp.getWidth();
        if (adv < 0f) adv = 0f;
        float h = tp.getHeightDir();
        if (h <= 0f) h = tp.getHeight();
        if (h <= 0f) h = Math.max(1f, tp.getFontSize());

        // Glyph rectangle in PDF coordinates (origin bottom-left), rotated by
        // the text direction.
        float x0;
        float x1;
        float y0;
        float y1;
        if (dir == 90) {
            x0 = tx - h;
            x1 = tx;
            y0 = ty;
            y1 = ty + adv;
        } else if (dir == 180) {
            x0 = tx - adv;
            x1 = tx;
            y0 = ty - h;
            y1 = ty;
        } else if (dir == 270) {
            x0 = tx;
            x1 = tx + h;
            y0 = ty - adv;
            y1 = ty;
        } else {
            x0 = tx;
            x1 = tx + adv;
            y0 = ty;
            y1 = ty + h;
        }

        // Unrotated top-left coordinates.
        float ux0 = x0;
        float ux1 = x1;
        float uy0 = cropH - y1;
        float uy1 = cropH - y0;

        // Apply the page rotation (clockwise, top-left origin).
        float dx0;
        float dx1;
        float dy0;
        float dy1;
        switch (pageRotation) {
            case 90:
                dx0 = cropH - uy1;
                dx1 = cropH - uy0;
                dy0 = ux0;
                dy1 = ux1;
                break;
            case 180:
                dx0 = cropW - ux1;
                dx1 = cropW - ux0;
                dy0 = cropH - uy1;
                dy1 = cropH - uy0;
                break;
            case 270:
                dx0 = uy0;
                dx1 = uy1;
                dy0 = cropW - ux1;
                dy1 = cropW - ux0;
                break;
            default:
                dx0 = ux0;
                dx1 = ux1;
                dy0 = uy0;
                dy1 = uy1;
                break;
        }

        int angle = (dir + pageRotation) % 360;
        return new Glyph(tp.getUnicode(), tx, cropH - ty,
                dx0, dy0, Math.max(0f, dx1 - dx0), Math.max(0f, dy1 - dy0), angle);
    }

    private static Built buildPage(List<List<TextPosition>> articles, int pageRotation,
                                   float cropW, float cropH) {
        List<Line> allLines = new ArrayList<>();

        if (articles != null) {
            for (List<TextPosition> article : articles) {
                if (article == null || article.isEmpty()) continue;
                List<TextPosition> positions = new ArrayList<>(article);
                Collections.sort(positions, new Comparator<TextPosition>() {
                    @Override
                    public int compare(TextPosition a, TextPosition b) {
                        int c = Float.compare(
                                cropH - a.getTextMatrix().getTranslateY(),
                                cropH - b.getTextMatrix().getTranslateY());
                        if (c != 0) return c;
                        return Float.compare(
                                a.getTextMatrix().getTranslateX(),
                                b.getTextMatrix().getTranslateX());
                    }
                });

                List<RawLine> rawLines = new ArrayList<>();
                for (TextPosition tp : positions) {
                    String u = tp.getUnicode();
                    if (u == null || u.isEmpty()) continue;
                    Glyph g = glyphOf(tp, pageRotation, cropW, cropH);

                    RawLine target = null;
                    if (!rawLines.isEmpty()) {
                        RawLine last = rawLines.get(rawLines.size() - 1);
                        if (last.accepts(g.baseline, g.h)) target = last;
                    }
                    if (target == null) {
                        target = new RawLine(g.baseline, g.h, g.angle);
                        rawLines.add(target);
                    }
                    target.add(u, g.ux, g.x, g.y, g.w, g.h, g.angle);
                }

                for (RawLine rl : rawLines) {
                    Line line = rl.toLine();
                    if (line != null && !line.boxes.isEmpty()) allLines.add(line);
                }
            }
        }

        StringBuilder sb = new StringBuilder();
        List<Line> kept = new ArrayList<>();
        for (int i = 0; i < allLines.size(); i++) {
            Line line = allLines.get(i);
            addSyntheticSpaces(line);
            line.start = sb.length();
            for (Box b : line.boxes) {
                b.start = sb.length();
                sb.append(b.text);
                b.end = sb.length();
            }
            line.end = sb.length();
            if (line.end > line.start) {
                kept.add(line);
                if (i < allLines.size() - 1) sb.append('\n');
            }
        }
        return new Built(sb.toString(), kept);
    }

    private static final class Stripper extends PDFTextStripper {
        private Built[] captured;
        private PageTextListener listener;
        private int captureIndex;
        private boolean keepLines;
        private int currentRotation;
        private float currentCropW;
        private float currentCropH;

        Stripper() throws IOException {
            super();
        }

        void capture(int pageCount, PageTextListener listener, boolean keepLines) {
            this.captured = new Built[Math.max(1, pageCount)];
            this.listener = listener;
            this.keepLines = keepLines;
            this.captureIndex = 0;
        }

        int capturedCount() {
            return captureIndex;
        }

        Built builtAt(int index) {
            if (captured == null || index < 0 || index >= captured.length) return null;
            return captured[index];
        }

        @Override
        protected void startPage(PDPage page) throws IOException {
            super.startPage(page);
            PDRectangle crop = page.getCropBox();
            currentRotation = ((page.getRotation() % 360) + 360) % 360;
            currentCropW = crop.getWidth();
            currentCropH = crop.getHeight();
        }

        @Override
        protected void writePage() throws IOException {
            if (captured == null) {
                super.writePage();
                return;
            }
            Built result = buildPage(getCharactersByArticle(), currentRotation,
                    currentCropW, currentCropH);
            if (!keepLines) {
                result = new Built(result.text, new ArrayList<Line>());
            }
            int index = captureIndex;
            if (index < captured.length) captured[index] = result;
            captureIndex++;
            if (listener != null) listener.onPageExtracted(index);
        }
    }

    private static void addSyntheticSpaces(Line line) {
        if (line.boxes.size() < 2) return;
        List<Box> expanded = new ArrayList<>();
        for (int i = 0; i < line.boxes.size(); i++) {
            Box current = line.boxes.get(i);
            if (!expanded.isEmpty()) {
                Box prev = expanded.get(expanded.size() - 1);
                float gap;
                if (!line.vertical) {
                    gap = line.reversed ? prev.x - current.right() : current.x - prev.right();
                } else {
                    gap = line.reversed ? prev.y - current.bottom() : current.y - prev.bottom();
                }
                float minH = Math.min(prev.h, current.h);
                float threshold = Math.max(1.2f, minH * 0.18f);
                boolean needsSpace = gap > threshold
                        && !endsWithSpace(prev.text)
                        && !startsWithSpace(current.text)
                        && isWordish(prev.text) && isWordish(current.text);
                if (needsSpace) {
                    Box space = new Box();
                    space.text = " ";
                    if (!line.vertical) {
                        space.x = line.reversed ? current.right() : prev.right();
                        space.y = Math.min(prev.y, current.y);
                        space.w = gap;
                        space.h = minH;
                    } else {
                        space.x = Math.min(prev.x, current.x);
                        space.y = line.reversed ? current.bottom() : prev.bottom();
                        space.w = Math.min(prev.w, current.w);
                        space.h = gap;
                    }
                    expanded.add(space);
                }
            }
            expanded.add(current);
        }
        if (expanded.size() != line.boxes.size()) {
            line.boxes.clear();
            line.boxes.addAll(expanded);
        }
    }

    private static boolean endsWithSpace(String s) {
        return !s.isEmpty() && Character.isWhitespace(s.charAt(s.length() - 1));
    }

    private static boolean startsWithSpace(String s) {
        return !s.isEmpty() && Character.isWhitespace(s.charAt(0));
    }

    private static boolean isWordish(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isLetterOrDigit(c)) return true;
        }
        return false;
    }

    /**
     * Returns a character offset for the given point (display points). The
     * result is always in the range [0, text.length()].
     */
    public int offsetAt(float x, float y) {
        if (lines.isEmpty() || text.isEmpty()) return 0;
        Line best = null;
        float bestDist = Float.MAX_VALUE;
        for (Line line : lines) {
            float dx = 0f;
            if (x < line.left) dx = line.left - x;
            else if (x > line.right) dx = x - line.right;
            float dy = 0f;
            if (y < line.top) dy = line.top - y;
            else if (y > line.bottom) dy = y - line.bottom;
            float d = dx * dx + dy * dy;
            if (d < bestDist) {
                bestDist = d;
                best = line;
            }
        }
        if (best == null) return 0;

        boolean vertical = best.vertical;
        boolean reversed = best.reversed;
        float pos = vertical ? y : x;
        float lo = vertical ? best.top : best.left;
        float hi = vertical ? best.bottom : best.right;
        if (!reversed) {
            if (pos <= lo) return best.start;
            if (pos >= hi) return best.end;
        } else {
            if (pos >= hi) return best.start;
            if (pos <= lo) return best.end;
        }

        for (int i = 0; i < best.boxes.size(); i++) {
            Box b = best.boxes.get(i);
            float blo = vertical ? b.y : b.x;
            float bhi = vertical ? b.bottom() : b.right();
            if (!reversed) {
                if (pos < blo) return b.start;
                if (pos <= bhi) {
                    int len = b.text.length();
                    if (len <= 1 || bhi <= blo) {
                        return pos < (blo + bhi) * 0.5f ? b.start : b.end;
                    }
                    float f = (pos - blo) / (bhi - blo);
                    int idx = Math.round(f * len);
                    if (idx < 0) idx = 0;
                    if (idx > len) idx = len;
                    return b.start + idx;
                }
            } else {
                if (pos > bhi) return b.start;
                if (pos >= blo) {
                    int len = b.text.length();
                    if (len <= 1 || bhi <= blo) {
                        return pos > (blo + bhi) * 0.5f ? b.start : b.end;
                    }
                    float f = (bhi - pos) / (bhi - blo);
                    int idx = Math.round(f * len);
                    if (idx < 0) idx = 0;
                    if (idx > len) idx = len;
                    return b.start + idx;
                }
            }
        }
        return best.end;
    }

    /** Returns [start, end) of the word at the offset, or null. */
    public int[] wordRangeAt(int offset) {
        if (text.isEmpty()) return null;
        int len = text.length();
        int off = Math.max(0, Math.min(len - 1, offset));
        char c = text.charAt(off);
        if (Character.isWhitespace(c)) return null;
        boolean word = isWordChar(c);
        int start = off;
        int end = off + 1;
        if (word) {
            while (start > 0 && isWordChar(text.charAt(start - 1))) start--;
            while (end < len && isWordChar(text.charAt(end))) end++;
        }
        if (start == end) return null;
        return new int[]{start, end};
    }

    private static boolean isWordChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '\u2019' || c == '\'';
    }

    public void rectsForRange(int start, int end, List<RectF> out) {
        if (start > end) {
            int t = start;
            start = end;
            end = t;
        }
        start = Math.max(0, start);
        end = Math.min(text.length(), end);
        if (end <= start) return;
        for (Line line : lines) {
            if (line.end <= start || line.start >= end) continue;
            float minX = Float.MAX_VALUE;
            float maxX = -Float.MAX_VALUE;
            float minY = Float.MAX_VALUE;
            float maxY = -Float.MAX_VALUE;
            for (Box b : line.boxes) {
                if (b.end <= start || b.start >= end) continue;
                float bx0 = b.x;
                float bx1 = b.right();
                if (!line.vertical && b.text.length() > 0 && b.end > b.start) {
                    int overlapStart = Math.max(start, b.start);
                    int overlapEnd = Math.min(end, b.end);
                    if (overlapStart > b.start) {
                        bx0 = b.x + b.w * (overlapStart - b.start) / (float) b.text.length();
                    }
                    if (overlapEnd < b.end) {
                        bx1 = b.x + b.w * (overlapEnd - b.start) / (float) b.text.length();
                    }
                }
                if (bx0 < minX) minX = bx0;
                if (bx1 > maxX) maxX = bx1;
                if (b.y < minY) minY = b.y;
                if (b.bottom() > maxY) maxY = b.bottom();
            }
            if (maxX <= minX || maxY <= minY) continue;
            if (line.vertical) {
                minX = line.left;
                maxX = line.right;
            } else {
                minY = line.top;
                maxY = line.bottom;
            }
            out.add(new RectF(minX, minY, maxX, maxY));
        }
    }

    public String substring(int start, int end) {
        start = Math.max(0, Math.min(text.length(), start));
        end = Math.max(0, Math.min(text.length(), end));
        if (end <= start) return "";
        return text.substring(start, end);
    }
}
