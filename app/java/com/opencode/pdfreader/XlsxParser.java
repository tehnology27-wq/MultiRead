package com.opencode.pdfreader;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads Excel 2007+ (.xlsx) workbooks: shared/inline strings, numbers,
 * booleans, errors, cached formula results and date-formatted cells.
 * Each visible sheet becomes a heading plus a table.
 */
final class XlsxParser {
    private static final String NS_R =
            "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final int MAX_XML = 64 * 1024 * 1024;
    private static final int MAX_ROWS = 20_000;
    private static final int MAX_COLS = 256;
    private static final int MAX_CELLS = 2_000_000;

    private static final class SheetRef {
        String name;
        String target;
        boolean hidden;
    }

    private final ZipFile zip;
    private final List<String> sharedStrings = new ArrayList<>();
    private final Map<Integer, String> numFmtCodes = new HashMap<>();
    private final List<Integer> cellXfFmts = new ArrayList<>();
    private boolean date1904;

    private XlsxParser(ZipFile zip) {
        this.zip = zip;
    }

    static boolean isXlsx(File file) {
        ZipFile zip = null;
        try {
            zip = new ZipFile(file);
            return zip.getEntry("xl/workbook.xml") != null;
        } catch (Throwable t) {
            return false;
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    static DocContent parse(File file) throws IOException {
        ZipFile zip = new ZipFile(file);
        try {
            XlsxParser parser = new XlsxParser(zip);
            parser.readSharedStrings();
            parser.readStyles();
            List<SheetRef> sheets;
            try {
                sheets = parser.readWorkbook();
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                sheets = new ArrayList<>();
            }
            DocContent content = new DocContent();
            for (SheetRef sheet : sheets) {
                if (sheet.hidden) continue;
                byte[] xml = readEntry(zip, sheet.target, MAX_XML);
                if (xml == null) continue;
                DocContent.Block heading = content.newBlock();
                heading.heading = 2;
                DocContent.Run hr = heading.addRun();
                hr.text = sheet.name;
                hr.bold = true;
                try {
                    parser.addSheetTable(content, xml, sheet.name);
                } catch (Exception ignored) {
                }
            }
            return content;
        } finally {
            zip.close();
        }
    }

    // ------------------------------------------------------------- workbook

    private void readSharedStrings() {
        try {
            byte[] xml = readEntry(zip, "xl/sharedStrings.xml", MAX_XML);
            if (xml == null) return;
            XmlPullParser p = newPullParser(xml);
            int event = p.getEventType();
            StringBuilder current = null;
            int depth = 0;
            boolean inSi = false;
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    if ("si".equals(p.getName())) {
                        inSi = true;
                        current = new StringBuilder();
                        depth = 1;
                    } else if (inSi && "t".equals(p.getName())) {
                        String v = p.nextText();
                        if (v != null) current.append(v);
                        event = p.next();
                        continue;
                    } else if (inSi) {
                        depth++;
                    }
                } else if (event == XmlPullParser.END_TAG && inSi) {
                    if ("si".equals(p.getName())) {
                        sharedStrings.add(current.toString());
                        inSi = false;
                        current = null;
                    } else {
                        depth--;
                    }
                }
                event = p.next();
            }
        } catch (Exception ignored) {
        }
    }

