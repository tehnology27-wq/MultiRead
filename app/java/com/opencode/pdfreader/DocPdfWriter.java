package com.opencode.pdfreader;

import android.graphics.Bitmap;

import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.font.PDFont;
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font;
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Lays parsed document content out on A4 pages and writes a searchable PDF
 * with embedded Liberation Sans fonts (full Cyrillic coverage).
 */
final class DocPdfWriter {
    private static final float PAGE_WIDTH = PDRectangle.A4.getWidth();
    private static final float PAGE_HEIGHT = PDRectangle.A4.getHeight();
    private static final float MARGIN_LEFT = 56f;
    private static final float MARGIN_TOP = 62f;
    private static final float MARGIN_BOTTOM = 60f;
    private float curContentW = PAGE_WIDTH - MARGIN_LEFT * 2f;
    private float curContentH = PAGE_HEIGHT - MARGIN_TOP - MARGIN_BOTTOM;
    private float curPageH = PAGE_HEIGHT;
    private boolean landscape;
    private PDPage curPage;
    private static final float DEFAULT_SIZE = 11f;

    private final PDDocument doc;
    private final FontSource fonts;
    private PDFont regular;
    private PDFont bold;
    private PDFont italic;
    private PDFont boldItalic;

    private PDPageContentStream cs;
    private float y;
    private boolean atPageTop;
    private boolean noPaginate;
    private boolean stripMode;
    private float sheetPageW;
    private float sheetPageH = 1600f;
    private String pendingSheetName;
    private final java.util.List<DocumentConverter.SheetMark> sheetMarks =
            new java.util.ArrayList<>();
    private final java.util.IdentityHashMap<Bitmap, Integer> imageUses =
            new java.util.IdentityHashMap<>();

    java.util.List<DocumentConverter.SheetMark> getSheetMarks() {
        return sheetMarks;
    }

    DocPdfWriter(PDDocument doc, FontSource fonts) {
        this.doc = doc;
        this.fonts = fonts;
    }

    void write(DocContent content, String title) throws IOException {
        if (title != null && !title.trim().isEmpty()) {
            doc.getDocumentInformation().setTitle(title);
        }
        doc.getDocumentInformation().setCreator("Читалка");
        for (Object block : content.blocks) {
            if (block instanceof DocContent.Block) {
                for (DocContent.Run run : ((DocContent.Block) block).runs) {
                    if (run.image != null) {
                        Integer n = imageUses.get(run.image);
                        imageUses.put(run.image, n == null ? 1 : n + 1);
                    }
                }
            }
        }
        newPage();
        for (int bi = 0; bi < content.blocks.size(); bi++) {
            Object block = content.blocks.get(bi);
            if (block instanceof DocContent.Table) {
                DocContent.Table table = (DocContent.Table) block;
                if (table.sheetTable) {
                    pendingSheetName = table.sheetName != null
                            ? table.sheetName : "Sheet";
                }
                drawTable(table);
            } else if (block instanceof DocContent.Block) {
                DocContent.Block textBlock = (DocContent.Block) block;
                // Sheet-name headings are represented by the sheet marks
                // themselves when the next block is a spreadsheet table.
                if (textBlock.heading == 2 && bi + 1 < content.blocks.size()
                        && content.blocks.get(bi + 1) instanceof DocContent.Table
                        && ((DocContent.Table) content.blocks.get(bi + 1)).sheetTable) {
                    continue;
                }
                drawBlock(textBlock);
            }
        }
        closePage();
        for (Bitmap bitmap : imageUses.keySet()) {
            if (!bitmap.isRecycled()) bitmap.recycle();
        }
        imageUses.clear();
    }

    /** Streams pre-rendered page images (DjVu) into the PDF one by one. */
    void writeImages(java.util.Iterator<Bitmap> images, String title)
            throws IOException {
        writeImages(images, title, null, 0);
    }

