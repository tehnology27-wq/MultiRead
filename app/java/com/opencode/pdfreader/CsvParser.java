package com.opencode.pdfreader;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads delimited text (CSV/TSV) into a table. The delimiter is sniffed
 * from the first lines; quoting follows RFC 4180.
 */
final class CsvParser {
    private static final int MAX_BYTES = 64 * 1024 * 1024;
    private static final int MAX_ROWS = 20_000;
    private static final int MAX_COLS = 256;

    private CsvParser() {
    }

    static DocContent parse(File file) throws IOException {
        long length = file.length();
        if (length <= 0) throw new DocumentConverter.UnsupportedFormatException("Empty file");
        if (length > MAX_BYTES) {
            throw new DocumentConverter.UnsupportedFormatException("CSV file is too large");
        }
        byte[] data = new byte[(int) length];
        InputStream in = new FileInputStream(file);
        try {
            int off = 0;
            while (off < data.length) {
                int read = in.read(data, off, data.length - off);
                if (read < 0) break;
                off += read;
            }
        } finally {
            in.close();
        }
        String text = DocumentConverter.decode(data);
        char delimiter = sniffDelimiter(text);
        List<List<String>> rows = parseRows(text, delimiter);

        DocContent content = new DocContent();
        if (rows.isEmpty()) return content;
        DocContent.Table table = new DocContent.Table();
        table.sheetTable = true;
        String base = file.getName();
        int dot = base.lastIndexOf('.');
        table.sheetName = dot > 0 ? base.substring(0, dot) : base;
        table.header = looksLikeHeader(rows);
        content.blocks.add(table);
        for (List<String> row : rows) {
            List<String> cells = new ArrayList<>(row.size());
            for (String cell : row) {
                cells.add(cell == null ? "" : cell.replace('\u00A0', ' '));
            }
            table.rows.add(cells);
        }
        return content;
    }

    private static boolean looksLikeHeader(List<List<String>> rows) {
        if (rows.size() < 2) return false;
        List<String> first = rows.get(0);
        List<String> second = rows.get(1);
        boolean firstHasText = false;
        boolean firstAllNumeric = true;
        for (String cell : first) {
            String t = cell.trim();
            if (t.isEmpty()) continue;
            if (!isNumeric(t)) {
                firstHasText = true;
                firstAllNumeric = false;
            }
        }
        if (!firstHasText || firstAllNumeric) return false;
        for (String cell : second) {
            String t = cell.trim();
            if (!t.isEmpty() && isNumeric(t)) return true;
        }
        return first.size() > 1;
    }

    private static boolean isNumeric(String t) {
        String s = t.replace(",", ".").replace(" ", "");
        if (s.isEmpty()) return false;
        try {
            Double.parseDouble(s);
            return true;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    static char sniffDelimiter(String text) {
        char[] candidates = {';', ',', '\t', '|'};
        int limit = Math.min(text.length(), 8192);
        Map<Character, Map<Integer, Integer>> counts = new HashMap<>();
        for (char c : candidates) counts.put(c, new HashMap<>());
        int lines = 0;
        boolean quoted = false;
        int perLineStart = 0;
        for (int i = 0; i < limit; i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') quoted = false;
                continue;
            }
            if (ch == '"') {
                quoted = true;
            } else if (ch == '\n') {
                if (i > perLineStart) {
                    tallyLine(text, perLineStart, i, counts);
                    if (++lines >= 25) break;
                }
                perLineStart = i + 1;
            }
        }
        if (lines == 0 && limit > 0) {
            tallyLine(text, 0, limit, counts);
        }
        char best = 0;
        int bestScore = 0;
        for (char c : candidates) {
            Map<Integer, Integer> byCount = counts.get(c);
            for (Map.Entry<Integer, Integer> e : byCount.entrySet()) {
                int score = e.getKey() * e.getValue();
                if (e.getKey() > 0 && score > bestScore) {
                    bestScore = score;
                    best = c;
                }
            }
        }
        return best != 0 ? best : ',';
    }

    private static void tallyLine(String text, int from, int to,
                                  Map<Character, Map<Integer, Integer>> counts) {
        boolean quoted = false;
        int[] per = new int[4];
        char[] candidates = {';', ',', '\t', '|'};
        for (int i = from; i < to; i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') quoted = false;
            } else if (ch == '"') {
                quoted = true;
            } else {
                for (int k = 0; k < candidates.length; k++) {
                    if (ch == candidates[k]) per[k]++;
                }
            }
        }
        for (int k = 0; k < candidates.length; k++) {
            Map<Integer, Integer> m = counts.get(candidates[k]);
            Integer cur = m.get(per[k]);
            m.put(per[k], cur == null ? 1 : cur + 1);
        }
    }

    static List<List<String>> parseRows(String text, char delimiter) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        boolean rowStarted = false;
        int i = 0;
        int n = text.length();
        while (i < n) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"') {
                    if (i + 1 < n && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i += 2;
                    } else {
                        quoted = false;
                        i++;
                    }
                } else {
                    cell.append(ch);
                    i++;
                }
            } else if (ch == '"' && cell.length() == 0) {
                quoted = true;
                rowStarted = true;
                i++;
            } else if (ch == delimiter) {
                row.add(cell.toString());
                cell.setLength(0);
                rowStarted = true;
                i++;
            } else if (ch == '\r' || ch == '\n') {
                if (ch == '\r' && i + 1 < n && text.charAt(i + 1) == '\n') i++;
                i++;
                if (rowStarted || cell.length() > 0 || !row.isEmpty()) {
                    row.add(cell.toString());
                    cell.setLength(0);
                    rows.add(row);
                    row = new ArrayList<>();
                    rowStarted = false;
                    if (rows.size() >= MAX_ROWS) return rows;
                }
            } else {
                cell.append(ch);
                rowStarted = true;
                i++;
            }
            if (row.size() > MAX_COLS) {
                // keep scanning minimally: truncate extra cells
                row = new ArrayList<>(row.subList(0, MAX_COLS));
            }
        }
        if (quoted || cell.length() > 0 || rowStarted || !row.isEmpty()) {
            row.add(cell.toString());
            rows.add(row);
        }
        // Drop completely empty trailing rows.
        while (!rows.isEmpty()) {
            List<String> last = rows.get(rows.size() - 1);
            boolean empty = true;
            for (String c : last) {
                if (!c.trim().isEmpty()) {
                    empty = false;
                    break;
                }
            }
            if (empty) rows.remove(rows.size() - 1);
            else break;
        }
        return rows;
    }
}
