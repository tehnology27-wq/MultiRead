package com.opencode.pdfreader;

import com.tom_roush.pdfbox.pdmodel.PDDocument;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.Locale;

/**
 * Detects and converts the supported non-PDF formats into a temporary PDF.
 */
final class DocumentConverter {
    enum Format {
        PDF, DOC, DOCX, TXT, RTF, XLS, XLSX, CSV, JPG, PNG, TIFF, BMP, SVG, DWG, DXF, DJVU, MD, PPT, PPTX, CHM, HTML, FRF, UNKNOWN
    }

    static final class UnsupportedFormatException extends IOException {
        UnsupportedFormatException(String message) {
            super(message);
        }
    }

    static final class ConversionException extends IOException {
        ConversionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Thrown when the user cancels a long conversion (DJVU/DWG). */
    static final class ConversionCancelledException extends IOException {
        ConversionCancelledException() {
            super("Conversion cancelled");
        }
    }

    /** Conversion progress + cancellation plumbing (null = no progress). */
    interface ProgressCallback {
        void onProgress(int done, int total);

        boolean isCancelled();
    }

    /** First PDF page of a spreadsheet sheet. */
    static final class SheetMark {
        final String name;
        final int page;

        SheetMark(String name, int page) {
            this.name = name;
            this.page = page;
        }
    }

    private static final int MAX_TEXT = 64 * 1024 * 1024;
    private static final int MAX_LINES = 250_000;

    private DocumentConverter() {
    }

    static Format detect(File file, String name) {
        byte[] head = readHead(file, 16);
        if (head.length >= 4 && head[0] == '%' && head[1] == 'P' && head[2] == 'D'
                && head[3] == 'F') {
            return Format.PDF;
        }
        if (head.length >= 4 && head[0] == 'I' && head[1] == 'T' && head[2] == 'S'
                && head[3] == 'F') {
            return Format.CHM;
        }
        if (head.length >= 2 && head[0] == 'P' && head[1] == 'K') {
            if (DocxParser.isDocx(file)) return Format.DOCX;
            if (XlsxParser.isXlsx(file)) return Format.XLSX;
            if (PptxParser.isPptx(file)) return Format.PPTX;
            return Format.UNKNOWN;
        }
        if (head.length >= 5 && head[0] == '{' && head[1] == '\\'
                && (head[2] == 'r' || head[2] == 'R')
                && (head[3] == 't' || head[3] == 'T')
                && (head[4] == 'f' || head[4] == 'F')) {
            return Format.RTF;
        }
        if (head.length >= 8 && (head[0] & 0xFF) == 0xD0 && (head[1] & 0xFF) == 0xCF
                && (head[2] & 0xFF) == 0x11 && (head[3] & 0xFF) == 0xE0) {
            if (isOleWorkbook(file)) return Format.XLS;
            if (PptParser.hasPowerPointStream(file)) return Format.PPT;
            return Format.DOC;
        }
        if (head.length >= 12 && head[0] == 'A' && head[1] == 'T' && head[2] == '&'
                && head[3] == 'T' && head[8] == 'D' && head[9] == 'J'
                && head[10] == 'V' && (head[11] == 'U' || head[11] == 'M')) {
            return Format.DJVU;
        }
        if (head.length >= 4 && head[0] == 'F' && head[1] == 'R' && head[2] == '5'
                && head[3] == 'S') {
            return Format.FRF;
        }
        if (head.length >= 4 && head[0] == 'A' && head[1] == 'C' && head[2] == '1'
                && head[3] == '0') {
            return Format.DWG;
        }
        String extension = extension(name);
        // HTML pages may embed inline <svg> near the top, so check the
        // extension before the loose SVG content sniffing.
        if (isHtmlExtension(extension)) return Format.HTML;
        if (isSvgFile(file)) return Format.SVG;
        if (head.length >= 3 && (head[0] & 0xFF) == 0xFF && (head[1] & 0xFF) == 0xD8
                && (head[2] & 0xFF) == 0xFF) {
            return Format.JPG;
        }
        if (head.length >= 4 && (head[0] & 0xFF) == 0x89 && head[1] == 'P'
                && head[2] == 'N' && head[3] == 'G') {
            return Format.PNG;
        }
        if (head.length >= 2 && head[0] == 'B' && head[1] == 'M') {
            return Format.BMP;
        }
        if (head.length >= 4 && ((head[0] == 'I' && head[1] == 'I'
                && head[2] == 42 && head[3] == 0)
                || (head[0] == 'M' && head[1] == 'M'
                && head[2] == 0 && head[3] == 42))) {
            return Format.TIFF;
        }
        if ("csv".equals(extension) || "tsv".equals(extension)) return Format.CSV;
        if ("txt".equals(extension) || "text".equals(extension)) return Format.TXT;
        if ("jpg".equals(extension) || "jpeg".equals(extension)) return Format.JPG;
        if ("png".equals(extension)) return Format.PNG;
        if ("tif".equals(extension) || "tiff".equals(extension)) return Format.TIFF;
        if ("bmp".equals(extension)) return Format.BMP;
        if ("svg".equals(extension)) return Format.SVG;
        if ("dwg".equals(extension) || "dwt".equals(extension)) return Format.DWG;
        if ("dxf".equals(extension)) return Format.DXF;
        if ("djvu".equals(extension) || "djv".equals(extension)) return Format.DJVU;
        if ("frf".equals(extension)) return Format.FRF;
        if ("md".equals(extension) || "markdown".equals(extension)) return Format.MD;
        if ("chm".equals(extension)) return Format.CHM;
        if ("ppt".equals(extension) || "pps".equals(extension) || "pot".equals(extension)) {
            return Format.PPT;
        }
        if ("pptx".equals(extension) || "pptm".equals(extension)
                || "ppsx".equals(extension) || "ppsm".equals(extension)
                || "potx".equals(extension) || "potm".equals(extension)) {
            return Format.PPTX;
        }
        if (looksLikeHtml(file)) return Format.HTML;
        return Format.UNKNOWN;
    }