    void writeImages(java.util.Iterator<Bitmap> images, String title,
                     DocumentConverter.ProgressCallback progress, int total)
            throws IOException {
        if (title != null && !title.trim().isEmpty()) {
            doc.getDocumentInformation().setTitle(title);
        }
        doc.getDocumentInformation().setCreator("Читалка");
        newPage();
        int done = 0;
        try {
            while (images.hasNext()) {
                if (progress != null && progress.isCancelled()) {
                    throw new DocumentConverter.ConversionCancelledException();
                }
                Bitmap bmp = images.next();
                if (bmp == null) continue;
                imageUses.put(bmp, 1);
                DocContent.Block block = new DocContent.Block();
                DocContent.Run run = block.addRun();
                run.image = bmp;
                run.jpeg = true;
                run.imageWidth = 700f;
                run.imageHeight = 700f * bmp.getHeight()
                        / Math.max(1, bmp.getWidth());
                drawBlock(block);
                done++;
                if (progress != null) progress.onProgress(done, total);
            }
        } finally {
            if (images instanceof AutoCloseable) {
                try {
                    ((AutoCloseable) images).close();
                } catch (Exception ignored) {
                }
            }
            for (Bitmap bitmap : imageUses.keySet()) {
                if (!bitmap.isRecycled()) bitmap.recycle();
            }
            imageUses.clear();
        }
        closePage();
    }

    // ------------------------------------------------------------------ text

    private void drawBlock(DocContent.Block block) throws IOException {
        float baseSize = baseSize(block);
        float before = block.spaceBefore >= 0 ? block.spaceBefore
                : (block.heading > 0 ? 13f : 0f);
        float after = block.spaceAfter >= 0 ? block.spaceAfter
                : (block.heading > 0 ? 7f : 5f);
        if (!atPageTop && before > 0) y -= before;

        List<DocContent.Run> text = new ArrayList<>();
        boolean drew = false;
        boolean markerUsed = false;
        for (DocContent.Run run : block.runs) {
            if (run.image != null) {
                if (!text.isEmpty()) {
                    layoutText(block, text, !markerUsed);
                    markerUsed = true;
                    text.clear();
                    drew = true;
                }
                drawImage(run);
                drew = true;
            } else {
                text.add(run);
            }
        }
        if (!text.isEmpty()) {
            layoutText(block, text, !markerUsed);
            drew = true;
        }
        if (!drew) {
            float lineHeight = baseSize * 1.3f * lineSpacing(block);
            ensure(lineHeight);
            y -= lineHeight;
            atPageTop = false;
        }
        if (after > 0) y -= after;
    }

    private void layoutText(DocContent.Block block, List<DocContent.Run> runs, boolean withMarker)
            throws IOException {
        if (block.preformatted) {
            layoutPreformatted(block, runs);
            return;
        }
        List<Atom> atoms = tokenize(runs);
        float baseSize = baseSize(block);
        float indent = Math.max(0f, block.indent);
        float textOffset = indent;
        float markerWidth = 0f;
        boolean marker = withMarker && block.marker != null && !block.marker.isEmpty();
        if (marker) {
            markerWidth = measure(block.marker + " ", font(false, false, block), baseSize) + 3f;
            textOffset = indent + markerWidth;
        }
        float firstOffset = marker ? textOffset : indent + block.firstLine;
        if (firstOffset < 0f) firstOffset = 0f;
        if (textOffset < 0f) textOffset = 0f;
        if (textOffset > curContentW - 24f) textOffset = Math.max(0f, curContentW - 24f);
        if (firstOffset > curContentW - 24f) firstOffset = textOffset;

        boolean firstLine = true;
        List<Placed> line = new ArrayList<>();
        float lineWidth = 0f;
        boolean[] markerDrawn = {false};

        for (int index = 0; index < atoms.size(); index++) {
            Atom atom = atoms.get(index);
            if (atom.lineBreak) {
                if (!line.isEmpty()) {
                    flushLine(block, line, lineWidth, firstLine, firstOffset, textOffset,
                            marker, indent, baseSize, markerDrawn);
                    line = new ArrayList<>();
                    lineWidth = 0f;
                    firstLine = false;
                } else {
                    float empty = baseSize * 1.3f * lineSpacing(block);
                    ensure(empty);
                    y -= empty;
                    atPageTop = false;
                    firstLine = false;
                }
                continue;
            }

            PDFont font = font(atom.run, block);
            float size = runSize(block, atom.run);
            String word = safeText(font, atom.text);
            if (word.isEmpty()) continue;
            float spaceWidth = (atom.spaceBefore && !line.isEmpty())
                    ? measure(" ", font, size) : 0f;
            float wordWidth = measure(word, font, size);
            float limit = firstLine ? curContentW - firstOffset : curContentW - textOffset;

            if (!line.isEmpty() && spaceWidth + wordWidth > limit - lineWidth) {
                flushLine(block, line, lineWidth, firstLine, firstOffset, textOffset,
                        marker, indent, baseSize, markerDrawn);
                line = new ArrayList<>();
                lineWidth = 0f;
                firstLine = false;
                spaceWidth = 0f;
                limit = curContentW - textOffset;
            }

            // Break words which do not fit a whole line (URLs, long identifiers).
            while (wordWidth > limit && word.length() > 1) {
                int fit = charsFitting(word, font, size, limit);
                if (fit <= 0) fit = 1;
                if (fit < word.length() && Character.isHighSurrogate(word.charAt(fit - 1))) {
                    fit--;
                    if (fit <= 0) fit = 1;
                }
                String part = word.substring(0, fit);
                line.add(new Placed(part, atom.run, false, 0f, measure(part, font, size)));
                lineWidth += measure(part, font, size);
                flushLine(block, line, lineWidth, firstLine, firstOffset, textOffset,
                        marker, indent, baseSize, markerDrawn);
                line = new ArrayList<>();
                lineWidth = 0f;
                firstLine = false;
                word = word.substring(fit);
                wordWidth = measure(word, font, size);
                limit = curContentW - textOffset;
            }

            line.add(new Placed(word, atom.run, spaceWidth > 0f, spaceWidth, wordWidth));
            lineWidth += spaceWidth + wordWidth;
        }

        if (!line.isEmpty()) {
            flushLine(block, line, lineWidth, firstLine, firstOffset, textOffset,
                    marker, indent, baseSize, markerDrawn);
        }
    }

