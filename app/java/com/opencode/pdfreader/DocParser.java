package com.opencode.pdfreader;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Extracts text from Word 97-2003 (.doc) files using the piece table of the
 * WordDocument stream. If the document contains no text, embedded JPEG/PNG
 * pictures are used instead.
 */
final class DocParser {
    private static final int MAX_CHARS = 8_000_000;
    private static final int MAX_IMAGES = 12;

    static DocContent parse(File file) throws IOException {
        OleFile ole = new OleFile(file);
        try {
            byte[] word = ole.read("WordDocument");
            if (word == null || word.length < 0x200) {
                throw new DocumentConverter.UnsupportedFormatException("No Word data");
            }
            int ident = u16(word, 0);
            if (ident != 0xA5EC) {
                throw new DocumentConverter.UnsupportedFormatException(
                        "Only Word 97-2003 documents are supported");
            }
            int flags = u16(word, 0x0A);
            if ((flags & 0x0100) != 0) {
                throw new DocumentConverter.UnsupportedFormatException(
                        "Password protected DOC files are not supported");
            }
            int lid = u16(word, 0x06);
            Charset charset = ansiCharset(lid);
            boolean oneTable = (flags & 0x0200) != 0;
            byte[] table = ole.read(oneTable ? "1Table" : "0Table");
            int ccpText = (int) Math.min(u32(word, 0x4C), MAX_CHARS);
            int fcClx = (int) u32(word, 0x1A2);
            int lcbClx = (int) u32(word, 0x1A6);

            String text = null;
            if (table != null && lcbClx > 0 && fcClx >= 0
                    && (long) fcClx + lcbClx <= table.length) {
                text = extractPieces(word, table, fcClx, lcbClx, ccpText, charset);
            }
            if (text == null) {
                int fcMin = (int) u32(word, 0x18);
                int fcMac = (int) u32(word, 0x1C);
                text = extractPlain(word, fcMin, fcMac, charset);
            }

            DocContent content = toContent(text);
            long textChars = 0;
            for (Object blockObj : content.blocks) {
                if (blockObj instanceof DocContent.Block) {
                    for (DocContent.Run run : ((DocContent.Block) blockObj).runs) {
                        if (run.text != null) textChars += run.text.length();
                    }
                }
            }
            // Image-only documents (typical vector schematics) get every
            // picture; documents with a little text also get their
            // drawings; full-text documents only get large vector
            // drawings, never decorative raster logos.
            boolean includeAll = textChars < 2000;
            int addedPictures = 0;
            byte[] pictures = ole.read("Data");
            if (pictures != null && pictures.length > 0) {
                addedPictures = appendPictures(content, pictures, includeAll);
            }
            if (addedPictures == 0) {
                // Some documents keep their pictures (often OLE-object
                // previews) inline in the WordDocument stream instead
                // of the Data stream.
                appendScannedPictures(content, word, includeAll);
            }
            return content;
        } finally {
            ole.close();
        }
    }

    private static String extractPieces(byte[] word, byte[] table, int fcClx, int lcbClx,
                                        int ccpText, Charset charset) {
        int pos = fcClx;
        int end = fcClx + lcbClx;
        while (pos + 5 <= end) {
            int type = table[pos] & 0xFF;
            if (type == 1) {
                if (pos + 3 > end) return "";
                int cb = u16(table, pos + 1);
                pos += 3 + cb;
            } else if (type == 2) {
                long lcb = u32(table, pos + 1);
                if (lcb <= 0 || pos + 5 + lcb > table.length) return "";
                return readPlcPcd(word, table, pos + 5, (int) lcb, ccpText, charset);
            } else {
                return "";
            }
        }
        return "";
    }

