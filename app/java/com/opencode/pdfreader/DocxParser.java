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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads Word 2007+ (.docx) packages: paragraphs, runs, headings, lists,
 * tables, underlines and inline raster pictures.
 */
final class DocxParser {
    private static final String NS_W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String NS_R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final String NS_A = "http://schemas.openxmlformats.org/drawingml/2006/main";
    private static final String NS_WP = "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing";
    private static final String NS_V = "urn:schemas-microsoft-com:vml";

    private static final int MAX_XML = 24 * 1024 * 1024;
    private static final int MAX_IMAGE = 24 * 1024 * 1024;
    private static final long MAX_IMAGE_PIXELS = 96L * 1024 * 1024;

    private final ZipFile zip;
    private final Map<String, String> relationships = new HashMap<>();
    private final List<String> headerParts = new ArrayList<>();
    private final List<String> footerParts = new ArrayList<>();
    private final List<PendingImage> pendingCellImages = new ArrayList<>();
    private final Styles styles = new Styles();
    private final Numbering numbering = new Numbering();
    private final DocContent content = new DocContent();
    private final Map<String, Bitmap> imageCache = new HashMap<>();
    private long decodedPixels;

    private DocxParser(ZipFile zip) {
        this.zip = zip;
    }

    static DocContent parse(File file) throws IOException {
        ZipFile zip = new ZipFile(file);
        try {
            DocxParser parser = new DocxParser(zip);
            parser.readRelationships();
            parser.styles.read(parser);
            parser.numbering.read(parser);
            parser.parseHeaderFooterParts(true);
            byte[] xml = readEntry(zip, "word/document.xml", MAX_XML);
            if (xml == null) throw new IOException("Not a DOCX document");
            XmlPullParser pull = newPullParser(xml);
            try {
                parser.parseBody(pull);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException("Cannot read document body", e);
            }
            parser.parseHeaderFooterParts(false);
            return parser.content;
        } finally {
            zip.close();
        }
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

    private void readRelationships() {
        try {
            byte[] xml = readEntry(zip, "word/_rels/document.xml.rels", MAX_XML);
            if (xml == null) return;
            XmlPullParser parser = newPullParser(xml);
            int event = parser.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG
                        && "Relationship".equals(parser.getName())) {
                    String id = parser.getAttributeValue(null, "Id");
                    String target = parser.getAttributeValue(null, "Target");
                    String type = parser.getAttributeValue(null, "Type");
                    String mode = parser.getAttributeValue(null, "TargetMode");
                    if (id != null && target != null && !"External".equalsIgnoreCase(mode)) {
                        String resolved = resolveTarget(target);
                        relationships.put(id, resolved);
                        if (type != null && type.endsWith("/header")) {
                            headerParts.add(resolved);
                        } else if (type != null && type.endsWith("/footer")) {
                            footerParts.add(resolved);
                        }
                    }
                }
                event = parser.next();
            }
        } catch (Exception ignored) {
        }
    }

    private static String resolveTarget(String target) {
        if (target.startsWith("/")) target = target.substring(1);
        String path = target.startsWith("word/") ? target : "word/" + target;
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

    private static boolean isW(XmlPullParser p, String name) {
        String ns = p.getNamespace();
        return name.equals(p.getName()) && (ns == null || NS_W.equals(ns));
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

    // --------------------------------------------------------------- document

    private void parseBody(XmlPullParser p) throws Exception {
        int event = p.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && isW(p, "body")) break;
            event = p.next();
        }
        if (event == XmlPullParser.END_DOCUMENT) throw new IOException("No document body");
        event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && isW(p, "body")) break;
            if (event == XmlPullParser.START_TAG) {
                if (isW(p, "p")) {
                    parseParagraph(p);
                } else if (isW(p, "tbl")) {
                    parseTable(p);
                } else if (isW(p, "sectPr")) {
                    skipElement(p, "sectPr");
                } else {
                    event = p.next();
                    continue;
                }
            }
            event = p.next();
        }
    }

    private void parseHeaderFooterParts(boolean headers) {
        List<String> parts = headers ? headerParts : footerParts;
        if (parts.isEmpty()) return;
        List<String> sorted = new ArrayList<>(parts);
        Collections.sort(sorted);
        for (String part : sorted) {
            try {
                byte[] xml = readEntry(zip, part, MAX_XML);
                if (xml == null) continue;
                XmlPullParser p = newPullParser(xml);
                int event = p.getEventType();
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        if (isW(p, "p")) {
                            parseParagraph(p);
                        } else if (isW(p, "tbl")) {
                            parseTable(p);
                        } else if ("AlternateContent".equals(p.getName())) {
                            DocContent.Block block = content.newBlock();
                            parseAlternateContent(p, block,
                                    styles.defaultTextStyle(), new HashSet<>());
                        }
                    }
                    event = p.next();
                }
            } catch (Exception ignored) {
            }
        }
    }

    private void parseParagraph(XmlPullParser p) throws Exception {
        DocContent.Block block = content.newBlock();
        TextStyle text = styles.defaultTextStyle();
        Set<String> emittedImages = new HashSet<>();
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && isW(p, "p")) break;
            if (event == XmlPullParser.START_TAG) {
                if (isW(p, "pPr")) {
                    applyParagraphProperties(p, block, text);
                } else if (isW(p, "r")) {
                    parseRun(p, block, text, emittedImages);
                } else if (isW(p, "del") || isW(p, "moveFrom")) {
                    skipElement(p, p.getName());
                } else if (isW(p, "tbl")) {
                    parseTable(p);
                } else if (isW(p, "drawing") || isW(p, "pict")) {
                    parsePicture(p, block, text, emittedImages);
                } else if ("AlternateContent".equals(p.getName())) {
                    parseAlternateContent(p, block, text, emittedImages);
                } else if ("txbxContent".equals(p.getName())) {
                    parseTextBox(p, block, text);
                } else {
                    event = p.next();
                    continue;
                }
            }
            event = p.next();
        }
    }

    private void applyParagraphProperties(XmlPullParser p, DocContent.Block block, TextStyle text)
            throws Exception {
        PPr props = new PPr();
        props.read(p);
        Style style = styles.resolve(props.styleId);

        if (props.outline != null) block.heading = Math.min(6, props.outline + 1);
        else if (style.heading != null) block.heading = Math.min(6, style.heading);

        if (props.jc != null) block.align = alignOf(props.jc);
        else if (style.align != null) block.align = style.align;

        float left = props.left != null ? props.left : style.left != null ? style.left : 0f;
        block.indent = left;
        if (props.hanging != null) block.firstLine = -props.hanging;
        else if (props.firstLine != null) block.firstLine = props.firstLine;
        else if (style.hanging != null) block.firstLine = -style.hanging;
        else if (style.firstLine != null) block.firstLine = style.firstLine;

        block.spaceBefore = props.before != null ? props.before
                : style.before != null ? style.before : -1f;
        block.spaceAfter = props.after != null ? props.after
                : style.after != null ? style.after : -1f;
        if (props.line != null) block.lineSpacing = props.line;
        else if (style.line != null) block.lineSpacing = style.line;

        int numId = props.numId != null ? props.numId : style.numId != null ? style.numId : -1;
        int ilvl = props.ilvl != null ? props.ilvl : style.ilvl != null ? style.ilvl : 0;
        if (numId > 0) {
            String marker = numbering.marker(numId, ilvl);
            if (marker != null && !marker.isEmpty()) {
                block.marker = marker;
                block.firstLine = 0f;
                block.indent = Math.max(left, 18f * (ilvl + 1));
            }
        }

        style.applyTo(text);
    }

    private void parseRun(XmlPullParser p, DocContent.Block block, TextStyle base,
                          Set<String> emittedImages)
            throws Exception {
        TextStyle style = base.copy();
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && isW(p, "r")) break;
            if (event == XmlPullParser.START_TAG) {
                if (isW(p, "rPr")) {
                    style.read(p);
                } else if (isW(p, "t")) {
                    String value = p.nextText();
                    addText(block, style, value);
                } else if (isW(p, "tab")) {
                    addText(block, style, "\t");
                    event = p.next();
                    continue;
                } else if (isW(p, "br") || isW(p, "cr")) {
                    addText(block, style, "\n");
                    event = p.next();
                    continue;
                } else if (isW(p, "noBreakHyphen")) {
                    addText(block, style, "-");
                    event = p.next();
                    continue;
                } else if (isW(p, "softHyphen")) {
                    event = p.next();
                    continue;
                } else if (isW(p, "sym")) {
                    String hex = attr(p, NS_W, "char");
                    if (hex != null) {
                        try {
                            int code = Integer.parseInt(hex, 16);
                            if (code > 0 && code <= 0xFFFF) {
                                char c = (char) code;
                                if (c >= 0xF000 && c <= 0xF0FF) {
                                    // Symbol/Wingdings private use: approximate punctuation.
                                    addText(block, style, "\u2022");
                                } else {
                                    addText(block, style, String.valueOf(c));
                                }
                            }
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    event = p.next();
                    continue;
                } else if (isW(p, "drawing") || isW(p, "pict")) {
                    parsePicture(p, block, style, emittedImages);
                } else if ("txbxContent".equals(p.getName())) {
                    parseTextBox(p, block, style);
                } else if ("AlternateContent".equals(p.getName())) {
                    parseAlternateContent(p, block, style, emittedImages);
                } else if (isW(p, "dbxText")) {
                    skipElement(p, "dbxText");
                } else {
                    event = p.next();
                    continue;
                }
            }
            event = p.next();
        }
    }

    private void addText(DocContent.Block block, TextStyle style, String value) {
        if (value == null || value.isEmpty()) return;
        DocContent.Run run = block.addRun();
        style.applyTo(run);
        run.text = value;
    }

    /**
     * Handles mc:AlternateContent by taking the Choice representation
     * (modern drawing) and skipping the Fallback duplicate.
     */
    private void parseAlternateContent(XmlPullParser p, DocContent.Block block,
                                       TextStyle style, Set<String> emittedImages)
            throws Exception {
        int depth = 1;
        int event = p.next();
        while (depth > 0 && event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if ("AlternateContent".equals(name)) {
                    depth++;
                } else if ("Fallback".equals(name)) {
                    skipElement(p, "Fallback");
                    event = p.getEventType();
                    if (depth <= 0) break;
                    event = p.next();
                    continue;
                } else if (isW(p, "drawing") || isW(p, "pict")) {
                    parsePicture(p, block, style, emittedImages);
                    event = p.getEventType();
                    if (depth <= 0) break;
                    event = p.next();
                    continue;
                } else if ("txbxContent".equals(name)) {
                    parseTextBox(p, block, style);
                    event = p.getEventType();
                    if (depth <= 0) break;
                    event = p.next();
                    continue;
                }
            } else if (event == XmlPullParser.END_TAG
                    && "AlternateContent".equals(p.getName())) {
                depth--;
            }
            if (depth > 0) event = p.next();
        }
    }

    /** Collects the text of a w:txbxContent / a:txbxContent element. */
    private void parseTextBox(XmlPullParser p, DocContent.Block block, TextStyle style)
            throws Exception {
        int depth = 1;
        boolean firstParagraph = true;
        int event = p.next();
        while (depth > 0 && event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if ("txbxContent".equals(name)) {
                    depth++;
                } else if ("p".equals(name)) {
                    if (!firstParagraph) addText(block, style, "\n");
                    firstParagraph = false;
                } else if ("t".equals(name)) {
                    String value = p.nextText();
                    addText(block, style, value);
                    event = p.next();
                    continue;
                } else if ("br".equals(name) || "cr".equals(name)) {
                    addText(block, style, "\n");
                } else if ("tab".equals(name)) {
                    addText(block, style, "\t");
                } else if (isW(p, "drawing") || isW(p, "pict")) {
                    parsePicture(p, block, style, null);
                    event = p.getEventType();
                    if (depth <= 0) break;
                    event = p.next();
                    continue;
                }
            } else if (event == XmlPullParser.END_TAG
                    && "txbxContent".equals(p.getName())) {
                depth--;
            }
            if (depth > 0) event = p.next();
        }
    }

    private String collectTextBoxText(XmlPullParser p) throws Exception {
        StringBuilder sb = new StringBuilder();
        int depth = 1;
        boolean firstParagraph = true;
        int event = p.next();
        while (depth > 0 && event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if ("txbxContent".equals(name)) {
                    depth++;
                } else if ("p".equals(name)) {
                    if (!firstParagraph) sb.append('\n');
                    firstParagraph = false;
                } else if ("t".equals(name)) {
                    String value = p.nextText();
                    if (value != null) sb.append(value);
                    event = p.next();
                    continue;
                } else if ("br".equals(name) || "cr".equals(name)) {
                    sb.append('\n');
                } else if ("tab".equals(name)) {
                    sb.append('\t');
                }
            } else if (event == XmlPullParser.END_TAG
                    && "txbxContent".equals(p.getName())) {
                depth--;
            }
            if (depth > 0) event = p.next();
        }
        return sb.toString();
    }

    private static final class PendingImage {
        String relId;
        float width;
        float height;
    }

    private void parseTable(XmlPullParser p) throws Exception {
        DocContent.Table table = new DocContent.Table();
        content.blocks.add(table);
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && isW(p, "tbl")) break;
            if (event == XmlPullParser.START_TAG) {
                if (isW(p, "tr")) {
                    parseTableRow(p, table);
                } else if (isW(p, "tblPr") || isW(p, "tblGrid")) {
                    skipElement(p, p.getName());
                } else {
                    event = p.next();
                    continue;
                }
            }
            event = p.next();
        }
        flushPendingCellImages();
    }

    private void flushPendingCellImages() {
        if (pendingCellImages.isEmpty()) return;
        Set<String> seen = new HashSet<>();
        for (PendingImage img : pendingCellImages) {
            if (img.relId == null || !seen.add(img.relId)) continue;
            Bitmap bitmap = loadImage(img.relId, img.width);
            if (bitmap == null) continue;
            DocContent.Block block = content.newBlock();
            DocContent.Run run = block.addRun();
            run.image = bitmap;
            if (img.width > 0 && img.height > 0) {
                run.imageWidth = img.width;
                run.imageHeight = img.height;
            }
        }
        pendingCellImages.clear();
    }

    private void parseTableRow(XmlPullParser p, DocContent.Table table) throws Exception {
        List<String> row = new ArrayList<>();
        boolean header = false;
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && isW(p, "tr")) break;
            if (event == XmlPullParser.START_TAG) {
                if (isW(p, "trPr")) {
                    int inner = p.next();
                    int depth = 1;
                    while (depth > 0) {
                        if (inner == XmlPullParser.START_TAG && isW(p, "trPr")) depth++;
                        else if (inner == XmlPullParser.END_TAG && isW(p, "trPr")) depth--;
                        else if (inner == XmlPullParser.START_TAG && isW(p, "tblHeader")) {
                            String val = attr(p, NS_W, "val");
                            header = val == null || isTrue(val);
                        }
                        if (depth > 0) inner = p.next();
                    }
                } else if (isW(p, "tc")) {
                    row.add(parseCellText(p));
                } else {
                    event = p.next();
                    continue;
                }
            }
            event = p.next();
        }
        if (!row.isEmpty()) table.rows.add(row);
        if (header) table.header = true;
    }

    private String parseCellText(XmlPullParser p) throws Exception {
        StringBuilder sb = new StringBuilder();
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && isW(p, "tc")) break;
            if (event == XmlPullParser.START_TAG) {
                if (isW(p, "p")) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(parseCellParagraph(p));
                } else if (isW(p, "tcPr")) {
                    skipElement(p, "tcPr");
                } else if (isW(p, "tbl")) {
                    skipElement(p, "tbl");
                } else {
                    event = p.next();
                    continue;
                }
            }
            event = p.next();
        }
        return sb.toString().trim();
    }

    private String parseCellParagraph(XmlPullParser p) throws Exception {
        StringBuilder sb = new StringBuilder();
        int event = p.next();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.END_TAG && isW(p, "p")) break;
            if (event == XmlPullParser.START_TAG) {
                if (isW(p, "t")) {
                    String value = p.nextText();
                    if (value != null) sb.append(value);
                } else if (isW(p, "tab")) {
                    sb.append(' ');
                    event = p.next();
                    continue;
                } else if (isW(p, "br") || isW(p, "cr")) {
                    sb.append('\n');
                    event = p.next();
                    continue;
                } else if (isW(p, "pPr") || isW(p, "rPr")) {
                    skipElement(p, p.getName());
                } else if (isW(p, "tbl")) {
                    skipElement(p, p.getName());
                } else if (isW(p, "drawing") || isW(p, "pict")) {
                    PendingImage img = scanPictureRef(p, sb);
                    if (img != null) pendingCellImages.add(img);
                } else if ("txbxContent".equals(p.getName())) {
                    sb.append(collectTextBoxText(p));
                } else if ("AlternateContent".equals(p.getName())) {
                    int depth = 1;
                    int altEvent = p.next();
                    while (depth > 0 && altEvent != XmlPullParser.END_DOCUMENT) {
                        if (altEvent == XmlPullParser.START_TAG) {
                            String nm = p.getName();
                            if ("AlternateContent".equals(nm)) {
                                depth++;
                            } else if ("Fallback".equals(nm)) {
                                skipElement(p, "Fallback");
                                altEvent = p.getEventType();
                                if (depth <= 0) break;
                                altEvent = p.next();
                                continue;
                            } else if (isW(p, "drawing") || isW(p, "pict")) {
                                PendingImage img = scanPictureRef(p, sb);
                                if (img != null) pendingCellImages.add(img);
                                altEvent = p.getEventType();
                                if (depth <= 0) break;
                                altEvent = p.next();
                                continue;
                            } else if ("txbxContent".equals(nm)) {
                                sb.append(collectTextBoxText(p));
                                altEvent = p.getEventType();
                                if (depth <= 0) break;
                                altEvent = p.next();
                                continue;
                            }
                        } else if (altEvent == XmlPullParser.END_TAG
                                && "AlternateContent".equals(p.getName())) {
                            depth--;
                        }
                        if (depth > 0) altEvent = p.next();
                    }
                } else {
                    event = p.next();
                    continue;
                }
            }
            event = p.next();
        }
        return sb.toString();
    }

    // --------------------------------------------------------------- pictures

    /** Consumes a drawing/pict element, collecting its image reference. */
    private PendingImage scanPictureRef(XmlPullParser p, StringBuilder cellText)
            throws Exception {
        PendingImage img = new PendingImage();
        String root = p.getName();
        int depth = 1;
        int event = p.next();
        while (depth > 0 && event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if (root.equals(name)) depth++;
                String ns = p.getNamespace();
                if ("blip".equals(name) && NS_A.equals(ns)) {
                    String id = attr(p, NS_R, "embed");
                    if (id == null) id = attr(p, NS_R, "link");
                    if (id != null && img.relId == null) img.relId = id;
                } else if ("imagedata".equals(name) && NS_V.equals(ns)) {
                    String id = attr(p, NS_R, "id");
                    if (id != null && img.relId == null) img.relId = id;
                } else if ("extent".equals(name) && NS_WP.equals(ns) && img.width == 0) {
                    img.width = longAttr(p, "cx") / 12700f;
                    img.height = longAttr(p, "cy") / 12700f;
                } else if ("ext".equals(name) && NS_A.equals(ns) && img.width == 0) {
                    img.width = longAttr(p, "cx") / 12700f;
                    img.height = longAttr(p, "cy") / 12700f;
                } else if ("txbxContent".equals(name) && cellText != null) {
                    cellText.append(collectTextBoxText(p));
                    event = p.getEventType();
                    if (depth <= 0) break;
                    event = p.next();
                    continue;
                }
            } else if (event == XmlPullParser.END_TAG && root.equals(p.getName())) {
                depth--;
            }
            if (depth > 0) event = p.next();
        }
        return img.relId != null ? img : null;
    }

    private void parsePicture(XmlPullParser p, DocContent.Block block, TextStyle style,
                              Set<String> emittedImages)
            throws Exception {
        String relId = null;
        long extentX = 0;
        long extentY = 0;
        String root = p.getName();
        int depth = 1;
        int event = p.next();
        while (depth > 0 && event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String name = p.getName();
                if (root.equals(name)) depth++;
                String ns = p.getNamespace();
                if ("blip".equals(name) && NS_A.equals(ns)) {
                    String id = attr(p, NS_R, "embed");
                    if (id == null) id = attr(p, NS_R, "link");
                    if (id != null && relId == null) relId = id;
                } else if ("imagedata".equals(name) && NS_V.equals(ns)) {
                    String id = attr(p, NS_R, "id");
                    if (id != null && relId == null) relId = id;
                } else if ("extent".equals(name) && NS_WP.equals(ns) && extentX == 0) {
                    extentX = longAttr(p, "cx");
                    extentY = longAttr(p, "cy");
                } else if ("ext".equals(name) && NS_A.equals(ns) && extentX == 0) {
                    extentX = longAttr(p, "cx");
                    extentY = longAttr(p, "cy");
                } else if ("txbxContent".equals(name)) {
                    parseTextBox(p, block, style);
                    event = p.getEventType();
                    if (depth <= 0) break;
                    event = p.next();
                    continue;
                }
            } else if (event == XmlPullParser.END_TAG && root.equals(p.getName())) {
                depth--;
            }
            if (depth > 0) event = p.next();
        }
        if (relId == null) return;
        if (emittedImages != null && !emittedImages.add(relId)) return;
        Bitmap bitmap = loadImage(relId, extentX > 0 ? extentX / 12700f : 0f);
        if (bitmap == null) return;
        DocContent.Run run = block.addRun();
        style.applyTo(run);
        run.image = bitmap;
        if (extentX > 0 && extentY > 0) {
            run.imageWidth = extentX / 12700f;
            run.imageHeight = extentY / 12700f;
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

    private Bitmap loadImage(String relId, float extentPtWidth) {
        if (imageCache.containsKey(relId)) return imageCache.get(relId);
        String target = relationships.get(relId);
        if (target == null) return null;
        Bitmap bitmap = null;
        try {
            byte[] data = readEntry(zip, target, MAX_IMAGE);
            if (data != null) {
                if (EmfWmfRenderer.isEmfOrWmf(data)) {
                    int targetPx = extentPtWidth > 0
                            ? Math.max(900, Math.min(3600,
                                    Math.round(extentPtWidth / 72f * 350f)))
                            : 2400;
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
        imageCache.put(relId, bitmap);
        return bitmap;
    }

    // ------------------------------------------------------------ text styles

    static final class TextStyle {
        boolean bold;
        boolean italic;
        boolean underline;
        boolean strike;
        boolean superscript;
        boolean subscript;
        boolean monospace;
        float size;

        TextStyle copy() {
            TextStyle s = new TextStyle();
            s.bold = bold;
            s.italic = italic;
            s.underline = underline;
            s.strike = strike;
            s.superscript = superscript;
            s.subscript = subscript;
            s.monospace = monospace;
            s.size = size;
            return s;
        }

        void applyTo(DocContent.Run run) {
            run.bold = bold;
            run.italic = italic;
            run.underline = underline;
            run.strike = strike;
            run.superscript = superscript;
            run.subscript = subscript;
            run.monospace = monospace;
            run.size = size;
        }

        void read(XmlPullParser p) throws Exception {
            int event = p.next();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.END_TAG && isW(p, "rPr")) break;
                if (event == XmlPullParser.START_TAG) {
                    String name = p.getName();
                    if (isW(p, "b")) {
                        bold = booleanVal(p, true);
                    } else if (isW(p, "i")) {
                        italic = booleanVal(p, true);
                    } else if (isW(p, "u")) {
                        String val = attr(p, NS_W, "val");
                        underline = val == null || !"none".equalsIgnoreCase(val);
                    } else if (isW(p, "strike")) {
                        strike = booleanVal(p, true);
                    } else if (isW(p, "sz")) {
                        size = intAttr(p, "val") / 2f;
                    } else if (isW(p, "vertAlign")) {
                        String val = attr(p, NS_W, "val");
                        superscript = "superscript".equalsIgnoreCase(val);
                        subscript = "subscript".equalsIgnoreCase(val);
                    } else if (isW(p, "rFonts")) {
                        String font = attr(p, NS_W, "ascii");
                        if (font == null) font = attr(p, NS_W, "hAnsi");
                        if (font != null && RtfParser.isMonospace(font)) monospace = true;
                    } else if (isW(p, "rStyle")) {
                        // character styles are resolved by the caller through Styles
                    }
                }
                event = p.next();
            }
        }
    }

    private static boolean booleanVal(XmlPullParser p, boolean fallback) {
        String val = attr(p, NS_W, "val");
        if (val == null) return fallback;
        return isTrue(val);
    }

    private static boolean isTrue(String val) {
        String v = val.trim().toLowerCase(Locale.ROOT);
        return v.isEmpty() || "1".equals(v) || "true".equals(v) || "on".equals(v);
    }

    private static int intAttr(XmlPullParser p, String name) {
        String val = attr(p, NS_W, name);
        if (val == null) return 0;
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Integer intAttrOrNull(XmlPullParser p, String name) {
        String val = attr(p, NS_W, name);
        if (val == null) return null;
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Float floatAttrOrNull(XmlPullParser p, String name) {
        String val = attr(p, NS_W, name);
        if (val == null) return null;
        try {
            return Float.parseFloat(val.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static float twips(XmlPullParser p, String name, float fallback) {
        Float value = floatAttrOrNull(p, name);
        return value == null ? fallback : value / 20f;
    }

    private static int alignOf(String value) {
        if (value == null) return DocContent.ALIGN_LEFT;
        switch (value.toLowerCase(Locale.ROOT)) {
            case "center":
                return DocContent.ALIGN_CENTER;
            case "right":
            case "end":
                return DocContent.ALIGN_RIGHT;
            default:
                return DocContent.ALIGN_LEFT;
        }
    }

    // --------------------------------------------------------------- PPr/data

    static final class PPr {
        String styleId;
        String jc;
        Float left;
        Float firstLine;
        Float hanging;
        Float before;
        Float after;
        Float line;
        Integer numId;
        Integer ilvl;
        Integer outline;

        void read(XmlPullParser p) throws Exception {
            int event = p.next();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.END_TAG && isW(p, "pPr")) break;
                if (event == XmlPullParser.START_TAG) {
                    String name = p.getName();
                    if (isW(p, "pStyle")) {
                        styleId = attr(p, NS_W, "val");
                    } else if (isW(p, "jc")) {
                        jc = attr(p, NS_W, "val");
                    } else if (isW(p, "ind")) {
                        if (attr(p, NS_W, "left") != null)
                            left = twips(p, "left", 0f);
                        if (attr(p, NS_W, "firstLine") != null)
                            firstLine = twips(p, "firstLine", 0f);
                        if (attr(p, NS_W, "hanging") != null)
                            hanging = twips(p, "hanging", 0f);
                    } else if (isW(p, "spacing")) {
                        if (attr(p, NS_W, "before") != null)
                            before = twips(p, "before", 0f);
                        if (attr(p, NS_W, "after") != null)
                            after = twips(p, "after", 0f);
                        if (attr(p, NS_W, "line") != null) {
                            float raw = twips(p, "line", 0f);
                            String rule = attr(p, NS_W, "lineRule");
                            if (rule == null || "auto".equalsIgnoreCase(rule)) {
                                float multiplier = raw / 12f;
                                if (multiplier > 0.5f && multiplier < 4f) line = multiplier;
                            }
                        }
                    } else if (isW(p, "numPr")) {
                        readNumPr(p);
                    } else if (isW(p, "outlineLvl")) {
                        int value = intAttr(p, "val");
                        if (value >= 0 && value <= 8) outline = value;
                    } else if (isW(p, "rPr")) {
                        skipElement(p, "rPr");
                    }
                }
                event = p.next();
            }
        }

        private void readNumPr(XmlPullParser p) throws Exception {
            int event = p.next();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.END_TAG && isW(p, "numPr")) break;
                if (event == XmlPullParser.START_TAG) {
                    if (isW(p, "numId")) numId = intAttrOrNull(p, "val");
                    else if (isW(p, "ilvl")) ilvl = intAttrOrNull(p, "val");
                }
                event = p.next();
            }
        }
    }

    // ---------------------------------------------------------------- styles

    static final class Style {
        String id;
        String name;
        String basedOn;
        Boolean bold;
        Boolean italic;
        Boolean underline;
        Float size;
        Integer heading;
        Integer align;
        Float left;
        Float firstLine;
        Float hanging;
        Float before;
        Float after;
        Float line;
        Integer numId;
        Integer ilvl;
        Style resolved;

        Style copy() {
            Style s = new Style();
            s.id = id;
            s.name = name;
            s.basedOn = basedOn;
            s.bold = bold;
            s.italic = italic;
            s.underline = underline;
            s.size = size;
            s.heading = heading;
            s.align = align;
            s.left = left;
            s.firstLine = firstLine;
            s.hanging = hanging;
            s.before = before;
            s.after = after;
            s.line = line;
            s.numId = numId;
            s.ilvl = ilvl;
            return s;
        }

        void mergeFrom(Style other) {
            if (other.bold != null) bold = other.bold;
            if (other.italic != null) italic = other.italic;
            if (other.underline != null) underline = other.underline;
            if (other.size != null) size = other.size;
            if (other.heading != null) heading = other.heading;
            if (other.align != null) align = other.align;
            if (other.left != null) left = other.left;
            if (other.firstLine != null) firstLine = other.firstLine;
            if (other.hanging != null) hanging = other.hanging;
            if (other.before != null) before = other.before;
            if (other.after != null) after = other.after;
            if (other.line != null) line = other.line;
            if (other.numId != null) numId = other.numId;
            if (other.ilvl != null) ilvl = other.ilvl;
        }

        void applyTo(TextStyle text) {
            if (bold != null) text.bold = bold;
            if (italic != null) text.italic = italic;
            if (underline != null) text.underline = underline;
            if (size != null) text.size = size;
        }
    }

    static final class Styles {
        private static final Pattern HEADING = Pattern.compile("heading\\s*([1-9])");
        private final Map<String, Style> map = new HashMap<>();
        private Float defaultSize;
        private String defaultStyleId;

        void read(DocxParser owner) {
            try {
                byte[] xml = readEntry(owner.zip, "word/styles.xml", MAX_XML);
                if (xml == null) return;
                XmlPullParser p = newPullParser(xml);
                int event = p.getEventType();
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        if (isW(p, "style")) {
                            readStyle(p);
                        } else if (isW(p, "docDefaults")) {
                            readDocDefaults(p);
                        }
                    }
                    event = p.next();
                }
            } catch (Throwable ignored) {
            }
        }

        private void readStyle(XmlPullParser p) throws Exception {
            String type = attr(p, NS_W, "type");
            if (type != null && !"paragraph".equals(type)) {
                skipElement(p, "style");
                return;
            }
            Style style = new Style();
            style.id = attr(p, NS_W, "styleId");
            String isDefault = attr(p, NS_W, "default");
            if (isDefault != null && isTrue(isDefault) && "paragraph".equals(type)) {
                defaultStyleId = style.id;
            }
            int event = p.next();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.END_TAG && isW(p, "style")) break;
                if (event == XmlPullParser.START_TAG) {
                    String name = p.getName();
                    if (isW(p, "name")) {
                        style.name = attr(p, NS_W, "val");
                    } else if (isW(p, "basedOn")) {
                        style.basedOn = attr(p, NS_W, "val");
                    } else if (isW(p, "pPr")) {
                        readStylePPr(p, style);
                    } else if (isW(p, "rPr")) {
                        readStyleRPr(p, style);
                    }
                }
                event = p.next();
            }
            if (style.id == null) return;
            String probe = (style.id + " " + (style.name == null ? "" : style.name))
                    .toLowerCase(Locale.ROOT);
            Matcher matcher = HEADING.matcher(probe);
            if (matcher.find()) {
                try {
                    style.heading = Integer.parseInt(matcher.group(1));
                } catch (NumberFormatException ignored) {
                }
            } else if (probe.contains("title") && !probe.contains("subtitle")) {
                style.heading = 1;
            }
            map.put(style.id, style);
        }

        private void readStylePPr(XmlPullParser p, Style style) throws Exception {
            int event = p.next();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.END_TAG && isW(p, "pPr")) break;
                if (event == XmlPullParser.START_TAG) {
                    String name = p.getName();
                    if (isW(p, "jc")) {
                        style.align = alignOf(attr(p, NS_W, "val"));
                    } else if (isW(p, "ind")) {
                        if (attr(p, NS_W, "left") != null)
                            style.left = twips(p, "left", 0f);
                        if (attr(p, NS_W, "firstLine") != null)
                            style.firstLine = twips(p, "firstLine", 0f);
                        if (attr(p, NS_W, "hanging") != null)
                            style.hanging = twips(p, "hanging", 0f);
                    } else if (isW(p, "spacing")) {
                        if (attr(p, NS_W, "before") != null)
                            style.before = twips(p, "before", 0f);
                        if (attr(p, NS_W, "after") != null)
                            style.after = twips(p, "after", 0f);
                        if (attr(p, NS_W, "line") != null) {
                            float raw = twips(p, "line", 0f);
                            String rule = attr(p, NS_W, "lineRule");
                            if (rule == null || "auto".equalsIgnoreCase(rule)) {
                                float multiplier = raw / 12f;
                                if (multiplier > 0.5f && multiplier < 4f) style.line = multiplier;
                            }
                        }
                    } else if (isW(p, "numPr")) {
                        PPr pp = new PPr();
                        pp.readNumPr(p);
                        if (pp.numId != null) style.numId = pp.numId;
                        if (pp.ilvl != null) style.ilvl = pp.ilvl;
                    } else if (isW(p, "outlineLvl")) {
                        int value = intAttr(p, "val");
                        if (value >= 0 && value <= 8) style.heading = value + 1;
                    }
                }
                event = p.next();
            }
        }

        private void readStyleRPr(XmlPullParser p, Style style) throws Exception {
            int event = p.next();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.END_TAG && isW(p, "rPr")) break;
                if (event == XmlPullParser.START_TAG) {
                    String name = p.getName();
                    if (isW(p, "b")) style.bold = booleanVal(p, true);
                    else if (isW(p, "i")) style.italic = booleanVal(p, true);
                    else if (isW(p, "u")) {
                        String val = attr(p, NS_W, "val");
                        style.underline = val == null || !"none".equalsIgnoreCase(val);
                    } else if (isW(p, "sz")) {
                        style.size = intAttr(p, "val") / 2f;
                    }
                }
                event = p.next();
            }
        }

        private void readDocDefaults(XmlPullParser p) throws Exception {
            int depth = 1;
            int event = p.next();
            while (depth > 0 && event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    if (isW(p, "docDefaults")) depth++;
                    else if (isW(p, "sz")) {
                        float size = intAttr(p, "val") / 2f;
                        if (size > 0) defaultSize = size;
                    }
                } else if (event == XmlPullParser.END_TAG && isW(p, "docDefaults")) {
                    depth--;
                }
                if (depth > 0) event = p.next();
            }
        }

        TextStyle defaultTextStyle() {
            TextStyle text = new TextStyle();
            text.size = defaultSize != null ? defaultSize : 11f;
            return text;
        }

        Style resolve(String id) {
            String key = id != null ? id : defaultStyleId;
            if (key == null) return new Style();
            return resolveInternal(key, 0);
        }

        private Style resolveInternal(String id, int depth) {
            if (id == null || depth > 12) return new Style();
            Style style = map.get(id);
            if (style == null) return new Style();
            if (style.resolved != null) return style.resolved;
            Style result = new Style();
            if (style.basedOn != null) {
                result.mergeFrom(resolveInternal(style.basedOn, depth + 1));
            }
            result.mergeFrom(style);
            style.resolved = result;
            return result;
        }
    }

    // ------------------------------------------------------------- numbering

    static final class Numbering {
        private static final class Level {
            String format = "decimal";
            String text;
            int start = 1;
        }

        private static final class Abstract {
            final List<Level> levels = new ArrayList<>();
        }

        private final Map<Integer, Integer> numToAbstract = new HashMap<>();
        private final Map<Integer, Abstract> abstracts = new HashMap<>();
        private final Map<Integer, int[]> counters = new HashMap<>();

        void read(DocxParser owner) {
            try {
                byte[] xml = readEntry(owner.zip, "word/numbering.xml", MAX_XML);
                if (xml == null) return;
                XmlPullParser p = newPullParser(xml);
                int event = p.getEventType();
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        if (isW(p, "abstractNum")) readAbstract(p);
                        else if (isW(p, "num")) readNum(p);
                    }
                    event = p.next();
                }
            } catch (Throwable ignored) {
            }
        }

        private void readAbstract(XmlPullParser p) throws Exception {
            Integer id = intAttrOrNull(p, "abstractNumId");
            Abstract abs = new Abstract();
            int event = p.next();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.END_TAG && isW(p, "abstractNum")) break;
                if (event == XmlPullParser.START_TAG) {
                    if (isW(p, "lvl")) {
                        Integer ilvl = intAttrOrNull(p, "ilvl");
                        if (ilvl != null && ilvl >= 0 && ilvl < 9) {
                            Level level = readLevel(p);
                            while (abs.levels.size() <= ilvl) abs.levels.add(new Level());
                            abs.levels.set(ilvl, level);
                        } else {
                            skipElement(p, "lvl");
                        }
                    }
                }
                event = p.next();
            }
            if (id != null) abstracts.put(id, abs);
        }

        private Level readLevel(XmlPullParser p) throws Exception {
            Level level = new Level();
            int event = p.next();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.END_TAG && isW(p, "lvl")) break;
                if (event == XmlPullParser.START_TAG) {
                    if (isW(p, "start")) {
                        int value = intAttr(p, "val");
                        if (value > 0) level.start = value;
                    } else if (isW(p, "numFmt")) {
                        String value = attr(p, NS_W, "val");
                        if (value != null) level.format = value;
                    } else if (isW(p, "lvlText")) {
                        level.text = attr(p, NS_W, "val");
                    }
                }
                event = p.next();
            }
            return level;
        }

        private void readNum(XmlPullParser p) throws Exception {
            Integer numId = intAttrOrNull(p, "numId");
            Integer abstractId = null;
            int event = p.next();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.END_TAG && isW(p, "num")) break;
                if (event == XmlPullParser.START_TAG) {
                    if (isW(p, "abstractNumId")) {
                        abstractId = intAttrOrNull(p, "val");
                    }
                }
                event = p.next();
            }
            if (numId != null && abstractId != null) numToAbstract.put(numId, abstractId);
        }

        String marker(int numId, int ilvl) {
            Integer abstractId = numToAbstract.get(numId);
            if (abstractId == null) return null;
            Abstract abs = abstracts.get(abstractId);
            if (abs == null || ilvl < 0 || ilvl >= abs.levels.size()) return null;
            Level level = abs.levels.get(ilvl);
            int[] values = counters.get(numId);
            if (values == null) {
                values = new int[9];
                counters.put(numId, values);
            }
            if (values[ilvl] == 0) values[ilvl] = level.start;
            else values[ilvl]++;
            for (int i = ilvl + 1; i < 9; i++) values[i] = 0;

            if (level.text == null || level.text.isEmpty()) {
                if ("bullet".equalsIgnoreCase(level.format)) return "\u2022";
                return formatNumber(values[ilvl], level.format) + ".";
            }
            String text = level.text;
            if ("bullet".equalsIgnoreCase(level.format)) {
                return "\u2022";
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '%' && i + 1 < text.length()
                        && Character.isDigit(text.charAt(i + 1))) {
                    int levelIndex = text.charAt(i + 1) - '1';
                    if (levelIndex >= 0 && levelIndex < 9) {
                        int value = values[levelIndex];
                        if (value == 0) {
                            Abstract parent = abstracts.get(abstractId);
                            value = levelIndex < parent.levels.size()
                                    ? parent.levels.get(levelIndex).start : 1;
                        }
                        String format = level.format;
                        if (levelIndex < abs.levels.size()) {
                            format = abs.levels.get(levelIndex).format;
                        }
                        sb.append(formatNumber(value, format));
                    }
                    i++;
                } else if (c == '\uF0B7' || c == '\uF0A7' || c == 'o') {
                    sb.append('\u2022');
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        private static String formatNumber(int value, String format) {
            if (format == null) return String.valueOf(value);
            switch (format.toLowerCase(Locale.ROOT)) {
                case "lowerletter":
                    return letters(value).toLowerCase(Locale.ROOT);
                case "upperletter":
                    return letters(value).toUpperCase(Locale.ROOT);
                case "lowerroman":
                    return roman(value).toLowerCase(Locale.ROOT);
                case "upperroman":
                    return roman(value).toUpperCase(Locale.ROOT);
                case "bullet":
                    return "\u2022";
                case "none":
                    return "";
                default:
                    return String.valueOf(value);
            }
        }

        private static String letters(int value) {
            StringBuilder sb = new StringBuilder();
            int v = Math.max(1, value);
            while (v > 0) {
                v--;
                sb.insert(0, (char) ('a' + (v % 26)));
                v /= 26;
            }
            return sb.toString();
        }

        private static String roman(int value) {
            int[] values = {1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1};
            String[] symbols = {"m", "cm", "d", "cd", "c", "xc", "l", "xl", "x",
                    "ix", "v", "iv", "i"};
            StringBuilder sb = new StringBuilder();
            int v = Math.max(1, value);
            for (int i = 0; i < values.length; i++) {
                while (v >= values[i]) {
                    sb.append(symbols[i]);
                    v -= values[i];
                }
            }
            return sb.toString();
        }
    }

    // -------------------------------------------------------------- leftovers

    static boolean isDocx(File file) {
        ZipFile zip = null;
        try {
            zip = new ZipFile(file);
            return zip.getEntry("word/document.xml") != null;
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
}
