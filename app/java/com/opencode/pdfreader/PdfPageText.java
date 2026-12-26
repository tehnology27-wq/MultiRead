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
 * with {@code /Rotate 90}, {@code 180} and {@code 270}. Text lines are grouped
 * in display space by each glyph's display direction, which keeps the logical
 * reading order on rotated pages as well.</p>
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
        final float x;
        final float y;
        final float w;
        final float h;
        /** Display direction is horizontal (advance along display X). */
        final boolean horiz;
        /** Display advance goes toward decreasing X (horizontal) or Y (vertical). */
        final boolean reversed;
        /** Cross-axis center in display points: Y for horizontal, X for vertical. */
        final float baselineCoord;
        /** Start edge along the reading direction (negated when reversed). */
        final float alongCoord;
        /** Box size across the advance direction. */
        final float crossSize;

        Glyph(String text, float x, float y, float w, float h, boolean horiz,
              boolean reversed, float baselineCoord, float alongCoord, float crossSize) {
            this.text = text;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
            this.horiz = horiz;
            this.reversed = reversed;
            this.baselineCoord = baselineCoord;
            this.alongCoord = alongCoord;
            this.crossSize = crossSize;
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

        float gw = Math.max(0f, dx1 - dx0);
        float gh = Math.max(0f, dy1 - dy0);
        // Display direction: rotate the unrotated direction vector
        // (cos/sin of the text direction, y-up) by the page rotation
        // (clockwise) into display coordinates (y-down).
        double rad = Math.toRadians(tp.getDir());
        double vx = Math.cos(rad);
        double vy = Math.sin(rad);
        double dvx;
        double dvy;
        switch (pageRotation) {
            case 90:
                dvx = vy;
                dvy = vx;
                break;
            case 180:
                dvx = -vx;
                dvy = vy;
                break;
            case 270:
                dvx = -vy;
                dvy = -vx;
                break;
            default:
                dvx = vx;
                dvy = -vy;
                break;
        }
        boolean horiz = Math.abs(dvx) >= Math.abs(dvy);
        boolean reversed = horiz ? dvx < 0 : dvy < 0;
        float baselineCoord = horiz ? dy0 + gh / 2f : dx0 + gw / 2f;
        float alongCoord = horiz ? (reversed ? -(dx0 + gw) : dx0)
                : (reversed ? -(dy0 + gh) : dy0);
        float crossSize = horiz ? gh : gw;
        return new Glyph(tp.getUnicode(), dx0, dy0, gw, gh, horiz, reversed,
                baselineCoord, alongCoord, crossSize);
    }

    private static Built buildPage(List<List<TextPosition>> articles, int pageRotation,
                                   float cropW, float cropH) {
        List<Line> allLines = new ArrayList<>();

        if (articles != null) {
            for (List<TextPosition> article : articles) {
                if (article == null || article.isEmpty()) continue;
                List<Glyph> glyphs = new ArrayList<>();
                for (TextPosition tp : article) {
                    String u = tp.getUnicode();
                    if (u == null || u.isEmpty()) continue;
                    glyphs.add(glyphOf(tp, pageRotation, cropW, cropH));
                }
                // Group in DISPLAY space: sort by orientation (horizontal
                // lines first), then by cross-axis position (display Y for
                // horizontal text, display X for vertical text), then
                // along the reading direction. Grouping in unrotated
                // space instead glues glyphs from different visual lines
                // together on rotated pages (e.g. /Rotate 90 with
                // direction-90 text), producing page-long bogus lines.
                Collections.sort(glyphs, new Comparator<Glyph>() {
                    @Override
                    public int compare(Glyph a, Glyph b) {
                        if (a.horiz != b.horiz) return a.horiz ? -1 : 1;
                        int c = Float.compare(a.baselineCoord, b.baselineCoord);
                        if (c != 0) return c;
                        return Float.compare(a.alongCoord, b.alongCoord);
                    }
                });

                Line current = null;
                float refBaseline = 0f;
                float refCross = 0f;
                float prevAlongEnd = 0f;
                for (Glyph g : glyphs) {
                    float alongSize = g.horiz ? g.w : g.h;
                    boolean sameLine = false;
                    if (current != null && current.vertical == !g.horiz) {
                        float cross = Math.min(refCross, g.crossSize);
                        float tol = Math.max(1.2f, cross * 0.55f);
                        sameLine = Math.abs(g.baselineCoord - refBaseline) <= tol;
                        if (sameLine) {
                            // A huge gap along the line means a new label
                            // or table cell starts here; gluing distant
                            // fragments into one line would invent words
                            // (and search matches) that are not adjacent
                            // in the document.
                            float gap = g.alongCoord - prevAlongEnd;
                            float splitAt = Math.min(100f, Math.max(24f,
                                    6f * Math.max(refCross, g.crossSize)));
                            if (gap > splitAt) sameLine = false;
                        }
                    }
                    if (!sameLine) {
                        if (current != null && !current.boxes.isEmpty()) {
                            allLines.add(current);
                        }
                        current = new Line();
                        current.vertical = !g.horiz;
                        current.reversed = g.reversed;
                        refBaseline = g.baselineCoord;
                        refCross = g.crossSize;
                    }
                    prevAlongEnd = g.alongCoord + alongSize;
                    String t = g.text.replace('\r', ' ').replace('\n', ' ');
                    if (t.isEmpty()) continue;
                    Box b = new Box();
                    b.text = t;
                    b.x = g.x;
                    b.y = g.y;
                    b.w = g.w;
                    b.h = g.h;
                    current.boxes.add(b);
                    current.updateBounds(b);
                }
                if (current != null && !current.boxes.isEmpty()) allLines.add(current);
            }
        }

        // Boxes inside a line arrive ordered by baseline, which can
        // interleave glyphs from distant labels sharing a baseline
        // band. Re-sort each line along the reading direction and cut
        // it at large gaps, so distant fragments become separate lines
        // in reading order (and do not invent adjacencies between them).
        List<Line> ordered = new ArrayList<>();
        for (Line line : allLines) {
            Collections.sort(line.boxes, new Comparator<Box>() {
                @Override
                public int compare(Box a, Box b) {
                    return Float.compare(alongStart(line, a), alongStart(line, b));
                }
            });
            Line cur = null;
            float prevEnd = 0f;
            float prevCross = 0f;
            for (Box b : line.boxes) {
                float aStart = alongStart(line, b);
                float aSize = line.vertical ? b.h : b.w;
                float cross = line.vertical ? b.w : b.h;
                boolean split = false;
                if (cur != null) {
                    float gap = aStart - prevEnd;
                    float splitAt = Math.min(100f, Math.max(24f,
                            6f * Math.max(prevCross, cross)));
                    split = gap > splitAt;
                }
                if (split || cur == null) {
                    if (cur != null && !cur.boxes.isEmpty()) ordered.add(cur);
                    cur = new Line();
                    cur.vertical = line.vertical;
                    cur.reversed = line.reversed;
                }
                cur.boxes.add(b);
                cur.updateBounds(b);
                prevEnd = aStart + aSize;
                prevCross = cross;
            }
            if (cur != null && !cur.boxes.isEmpty()) ordered.add(cur);
        }
        allLines = ordered;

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

    private static float alongStart(Line line, Box b) {
        if (!line.vertical) {
            return line.reversed ? -(b.x + b.w) : b.x;
        }
        return line.reversed ? -(b.y + b.h) : b.y;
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
                float minH = line.vertical
                        ? Math.min(prev.w, current.w)
                        : Math.min(prev.h, current.h);
                // Vertical labels in CAD drawings space their glyphs by
                // more than the glyph boxes, so a modest gap there is
                // tracking, not a word space (inserting one would break
                // numbers like "23" into "2 3" and hide the matches).
                float threshold = line.vertical
                        ? Math.max(1.2f, minH)
                        : Math.max(1.2f, minH * 0.18f);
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
            float prevAlongEnd = 0f;
            float prevAlongSize = 0f;
            boolean started = false;
            for (Box b : line.boxes) {
                if (b.end <= start || b.start >= end) continue;
                float bx0 = b.x;
                float bx1 = b.right();
                float by0 = b.y;
                float by1 = b.bottom();
                if (b.text.length() > 0 && b.end > b.start) {
                    int overlapStart = Math.max(start, b.start);
                    int overlapEnd = Math.min(end, b.end);
                    float frac0 = (overlapStart - b.start) / (float) b.text.length();
                    float frac1 = (overlapEnd - b.start) / (float) b.text.length();
                    if (!line.vertical) {
                        if (!line.reversed) {
                            bx0 = b.x + b.w * frac0;
                            bx1 = b.x + b.w * frac1;
                        } else {
                            bx1 = b.right() - b.w * frac0;
                            bx0 = b.right() - b.w * frac1;
                        }
                    } else {
                        if (!line.reversed) {
                            by0 = b.y + b.h * frac0;
                            by1 = b.y + b.h * frac1;
                        } else {
                            by1 = b.bottom() - b.h * frac0;
                            by0 = b.bottom() - b.h * frac1;
                        }
                    }
                }
                // Split the highlight into clusters at large gaps along
                // the reading direction. A line can contain distant
                // labels on the same row; without this the rectangle
                // would stretch across the whole gap between them.
                float alongStart;
                float alongEnd;
                float alongSize;
                if (!line.vertical) {
                    alongSize = bx1 - bx0;
                    alongStart = line.reversed ? -bx1 : bx0;
                    alongEnd = alongStart + alongSize;
                } else {
                    alongSize = by1 - by0;
                    alongStart = line.reversed ? -by1 : by0;
                    alongEnd = alongStart + alongSize;
                }
                boolean splitHere = false;
                if (started) {
                    float gap = alongStart - prevAlongEnd;
                    float splitAt = Math.max(18f,
                            5f * Math.max(prevAlongSize, alongSize));
                    if (gap > splitAt) {
                        splitHere = true;
                        if (maxX > minX && maxY > minY) {
                            out.add(new RectF(minX, minY, maxX, maxY));
                        }
                        minX = Float.MAX_VALUE;
                        maxX = -Float.MAX_VALUE;
                        minY = Float.MAX_VALUE;
                        maxY = -Float.MAX_VALUE;
                    }
                }
                boolean newCluster = !started || splitHere;
                if (bx0 < minX) minX = bx0;
                if (bx1 > maxX) maxX = bx1;
                if (by0 < minY) minY = by0;
                if (by1 > maxY) maxY = by1;
                prevAlongEnd = newCluster ? alongEnd
                        : Math.max(prevAlongEnd, alongEnd);
                prevAlongSize = alongSize;
                started = true;
            }
            // Deliberately no expansion to the whole line bounds here:
            // on pages whose lines were grouped imperfectly that would
            // stretch the highlight across the entire page.
            if (started && maxX > minX && maxY > minY) {
                out.add(new RectF(minX, minY, maxX, maxY));
            }
        }
    }

    public String substring(int start, int end) {
        start = Math.max(0, Math.min(text.length(), start));
        end = Math.max(0, Math.min(text.length(), end));
        if (end <= start) return "";
        return text.substring(start, end);
    }
}