    private static String readPlcPcd(byte[] word, byte[] table, int offset, int length,
                                     int ccpText, Charset charset) {
        int pieces = (length - 4) / 12;
        if (pieces <= 0) return "";
        StringBuilder out = new StringBuilder(Math.min(ccpText, 1 << 20));
        int cpBase = offset;
        int pcdBase = offset + (pieces + 1) * 4;
        int produced = 0;
        for (int i = 0; i < pieces; i++) {
            long cpStart = u32(table, cpBase + i * 4);
            long cpEnd = u32(table, cpBase + (i + 1) * 4);
            if (cpStart >= ccpText) break;
            if (cpEnd > ccpText) cpEnd = ccpText;
            int count = (int) (cpEnd - cpStart);
            if (count <= 0) continue;
            if (produced + count > MAX_CHARS) count = MAX_CHARS - produced;
            if (count <= 0) break;

            int pcd = pcdBase + i * 8;
            if (pcd + 8 > table.length) break;
            long fcField = u32(table, pcd + 2);
            boolean compressed = (fcField & 0x40000000L) != 0;
            long fc = fcField & 0x3FFFFFFFL;
            if (compressed) fc /= 2;

            String piece;
            if (compressed) {
                if (fc < 0 || fc + count > word.length) continue;
                piece = new String(word, (int) fc, count, charset);
            } else {
                long bytes = (long) count * 2;
                if (fc < 0 || fc + bytes > word.length) continue;
                piece = new String(word, (int) fc, (int) bytes,
                        java.nio.charset.StandardCharsets.UTF_16LE);
            }
            out.append(piece);
            produced += count;
        }
        return out.toString();
    }

    private static String extractPlain(byte[] word, int fcMin, int fcMac, Charset charset) {
        if (fcMin < 0 || fcMac <= fcMin || fcMac > word.length) return "";
        int length = Math.min(fcMac - fcMin, MAX_CHARS);
        String text = new String(word, fcMin, length, charset);
        // Word 6/95 stores plain text as 8 bit; UTF-16 text starts with a letter + NUL.
        if (text.length() > 4 && text.charAt(1) == '\u0000' && text.charAt(3) == '\u0000') {
            text = new String(word, fcMin, length & ~1,
                    java.nio.charset.StandardCharsets.UTF_16LE);
        }
        return text;
    }

    private static final class Tok {
        final boolean cell;
        final String text;

        Tok(boolean cell, String text) {
            this.cell = cell;
            this.text = text;
        }
    }

    private static DocContent toContent(String source) {
        if (source == null) return new DocContent();
        // Tokenize into paragraph tokens (\r) and cell-mark tokens (0x07).
        // Inside a table a row is a run of cells each ended by a mark,
        // plus one extra mark terminating the row.
        List<Tok> tokens = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        int fieldState = 0;
        int i = 0;
        int length = source.length();
        while (i < length) {
            char c = source.charAt(i++);
            if (c == 0x13) {
                fieldState = 1;
                continue;
            }
            if (c == 0x14) {
                fieldState = 2;
                continue;
            }
            if (c == 0x15) {
                fieldState = 0;
                continue;
            }
            if (fieldState == 1) continue;
            if (c == '\r' || c == 0x0C) {
                tokens.add(new Tok(false, buf.toString()));
                buf.setLength(0);
                continue;
            }
            if (c == 0x07) {
                tokens.add(new Tok(true, buf.toString()));
                buf.setLength(0);
                continue;
            }
            if (c == 0x0B) {
                buf.append('\n');
                continue;
            }
            if (c == 0x1E) {
                buf.append('-');
                continue;
            }
            if (c == 0x1F) continue;
            if (c == 0x01 || c == 0x02 || c == 0x05 || c == 0x08) continue;
            if (c == 0xA0) c = ' ';
            if (c < 0x20 && c != '\t' && c != '\n') continue;
            buf.append(c);
            if (buf.length() >= MAX_CHARS) break;
        }
        if (buf.length() > 0) tokens.add(new Tok(false, buf.toString()));
        while (!tokens.isEmpty() && !tokens.get(tokens.size() - 1).cell
                && tokens.get(tokens.size() - 1).text.isEmpty()) {
            tokens.remove(tokens.size() - 1);
        }
        return buildFromTokens(tokens);
    }

