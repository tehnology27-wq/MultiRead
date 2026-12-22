package com.opencode.pdfreader;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Reads Excel 97-2003 (.xls, BIFF8) workbooks from the OLE Workbook
 * stream: shared strings (with CONTINUE-aware SST parsing), numbers,
 * RK numbers, labels, cached formula results and date formats.
 */
final class XlsParser {
    private static final int MAX_ROWS = 20_000;
    private static final int MAX_COLS = 256;
    private static final int MAX_CELLS = 2_000_000;

    private static final class SheetInfo {
        int offset;
        boolean hidden;
        String name;
    }

    private final byte[] data;
    private Charset codePageCharset = Charset.forName("windows-1251");
    private boolean date1904;
    private final Map<Integer, String> formatCodes = new HashMap<>();
    private final List<Integer> xfFmts = new ArrayList<>();
    private final List<String> sharedStrings = new ArrayList<>();

    private XlsParser(byte[] data) {
        this.data = data;
    }

    static DocContent parse(File file) throws IOException {
        OleFile ole = new OleFile(file);
        try {
            byte[] workbook = ole.read("Workbook");
            if (workbook == null) workbook = ole.read("Book");
            if (workbook == null) {
                throw new DocumentConverter.UnsupportedFormatException(
                        "Not an Excel workbook");
            }
            XlsParser parser = new XlsParser(workbook);
            return parser.parseWorkbook();
        } finally {
            ole.close();
        }
    }

    private DocContent parseWorkbook() throws IOException {
        List<SheetInfo> sheets = new ArrayList<>();
        int pos = 0;
        boolean inGlobals = true;
        while (pos + 4 <= data.length) {
            int type = u16(data, pos);
            int size = u16(data, pos + 2);
            if (size < 0 || pos + 4 + size > data.length) break;
            int rec = pos + 4;
            int recEnd = rec + size;
            switch (type) {
                case 0x000A: // EOF
                    if (inGlobals) {
                        inGlobals = false;
                        // Sheets continue at their boundsheet offsets.
                        pos = sheets.isEmpty() ? recEnd : sheets.get(0).offset;
                        continue;
                    }
                    pos = recEnd;
                    continue;
                case 0x0085: { // BOUNDSHEET
                    if (size >= 8) {
                        SheetInfo s = new SheetInfo();
                        s.offset = i32(data, rec);
                        int visibility = data[rec + 4] & 0xFF;
                        s.hidden = visibility != 0;
                        int cch = data[rec + 6] & 0xFF;
                        boolean wide = size >= 8 && (data[rec + 7] & 1) != 0;
                        s.name = readShortString(data, rec + 8, cch, wide, codePageCharset);
                        sheets.add(s);
                    }
                    break;
                }
                case 0x0042: // CODEPAGE
                    if (size >= 2) codePageCharset = charsetForCodePage(u16(data, rec));
                    break;
                case 0x0022: // DATEMODE
                    if (size >= 2) date1904 = u16(data, rec) != 0;
                    break;
                case 0x041E: { // FORMAT
                    if (size >= 5) {
                        int fmtId = u16(data, rec);
                        int cch = u16(data, rec + 2);
                        boolean wide = (data[rec + 4] & 1) != 0;
                        String code = readShortString(data, rec + 5, cch, wide,
                                codePageCharset);
                        formatCodes.put(fmtId, code);
                    }
                    break;
                }
                case 0x00E0: { // XF
                    if (size >= 4) xfFmts.add(u16(data, rec + 2));
                    break;
                }
                case 0x00FC: // SST handled separately (needs CONTINUE)
                    parseSst(pos);
                    break;
                default:
                    break;
            }
            pos = recEnd;
            if (!inGlobals) break;
        }

        DocContent content = new DocContent();
        for (SheetInfo sheet : sheets) {
            if (sheet.hidden || sheet.offset < 0 || sheet.offset >= data.length) continue;
            DocContent.Block heading = content.newBlock();
            heading.heading = 2;
            DocContent.Run hr = heading.addRun();
            hr.text = sheet.name;
            hr.bold = true;
            parseSheet(content, sheet.offset, sheet.name);
        }
        return content;
    }