    static boolean isHtmlName(String name) {
        return isHtmlExtension(extension(name));
    }

    private static boolean isHtmlExtension(String extension) {
        return "html".equals(extension) || "htm".equals(extension)
                || "xhtml".equals(extension) || "xht".equals(extension)
                || "shtml".equals(extension);
    }

    /** Content sniffing for HTML files without a telling extension. */
    private static boolean looksLikeHtml(File file) {
        byte[] head = readHead(file, 2048);
        int n = head.length;
        int i = 0;
        if (n >= 3 && (head[0] & 0xFF) == 0xEF && (head[1] & 0xFF) == 0xBB
                && (head[2] & 0xFF) == 0xBF) {
            i = 3;
        }
        while (i < n && (head[i] == ' ' || head[i] == '\t' || head[i] == '\r'
                || head[i] == '\n')) {
            i++;
        }
        if (i >= n) return false;
        String text = new String(head, i, Math.min(n - i, 1024),
                Charset.forName("ISO-8859-1")).toLowerCase(Locale.ROOT);
        if (text.startsWith("<!doctype html") || text.startsWith("<html")
                || text.startsWith("<head") || text.startsWith("<body")) {
            return true;
        }
        if (text.startsWith("<?xml") || text.startsWith("<!--")) {
            int lt = text.indexOf("<html");
            return lt >= 0 && lt < 1500;
        }
        return false;
    }

    static java.util.List<SheetMark> convert(File source, String displayName, File destination,
                                            FontSource fonts, String emptyNotice)
            throws IOException {
        return convert(source, displayName, destination, fonts, emptyNotice, null);
    }