    /**
     * Builds blocks from paragraph/cell tokens, reconstructing tables:
     * a cell token ends the current cell; a cell token with empty text
     * arriving when the row is already full (or the column count is not
     * known yet) terminates the row.
     */
    private static DocContent buildFromTokens(List<Tok> tokens) {
        DocContent content = new DocContent();
        int n = tokens.size();
        List<String> pendingNormal = new ArrayList<>();
        List<String> cellParas = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        List<List<String>> pendingRows = new ArrayList<>();
        boolean inTable = false;
        int cols = -1;
        int idx = 0;
        while (idx < n) {
            Tok tok = tokens.get(idx);
            if (!tok.cell) {
                if (!inTable) {
                    pendingNormal.add(tok.text);
                    idx++;
                    continue;
                }
                boolean markerSoon = false;
                for (int k = idx + 1; k < Math.min(n, idx + 5); k++) {
                    if (tokens.get(k).cell) {
                        markerSoon = true;
                        break;
                    }
                }
                if (markerSoon) {
                    cellParas.add(tok.text);
                    idx++;
                    continue;
                }
                // Table ended: flush rows, leftover fragments as paragraphs.
                if (!pendingRows.isEmpty()) {
                    emitTableOrParagraphs(content, pendingRows);
                }
                for (String cell : currentRow) emitParagraph(content, cell);
                for (String p : cellParas) emitParagraph(content, p);
                pendingRows.clear();
                currentRow.clear();
                cellParas.clear();
                cols = -1;
                inTable = false;
                continue; // reprocess as normal text
            }
            // Cell-mark token.
            if (!inTable) {
                if (tok.text.isEmpty() && pendingNormal.isEmpty()
                        && cellParas.isEmpty()) {
                    idx++;
                    continue;
                }
                int take = 0;
                for (int k = pendingNormal.size() - 1; k >= 0; k--) {
                    if (pendingNormal.get(k).length() <= 40) take++;
                    else break;
                }
                int emitCount = pendingNormal.size() - take;
                for (int k = 0; k < emitCount; k++) {
                    emitParagraph(content, pendingNormal.get(k));
                }
                cellParas.clear();
                for (int k = emitCount; k < pendingNormal.size(); k++) {
                    cellParas.add(pendingNormal.get(k));
                }
                pendingNormal.clear();
                currentRow.clear();
                pendingRows.clear();
                cols = -1;
                inTable = true;
            }
            if (tok.text.isEmpty() && cellParas.isEmpty() && !currentRow.isEmpty()
                    && (cols < 0 || currentRow.size() >= cols)) {
                if (cols < 0) cols = currentRow.size();
                pendingRows.add(new ArrayList<>(currentRow));
                currentRow.clear();
                idx++;
                continue;
            }
            cellParas.add(tok.text);
            currentRow.add(joinCell(cellParas));
            cellParas.clear();
            if (cols > 0 && currentRow.size() > cols) cols = currentRow.size();
            idx++;
        }
        if (inTable) {
            if (!pendingRows.isEmpty()) {
                if (!currentRow.isEmpty() || !cellParas.isEmpty()) {
                    currentRow.add(joinCell(cellParas));
                    pendingRows.add(new ArrayList<>(currentRow));
                }
                emitTableOrParagraphs(content, pendingRows);
            } else {
                for (String cell : currentRow) emitParagraph(content, cell);
                for (String p : cellParas) emitParagraph(content, p);
            }
        } else {
            for (String p : pendingNormal) emitParagraph(content, p);
        }
        // Do not keep a large run of trailing empty paragraphs.
        while (!content.blocks.isEmpty()) {
            Object last = content.blocks.get(content.blocks.size() - 1);
            if (last instanceof DocContent.Block && ((DocContent.Block) last).isEmpty()) {
                content.blocks.remove(content.blocks.size() - 1);
            } else {
                break;
            }
        }
        return content;
    }