    private void flushLine(DocContent.Block block, List<Placed> line, float lineWidth,
                           boolean firstLine, float firstOffset, float textOffset,
                           boolean marker, float indent, float baseSize,
                           boolean[] markerDrawn) throws IOException {
        if (line.isEmpty()) return;
        float maxSize = baseSize;
        for (Placed placed : line) {
            maxSize = Math.max(maxSize, runSize(block, placed.run));
        }
        float lineHeight = maxSize * 1.3f * lineSpacing(block);
        ensure(lineHeight);

        float startX = MARGIN_LEFT + (firstLine ? firstOffset : textOffset);
        float limit = curContentW - (firstLine ? firstOffset : textOffset);
        if (block.align == DocContent.ALIGN_CENTER) {
            startX += Math.max(0f, (limit - lineWidth) / 2f);
        } else if (block.align == DocContent.ALIGN_RIGHT) {
            startX += Math.max(0f, limit - lineWidth);
        }
        float baseline = y - maxSize * 0.86f;

        if (marker && !markerDrawn[0]) {
            drawTextLine(MARGIN_LEFT + indent, baseline,
                    font(false, false, block), baseSize, block.marker);
            markerDrawn[0] = true;
        }

        float x = startX;
        for (Placed placed : line) {
            PDFont font = font(placed.run, block);
            float size = runSize(block, placed.run);
            String shown = placed.space ? " " + placed.text : placed.text;
            float shift = 0f;
            if (placed.run.superscript) shift = size * 0.32f;
            else if (placed.run.subscript) shift = -size * 0.18f;
            drawText(x, baseline + shift, font, size, shown);
            float advance = placed.width + (placed.space ? placed.spaceWidth : 0f);
            if (placed.run.underline) {
                drawRule(x, baseline - size * 0.13f, x + advance, true);
            }
            if (placed.run.strike) {
                drawRule(x, baseline + size * 0.28f, x + advance, true);
            }
            x += advance;
        }
        y -= lineHeight;
        atPageTop = false;
    }