    static java.util.List<SheetMark> convert(File source, String displayName, File destination,
                                            FontSource fonts, String emptyNotice,
                                            ProgressCallback progress)
            throws IOException {
        if (progress != null && progress.isCancelled()) {
            throw new ConversionCancelledException();
        }
        Format format = detect(source, displayName);
        if (format == Format.DJVU) {
            return convertDjVu(source, displayName, destination, fonts, progress);
        }
        // DWG/DXF are written as true vector PDF (crisp at any zoom);
        // the bitmap path below remains as a fallback.
        if (format == Format.DWG) {
            File tmp = DwgParser.tryConvertToDxf(source, progress);
            if (tmp != null) {
                boolean ok = false;
                try {
                    ok = DxfParser.writeVectorPdf(tmp, destination, fonts,
                            progress, true);
                } catch (ConversionCancelledException e) {
                    tmp.delete();
                    destination.delete();
                    throw e;
                } catch (Throwable ignored) {
                    ok = false;
                } finally {
                    tmp.delete();
                }
                if (ok) return java.util.Collections.emptyList();
                destination.delete();
            }
        }
        if (format == Format.DXF) {
            boolean ok = false;
            try {
                ok = DxfParser.writeVectorPdf(source, destination, fonts,
                        progress, false);
            } catch (ConversionCancelledException e) {
                destination.delete();
                throw e;
            } catch (Throwable ignored) {
                ok = false;
            }
            if (ok) return java.util.Collections.emptyList();
            destination.delete();
        }
        DocContent content;
        try {
            switch (format) {
                case TXT:
                    content = parseText(source);
                    break;
                case RTF:
                    content = RtfParser.parse(source);
                    break;
                case DOCX:
                    content = DocxParser.parse(source);
                    break;
                case DOC:
                    content = DocParser.parse(source);
                    break;
                case XLSX:
                    content = XlsxParser.parse(source);
                    break;
                case XLS:
                    content = XlsParser.parse(source);
                    break;
                case CSV:
                    content = CsvParser.parse(source);
                    break;
                case JPG:
                case PNG:
                case BMP:
                    content = ImageFileParser.parseRaster(source);
                    break;
                case TIFF:
                    content = TiffParser.parse(source);
                    break;
                case SVG:
                    content = SvgParser.parse(source);
                    break;
                case DWG:
                    content = DwgParser.parse(source, progress);
                    break;
                case DXF:
                    content = DxfParser.parse(source, false, progress);
                    break;
                case MD:
                    content = MdParser.parse(source);
                    break;
                case PPTX:
                    content = PptxParser.parse(source);
                    break;
                case PPT:
                    content = PptParser.parse(source);
                    break;
                case CHM:
                    content = ChmParser.parse(source, progress);
                    break;
                case HTML:
                    content = HtmlFileParser.parse(source, progress);
                    break;
                case FRF:
                    content = parseFrf(source);
                    break;
                case PDF:
                    throw new UnsupportedFormatException("Already a PDF");
                default:
                    throw new UnsupportedFormatException("Unsupported document format");
            }
        } catch (UnsupportedFormatException e) {
            throw e;
        } catch (ConversionCancelledException e) {
            throw e;
        } catch (Throwable t) {
            throw new ConversionException("Could not read the document", t);
        }

        if (progress != null && progress.isCancelled()) {
            throw new ConversionCancelledException();
        }

        if (content.isEmpty() && emptyNotice != null && !emptyNotice.isEmpty()) {
            DocContent.Block block = content.newBlock();
            DocContent.Run run = block.addRun();
            run.text = emptyNotice;
            run.italic = true;
            run.size = 11f;
        }

        PDDocument pdf = new PDDocument();
        java.util.List<SheetMark> marks = java.util.Collections.emptyList();
        try {
            DocPdfWriter writer = new DocPdfWriter(pdf, fonts);
            writer.write(content, displayName);
            marks = writer.getSheetMarks();
            pdf.save(destination);
        } catch (Throwable t) {
            destination.delete();
            throw new ConversionException("Could not build the PDF", t);
        } finally {
            try {
                pdf.close();
            } catch (IOException ignored) {
            }
        }
        return marks;
    }