    private void readStyles() {
        try {
            byte[] xml = readEntry(zip, "xl/styles.xml", MAX_XML);
            if (xml == null) return;
            XmlPullParser p = newPullParser(xml);
            int event = p.getEventType();
            boolean inNumFmts = false;
            boolean inCellXfs = false;
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    String name = p.getName();
                    if ("numFmts".equals(name)) inNumFmts = true;
                    else if ("cellXfs".equals(name)) inCellXfs = true;
                    else if (inNumFmts && "numFmt".equals(name)) {
                        String id = p.getAttributeValue(null, "numFmtId");
                        String code = p.getAttributeValue(null, "formatCode");
                        if (id != null && code != null) {
                            try {
                                numFmtCodes.put(Integer.parseInt(id), code);
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    } else if (inCellXfs && "xf".equals(name)) {
                        String id = p.getAttributeValue(null, "numFmtId");
                        int fmt = 0;
                        if (id != null) {
                            try {
                                fmt = Integer.parseInt(id);
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        cellXfFmts.add(fmt);
                    }
                } else if (event == XmlPullParser.END_TAG) {
                    if ("numFmts".equals(p.getName())) inNumFmts = false;
                    else if ("cellXfs".equals(p.getName())) inCellXfs = false;
                }
                event = p.next();
            }
        } catch (Exception ignored) {
        }
    }

    private List<SheetRef> readWorkbook() throws Exception {
        Map<String, String> rels = new HashMap<>();
        try {
            byte[] relXml = readEntry(zip, "xl/_rels/workbook.xml.rels", MAX_XML);
            if (relXml != null) {
                XmlPullParser rp = newPullParser(relXml);
                int ev = rp.getEventType();
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG
                            && "Relationship".equals(rp.getName())) {
                        String id = rp.getAttributeValue(null, "Id");
                        String target = rp.getAttributeValue(null, "Target");
                        if (id != null && target != null) {
                            rels.put(id, resolveTarget("xl/", target));
                        }
                    }
                    ev = rp.next();
                }
            }
        } catch (Exception ignored) {
        }

        List<SheetRef> sheets = new ArrayList<>();
        byte[] xml = readEntry(zip, "xl/workbook.xml", MAX_XML);
        if (xml == null) {
            // Fallback: every worksheet part in name order.
            java.util.List<String> names = new ArrayList<>();
            java.util.Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                String n = en.nextElement().getName();
                if (n.startsWith("xl/worksheets/") && n.endsWith(".xml")
                        && !n.contains("_rels")) {
                    names.add(n);
                }
            }
            java.util.Collections.sort(names);
            for (String n : names) {
                SheetRef s = new SheetRef();
                s.name = n;
                s.target = n;
                sheets.add(s);
            }
            return sheets;
        }
        XmlPullParser p = newPullParser(xml);
        int event = p.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if ("workbookPr".equals(name)) {
                    String v = p.getAttributeValue(null, "date1904");
                    date1904 = v != null && (v.equals("1") || v.equalsIgnoreCase("true"));
                } else if ("sheet".equals(name)) {
                    SheetRef s = new SheetRef();
                    s.name = p.getAttributeValue(null, "name");
                    String state = p.getAttributeValue(null, "state");
                    s.hidden = state != null && !state.isEmpty()
                            && !"visible".equalsIgnoreCase(state);
                    String rid = p.getAttributeValue(NS_R, "id");
                    if (rid == null) rid = p.getAttributeValue(null, "id");
                    s.target = rid != null ? rels.get(rid) : null;
                    if (s.name != null && s.target != null) sheets.add(s);
                }
            }
            event = p.next();
        }
        return sheets;
    }

    private static String resolveTarget(String baseDir, String target) {
        String path = target.startsWith("/") ? target.substring(1) : baseDir + target;
        List<String> out = new ArrayList<>();
        for (String part : path.split("/")) {
            if (part.isEmpty() || ".".equals(part)) continue;
            if ("..".equals(part)) {
                if (!out.isEmpty()) out.remove(out.size() - 1);
            } else {
                out.add(part);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String part : out) {
            if (sb.length() > 0) sb.append('/');
            sb.append(part);
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- sheet

    private void addSheetTable(DocContent content, byte[] xml, String sheetName)
            throws Exception {
        XmlPullParser p = newPullParser(xml);
        TreeMap<Integer, TreeMap<Integer, String>> grid = new TreeMap<>();
        int cellCount = 0;
        int maxCol = -1;
        int event = p.getEventType();
        int sequentialRow = 0;
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && "row".equals(p.getName())) {
                int rowIdx = sequentialRow;
                String rAttr = p.getAttributeValue(null, "r");
                if (rAttr != null) {
                    try {
                        rowIdx = Integer.parseInt(rAttr) - 1;
                    } catch (NumberFormatException ignored) {
                    }
                }
                sequentialRow = rowIdx + 1;
                if (rowIdx >= MAX_ROWS) {
                    // still need to consume the row element properly below
                }
                event = p.next();
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.END_TAG && "row".equals(p.getName())) break;
                    if (event == XmlPullParser.START_TAG && "c".equals(p.getName())) {
                        String ref = p.getAttributeValue(null, "r");
                        int col = ref != null ? columnIndex(ref) : -1;
                        String type = p.getAttributeValue(null, "t");
                        String styleAttr = p.getAttributeValue(null, "s");
                        int styleIdx = -1;
                        if (styleAttr != null) {
                            try {
                                styleIdx = Integer.parseInt(styleAttr);
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        String value = readCellValue(p, type, styleIdx);
                        if (col >= 0 && col < MAX_COLS && rowIdx < MAX_ROWS) {
                            TreeMap<Integer, String> rowMap = grid.get(rowIdx);
                            if (rowMap == null) {
                                rowMap = new TreeMap<>();
                                grid.put(rowIdx, rowMap);
                            }
                            rowMap.put(col, value);
                            if (col > maxCol) maxCol = col;
                            if (++cellCount > MAX_CELLS) break;
                        }
                        event = p.getEventType();
                        if (event == XmlPullParser.END_TAG && "c".equals(p.getName())) {
                            // consumed by readCellValue
                        }
                    }
                    if (cellCount > MAX_CELLS) break;
                    event = p.next();
                }
                if (cellCount > MAX_CELLS) break;
            }
            if (cellCount > MAX_CELLS) break;
            event = p.next();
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
            if (!first) {
                int gap = r - previousRow - 1;
                int blanks = Math.min(Math.max(gap, 0), 3);
                for (int i = 0; i < blanks; i++) {
                    table.rows.add(emptyRow(width));
                }
            }
            first = false;
            List<String> row = emptyRow(width);
            for (Map.Entry<Integer, String> c : e.getValue().entrySet()) {
                row.set(c.getKey(), c.getValue());
            }
            table.rows.add(row);
            previousRow = r;
        }
        table.header = looksLikeHeaderRow(table.rows);
    }

    private static List<String> emptyRow(int width) {
        List<String> row = new ArrayList<>(width);
        for (int i = 0; i < width; i++) row.add("");
        return row;
    }

    private static boolean looksLikeHeaderRow(List<List<String>> rows) {
        if (rows.isEmpty()) return false;
        List<String> first = rows.get(0);
        boolean anyText = false;
        boolean anyNumeric = false;
        for (String cell : first) {
            String t = cell.trim();
            if (t.isEmpty()) continue;
            if (isNumericText(t)) anyNumeric = true;
            else anyText = true;
        }
        return anyText && !anyNumeric;
    }

    private static boolean isNumericText(String t) {
        try {
            Double.parseDouble(t.replace(",", "."));
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Consumes a <c> element body and returns its display text. */
    private String readCellValue(XmlPullParser p, String type, int styleIdx)
            throws Exception {
        String rawValue = null;
        String inline = null;
        int depth = 1;
        int event = p.next();
        while (depth > 0 && event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if ("c".equals(name)) {
                    depth++;
                } else if ("v".equals(name)) {
                    rawValue = p.nextText();
                } else if ("is".equals(name)) {
                    StringBuilder sb = new StringBuilder();
                    int inner = p.next();
                    int d2 = 1;
                    while (d2 > 0 && inner != XmlPullParser.END_DOCUMENT) {
                        if (inner == XmlPullParser.START_TAG) {
                            if ("is".equals(p.getName())) d2++;
                            else if ("t".equals(p.getName())) {
                                String v = p.nextText();
                                if (v != null) sb.append(v);
                                inner = p.next();
                                continue;
                            }
                        } else if (inner == XmlPullParser.END_TAG
                                && "is".equals(p.getName())) {
                            d2--;
                        }
                        if (d2 > 0) inner = p.next();
                    }
                    inline = sb.toString();
                } else if ("f".equals(name)) {
                    skipElement(p, "f");
                    event = p.getEventType();
                    if (depth > 0) {
                        event = p.next();
                        continue;
                    }
                    break;
                }
            } else if (event == XmlPullParser.END_TAG && "c".equals(p.getName())) {
                depth--;
                break;
            }
            if (depth > 0) event = p.next();
        }

        if (inline != null) return inline;
        if ("inlineStr".equals(type)) return rawValue != null ? rawValue : "";
        if (rawValue == null) return "";
        if ("s".equals(type)) {
            try {
                int idx = Integer.parseInt(rawValue.trim());
                if (idx >= 0 && idx < sharedStrings.size()) return sharedStrings.get(idx);
            } catch (NumberFormatException ignored) {
            }
            return "";
        }
        if ("b".equals(type)) {
            return "1".equals(rawValue.trim()) ? "TRUE" : "FALSE";
        }
        if ("e".equals(type) || "str".equals(type)) {
            return rawValue;
        }
        // Numeric (possibly date/percent formatted).
        int fmtId = styleIdx >= 0 && styleIdx < cellXfFmts.size()
                ? cellXfFmts.get(styleIdx) : 0;
        String code = numFmtCodes.get(fmtId);
        try {
            double v = Double.parseDouble(rawValue.trim());
            if (DocumentConverter.isDateNumFmt(fmtId)
                    || DocumentConverter.isDateFormatCode(code)) {
                return DocumentConverter.excelDateString(v, date1904);
            }
            String formatted = DocumentConverter.formatExcelNumber(v);
            if (fmtId == 9 || fmtId == 10
                    || (code != null && code.contains("%"))) {
                return formatted + "%";
            }
            return formatted;
        } catch (NumberFormatException e) {
            return rawValue;
        }
    }

    private static void skipElement(XmlPullParser p, String name) throws Exception {
        int depth = 1;
        while (depth > 0) {
            int event = p.next();
            if (event == XmlPullParser.START_TAG && name.equals(p.getName())) depth++;
            else if (event == XmlPullParser.END_TAG && name.equals(p.getName())) depth--;
            else if (event == XmlPullParser.END_DOCUMENT) return;
        }
    }

    private static int columnIndex(String ref) {
        int col = 0;
        boolean any = false;
        for (int i = 0; i < ref.length(); i++) {
            char c = ref.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                col = col * 26 + (c - 'A' + 1);
                any = true;
            } else if (c >= 'a' && c <= 'z') {
                col = col * 26 + (c - 'a' + 1);
                any = true;
            } else {
                break;
            }
        }
        return any ? col - 1 : -1;
    }

    // ------------------------------------------------------------- XML utils

    private static XmlPullParser newPullParser(byte[] xml) throws IOException {
        try {
            XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
            factory.setNamespaceAware(true);
            XmlPullParser parser = factory.newPullParser();
            parser.setInput(new ByteArrayInputStream(xml), "UTF-8");
            return parser;
        } catch (Exception e) {
            throw new IOException("Cannot parse XML", e);
        }
    }

    private static byte[] readEntry(ZipFile zip, String name, int max) throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null) return null;
        InputStream in = zip.getInputStream(entry);
        ByteArrayOutputStream out = new ByteArrayOutputStream(
                entry.getSize() > 0 && entry.getSize() < max ? (int) entry.getSize() : 8192);
        try {
            byte[] buffer = new byte[16 * 1024];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > max) throw new IOException("Document part is too large");
                out.write(buffer, 0, read);
            }
        } finally {
            in.close();
        }
        return out.toByteArray();
    }

    @SuppressWarnings("unused")
    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