    /**
     * Emits a reconstructed table, unless it looks misparsed (too many
     * columns, e.g. from merged section rows) — then plain paragraphs
     * preserve the text more readably.
     */
    private static void emitTableOrParagraphs(DocContent content,
                                              List<List<String>> rows) {
        int maxCols = 0;
        for (List<String> row : rows) maxCols = Math.max(maxCols, row.size());
        if (maxCols < 2 || maxCols > 10) {
            for (List<String> row : rows) {
                StringBuilder sb = new StringBuilder();
                for (String cell : row) {
                    String cleaned = cleanSegmentText(cell);
                    if (cleaned.isEmpty()) continue;
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(cleaned.replace('\n', ' '));
                }
                emitParagraph(content, sb.toString());
            }
            return;
        }
        emitTable(content, rows);
    }

    private static void emitTable(DocContent content, List<List<String>> rows) {
        DocContent.Table table = new DocContent.Table();
        for (List<String> row : rows) {
            List<String> cells = new ArrayList<>(row.size());
            for (String cell : row) cells.add(cleanSegmentText(cell));
            table.rows.add(cells);
        }
        table.header = looksLikeHeader(table.rows);
        content.blocks.add(table);
    }

    private static boolean looksLikeHeader(List<List<String>> rows) {
        if (rows.isEmpty()) return false;
        boolean anyText = false;
        boolean anyNumeric = false;
        for (String cell : rows.get(0)) {
            String t = cell.trim();
            if (t.isEmpty()) continue;
            try {
                Double.parseDouble(t.replace(",", "."));
                anyNumeric = true;
            } catch (RuntimeException e) {
                anyText = true;
            }
        }
        return anyText && !anyNumeric;
    }