    private static java.util.List<SheetMark> convertDjVu(File source, String displayName,
                                                         File destination,
                                                         FontSource fonts,
                                                         ProgressCallback progress)
            throws IOException {
        if (!DjvuParser.isAvailable()) {
            throw new UnsupportedFormatException(
                    "DjVu decoder unavailable: " + DjvuParser.loadError());
        }
        int count = DjvuParser.pageCount(source);
        if (count <= 0) {
            throw new ConversionException("Could not read DjVu", null);
        }
        if (count > 500) count = 500;
        PDDocument pdf = new PDDocument();
        DjvuParser.PageIterator pages =
                new DjvuParser.PageIterator(source, count, 1200);
        if (!pages.isOpen()) {
            try {
                pdf.close();
            } catch (IOException ignored) {
            }
            throw new ConversionException("Could not open DjVu", null);
        }
        try {
            DocPdfWriter writer = new DocPdfWriter(pdf, fonts);
            writer.writeImages(pages, displayName, progress, count);
            pdf.save(destination);
        } catch (ConversionCancelledException e) {
            destination.delete();
            throw e;
        } catch (Throwable t) {
            destination.delete();
            throw new ConversionException("Could not build the PDF", t);
        } finally {
            try {
                pdf.close();
            } catch (IOException ignored) {
            }
        }
        return java.util.Collections.emptyList();
    }

    /**
     * FRF files with the FR5S magic are tiny per-page metadata
     * sidecars (dimensions/dpi/hash) for scanned TIFF pages; they
     * carry no image data themselves. Opening one means opening the
     * TIFF page with the same base name in the same folder.
     */
    private static DocContent parseFrf(File source) throws IOException {
        File companion = findFrfCompanionTiff(source);
        if (companion == null) {
            throw new ConversionException("FRF companion TIFF not found", null);
        }
        return TiffParser.parse(companion);
    }

