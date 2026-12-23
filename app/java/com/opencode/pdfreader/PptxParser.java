package com.opencode.pdfreader;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads PowerPoint 2007+ (.pptx/.pptm/.ppsx) packages: every slide in
 * presentation order, including titles, paragraphs, bullet lists, tables
 * and pictures (raster, EMF/WMF).
 */
final class PptxParser {
    private static final String NS_P = "http://schemas.openxmlformats.org/presentationml/2006/main";
    private static final String NS_A = "http://schemas.openxmlformats.org/drawingml/2006/main";
    private static final String NS_R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";

    private static final int MAX_XML = 24 * 1024 * 1024;
    private static final int MAX_IMAGE = 24 * 1024 * 1024;
    private static final long MAX_IMAGE_PIXELS = 64L * 1024 * 1024;
    private static final int MAX_SLIDES = 1000;
    private static final Pattern SLIDE_ENTRY = Pattern.compile("ppt/slides/slide(\\d+)\\.xml");

    private final ZipFile zip;
    private final DocContent content = new DocContent();
    private final Map<String, Bitmap> imageCache = new HashMap<>();
    private long decodedPixels;

    private PptxParser(ZipFile zip) {
        this.zip = zip;
    }

    static boolean isPptx(File file) {
        ZipFile zip = null;
        try {
            zip = new ZipFile(file);
            return zip.getEntry("ppt/presentation.xml") != null;
        } catch (Throwable t) {
            return false;
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    static DocContent parse(File file) throws IOException {
        ZipFile zip = new ZipFile(file);
        try {
            PptxParser parser = new PptxParser(zip);
            parser.parsePackage();
            return parser.content;
        } finally {
            zip.close();
        }
    }

    private void parsePackage() throws IOException {
        List<String> slides = new ArrayList<>();
        Map<String, String> presentationRels = readRelationships("ppt/presentation.xml");
        byte[] presentation = readEntry(zip, "ppt/presentation.xml", MAX_XML);
        if (presentation != null) {
            try {
                XmlPullParser p = newPullParser(presentation);
                int event = p.getEventType();
                boolean inList = false;
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        if (isP(p, "sldIdLst")) {
                            inList = true;
                        } else if (inList && isP(p, "sldId")) {
                            String id = attr(p, NS_R, "id");
                            String target = id == null ? null : presentationRels.get(id);
                            if (target != null && !slides.contains(target)) slides.add(target);
                        }
                    } else if (event == XmlPullParser.END_TAG && isP(p, "sldIdLst")) {
                        inList = false;
                    }
                    event = p.next();
                }
            } catch (Exception ignored) {
            }
        }
        if (slides.isEmpty()) {
            // Fallback: numbered slide parts in slideN order.
            List<String> names = new ArrayList<>();
            for (java.util.Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
                String name = e.nextElement().getName();
                if (SLIDE_ENTRY.matcher(name).matches()) names.add(name);
            }
            Collections.sort(names, new Comparator<String>() {
                @Override
                public int compare(String a, String b) {
                    return Integer.compare(slideNumber(a), slideNumber(b));
                }
            });
            slides.addAll(names);
        }
        if (slides.isEmpty()) throw new IOException("Not a PowerPoint presentation");
        if (slides.size() > MAX_SLIDES) slides = slides.subList(0, MAX_SLIDES);
        for (String part : slides) {
            byte[] xml = readEntry(zip, part, MAX_XML);
            if (xml == null) continue;
            Map<String, String> rels = readRelationships(part);
            try {
                XmlPullParser p = newPullParser(xml);
                int event = p.getEventType();
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && isP(p, "spTree")) {
                        parseSpTree(p, rels, "spTree");
                        break;
                    }
                    event = p.next();
                }
            } catch (IOException e) {
                throw e;
            } catch (Exception ignored) {
            }
        }
    }

    private static int slideNumber(String path) {
        Matcher m = SLIDE_ENTRY.matcher(path);
        if (m.matches()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return Integer.MAX_VALUE;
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

    private Map<String, String> readRelationships(String part) {
        Map<String, String> map = new HashMap<>();
        String relsPath = relationshipsPath(part);
        if (relsPath == null) return map;
        try {
            byte[] xml = readEntry(zip, relsPath, MAX_XML);
            if (xml == null) return map;
            String baseDir = directory(part);
            XmlPullParser p = newPullParser(xml);
            int event = p.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && "Relationship".equals(p.getName())) {
                    String id = p.getAttributeValue(null, "Id");
                    String target = p.getAttributeValue(null, "Target");
                    String mode = p.getAttributeValue(null, "TargetMode");
                    if (id != null && target != null && !"External".equalsIgnoreCase(mode)) {
                        map.put(id, resolveTarget(baseDir, target));
                    }
                }
                event = p.next();
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    private static String relationshipsPath(String part) {
        int slash = part.lastIndexOf('/');
        String dir = slash >= 0 ? part.substring(0, slash) : "";
        String name = slash >= 0 ? part.substring(slash + 1) : part;
        if (name.isEmpty()) return null;
        return (dir.isEmpty() ? "" : dir + "/") + "_rels/" + name + ".rels";
    }

    private static String directory(String part) {
        int slash = part.lastIndexOf('/');
        return slash > 0 ? part.substring(0, slash) : "";
    }

    private static String resolveTarget(String baseDir, String target) {
        String path;
        if (target.startsWith("/")) {
            path = target.substring(1);
        } else {
            path = baseDir.isEmpty() ? target : baseDir + "/" + target;
        }
        String[] parts = path.split("/");
        List<String> out = new ArrayList<>();
        for (String part : parts) {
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

    private static String attr(XmlPullParser p, String ns, String name) {
        String value = p.getAttributeValue(ns, name);
        if (value == null) value = p.getAttributeValue(null, name);
        return value;
    }

    private static boolean isP(XmlPullParser p, String name) {
        String ns = p.getNamespace();
        return name.equals(p.getName()) && (ns == null || NS_P.equals(ns));
    }

    private static boolean isA(XmlPullParser p, String name) {
        String ns = p.getNamespace();
        return name.equals(p.getName()) && (ns == null || NS_A.equals(ns));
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

    private static long longAttr(XmlPullParser p, String name) {
        String value = p.getAttributeValue(null, name);
        if (value == null) return 0;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static int intAttr(XmlPullParser p, String name, int fallback) {
        String value = p.getAttributeValue(null, name);
        if (value == null) return fallback;
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean isOn(String value) {
        if (value == null) return false;
        String v = value.trim().toLowerCase(Locale.ROOT);
        return "1".equals(v) || "true".equals(v) || "on".equals(v);
    }

    // ------------------------------------------------------------- structure

    private void parseSpTree(XmlPullParser p, Map<String, String> rels, String rootName)
            throws Exception {
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && rootName.equals(p.getName())) break;
            if (event == XmlPullParser.START_TAG) {
                if (isP(p, "sp")) {
                    parseShape(p, rels);
                } else if (isP(p, "pic")) {
                    parsePic(p, rels);
                } else if (isP(p, "graphicFrame")) {
                    parseGraphicFrame(p, rels);
                } else if (isP(p, "grpSp")) {
                    parseSpTree(p, rels, "grpSp");
                } else if ("AlternateContent".equals(p.getName())) {
                    parseAlternateContent(p, rels);
                } else {
                    event = p.next();
                    continue;
                }
            }
            event = p.next();
        }
    }

    private void parseAlternateContent(XmlPullParser p, Map<String, String> rels)
            throws Exception {
        int depth = 1;
        boolean choiceParsed = false;
        int event = p.next();
        while (depth > 0 && event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if ("AlternateContent".equals(name)) {
                    depth++;
                } else if ("Choice".equals(name)) {
                    if (choiceParsed) {
                        skipElement(p, "Choice");
                        event = p.getEventType();
                    } else {
                        choiceParsed = true;
                    }
                } else if ("Fallback".equals(name)) {
                    skipElement(p, "Fallback");
                    event = p.getEventType();
                } else if (isP(p, "sp")) {
                    parseShape(p, rels);
                } else if (isP(p, "pic")) {
                    parsePic(p, rels);
                } else if (isP(p, "graphicFrame")) {
                    parseGraphicFrame(p, rels);
                } else if (isP(p, "grpSp")) {
                    parseSpTree(p, rels, "grpSp");
                }
            } else if (event == XmlPullParser.END_TAG
                    && "AlternateContent".equals(p.getName())) {
                depth--;
            }
            if (depth > 0) event = p.next();
        }
    }

    private void parseShape(XmlPullParser p, Map<String, String> rels) throws Exception {
        boolean title = false;
        boolean subtitle = false;
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && "sp".equals(p.getName())) break;
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if (isP(p, "ph")) {
                    String type = p.getAttributeValue(null, "type");
                    if ("title".equals(type) || "ctrTitle".equals(type)) title = true;
                    else if ("subTitle".equals(type)) subtitle = true;
                } else if (isP(p, "txBody")) {
                    int heading = title ? 1 : (subtitle ? 2 : 0);
                    parseTxBody(p, rels, heading);
                    event = p.getEventType();
                } else if (isP(p, "extLst")) {
                    skipElement(p, "extLst");
                    event = p.getEventType();
                }
            }
            event = p.next();
        }
    }

    private void parseTxBody(XmlPullParser p, Map<String, String> rels, int heading)
            throws Exception {
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && "txBody".equals(p.getName())) break;
            if (event == XmlPullParser.START_TAG) {
                if (isA(p, "p")) {
                    parseParagraph(p, heading);
                    event = p.getEventType();
                } else if (isA(p, "bodyPr") || isA(p, "lstStyle")) {
                    skipElement(p, p.getName());
                    event = p.getEventType();
                }
            }
            event = p.next();
        }
    }

    // ------------------------------------------------------------- paragraphs

    private static final class RunInfo {
        String text = "";
        boolean bold;
        boolean italic;
        boolean underline;
        boolean strike;
        boolean superscript;
        boolean subscript;
        float size;
    }

    private void parseParagraph(XmlPullParser p, int heading) throws Exception {
        List<RunInfo> runs = new ArrayList<>();
        boolean buNone = false;
        boolean buChar = false;
        boolean buAutoNum = false;
        String buCharValue = null;
        int lvl = 0;
        String algn = null;
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && "p".equals(p.getName())) break;
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if (isA(p, "pPr")) {
                    lvl = intAttr(p, "lvl", 0);
                    String algnAttr = p.getAttributeValue(null, "algn");
                    if (algnAttr != null) algn = algnAttr;
                    int inner = p.next();
                    while (inner != XmlPullParser.END_DOCUMENT) {
                        if (inner == XmlPullParser.END_TAG && "pPr".equals(p.getName())) break;
                        if (inner == XmlPullParser.START_TAG) {
                            if (isA(p, "buNone")) buNone = true;
                            else if (isA(p, "buChar")) {
                                buChar = true;
                                buCharValue = p.getAttributeValue(null, "char");
                            } else if (isA(p, "buAutoNum")) {
                                buAutoNum = true;
                            }
                        }
                        inner = p.next();
                    }
                    event = p.getEventType();
                } else if (isA(p, "r") || isA(p, "fld")) {
                    readRun(p, runs);
                    event = p.getEventType();
                } else if (isA(p, "br")) {
                    RunInfo br = new RunInfo();
                    br.text = "\n";
                    runs.add(br);
                } else if (isA(p, "endParaRPr")) {
                    skipElement(p, "endParaRPr");
                    event = p.getEventType();
                }
            }
            event = p.next();
        }
        StringBuilder check = new StringBuilder();
        for (RunInfo run : runs) {
            if (run.text != null) check.append(run.text);
        }
        if (check.toString().trim().isEmpty()) return;

        DocContent.Block block = content.newBlock();
        if (heading > 0) {
            block.heading = heading;
        } else {
            block.spaceBefore = 3f;
            block.spaceAfter = 3f;
            block.lineSpacing = 1.05f;
            if ("ctr".equals(algn)) block.align = DocContent.ALIGN_CENTER;
            else if ("r".equals(algn)) block.align = DocContent.ALIGN_RIGHT;
            if (buChar || buAutoNum) {
                block.marker = buAutoNum ? "\u2022" : mapBullet(buCharValue);
                block.indent = 8f + Math.max(0, Math.min(lvl, 8)) * 16f;
            } else if (lvl > 0 && !buNone) {
                block.marker = "\u2022";
                block.indent = 8f + Math.max(0, Math.min(lvl, 8)) * 16f;
            } else if (lvl > 0) {
                block.indent = Math.max(0, Math.min(lvl, 8)) * 16f;
            }
        }
        for (RunInfo info : runs) {
            if (info.text == null || info.text.isEmpty()) continue;
            DocContent.Run run = block.addRun();
            run.text = info.text;
            run.bold = info.bold;
            run.italic = info.italic;
            run.underline = info.underline;
            run.strike = info.strike;
            run.superscript = info.superscript;
            run.subscript = info.subscript;
            if (heading == 0 && info.size > 0f) {
                run.size = Math.max(7f, Math.min(36f, info.size));
            }
        }
    }

    private void readRun(XmlPullParser p, List<RunInfo> runs) throws Exception {
        String root = p.getName();
        RunInfo info = new RunInfo();
        String text = null;
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && root.equals(p.getName())) break;
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if (isA(p, "rPr")) {
                    info.bold = isOn(p.getAttributeValue(null, "b"));
                    info.italic = isOn(p.getAttributeValue(null, "i"));
                    String u = p.getAttributeValue(null, "u");
                    info.underline = u != null && !"none".equalsIgnoreCase(u);
                    String strike = p.getAttributeValue(null, "strike");
                    info.strike = strike != null && !"noStrike".equalsIgnoreCase(strike);
                    int sz = intAttr(p, "sz", 0);
                    if (sz > 0) info.size = sz / 100f;
                    int baseline = intAttr(p, "baseline", 0);
                    info.superscript = baseline > 0;
                    info.subscript = baseline < 0;
                    skipElement(p, "rPr");
                    event = p.getEventType();
                } else if (isA(p, "t")) {
                    String value = p.nextText();
                    if (value != null) text = value;
                    event = p.getEventType();
                }
            }
            event = p.next();
        }
        if (text == null || text.isEmpty()) return;
        info.text = text;
        runs.add(info);
    }

    private static String mapBullet(String ch) {
        if (ch == null || ch.isEmpty()) return "\u2022";
        if (ch.length() == 1) {
            char c = ch.charAt(0);
            if ("\u2022\u00b7\u25aa\u25ab\u25a0\u25a1\u2013\u2014\u2023\u2043\u25e6\u27a2\u27a4\u2713\u2714".indexOf(c) >= 0) {
                return ch;
            }
            if (c == '\u00e0') return "\u2192";
            if (c == '\u00e8') return "\u21d2";
        }
        return "\u2022";
    }

    // ---------------------------------------------------------------- tables

    private void parseGraphicFrame(XmlPullParser p, Map<String, String> rels)
            throws Exception {
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && "graphicFrame".equals(p.getName())) break;
            if (event == XmlPullParser.START_TAG) {
                if (isA(p, "tbl")) {
                    parseTable(p);
                    event = p.getEventType();
                }
            }
            event = p.next();
        }
    }

    private void parseTable(XmlPullParser p) throws Exception {
        DocContent.Table table = new DocContent.Table();
        boolean headerSet = false;
        boolean header = false;
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && isA(p, "tbl")) break;
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if (isA(p, "tblPr")) {
                    String firstRow = p.getAttributeValue(null, "firstRow");
                    if (firstRow != null) {
                        header = isOn(firstRow);
                        headerSet = true;
                    }
                    skipElement(p, "tblPr");
                    event = p.getEventType();
                } else if (isA(p, "tblGrid")) {
                    skipElement(p, "tblGrid");
                    event = p.getEventType();
                } else if (isA(p, "tr")) {
                    parseTableRow(p, table);
                    event = p.getEventType();
                }
            }
            event = p.next();
        }
        if (table.rows.isEmpty()) return;
        table.header = headerSet ? header : table.rows.size() > 1;
        content.blocks.add(table);
    }

    private void parseTableRow(XmlPullParser p, DocContent.Table table) throws Exception {
        List<String> row = new ArrayList<>();
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && isA(p, "tr")) break;
            if (event == XmlPullParser.START_TAG) {
                if (isA(p, "tc")) {
                    row.add(parseTableCell(p));
                    event = p.getEventType();
                }
            }
            event = p.next();
        }
        if (!row.isEmpty()) table.rows.add(row);
    }

    private String parseTableCell(XmlPullParser p) throws Exception {
        StringBuilder cell = new StringBuilder();
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && isA(p, "tc")) break;
            if (event == XmlPullParser.START_TAG) {
                if (isA(p, "txBody")) {
                    String text = collectCellTxBody(p);
                    if (!text.trim().isEmpty()) {
                        if (cell.length() > 0) cell.append('\n');
                        cell.append(text);
                    }
                    event = p.getEventType();
                } else if (isA(p, "tcPr")) {
                    skipElement(p, "tcPr");
                    event = p.getEventType();
                } else if (isA(p, "extLst")) {
                    skipElement(p, "extLst");
                    event = p.getEventType();
                }
            }
            event = p.next();
        }
        return cell.toString().trim();
    }

    private String collectCellTxBody(XmlPullParser p) throws Exception {
        StringBuilder out = new StringBuilder();
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && isA(p, "txBody")) break;
            if (event == XmlPullParser.START_TAG) {
                if (isA(p, "p")) {
                    String para = collectCellParagraph(p);
                    if (!para.isEmpty()) {
                        if (out.length() > 0) out.append('\n');
                        out.append(para);
                    }
                    event = p.getEventType();
                }
            }
            event = p.next();
        }
        return out.toString();
    }

    private String collectCellParagraph(XmlPullParser p) throws Exception {
        StringBuilder sb = new StringBuilder();
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && isA(p, "p")) break;
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if (isA(p, "t")) {
                    String value = p.nextText();
                    if (value != null) sb.append(value);
                    event = p.getEventType();
                } else if (isA(p, "br")) {
                    sb.append('\n');
                } else if (isA(p, "pPr") || isA(p, "rPr") || isA(p, "endParaRPr")) {
                    skipElement(p, name);
                    event = p.getEventType();
                }
            }
            event = p.next();
        }
        return sb.toString().trim();
    }

    // --------------------------------------------------------------- pictures

    private static final class Crop {
        int l;
        int t;
        int r;
        int b;
    }

    private void parsePic(XmlPullParser p, Map<String, String> rels) throws Exception {
        String relId = null;
        long extentX = 0;
        long extentY = 0;
        Crop crop = null;
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && "pic".equals(p.getName())) break;
            if (event == XmlPullParser.START_TAG) {
                if (isA(p, "blip")) {
                    String id = attr(p, NS_R, "embed");
                    if (id == null) id = attr(p, NS_R, "link");
                    if (id != null && relId == null) relId = id;
                } else if (isA(p, "ext")) {
                    String cx = p.getAttributeValue(null, "cx");
                    String cy = p.getAttributeValue(null, "cy");
                    if (cx != null && cy != null && extentX == 0) {
                        try {
                            extentX = Long.parseLong(cx.trim());
                            extentY = Long.parseLong(cy.trim());
                        } catch (NumberFormatException ignored) {
                        }
                    }
                } else if (isA(p, "srcRect")) {
                    crop = new Crop();
                    crop.l = intAttr(p, "l", 0);
                    crop.t = intAttr(p, "t", 0);
                    crop.r = intAttr(p, "r", 0);
                    crop.b = intAttr(p, "b", 0);
                }
            }
            event = p.next();
        }
        if (relId == null) return;
        String target = rels.get(relId);
        if (target == null) return;
        float widthPt = extentX > 0 ? extentX / 12700f : 0f;
        Bitmap bitmap = loadImage(target, widthPt);
        if (bitmap == null) return;
        if (crop != null) bitmap = cropBitmap(bitmap, crop);
        if (bitmap == null) return;
        DocContent.Block block = content.newBlock();
        block.spaceBefore = 4f;
        block.spaceAfter = 4f;
        DocContent.Run run = block.addRun();
        run.image = bitmap;
        if (extentX > 0 && extentY > 0) {
            run.imageWidth = extentX / 12700f;
            run.imageHeight = extentY / 12700f;
        }
    }

    private static Bitmap cropBitmap(Bitmap src, Crop crop) {
        if (src == null || crop == null) return src;
        int l = Math.max(0, crop.l);
        int t = Math.max(0, crop.t);
        int r = Math.max(0, crop.r);
        int b = Math.max(0, crop.b);
        if (l + r + t + b <= 0) return src;
        if (l + r >= 99999 || t + b >= 99999) return src;
        int sw = src.getWidth();
        int sh = src.getHeight();
        int x = (int) Math.floor(sw * (l / 100000f));
        int y = (int) Math.floor(sh * (t / 100000f));
        int w = (int) Math.ceil(sw * ((100000 - l - r) / 100000f));
        int h = (int) Math.ceil(sh * ((100000 - t - b) / 100000f));
        if (x < 0) x = 0;
        if (y < 0) y = 0;
        if (x + w > sw) w = sw - x;
        if (y + h > sh) h = sh - y;
        if (w <= 0 || h <= 0) return src;
        try {
            return Bitmap.createBitmap(src, x, y, w, h);
        } catch (Throwable t2) {
            return src;
        }
    }

    private Bitmap loadImage(String target, float extentPtWidth) {
        if (imageCache.containsKey(target)) return imageCache.get(target);
        Bitmap bitmap = null;
        try {
            byte[] data = readEntry(zip, target, MAX_IMAGE);
            if (data != null) {
                if (EmfWmfRenderer.isEmfOrWmf(data)) {
                    int targetPx = extentPtWidth > 0
                            ? Math.max(900, Math.min(3600,
                                    Math.round(extentPtWidth / 72f * 350f)))
                            : 2000;
                    bitmap = EmfWmfRenderer.decode(data, targetPx);
                    if (bitmap != null
                            && decodedPixels + (long) bitmap.getWidth() * bitmap.getHeight()
                            <= MAX_IMAGE_PIXELS) {
                        decodedPixels += (long) bitmap.getWidth() * bitmap.getHeight();
                    } else if (bitmap != null) {
                        bitmap.recycle();
                        bitmap = null;
                    }
                }
                if (bitmap == null) {
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        int sample = 1;
                        while (bounds.outWidth / (sample * 2) >= 1400
                                || bounds.outHeight / (sample * 2) >= 1400) {
                            sample *= 2;
                        }
                        long pixels = (long) (bounds.outWidth / sample)
                                * (long) (bounds.outHeight / sample);
                        if (decodedPixels + pixels <= MAX_IMAGE_PIXELS) {
                            BitmapFactory.Options options = new BitmapFactory.Options();
                            options.inSampleSize = sample;
                            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                            bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
                            if (bitmap != null) {
                                decodedPixels += (long) bitmap.getWidth() * bitmap.getHeight();
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            bitmap = null;
        }
        imageCache.put(target, bitmap);
        return bitmap;
    }
}