    private static String joinCell(List<String> paras) {
        int from = 0;
        int to = paras.size();
        while (from < to && paras.get(from).trim().isEmpty()) from++;
        while (to > from && paras.get(to - 1).trim().isEmpty()) to--;
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < to; i++) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(cleanSegmentText(paras.get(i)));
        }
        return sb.toString().trim();
    }

    private static String cleanSegmentText(String text) {
        String cleaned = text.replace('\u0007', ' ');
        int end = cleaned.length();
        while (end > 0 && (cleaned.charAt(end - 1) == '\t'
                || cleaned.charAt(end - 1) == ' ')) {
            end--;
        }
        return cleaned.substring(0, end);
    }

    private static void emitParagraph(DocContent content, String text) {
        String cleaned = cleanSegmentText(text == null ? "" : text);
        DocContent.Block block = content.newBlock();
        if (!cleaned.isEmpty()) {
            DocContent.Run run = block.addRun();
            run.text = cleaned;
        }
    }

    private static Charset ansiCharset(int lid) {
        int primary = lid & 0x3FF;
        switch (primary) {
            case 0x02: // Bulgarian
            case 0x19: // Russian
            case 0x22: // Ukrainian
            case 0x23: // Belarusian
            case 0x1B: // Serbian
            case 0x2F: // Macedonian
            case 0x3F: // Kazakh
                return safe("windows-1251");
            case 0x05: // Czech
            case 0x0E: // Hungarian
            case 0x15: // Polish
            case 0x18: // Romanian
            case 0x1A: // Croatian
            case 0x1C: // Slovak
            case 0x24: // Slovenian
                return safe("windows-1250");
            case 0x08: // Greek
                return safe("windows-1253");
            case 0x1F: // Turkish
                return safe("windows-1254");
            case 0x0D: // Hebrew
                return safe("windows-1255");
            case 0x01: // Arabic
                return safe("windows-1256");
            case 0x25: // Estonian
            case 0x26: // Latvian
            case 0x27: // Lithuanian
                return safe("windows-1257");
            case 0x2A: // Vietnamese
                return safe("windows-1258");
            default:
                return safe("windows-1252");
        }
    }

    private static Charset safe(String name) {
        try {
            return Charset.forName(name);
        } catch (Throwable t) {
            return Charset.forName("windows-1252");
        }
    }

    // -------------------------------------------------------------- pictures

    private static int appendPictures(DocContent content, byte[] data, boolean includeAll) {
        // Legacy Word pictures: the Data stream is a sequence of blocks
        // (68-byte header: cbSize, extents in twips, ...) whose payload after
        // two small records holds a zlib-compressed EMF/WMF.
        int added = appendLegacyPictures(content, data, includeAll);
        if (added > 0) {
            return added;
        }
        return appendScannedPictures(content, data, includeAll);
    }

    private static int appendLegacyPictures(DocContent content, byte[] data,
                                            boolean includeAll) {
        int added = 0;
        int pos = 0;
        while (pos + 68 <= data.length && added < MAX_IMAGES) {
            long cbSize = u32(data, pos);
            if (cbSize < 76 || pos + cbSize > data.length
                    || u16(data, pos + 4) != 68 || u16(data, pos + 6) != 100) {
                break;
            }
            int end = pos + (int) cbSize;
            byte[] inflated = inflateMetafile(data, pos + 68, end - pos - 68);
            if (inflated != null) {
                int twipsW = u16(data, pos + 28);
                int twipsH = u16(data, pos + 30);
                int targetPx = twipsW > 0
                        ? Math.max(900, Math.min(3600,
                                Math.round(twipsW / 20f / 72f * 350f)))
                        : 2400;
                Bitmap bitmap = EmfWmfRenderer.decode(inflated, targetPx);
                if (bitmap != null && (includeAll || bitmap.getWidth() >= 300)) {
                    DocContent.Block block = content.newBlock();
                    DocContent.Run run = block.addRun();
                    run.image = bitmap;
                    if (twipsW > 0 && twipsH > 0) {
                        run.imageWidth = twipsW / 20f;
                        run.imageHeight = twipsH / 20f;
                    }
                    added++;
                } else if (bitmap != null) {
                    bitmap.recycle();
                }
            }
            pos = end;
        }
        return added;
    }

    /** Finds and inflates a zlib stream that expands to an EMF/WMF. */
    private static byte[] inflateMetafile(byte[] data, int off, int len) {
        int end = off + len;
        for (int i = off; i + 2 <= end; i++) {
            if ((data[i] & 0xFF) != 0x78) continue;
            int second = data[i + 1] & 0xFF;
            if (second != 0x01 && second != 0x5E && second != 0x9C && second != 0xDA) {
                continue;
            }
            if (((data[i] & 0xFF) * 256 + second) % 31 != 0) continue;
            java.util.zip.Inflater inflater = new java.util.zip.Inflater();
            try {
                inflater.setInput(data, i, end - i);
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                while (!inflater.finished()) {
                    int n = inflater.inflate(buf);
                    if (n == 0) break;
                    out.write(buf, 0, n);
                    if (out.size() > 64 * 1024 * 1024) break;
                }
                if (inflater.finished() && out.size() >= 18) {
                    byte[] bytes = out.toByteArray();
                    if (EmfWmfRenderer.isEmfOrWmf(bytes)) return bytes;
                }
            } catch (Throwable ignored) {
                // not a zlib stream at this offset
            } finally {
                inflater.end();
            }
        }
        return null;
    }

    private static int appendScannedPictures(DocContent content, byte[] data,
                                             boolean includeAll) {
        int added = 0;
        int i = 0;
        while (i < data.length - 8 && added < MAX_IMAGES) {
            int jpeg = indexOf(data, new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF}, i);
            int png = indexOf(data, new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A,
                    0x1A, 0x0A}, i);
            int emfSig = indexOf(data, new byte[]{' ', 'E', 'M', 'F'}, i);
            int emfStart = emfSig >= 40 ? emfSig - 40 : -1;
            if (emfStart >= 0
                    && !EmfWmfRenderer.isEmf(data, emfStart, data.length - emfStart)) {
                emfStart = -1;
            }
            int wmfStart = indexOf(data, new byte[]{
                    (byte) 0x9A, (byte) 0xC6, (byte) 0xCD, (byte) 0xD7}, i);

            int start = Integer.MAX_VALUE;
            int kind = -1; // 0 jpeg, 1 png, 2 emf, 3 wmf
            if (jpeg >= 0 && jpeg < start) { start = jpeg; kind = 0; }
            if (png >= 0 && png < start) { start = png; kind = 1; }
            if (emfStart >= 0 && emfStart < start) { start = emfStart; kind = 2; }
            if (wmfStart >= 0 && wmfStart < start) { start = wmfStart; kind = 3; }
            if (kind < 0) break;

            Bitmap bitmap = null;
            int end;
            if (kind == 2) {
                long declared = u32(data, start + 4);
                end = declared > 0 && declared <= Integer.MAX_VALUE
                        ? (int) Math.min(data.length, start + declared)
                        : data.length;
                if (includeAll || end - start > 4096) {
                    bitmap = EmfWmfRenderer.decode(data, start, end - start);
                }
            } else if (kind == 3) {
                end = wmfEnd(data, start);
                if (includeAll || end - start > 4096) {
                    bitmap = EmfWmfRenderer.decode(data, start, end - start);
                }
            } else {
                end = kind == 1 ? pngEnd(data, start) : jpegEnd(data, start);
                if (end <= start) {
                    i = start + 4;
                    continue;
                }
                if (includeAll) {
                    byte[] slice = new byte[end - start];
                    System.arraycopy(data, start, slice, 0, slice.length);
                    bitmap = decode(slice);
                }
            }
            if (bitmap != null && (includeAll || bitmap.getWidth() >= 300)) {
                DocContent.Block block = content.newBlock();
                DocContent.Run run = block.addRun();
                run.image = bitmap;
                added++;
            } else if (bitmap != null) {
                bitmap.recycle();
            }
            i = Math.max(end, start + 4);
        }
        return added;
    }

    private static int wmfEnd(byte[] data, int start) {
        int std = start + 22;
        if (std + 18 <= data.length && u16(data, std) == 1 && u16(data, std + 2) == 9) {
            long words = u32(data, std + 6);
            long total = 22 + words * 2;
            if (total > 22 && total <= data.length - start) {
                return start + (int) total;
            }
        }
        return data.length;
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

    private static int jpegEnd(byte[] data, int start) {
        for (int i = start + 3; i + 1 < data.length; i++) {
            if ((data[i] & 0xFF) == 0xFF && (data[i + 1] & 0xFF) == 0xD9) {
                return i + 2;
            }
        }
        return -1;
    }

    private static int pngEnd(byte[] data, int start) {
        byte[] iend = {'I', 'E', 'N', 'D'};
        int index = indexOf(data, iend, start + 8);
        if (index < 0 || index + 8 > data.length) return -1;
        return index + 8;
    }

    private static Bitmap decode(byte[] bytes) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth < 48 || bounds.outHeight < 48) return null;
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= 1400
                    || bounds.outHeight / (sample * 2) >= 1400) {
                sample *= 2;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int u16(byte[] b, int offset) {
        if (offset < 0 || offset + 2 > b.length) return 0;
        return (b[offset] & 0xFF) | ((b[offset + 1] & 0xFF) << 8);
    }

    private static long u32(byte[] b, int offset) {
        if (offset < 0 || offset + 4 > b.length) return 0;
        return (b[offset] & 0xFFL) | ((b[offset + 1] & 0xFFL) << 8)
                | ((b[offset + 2] & 0xFFL) << 16) | ((b[offset + 3] & 0xFFL) << 24);
    }
}