    private void layoutPreformatted(DocContent.Block block, List<DocContent.Run> runs)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        float size = DEFAULT_SIZE;
        for (DocContent.Run run : runs) {
            if (run.text != null) sb.append(run.text);
            if (run.size > 0f && run.text != null && !run.text.isEmpty()) size = run.size;
        }
        PDFont font = regular();
        float indent = Math.max(0f, block.indent);
        float limit = curContentW - indent;
        float lineHeight = size * 1.28f * lineSpacing(block);
        String[] lines = sb.toString().replace("\r\n", "\n").replace('\r', '\n')
                .split("\n", -1);
        for (String source : lines) {
            String line = safeText(font, source.replace("\t", "    "));
            if (line.isEmpty()) {
                ensure(lineHeight);
                y -= lineHeight;
                atPageTop = false;
                continue;
            }
            while (true) {
                float width = measure(line, font, size);
                if (width <= limit || line.length() == 1) {
                    drawPlainLine(MARGIN_LEFT + indent, line, font, size, lineHeight);
                    break;
                }
                int fit = charsFitting(line, font, size, limit);
                if (fit <= 0) fit = 1;
                if (fit < line.length() && Character.isHighSurrogate(line.charAt(fit - 1))) {
                    fit--;
                    if (fit <= 0) fit = 1;
                }
                drawPlainLine(MARGIN_LEFT + indent, line.substring(0, fit), font, size,
                        lineHeight);
                line = line.substring(fit);
            }
        }
    }

    private void drawPlainLine(float x, String text, PDFont font, float size,
                               float lineHeight) throws IOException {
        ensure(lineHeight);
        drawText(x, y - size * 0.86f, font, size, text);
        y -= lineHeight;
        atPageTop = false;
    }

    private void drawTextLine(float x, float baseline, PDFont font, float size, String text)
            throws IOException {
        if (text == null || text.isEmpty()) return;
        drawText(x, baseline, font, size, safeText(font, text));
    }

    private void drawText(float x, float baseline, PDFont font, float size, String text)
            throws IOException {
        if (text == null || text.isEmpty()) return;
        cs.beginText();
        cs.setFont(font, size);
        cs.newLineAtOffset(x, baseline);
        cs.showText(text);
        cs.endText();
    }

    private void drawRule(float x1, float y, float x2, boolean textGray) throws IOException {
        cs.setStrokingColor(0.15f, 0.15f, 0.15f);
        cs.setLineWidth(0.5f);
        cs.moveTo(x1, y);
        cs.lineTo(x2, y);
        cs.stroke();
        cs.setStrokingColor(0.82f, 0.82f, 0.82f);
    }

    // ---------------------------------------------------------------- tables

    private void drawTable(DocContent.Table table) throws IOException {
        if (table.rows.isEmpty()) return;
        int cols = 1;
        for (List<String> row : table.rows) {
            cols = Math.max(cols, row.size());
        }
        if (cols <= 0) return;
        float indent = Math.max(0f, table.indent);
        float pad = 4f;
        float size = 10f;
        float lineHeight = size * 1.28f;
        float[] colWidths = new float[cols];
        float tableWidth = 0f;
        if (table.sheetTable) {
            float[] numericMins = new float[cols];
            naturalColumnWidths(table, cols, size, pad, colWidths, numericMins);
            float totalW = 0f;
            for (float w : colWidths) totalW += w;
            float maxTableW = 2800f - MARGIN_LEFT * 2f;
            if (totalW > maxTableW) {
                float scale = maxTableW / totalW;
                for (int c = 0; c < cols; c++) {
                    colWidths[c] = Math.max(colWidths[c] * scale, numericMins[c]);
                }
                totalW = 0f;
                for (float w : colWidths) totalW += w;
                float hardMax = 14400f - MARGIN_LEFT * 2f;
                if (totalW > hardMax) {
                    float scale2 = hardMax / totalW;
                    for (int c = 0; c < cols; c++) colWidths[c] *= scale2;
                    totalW = hardMax;
                }
            }
            float estH = estimateSheetHeight(table, colWidths, size,
                    lineHeight, pad);
            indent = 0f;
            tableWidth = totalW;
            if (estH + MARGIN_TOP + MARGIN_BOTTOM <= 14400f) {
                // Whole sheet fits one (possibly very large) page.
                newCustomPage(totalW + MARGIN_LEFT * 2f,
                        estH + MARGIN_TOP + MARGIN_BOTTOM);
                noPaginate = true;
            } else {
                // Tall sheet: horizontal strips of natural width, so
                // columns keep their widths (cells stay within a few
                // lines) and the reader pans/zooms inside the sheet.
                sheetPageW = totalW + MARGIN_LEFT * 2f;
                sheetPageH = 1600f;
                stripMode = true;
                newCustomPage(sheetPageW, sheetPageH);
            }
        } else {
            if (cols >= 7 && !landscape) {
                switchToLandscapePage();
            }
            tableWidth = curContentW - indent;
            // Column widths proportional to the longest cell (sqrt-scaled
            // so wide columns do not starve the narrow ones).
            float[] weights = new float[cols];
            float totalWeight = 0f;
            for (int c = 0; c < cols; c++) {
                int maxLen = 1;
                for (List<String> row : table.rows) {
                    if (c < row.size()) {
                        String v = row.get(c);
                        if (v != null && v.length() > maxLen) maxLen = v.length();
                    }
                }
                weights[c] = (float) Math.sqrt(Math.min(maxLen, 60)) + 0.5f;
                totalWeight += weights[c];
            }
            for (int c = 0; c < cols; c++) {
                colWidths[c] = tableWidth * weights[c] / totalWeight;
            }
        }

        for (int r = 0; r < table.rows.size(); r++) {
            List<String> row = table.rows.get(r);
            boolean header = table.header && r == 0;
            PDFont font = header ? bold() : regular();
            List<List<String>> cells = new ArrayList<>();
            int maxLines = 1;
            for (int c = 0; c < cols; c++) {
                String text = c < row.size() ? row.get(c) : "";
                List<String> lines = wrapCell(text, font, size, colWidths[c] - pad * 2f);
                maxLines = Math.max(maxLines, lines.size());
                cells.add(lines);
            }
            float rowHeight = maxLines * lineHeight + pad * 2f;
            if (rowHeight > curContentH) rowHeight = curContentH;
            ensure(rowHeight);
            if (r == 0 && pendingSheetName != null) {
                sheetMarks.add(new DocumentConverter.SheetMark(pendingSheetName,
                        doc.getNumberOfPages() - 1));
                pendingSheetName = null;
            }
            float top = y;
            float bottom = y - rowHeight;
            float left = MARGIN_LEFT + indent;

            if (header) {
                cs.setNonStrokingColor(0.95f, 0.95f, 0.95f);
                cs.addRect(left, bottom, tableWidth, rowHeight);
                cs.fill();
                cs.setNonStrokingColor(0.09f, 0.09f, 0.09f);
            }

            for (int c = 0; c < cols; c++) {
                float tx = left + colX(colWidths, c) + pad;
                float baseline = top - pad - size * 0.86f;
                for (String line : cells.get(c)) {
                    if (baseline < bottom + 1f) break;
                    drawText(tx, baseline, font, size, line);
                    baseline -= lineHeight;
                }
            }

            cs.setStrokingColor(0.8f, 0.8f, 0.8f);
            cs.setLineWidth(0.5f);
            cs.addRect(left, bottom, tableWidth, rowHeight);
            cs.stroke();
            for (int c = 1; c < cols; c++) {
                float x = left + colX(colWidths, c);
                cs.moveTo(x, bottom);
                cs.lineTo(x, top);
                cs.stroke();
            }
            y = bottom;
            atPageTop = false;
        }
        noPaginate = false;
        stripMode = false;
        landscape = false;
    }

    private void switchToLandscapePage() throws IOException {
        landscape = true;
        if (atPageTop && curPage != null) {
            closePage();
            try {
                doc.removePage(curPage);
            } catch (Throwable ignored) {
            }
            newPage();
        } else {
            newPage();
        }
    }

    private void naturalColumnWidths(DocContent.Table table, int cols, float size,
                                     float pad, float[] out, float[] numericMins)
            throws IOException {
        PDFont font = regular();
        for (int c = 0; c < cols; c++) {
            float maxLineW = 0f;
            float maxNumericW = 0f;
            for (List<String> row : table.rows) {
                if (c >= row.size()) continue;
                String v = row.get(c);
                if (v == null || v.isEmpty()) continue;
                String trimmed = v.trim();
                for (String line : v.split("\n", -1)) {
                    float w = measure(line, font, size);
                    if (w > maxLineW) maxLineW = w;
                }
                if (trimmed.length() <= 14 && isNumericCell(trimmed)) {
                    float w = measure(trimmed, font, size);
                    if (w > maxNumericW) maxNumericW = w;
                } else if (trimmed.length() <= 10 && trimmed.indexOf(' ') < 0
                        && trimmed.indexOf('\n') < 0 && !trimmed.isEmpty()) {
                    // Short codes/identifiers (P0022, A3, 0x05) stay on
                    // one line too.
                    float w = measure(trimmed, font, size);
                    if (w > maxNumericW) maxNumericW = w;
                }
            }
            // Target roughly 3 lines for the longest cell (never more
            // than 6), while numeric cells always fit on one line.
            float usable = Math.max(maxNumericW, maxLineW / 3f);
            float colW = Math.max(48f, Math.min(520f, usable + pad * 2f));
            out[c] = colW;
            numericMins[c] = Math.min(520f, maxNumericW + pad * 2f);
        }
    }

    private static boolean isNumericCell(String t) {
        int start = t.startsWith("-") || t.startsWith("+") ? 1 : 0;
        boolean digit = false;
        for (int i = start; i < t.length(); i++) {
            char ch = t.charAt(i);
            if (Character.isDigit(ch)) {
                digit = true;
            } else if (ch != '.' && ch != ',' && ch != ' ') {
                return false;
            }
        }
        return digit;
    }

    private float estimateSheetHeight(DocContent.Table table, float[] colWidths,
                                      float size, float lineHeight, float pad)
            throws IOException {
        float total = 0f;
        for (int r = 0; r < table.rows.size(); r++) {
            boolean header = table.header && r == 0;
            PDFont font = header ? bold() : regular();
            List<String> row = table.rows.get(r);
            int maxLines = 1;
            for (int c = 0; c < colWidths.length; c++) {
                String text = c < row.size() ? row.get(c) : "";
                int lines = wrapCell(text, font, size,
                        colWidths[c] - pad * 2f).size();
                if (lines > maxLines) maxLines = lines;
            }
            total += maxLines * lineHeight + pad * 2f;
            if (total > 14400f) return total;
        }
        return total;
    }

    private void newCustomPage(float pw, float ph) throws IOException {
        if (atPageTop && curPage != null) {
            closePage();
            try {
                doc.removePage(curPage);
            } catch (Throwable ignored) {
            }
            curPage = null;
        }
        closePage();
        curContentW = pw - MARGIN_LEFT * 2f;
        curContentH = ph - MARGIN_TOP - MARGIN_BOTTOM;
        curPageH = ph;
        curPage = new PDPage(new PDRectangle(pw, ph));
        doc.addPage(curPage);
        cs = new PDPageContentStream(doc, curPage);
        cs.setNonStrokingColor(0.09f, 0.09f, 0.09f);
        cs.setStrokingColor(0.82f, 0.82f, 0.82f);
        y = ph - MARGIN_TOP;
        atPageTop = true;
        landscape = false;
    }

    private static float colX(float[] colWidths, int col) {
        float x = 0f;
        for (int i = 0; i < col; i++) x += colWidths[i];
        return x;
    }

    private List<String> wrapCell(String text, PDFont font, float size, float width)
            throws IOException {
        List<String> out = new ArrayList<>();
        if (text == null) text = "";
        String[] paragraphs = text.replace("\r\n", "\n").replace('\r', '\n')
                .split("\n", -1);
        for (String paragraph : paragraphs) {
            paragraph = paragraph.replace('\t', ' ').trim();
            if (paragraph.isEmpty()) {
                out.add("");
                continue;
            }
            String[] words = paragraph.split("\\s+");
            StringBuilder line = new StringBuilder();
            for (String raw : words) {
                String word = safeText(font, raw);
                if (word.isEmpty()) continue;
                String candidate = line.length() == 0 ? word : line + " " + word;
                if (measure(candidate, font, size) <= width) {
                    line.setLength(0);
                    line.append(candidate);
                } else {
                    if (line.length() > 0) out.add(line.toString());
                    line.setLength(0);
                    // split overlong word
                    while (measure(word, font, size) > width && word.length() > 1) {
                        int fit = charsFitting(word, font, size, width);
                        if (fit <= 0) fit = 1;
                        out.add(word.substring(0, fit));
                        word = word.substring(fit);
                    }
                    line.append(word);
                }
            }
            if (line.length() > 0) out.add(line.toString());
            else if (paragraph.isEmpty()) out.add("");
        }
        if (out.isEmpty()) out.add("");
        return out;
    }

    // ---------------------------------------------------------------- images

    private void drawImage(DocContent.Run run) throws IOException {
        Bitmap bitmap = run.image;
        if (bitmap == null) return;
        try {
            drawImageBitmap(run, bitmap);
        } finally {
            releaseImage(bitmap);
        }
    }

    private void releaseImage(Bitmap bitmap) {
        Integer n = imageUses.get(bitmap);
        if (n == null) return;
        if (n <= 1) {
            imageUses.remove(bitmap);
            if (!bitmap.isRecycled()) bitmap.recycle();
        } else {
            imageUses.put(bitmap, n - 1);
        }
    }

    private void drawImageBitmap(DocContent.Run run, Bitmap bitmap) throws IOException {
        if (bitmap.isRecycled()) return;
        float width = run.imageWidth > 0 ? run.imageWidth : bitmap.getWidth() * 72f / 96f;
        float height = run.imageHeight > 0 ? run.imageHeight : bitmap.getHeight() * 72f / 96f;
        if (width <= 0f || height <= 0f) {
            width = Math.max(1, bitmap.getWidth());
            height = Math.max(1, bitmap.getHeight());
        }
        // Wide schemes are far more legible on a landscape page than
        // squeezed into portrait width: switch orientation for them.
        boolean switchedToLandscape = false;
        // Only large wide pictures (schematics, screenshots) switch the page
        // to landscape; small inline icons/buttons must not rotate the page.
        if (!landscape && width >= 320f && height >= 100f && height > 0
                && width / height > 1.25f) {
            landscape = true;
            switchedToLandscape = true;
            if (atPageTop && curPage != null) {
                closePage();
                try {
                    doc.removePage(curPage);
                } catch (Throwable ignored) {
                }
                newPage();
            } else {
                newPage();
            }
        }
        if (width > curContentW) {
            height = height * curContentW / width;
            width = curContentW;
        }
        if (height > curContentH) {
            width = width * curContentH / height;
            height = curContentH;
        }
        if (height > y - MARGIN_BOTTOM && !atPageTop) newPage();
        ensure(height + 6f);
        PDImageXObject image;
        if (run.jpeg) {
            try {
                java.io.ByteArrayOutputStream baos =
                        new java.io.ByteArrayOutputStream();
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 75, baos)) {
                    throw new IOException("JPEG encode failed");
                }
                image = com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
                        .createFromStream(doc,
                                new java.io.ByteArrayInputStream(baos.toByteArray()));
            } catch (Throwable t) {
                image = LosslessFactory.createFromImage(doc, bitmap);
            }
        } else {
            image = LosslessFactory.createFromImage(doc, bitmap);
        }
        cs.drawImage(image, MARGIN_LEFT, y - height, width, height);
        y -= height + 6f;
        atPageTop = false;
        landscape = false;
    }

    // ------------------------------------------------------------- utilities

    private void newPage() throws IOException {
        closePage();
        float pw = landscape ? PAGE_HEIGHT : PAGE_WIDTH;
        float ph = landscape ? PAGE_WIDTH : PAGE_HEIGHT;
        curContentW = pw - MARGIN_LEFT * 2f;
        curContentH = ph - MARGIN_TOP - MARGIN_BOTTOM;
        curPageH = ph;
        curPage = new PDPage(new PDRectangle(pw, ph));
        doc.addPage(curPage);
        cs = new PDPageContentStream(doc, curPage);
        cs.setNonStrokingColor(0.09f, 0.09f, 0.09f);
        cs.setStrokingColor(0.82f, 0.82f, 0.82f);
        y = ph - MARGIN_TOP;
        atPageTop = true;
    }

    private void closePage() throws IOException {
        if (cs != null) {
            cs.close();
            cs = null;
        }
    }

    private void ensure(float height) throws IOException {
        if (noPaginate) return;
        if (height > curContentH) height = curContentH;
        if (y - height < MARGIN_BOTTOM) {
            if (stripMode) {
                newCustomPage(sheetPageW, sheetPageH);
            } else {
                newPage();
            }
        }
    }

    private float baseSize(DocContent.Block block) {
        if (block.heading <= 0) return DEFAULT_SIZE;
        switch (block.heading) {
            case 1:
                return 20f;
            case 2:
                return 17f;
            case 3:
                return 15f;
            case 4:
                return 13f;
            case 5:
                return 12f;
            default:
                return 11f;
        }
    }

    private float runSize(DocContent.Block block, DocContent.Run run) {
        return run.size > 0f ? run.size : baseSize(block);
    }

    private float lineSpacing(DocContent.Block block) {
        return block.lineSpacing > 0f ? block.lineSpacing : 1f;
    }

    private PDFont font(boolean isBold, boolean isItalic, DocContent.Block block)
            throws IOException {
        return font(isBold, isItalic);
    }

    private PDFont font(DocContent.Run run, DocContent.Block block) throws IOException {
        boolean isBold = run.bold || block.heading > 0;
        return font(isBold, run.italic);
    }

    private PDFont font(boolean isBold, boolean isItalic) throws IOException {
        if (isBold && isItalic) {
            if (boldItalic == null) boldItalic = load("LiberationSans-BoldItalic.ttf");
            return boldItalic;
        }
        if (isBold) {
            if (bold == null) bold = load("LiberationSans-Bold.ttf");
            return bold;
        }
        if (isItalic) {
            if (italic == null) italic = load("LiberationSans-Italic.ttf");
            return italic;
        }
        return regular();
    }

    private PDFont bold() throws IOException {
        if (bold == null) bold = load("LiberationSans-Bold.ttf");
        return bold;
    }

    private PDFont regular() throws IOException {
        if (regular == null) regular = load("LiberationSans-Regular.ttf");
        return regular;
    }

    private PDFont load(String name) throws IOException {
        InputStream in = fonts.open(name);
        if (in == null) throw new IOException("Missing font " + name);
        try {
            return PDType0Font.load(doc, in, true);
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    private float measure(String text, PDFont font, float size) {
        if (text == null || text.isEmpty()) return 0f;
        try {
            return font.getStringWidth(text) / 1000f * size;
        } catch (Throwable t) {
            return text.length() * size * 0.5f;
        }
    }

    private int charsFitting(String text, PDFont font, float size, float width) {
        float total = 0f;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            int count = Character.charCount(cp);
            String ch = text.substring(i, i + count);
            float w = measure(ch, font, size);
            if (total + w > width) return i;
            total += w;
            i += count;
        }
        return text.length();
    }

    private String safeText(PDFont font, String text) {
        if (text == null || text.isEmpty()) return "";
        boolean clean = true;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (cp == 0x200B || cp == 0x200C || cp == 0x200D || cp == 0xFEFF) {
                clean = false;
                break;
            }
            if (cp < 0x20 && cp != '\t' && cp != '\n' && cp != '\r') {
                clean = false;
                break;
            }
            if (!supports(font, cp)) {
                clean = false;
                break;
            }
            i += Character.charCount(cp);
        }
        if (clean) return text;
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            if (cp == 0x200B || cp == 0x200C || cp == 0x200D || cp == 0xFEFF) {
                i += Character.charCount(cp);
                continue;
            }
            if (cp < 0x20 && cp != '\t' && cp != '\n' && cp != '\r') {
                i += Character.charCount(cp);
                continue;
            }
            if (supports(font, cp)) {
                sb.appendCodePoint(cp);
            } else {
                sb.append('?');
            }
            i += Character.charCount(cp);
        }
        return sb.toString();
    }

    private boolean supports(PDFont font, int codePoint) {
        try {
            font.getStringWidth(new String(Character.toChars(codePoint)));
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------- tokenizer

    private static final class Atom {
        String text;
        DocContent.Run run;
        boolean spaceBefore;
        boolean lineBreak;
    }

    private static final class Placed {
        String text;
        DocContent.Run run;
        boolean space;
        float spaceWidth;
        float width;

        Placed(String text, DocContent.Run run, boolean space, float spaceWidth, float width) {
            this.text = text;
            this.run = run;
            this.space = space;
            this.spaceWidth = spaceWidth;
            this.width = width;
        }
    }

    private static List<Atom> tokenize(List<DocContent.Run> runs) {
        List<Atom> atoms = new ArrayList<>();
        boolean pendingSpace = false;
        for (DocContent.Run run : runs) {
            if (run.text == null) continue;
            String text = run.text;
            int i = 0;
            while (i < text.length()) {
                char c = text.charAt(i);
                if (c == '\n' || c == '\r') {
                    Atom atom = new Atom();
                    atom.run = run;
                    atom.lineBreak = true;
                    atoms.add(atom);
                    pendingSpace = false;
                    i++;
                } else if (c == ' ' || c == '\t' || c == '\u00A0') {
                    pendingSpace = true;
                    i++;
                } else if (c < 0x20) {
                    i++;
                } else {
                    int start = i;
                    while (i < text.length()) {
                        char n = text.charAt(i);
                        if (n == ' ' || n == '\t' || n == '\n' || n == '\r'
                                || n == '\u00A0' || n < 0x20) break;
                        i++;
                    }
                    Atom atom = new Atom();
                    atom.text = text.substring(start, i);
                    atom.run = run;
                    atom.spaceBefore = pendingSpace;
                    atoms.add(atom);
                    pendingSpace = false;
                }
            }
        }
        return atoms;
    }
}