    // ------------------------------------------------------------ SST parsing

    private void parseSst(int sstRecordPos) {
        // Collect the SST record and following CONTINUE records.
        List<int[]> segments = new ArrayList<>(); // [start, end) payload ranges
        int pos = sstRecordPos;
        while (pos + 4 <= data.length) {
            int type = u16(data, pos);
            int size = u16(data, pos + 2);
            if (size < 0 || pos + 4 + size > data.length) break;
            if (type == 0x00FC || type == 0x003C) {
                segments.add(new int[]{pos + 4, pos + 4 + size});
                pos += 4 + size;
                if (type == 0x00FC) continue;
                // peek: continue only while CONTINUE records follow
                if (pos + 4 > data.length || u16(data, pos) != 0x003C) break;
            } else {
                break;
            }
        }
        if (segments.isEmpty()) return;
        Cursor cur = new Cursor(segments);
        try {
            cur.u32();
            long unique = cur.u32();
            for (long i = 0; i < unique && i < 1_000_000; i++) {
                int cch = cur.u16();
                int flags = cur.u8();
                boolean wide = (flags & 1) != 0;
                boolean rich = (flags & 8) != 0;
                boolean phonetic = (flags & 4) != 0;
                int runs = rich ? cur.u16() : 0;
                long phoneticSize = phonetic ? cur.u32() : 0;
                String text = cur.readChars(cch, wide);
                sharedStrings.add(text);
                for (int r = 0; r < runs; r++) cur.skip(4);
                if (phonetic) cur.skip(phoneticSize);
                if (cur.exhausted()) break;
            }
        } catch (RuntimeException ignored) {
        }
    }

    /** Byte cursor over SST+CONTINUE payloads with mid-string continuation flags. */
    private final class Cursor {
        private final List<int[]> segs;
        private int seg;
        private int off;

        Cursor(List<int[]> segs) {
            this.segs = segs;
            this.seg = 0;
            this.off = segs.get(0)[0];
        }

        boolean exhausted() {
            return seg >= segs.size();
        }

        private int nextByteRaw() {
            while (seg < segs.size() && off >= segs.get(seg)[1]) {
                seg++;
                if (seg < segs.size()) off = segs.get(seg)[0];
            }
            if (seg >= segs.size()) throw new IndexOutOfBoundsException();
            return data[off++] & 0xFF;
        }

        int u8() {
            return nextByteRaw();
        }

        int u16() {
            return nextByteRaw() | (nextByteRaw() << 8);
        }

        long u32() {
            return (long) u16() | ((long) u16() << 16);
        }

        String readChars(int count, boolean wide) {
            StringBuilder sb = new StringBuilder(Math.min(count, 8192));
            boolean curWide = wide;
            for (int i = 0; i < count; i++) {
                if (seg < segs.size() && off >= segs.get(seg)[1]) {
                    // Crossed into a CONTINUE record mid-string: first byte
                    // is a fresh unicode/latin flag for the remaining chars.
                    seg++;
                    if (seg >= segs.size()) break;
                    off = segs.get(seg)[0];
                    if (off < segs.get(seg)[1]) {
                        curWide = (data[off++] & 1) != 0;
                    }
                }
                if (curWide) {
                    int lo = nextByteRaw();
                    int hi = nextByteRaw();
                    sb.append((char) (lo | (hi << 8)));
                } else {
                    sb.append(decodeByte(nextByteRaw()));
                }
            }
            return sb.toString();
        }

        void skip(long n) {
            for (long i = 0; i < n; i++) {
                try {
                    nextByteRaw();
                } catch (IndexOutOfBoundsException e) {
                    return;
                }
            }
        }
    }

    private char decodeByte(int b) {
        // 8-bit BIFF strings use the workbook code page; decode single
        // bytes through it (fast path for ASCII).
        if (b < 0x80) return (char) b;
        return new String(new byte[]{(byte) b}, codePageCharset).charAt(0);
    }