    static File findFrfCompanionTiff(File frf) {
        if (frf == null) return null;
        File dir = frf.getParentFile();
        if (dir == null) return null;
        String name = frf.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String[] exts = {".tif", ".tiff", ".TIF", ".TIFF"};
        for (String ext : exts) {
            File cand = new File(dir, base + ext);
            if (cand.isFile() && cand.canRead()) return cand;
        }
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                String fn = f.getName();
                if (f.isFile() && (fn.equalsIgnoreCase(base + ".tif")
                        || fn.equalsIgnoreCase(base + ".tiff"))) {
                    return f;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ text

    private static DocContent parseText(File file) throws IOException {
        long length = file.length();
        if (length <= 0) throw new UnsupportedFormatException("Empty file");
        if (length > MAX_TEXT) throw new UnsupportedFormatException("Text file is too large");
        byte[] data = new byte[(int) length];
        InputStream in = new FileInputStream(file);
        try {
            int offset = 0;
            while (offset < data.length) {
                int read = in.read(data, offset, data.length - offset);
                if (read < 0) break;
                offset += read;
            }
        } finally {
            in.close();
        }
        String text = decode(data);
        DocContent content = new DocContent();
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        int count = 0;
        for (String line : lines) {
            if (++count > MAX_LINES) break;
            DocContent.Block block = content.newBlock();
            block.preformatted = true;
            block.spaceBefore = 0f;
            block.spaceAfter = 0f;
            block.lineSpacing = 1f;
            if (!line.isEmpty()) {
                DocContent.Run run = block.addRun();
                run.text = line.replace("\t", "    ");
                run.size = 10.5f;
            }
        }
        return content;
    }

    static String decode(byte[] data) {
        if (data.length >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB
                && (data[2] & 0xFF) == 0xBF) {
            return new String(data, 3, data.length - 3, Charset.forName("UTF-8"));
        }
        if (data.length >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xFE) {
            return new String(data, 2, data.length - 2,
                    java.nio.charset.StandardCharsets.UTF_16LE);
        }
        if (data.length >= 2 && (data[0] & 0xFF) == 0xFE && (data[1] & 0xFF) == 0xFF) {
            return new String(data, 2, data.length - 2,
                    java.nio.charset.StandardCharsets.UTF_16BE);
        }
        if (looksLikeUtf16(data)) {
            return new String(data, 0, data.length & ~1,
                    data[0] == 0 ? java.nio.charset.StandardCharsets.UTF_16BE
                            : java.nio.charset.StandardCharsets.UTF_16LE);
        }
        try {
            return Charset.forName("UTF-8").newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            return new String(data, Charset.forName("windows-1251"));
        }
    }

    private static boolean looksLikeUtf16(byte[] data) {
        int sample = Math.min(data.length, 2048);
        if (sample < 4) return false;
        int evenZeros = 0;
        int oddZeros = 0;
        for (int i = 0; i < sample; i++) {
            if (data[i] == 0) {
                if ((i & 1) == 0) evenZeros++;
                else oddZeros++;
            }
        }
        int pairs = sample / 2;
        return oddZeros > pairs / 2 || (data[0] == 0 && evenZeros > pairs / 2);
    }

    private static boolean isSvgFile(File file) {
        byte[] head = readHead(file, 4096);
        String text = new String(head, Charset.forName("US-ASCII"));
        return text.contains("<svg");
    }

    private static boolean isOleWorkbook(File file) {
        OleFile ole = null;
        try {
            ole = new OleFile(file);
            return ole.hasStream("Workbook") || ole.hasStream("Book");
        } catch (Throwable t) {
            return false;
        } finally {
            if (ole != null) {
                try {
                    ole.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ----------------------------------------------------- spreadsheet utils

    static boolean isDateNumFmt(int fmtId) {
        switch (fmtId) {
            case 14: case 15: case 16: case 17: case 18: case 19: case 20:
            case 21: case 22: case 27: case 28: case 29: case 30: case 31:
            case 32: case 33: case 34: case 35: case 36: case 45: case 46:
            case 47: case 50: case 57:
                return true;
            default:
                return fmtId >= 165;
        }
    }

    static boolean isDateFormatCode(String code) {
        if (code == null) return false;
        String c = code.toLowerCase(Locale.ROOT);
        // Remove quoted literals and bracketed sections before probing.
        StringBuilder sb = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < c.length(); i++) {
            char ch = c.charAt(i);
            if (ch == '"') inQuote = !inQuote;
            else if (!inQuote && ch != '[' && ch != ']') sb.append(ch);
        }
        String s = sb.toString();
        boolean hasY = s.contains("yy") || s.indexOf('y') >= 0;
        boolean hasD = s.contains("dd") || s.indexOf('d') >= 0;
        boolean hasM = s.indexOf('m') >= 0;
        boolean hasH = s.indexOf('h') >= 0;
        boolean hasS = s.indexOf('s') >= 0;
        return (hasY && (hasD || hasM)) || (hasD && hasM) || (hasH && hasS && !s.contains("%"));
    }

    static String formatExcelNumber(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        try {
            double v = Double.parseDouble(s);
            if (Double.isNaN(v) || Double.isInfinite(v)) return s;
            if (v == Math.rint(v) && Math.abs(v) < 1e15) {
                return Long.toString(Math.round(v));
            }
            return new java.math.BigDecimal(s).stripTrailingZeros().toPlainString();
        } catch (RuntimeException e) {
            return s;
        }
    }

    static String formatExcelNumber(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "";
        if (v == Math.rint(v) && Math.abs(v) < 1e15) {
            return Long.toString(Math.round(v));
        }
        return java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    static String excelDateString(double serial, boolean date1904) {
        try {
            long days = (long) Math.floor(serial);
            double frac = serial - days;
            java.time.LocalDate base = date1904
                    ? java.time.LocalDate.of(1904, 1, 1)
                    : java.time.LocalDate.of(1899, 12, 30);
            java.time.LocalDate date = base.plusDays(days);
            String text = date.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy"));
            if (frac > 0.00001) {
                long seconds = Math.round(frac * 86400.0);
                long hh = seconds / 3600;
                long mm = (seconds % 3600) / 60;
                long ss = seconds % 60;
                text += String.format(Locale.ROOT, " %02d:%02d", hh, mm);
                if (ss != 0) text += String.format(Locale.ROOT, ":%02d", ss);
            }
            return text;
        } catch (Throwable t) {
            return formatExcelNumber(serial);
        }
    }

    // --------------------------------------------------------------- helpers

    static String extension(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "";
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    static String label(String name) {
        switch (extension(name)) {
            case "pdf":
                return "PDF";
            case "doc":
                return "DOC";
            case "docx":
            case "docm":
                return "DOCX";
            case "rtf":
                return "RTF";
            case "txt":
            case "text":
                return "TXT";
            case "xls":
                return "XLS";
            case "xlsx":
            case "xlsm":
                return "XLSX";
            case "csv":
            case "tsv":
                return "CSV";
            case "jpg":
            case "jpeg":
                return "JPG";
            case "png":
                return "PNG";
            case "tif":
            case "tiff":
                return "TIFF";
            case "bmp":
                return "BMP";
            case "svg":
                return "SVG";
            case "dwg":
            case "dwt":
                return "DWG";
            case "dxf":
                return "DXF";
            case "djvu":
            case "djv":
                return "DJVU";
            case "md":
            case "markdown":
                return "MD";
            case "ppt":
            case "pps":
            case "pot":
                return "PPT";
            case "pptx":
            case "pptm":
            case "ppsx":
            case "ppsm":
            case "potx":
            case "potm":
                return "PPTX";
            case "chm":
                return "CHM";
            case "frf":
                return "FRF";
            case "html":
            case "htm":
            case "xhtml":
            case "xht":
            case "shtml":
                return "HTML";
            default:
                return "PDF";
        }
    }

    static boolean isSupportedName(String name) {
        switch (extension(name)) {
            case "pdf":
            case "doc":
            case "docx":
            case "docm":
            case "rtf":
            case "txt":
            case "text":
            case "xls":
            case "xlsx":
            case "xlsm":
            case "csv":
            case "tsv":
            case "jpg":
            case "jpeg":
            case "png":
            case "tif":
            case "tiff":
            case "bmp":
            case "svg":
            case "dwg":
            case "dwt":
            case "dxf":
            case "djvu":
            case "djv":
            case "md":
            case "markdown":
            case "zip":
            case "rar":
            case "ppt":
            case "pps":
            case "pot":
            case "pptx":
            case "pptm":
            case "ppsx":
            case "ppsm":
            case "potx":
            case "potm":
            case "chm":
            case "frf":
            case "html":
            case "htm":
            case "xhtml":
            case "xht":
            case "shtml":
                return true;
            default:
                return false;
        }
    }

    static String label(Format format) {
        switch (format) {
            case DOC:
                return "DOC";
            case DOCX:
                return "DOCX";
            case TXT:
                return "TXT";
            case RTF:
                return "RTF";
            case XLS:
                return "XLS";
            case XLSX:
                return "XLSX";
            case CSV:
                return "CSV";
            case JPG:
                return "JPG";
            case PNG:
                return "PNG";
            case TIFF:
                return "TIFF";
            case BMP:
                return "BMP";
            case SVG:
                return "SVG";
            case DWG:
                return "DWG";
            case DXF:
                return "DXF";
            case DJVU:
                return "DJVU";
            case MD:
                return "MD";
            case PPT:
                return "PPT";
            case PPTX:
                return "PPTX";
            case CHM:
                return "CHM";
            case HTML:
                return "HTML";
            case FRF:
                return "FRF";
            case PDF:
                return "PDF";
            default:
                return "";
        }
    }

    private static byte[] readHead(File file, int length) {
        byte[] head = new byte[length];
        InputStream in = null;
        try {
            in = new FileInputStream(file);
            int offset = 0;
            while (offset < length) {
                int read = in.read(head, offset, length - offset);
                if (read < 0) break;
                offset += read;
            }
            if (offset == length) return head;
            byte[] smaller = new byte[offset];
            System.arraycopy(head, 0, smaller, 0, offset);
            return smaller;
        } catch (Throwable t) {
            return new byte[0];
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
