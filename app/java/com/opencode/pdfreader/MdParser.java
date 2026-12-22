package com.opencode.pdfreader;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Markdown reader: headings, paragraphs, emphasis/links/code spans,
 * lists, GFM tables, fenced code blocks, blockquotes and images
 * (embedded data URIs or files relative to the markdown file).
 */
final class MdParser {
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final Pattern ATX = Pattern.compile("^(#{1,6})\\s+(.*)$");
    private static final Pattern FENCE = Pattern.compile("^\\s*```+");
    private static final Pattern HR = Pattern.compile("^\\s*([-*_])(\\s*\\1){2,}\\s*$");
    private static final Pattern UL = Pattern.compile("^(\\s*)[-*+]\\s+(.*)$");
    private static final Pattern OL = Pattern.compile("^(\\s*)(\\d+)[.)]\\s+(.*)$");
    private static final Pattern LINK_DEF = Pattern.compile(
            "^\\s{0,3}\\[([^\\]]+)\\]:\\s*(\\S+).*");

    private final File source;
    private final Map<String, String> linkDefs = new HashMap<>();

    private MdParser(File source) {
        this.source = source;
    }

    static DocContent parse(File file) throws IOException {
        long len = file.length();
        if (len <= 0 || len > MAX_BYTES) {
            throw new DocumentConverter.UnsupportedFormatException("File is too large");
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
        String text = DocumentConverter.decode(data);
        MdParser parser = new MdParser(file);
        return parser.parseText(text);
    }

    private DocContent parseText(String text) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n')
                .split("\n", -1);
        for (String line : lines) {
            Matcher m = LINK_DEF.matcher(line);
            if (m.matches()) {
                linkDefs.put(m.group(1).toLowerCase(Locale.ROOT), m.group(2));
            }
        }
        DocContent content = new DocContent();
        int i = 0;
        int n = lines.length;
        int orderedCounter = 0;
        boolean inOrderedList = false;
        while (i < n) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                i++;
                continue;
            }
            if (LINK_DEF.matcher(line).matches()) {
                i++;
                continue;
            }
            Matcher fence = FENCE.matcher(line);
            if (fence.find()) {
                StringBuilder code = new StringBuilder();
                i++;
                while (i < n && !FENCE.matcher(lines[i]).find()) {
                    code.append(lines[i]).append('\n');
                    i++;
                }
                if (i < n) i++;
                DocContent.Block block = content.newBlock();
                block.preformatted = true;
                block.spaceBefore = 6f;
                block.spaceAfter = 6f;
                DocContent.Run run = block.addRun();
                run.text = code.toString();
                run.monospace = true;
                continue;
            }
            Matcher atx = ATX.matcher(trimmed);
            if (atx.matches()) {
                DocContent.Block block = content.newBlock();
                block.heading = Math.min(6, atx.group(1).length());
                parseInline(content, block, stripClosingHashes(atx.group(2)),
                        false, false, false);
                i++;
                continue;
            }
            if (HR.matcher(trimmed).matches()) {
                content.newBlock();
                i++;
                continue;
            }
            // GFM table: header row with pipes + separator row.
            if (i + 1 < n && trimmed.contains("|")
                    && isTableSeparator(lines[i + 1])) {
                i = parseTable(content, lines, i);
                inOrderedList = false;
                continue;
            }
            // Setext heading.
            if (i + 1 < n && (isSetextLine(lines[i + 1], '=')
                    || isSetextLine(lines[i + 1], '-'))) {
                DocContent.Block block = content.newBlock();
                block.heading = isSetextLine(lines[i + 1], '=') ? 1 : 2;
                parseInline(content, block, trimmed, false, false, false);
                i += 2;
                continue;
            }
            if (trimmed.startsWith(">")) {
                StringBuilder quote = new StringBuilder();
                while (i < n && lines[i].trim().startsWith(">")) {
                    String q = lines[i].trim().substring(1);
                    if (q.startsWith(" ")) q = q.substring(1);
                    if (quote.length() > 0) quote.append(' ');
                    quote.append(q.trim());
                    i++;
                }
                DocContent.Block block = content.newBlock();
                block.indent = 18f;
                parseInline(content, block, quote.toString(), false, false, false);
                inOrderedList = false;
                continue;
            }
            Matcher ul = UL.matcher(line);
            Matcher ol = OL.matcher(line);
            if (ul.matches() || ol.matches()) {
                boolean ordered = ol.matches();
                int level = (ordered ? ol.group(1) : ul.group(1)).length() / 2;
                String itemText = ordered ? ol.group(3) : ul.group(2);
                if (ordered) {
                    if (!inOrderedList) {
                        orderedCounter = parseIntSafe(ol.group(2), 1);
                        inOrderedList = true;
                    }
                } else {
                    inOrderedList = false;
                }
                // Continuation lines belong to the same item.
                StringBuilder item = new StringBuilder(itemText);
                i++;
                while (i < n) {
                    String next = lines[i];
                    if (next.trim().isEmpty()) break;
                    if (UL.matcher(next).matches() || OL.matcher(next).matches()) break;
                    if (ATX.matcher(next.trim()).matches()) break;
                    item.append(' ').append(next.trim());
                    i++;
                }
                DocContent.Block block = content.newBlock();
                block.indent = level * 18f;
                block.marker = ordered ? (orderedCounter++) + "." : "\u2022";
                block.spaceBefore = 1f;
                block.spaceAfter = 1f;
                parseInline(content, block, item.toString(), false, false, false);
                continue;
            }
            inOrderedList = false;
            // Paragraph (possibly with HTML block lines stripped).
            StringBuilder para = new StringBuilder();
            while (i < n) {
                String next = lines[i];
                String t = next.trim();
                if (t.isEmpty()) break;
                if (para.length() > 0) {
                    if (ATX.matcher(t).matches() || FENCE.matcher(next).find()
                            || HR.matcher(t).matches()
                            || UL.matcher(next).matches()
                            || OL.matcher(next).matches()
                            || t.startsWith(">")) {
                        break;
                    }
                    // Setext underline ends paragraph as heading (handled
                    // before paragraph loop for single-line case; here the
                    // accumulated paragraph stops).
                    if (isSetextLine(next, '=') || isSetextLine(next, '-')) break;
                }
                para.append(t);
                i++;
                if (i < n && (isSetextLine(lines[i], '=')
                        || isSetextLine(lines[i], '-'))) {
                    DocContent.Block block = content.newBlock();
                    block.heading = isSetextLine(lines[i], '=') ? 1 : 2;
                    parseInline(content, block, para.toString(),
                            false, false, false);
                    para.setLength(0);
                    i++;
                    break;
                }
            }
            if (para.length() > 0) {
                DocContent.Block block = content.newBlock();
                parseInline(content, block, para.toString(), false, false, false);
            }
        }
        return content;
    }

    private int parseTable(DocContent content, String[] lines, int start) {
        List<String> header = splitRow(lines[start]);
        DocContent.Table table = new DocContent.Table();
        table.header = true;
        content.blocks.add(table);
        table.rows.add(cleanCells(header));
        int i = start + 2;
        while (i < lines.length) {
            String line = lines[i];
            if (line.trim().isEmpty()) break;
            if (!line.contains("|")) break;
            table.rows.add(cleanCells(splitRow(line)));
            i++;
        }
        return i;
    }

    private List<String> cleanCells(List<String> cells) {
        List<String> out = new ArrayList<>(cells.size());
        for (String cell : cells) {
            DocContent.Block tmp = new DocContent.Block();
            parseInlineIntoText(tmp, cell.trim());
            out.add(plainText(tmp).trim());
        }
        return out;
    }

    private static String plainText(DocContent.Block block) {
        StringBuilder sb = new StringBuilder();
        for (DocContent.Run run : block.runs) {
            if (run.text != null) sb.append(run.text);
        }
        return sb.toString();
    }

    private static List<String> splitRow(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        String t = line.trim();
        boolean inCode = false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '`') inCode = !inCode;
            if (c == '|' && !inCode && (i == 0 || t.charAt(i - 1) != '\\')) {
                cells.add(cur.toString());
                cur.setLength(0);
            } else if (c == '|' && i > 0 && t.charAt(i - 1) == '\\') {
                cur.setLength(cur.length() - 1);
                cur.append('|');
            } else {
                cur.append(c);
            }
        }
        cells.add(cur.toString());
        if (!cells.isEmpty() && cells.get(0).trim().isEmpty()) cells.remove(0);
        if (!cells.isEmpty() && cells.get(cells.size() - 1).trim().isEmpty()) {
            cells.remove(cells.size() - 1);
        }
        return cells;
    }

    private static boolean isTableSeparator(String line) {
        String t = line.trim();
        if (!t.contains("-")) return false;
        String[] parts = t.split("\\|", -1);
        for (String part : parts) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            if (!p.matches(":?-{1,}:?")) return false;
        }
        return parts.length >= 1;
    }

    private static boolean isSetextLine(String line, char ch) {
        String t = line.trim();
        if (t.length() < 1) return false;
        for (int i = 0; i < t.length(); i++) {
            if (t.charAt(i) != ch) return false;
        }
        return true;
    }

    private static String stripClosingHashes(String s) {
        String t = s.trim();
        int end = t.length();
        while (end > 0 && t.charAt(end - 1) == '#') end--;
        if (end < t.length() && end > 0 && t.charAt(end - 1) == ' ') {
            return t.substring(0, end).trim();
        }
        return t;
    }

    private static int parseIntSafe(String s, int def) {
        try {
            return Integer.parseInt(s.trim());
        } catch (RuntimeException e) {
            return def;
        }
    }

    // ------------------------------------------------------------- inline parse

    private void parseInlineIntoText(DocContent.Block block, String text) {
        parseInline(null, block, text, false, false, false);
    }

    private void parseInline(DocContent content, DocContent.Block block, String text,
                             boolean bold, boolean italic, boolean strike) {
        int i = 0;
        int n = text.length();
        StringBuilder buf = new StringBuilder();
        while (i < n) {
            char c = text.charAt(i);
            // Escaped character.
            if (c == '\\' && i + 1 < n && isAsciiPunct(text.charAt(i + 1))) {
                buf.append(text.charAt(i + 1));
                i += 2;
                continue;
            }
            // Code span.
            if (c == '`') {
                int ticks = 1;
                while (i + ticks < n && text.charAt(i + ticks) == '`') ticks++;
                String delim = repeat("`", ticks);
                int close = text.indexOf(delim, i + ticks);
                if (close >= 0) {
                    flushRun(block, buf, bold, italic, strike, false);
                    DocContent.Run run = block.addRun();
                    run.bold = bold;
                    run.italic = italic;
                    run.monospace = true;
                    run.text = text.substring(i + ticks, close)
                            .replace('\n', ' ');
                    i = close + ticks;
                    continue;
                }
            }
            // Image.
            if (c == '!' && i + 1 < n && text.charAt(i + 1) == '[') {
                int closeBracket = findClosingBracket(text, i + 1);
                if (closeBracket > 0 && closeBracket + 1 < n
                        && text.charAt(closeBracket + 1) == '(') {
                    int closeParen = text.indexOf(')', closeBracket + 2);
                    if (closeParen > 0) {
                        flushRun(block, buf, bold, italic, strike, false);
                        String alt = text.substring(i + 2, closeBracket);
                        String src = text.substring(closeBracket + 2, closeParen)
                                .trim().split("\\s+")[0];
                        if (!addImageRun(block, src)) {
                            DocContent.Run run = block.addRun();
                            run.bold = bold;
                            run.italic = italic;
                            run.text = alt;
                        }
                        i = closeParen + 1;
                        continue;
                    }
                }
            }
            // Link.
            if (c == '[') {
                int closeBracket = findClosingBracket(text, i);
                if (closeBracket > 0) {
                    String label = text.substring(i + 1, closeBracket);
                    int after = closeBracket + 1;
                    if (after < n && text.charAt(after) == '(') {
                        int closeParen = text.indexOf(')', after + 1);
                        if (closeParen > 0) {
                            flushRun(block, buf, bold, italic, strike, false);
                            parseInline(null, block, label, bold, italic, strike);
                            markLinksUnderline(block);
                            i = closeParen + 1;
                            continue;
                        }
                    } else if (after < n && text.charAt(after) == '[') {
                        int close2 = text.indexOf(']', after + 1);
                        if (close2 > 0) {
                            String ref = text.substring(after + 1, close2);
                            String key = (ref.isEmpty() ? label : ref)
                                    .toLowerCase(Locale.ROOT);
                            if (linkDefs.containsKey(key)) {
                                flushRun(block, buf, bold, italic, strike, false);
                                parseInline(null, block, label, bold, italic, strike);
                                markLinksUnderline(block);
                                i = close2 + 1;
                                continue;
                            }
                        }
                    } else {
                        String key = label.toLowerCase(Locale.ROOT);
                        if (linkDefs.containsKey(key)) {
                            flushRun(block, buf, bold, italic, strike, false);
                            parseInline(null, block, label, bold, italic, strike);
                            markLinksUnderline(block);
                            i = closeBracket + 1;
                            continue;
                        }
                    }
                }
            }
            // Emphasis / strong / strike.
            String delim = null;
            boolean wantBold = bold, wantItalic = italic, wantStrike = strike;
            if (text.startsWith("***", i) || text.startsWith("___", i)) {
                delim = text.substring(i, i + 3);
                wantBold = true;
                wantItalic = true;
            } else if (text.startsWith("**", i) || text.startsWith("__", i)
                    || text.startsWith("~~", i)) {
                delim = text.substring(i, i + 2);
                if (delim.startsWith("~")) wantStrike = true;
                else wantBold = true;
            } else if (c == '*' || c == '_') {
                if (c == '_' && i > 0 && Character.isLetterOrDigit(text.charAt(i - 1))) {
                    buf.append(c);
                    i++;
                    continue;
                }
                if (i + 1 < n && !Character.isWhitespace(text.charAt(i + 1))) {
                    delim = String.valueOf(c);
                    wantItalic = true;
                }
            }
            if (delim != null) {
                int close = text.indexOf(delim, i + delim.length());
                if (close > i + delim.length()) {
                    flushRun(block, buf, bold, italic, strike, false);
                    parseInline(null, block,
                            text.substring(i + delim.length(), close),
                            wantBold, wantItalic, wantStrike);
                    i = close + delim.length();
                    continue;
                }
            }
            // Inline HTML: strip tags, keep autolink text.
            if (c == '<') {
                int gt = text.indexOf('>', i);
                if (gt > i) {
                    String inside = text.substring(i + 1, gt).trim();
                    if (inside.startsWith("http://") || inside.startsWith("https://")) {
                        buf.append(inside);
                    }
                    i = gt + 1;
                    continue;
                }
            }
            buf.append(c);
            i++;
        }
        flushRun(block, buf, bold, italic, strike, false);
    }

    private static void markLinksUnderline(DocContent.Block block) {
        // Underline the runs just added for the link label (already appended).
        for (int k = block.runs.size() - 1; k >= 0; k--) {
            DocContent.Run run = block.runs.get(k);
            if (run.text != null && run.text.isEmpty()) continue;
            run.underline = true;
            break;
        }
    }

    private static void flushRun(DocContent.Block block, StringBuilder buf,
                                 boolean bold, boolean italic, boolean strike,
                                 boolean mono) {
        if (buf.length() == 0) return;
        DocContent.Run run = block.addRun();
        run.bold = bold;
        run.italic = italic;
        run.strike = strike;
        run.monospace = mono;
        run.text = buf.toString();
        buf.setLength(0);
    }

    private boolean addImageRun(DocContent.Block block, String src) {
        if (src == null || src.isEmpty()) return false;
        Bitmap bmp = null;
        try {
            if (src.startsWith("data:")) {
                int comma = src.indexOf(',');
                if (comma > 0) {
                    byte[] bytes = Base64.decode(src.substring(comma + 1),
                            Base64.DEFAULT);
                    bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                }
            } else if (!src.contains("://")) {
                File img = new File(source.getParentFile(), src);
                if (img.isFile()) {
                    bmp = BitmapFactory.decodeFile(img.getAbsolutePath());
                }
            }
        } catch (Throwable ignored) {
        }
        if (bmp == null) return false;
        DocContent.Run run = block.addRun();
        run.image = bmp;
        return true;
    }

    private static int findClosingBracket(String s, int open) {
        int depth = 0;
        for (int i = open; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '[') depth++;
            else if (c == ']') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static boolean isAsciiPunct(char c) {
        return (c >= '!' && c <= '/') || (c >= ':' && c <= '@')
                || (c >= '[' && c <= '`') || (c >= '{' && c <= '~');
    }

    private static String repeat(String s, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) sb.append(s);
        return sb.toString();
    }
}