    // ------------------------------------------------------------- sheet data

    private void parseSheet(DocContent content, int start, String sheetName) {
        TreeMap<Integer, TreeMap<Integer, String>> grid = new TreeMap<>();
        int maxCol = -1;
        sheetCellCount = 0;
        pendingFormulaCell = null;
        int pos = start;
        String pendingFormulaString = null;
        while (pos + 4 <= data.length) {
            int type = u16(data, pos);
            int size = u16(data, pos + 2);
            if (size < 0 || pos + 4 + size > data.length) break;
            int rec = pos + 4;
            int recEnd = rec + size;
            if (type == 0x000A) break; // EOF
            try {
                switch (type) {
                    case 0x00FD: { // LABELSST
                        if (size >= 10) {
                            int row = u16(data, rec);
                            int col = u16(data, rec + 2);
                            int xf = u16(data, rec + 4);
                            long idx = u32(data, rec + 6) & 0xFFFFFFFFL;
                            String v = idx >= 0 && idx < sharedStrings.size()
                                    ? sharedStrings.get((int) idx) : "";
                            putCell(grid, row, col, v);
                            maxCol = Math.max(maxCol, col);
                        }
                        break;
                    }
                    case 0x0203: { // NUMBER
                        if (size >= 14) {
                            int row = u16(data, rec);
                            int col = u16(data, rec + 2);
                            int xf = u16(data, rec + 4);
                            double v = Double.longBitsToDouble(
                                    (long) u32(data, rec + 6) & 0xFFFFFFFFL
                                            | ((long) u32(data, rec + 10) << 32));
                            putCell(grid, row, col, formatNumeric(v, xf));
                            maxCol = Math.max(maxCol, col);
                        }
                        break;
                    }
                    case 0x027E: { // RK
                        if (size >= 10) {
                            int row = u16(data, rec);
                            int col = u16(data, rec + 2);
                            int xf = u16(data, rec + 4);
                            double v = decodeRk((int) u32(data, rec + 6));
                            putCell(grid, row, col, formatNumeric(v, xf));
                            maxCol = Math.max(maxCol, col);
                        }
                        break;
                    }
                    case 0x00BD: { // MULRK
                        if (size >= 6) {
                            int row = u16(data, rec);
                            int firstCol = u16(data, rec + 2);
                            int count = (size - 6) / 6;
                            for (int i = 0; i < count; i++) {
                                int off = rec + 4 + i * 6;
                                int xf = u16(data, off);
                                double v = decodeRk((int) u32(data, off + 2));
                                int col = firstCol + i;
                                putCell(grid, row, col, formatNumeric(v, xf));
                                maxCol = Math.max(maxCol, col);
                            }
                        }
                        break;
                    }
                    case 0x0204: { // LABEL (BIFF8)
                        if (size >= 9) {
                            int row = u16(data, rec);
                            int col = u16(data, rec + 2);
                            int cch = u16(data, rec + 6);
                            boolean wide = (data[rec + 8] & 1) != 0;
                            String v = readShortString(data, rec + 9, cch, wide,
                                    codePageCharset);
                            putCell(grid, row, col, v);
                            maxCol = Math.max(maxCol, col);
                        }
                        break;
                    }
                    case 0x00D6: { // RSTRING
                        if (size >= 12) {
                            int row = u16(data, rec);
                            int col = u16(data, rec + 2);
                            int cch = u16(data, rec + 6);
                            int flags = data[rec + 8] & 0xFF;
                            boolean wide = (flags & 1) != 0;
                            boolean rich = (flags & 8) != 0;
                            int p = rec + 9;
                            int runs = rich ? u16(data, p) : 0;
                            if (rich) p += 2;
                            String v = readShortString(data, p, cch, wide, codePageCharset);
                            putCell(grid, row, col, v);
                            maxCol = Math.max(maxCol, col);
                        }
                        break;
                    }
                    case 0x0205: { // BOOLERR
                        if (size >= 8) {
                            int row = u16(data, rec);
                            int col = u16(data, rec + 2);
                            int val = data[rec + 6] & 0xFF;
                            boolean isErr = (data[rec + 7] & 0xFF) != 0;
                            String v = isErr ? errorText(val) : (val != 0 ? "TRUE" : "FALSE");
                            putCell(grid, row, col, v);
                            maxCol = Math.max(maxCol, col);
                        }
                        break;
                    }
                    case 0x0006: { // FORMULA
                        if (size >= 14) {
                            int row = u16(data, rec);
                            int col = u16(data, rec + 2);
                            int xf = u16(data, rec + 4);
                            int b6 = data[rec + 12] & 0xFF;
                            int b7 = data[rec + 13] & 0xFF;
                            String v;
                            if (b6 == 0xFF && b7 == 0xFF) {
                                int kind = data[rec + 6] & 0xFF;
                                if (kind == 0) {
                                    pendingFormulaString = "PENDING";
                                    v = null;
                                } else if (kind == 1) {
                                    v = (data[rec + 7] & 0xFF) != 0 ? "TRUE" : "FALSE";
                                } else if (kind == 2) {
                                    int code = data[rec + 7] & 0xFF;
                                    if (code == 0) code = data[rec + 8] & 0xFF;
                                    v = errorText(code);
                                } else {
                                    v = "";
                                }
                            } else {
                                double dv = Double.longBitsToDouble(
                                        (long) u32(data, rec + 6) & 0xFFFFFFFFL
                                                | ((long) u32(data, rec + 10) << 32));
                                v = formatNumeric(dv, xf);
                            }
                            if (v != null) {
                                putCell(grid, row, col, v);
                                maxCol = Math.max(maxCol, col);
                            } else {
                                pendingFormulaCell = new int[]{row, col};
                            }
                        }
                        break;
                    }
                    case 0x0207: { // STRING (formula result)
                        if (size >= 3) {
                            int cch = u16(data, rec);
                            boolean wide = (data[rec + 2] & 1) != 0;
                            String v = readShortString(data, rec + 3, cch, wide,
                                    codePageCharset);
                            if (pendingFormulaCell != null) {
                                putCell(grid, pendingFormulaCell[0],
                                        pendingFormulaCell[1], v);
                                maxCol = Math.max(maxCol, pendingFormulaCell[1]);
                                pendingFormulaCell = null;
                            }
                        }
                        break;
                    }
                    default:
                        break;
                }
            } catch (RuntimeException ignored) {
            }
            if (sheetCellCount > MAX_CELLS) break;
            pos = recEnd;
        }
        if (grid.isEmpty()) return;

        DocContent.Table table = new DocContent.Table();
        table.sheetTable = true;
        table.sheetName = sheetName;
        content.blocks.add(table);
        int width = maxCol + 1;
        int previousRow = -2;
        boolean first = true;
        for (Map.Entry<Integer, TreeMap<Integer, String>> e : grid.entrySet()) {
            int r = e.getKey();
            if (r >= MAX_ROWS) continue;
            if (!first) {
                int gap = r - previousRow - 1;
                int blanks = Math.min(Math.max(gap, 0), 3);
                for (int i = 0; i < blanks; i++) table.rows.add(emptyRow(width));
            }
            first = false;
            List<String> row = emptyRow(width);
            for (Map.Entry<Integer, String> c : e.getValue().entrySet()) {
                if (c.getKey() < width) row.set(c.getKey(), c.getValue());
            }
            table.rows.add(row);
            previousRow = r;
        }
        table.header = looksLikeHeader(table.rows);
    }

    private int[] pendingFormulaCell;
    private int sheetCellCount;

    private static int countCells(TreeMap<Integer, TreeMap<Integer, String>> grid) {
        int n = 0;
        for (TreeMap<Integer, String> row : grid.values()) n += row.size();
        return n;
    }

    private void putCell(TreeMap<Integer, TreeMap<Integer, String>> grid,
                         int row, int col, String value) {
        if (row < 0 || row >= MAX_ROWS || col < 0 || col >= MAX_COLS) return;
        TreeMap<Integer, String> r = grid.get(row);
        if (r == null) {
            r = new TreeMap<>();
            grid.put(row, r);
        }
        if (!r.containsKey(col)) sheetCellCount++;
        r.put(col, value == null ? "" : value);
    }

    private static List<String> emptyRow(int width) {
        List<String> row = new ArrayList<>(width);
        for (int i = 0; i < width; i++) row.add("");
        return row;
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

    private String formatNumeric(double v, int xf) {
        int fmtId = xf >= 0 && xf < xfFmts.size() ? xfFmts.get(xf) : 0;
        String code = formatCodes.get(fmtId);
        if (DocumentConverter.isDateNumFmt(fmtId)
                || DocumentConverter.isDateFormatCode(code)) {
            return DocumentConverter.excelDateString(v, date1904);
        }
        String formatted = DocumentConverter.formatExcelNumber(v);
        if (fmtId == 9 || fmtId == 10 || (code != null && code.contains("%"))) {
            return formatted + "%";
        }
        return formatted;
    }

    private static double decodeRk(int rk) {
        boolean divide100 = (rk & 0x01) != 0;
        boolean isInt = (rk & 0x02) != 0;
        double v;
        if (isInt) {
            v = rk >> 2;
        } else {
            long bits = ((long) rk & 0xFFFFFFFCL) << 32;
            v = Double.longBitsToDouble(bits);
        }
        return divide100 ? v / 100.0 : v;
    }

    private static String errorText(int code) {
        switch (code) {
            case 0x00: return "#NULL!";
            case 0x07: return "#DIV/0!";
            case 0x0F: return "#VALUE!";
            case 0x17: return "#REF!";
            case 0x1D: return "#NAME?";
            case 0x24: return "#NUM!";
            case 0x2A: return "#N/A";
            case 0x2B: return "#GETTING_DATA";
            default: return "#ERR";
        }
    }

    private static Charset charsetForCodePage(int cp) {
        try {
            switch (cp) {
                case 1200:
                    return java.nio.charset.StandardCharsets.UTF_16LE;
                case 65001:
                    return Charset.forName("UTF-8");
                case 1251:
                case 1250:
                case 1252:
                case 1253:
                case 1254:
                case 1255:
                case 1256:
                case 1257:
                case 1258:
                    return Charset.forName("windows-" + cp);
                case 932:
                    return Charset.forName("Shift_JIS");
                case 936:
                    return Charset.forName("GBK");
                case 949:
                    return Charset.forName("EUC-KR");
                case 950:
                    return Charset.forName("Big5");
                default:
                    return Charset.forName("windows-1251");
            }
        } catch (RuntimeException e) {
            return Charset.forName("windows-1251");
        }
    }

    private static String readShortString(byte[] d, int off, int cch, boolean wide,
                                          Charset cs) {
        if (cch <= 0) return "";
        if (wide) {
            int end = Math.min(d.length, off + cch * 2);
            if (end <= off) return "";
            return new String(d, off, (end - off) & ~1,
                    java.nio.charset.StandardCharsets.UTF_16LE);
        }
        int end = Math.min(d.length, off + cch);
        if (end <= off) return "";
        return new String(d, off, end - off, cs);
    }

    private static int u16(byte[] d, int off) {
        if (off < 0 || off + 2 > d.length) return 0;
        return (d[off] & 0xFF) | ((d[off + 1] & 0xFF) << 8);
    }

    private static int i32(byte[] d, int off) {
        return (int) u32(d, off);
    }

    private static long u32(byte[] d, int off) {
        if (off < 0 || off + 4 > d.length) return 0;
        return (d[off] & 0xFFL) | ((d[off + 1] & 0xFFL) << 8)
                | ((d[off + 2] & 0xFFL) << 16) | ((d[off + 3] & 0xFFL) << 24);
    }
}
