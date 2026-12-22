package com.opencode.pdfreader;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Small RTF reader. It keeps character formatting, paragraph breaks,
 * alignment and indents, and decodes code-page escapes (CP1251 etc.).
 * Pictures and fields are skipped.
 */
final class RtfParser {
    private static final int MAX_INPUT = 40 * 1024 * 1024;
    private static final int MAX_CHARS = 8_000_000;
    private static final Set<String> SKIP_DESTINATIONS = new HashSet<>();

    static {
        String[] skip = {
                "colortbl", "stylesheet", "info", "pict", "object", "header", "headerl",
                "headerr", "headerf", "footer", "footerl", "footerr", "footerf",
                "footnote", "annotation", "atnid", "atnauthor", "bkmkstart", "bkmkend",
                "xe", "tc", "tx", "fldinst", "shpinst", "shppict", "nonshppict",
                "themedata", "colorschememapping", "latentstyles", "datastore",
                "generator", "listtable", "listoverridetable", "rsidtbl", "xmlnstbl",
                "mmathpr", "filetbl", "revtbl", "pnseclvl", "pgdsctbl", "wgrffmtfilter",
                "template", "docvar", "userprops", "author"
        };
        for (String s : skip) SKIP_DESTINATIONS.add(s);
    }

    private static final class State {
        boolean bold;
        boolean italic;
        boolean underline;
        boolean strike;
        boolean hidden;
        boolean mono;
        float size = 12f;
        int font;
        int align = DocContent.ALIGN_LEFT;
        float leftIndent;
        float firstLine;
        int outline = -1;
        int uc = 1;

        State copy() {
            State s = new State();
            s.bold = bold;
            s.italic = italic;
            s.underline = underline;
            s.strike = strike;
            s.hidden = hidden;
            s.mono = mono;
            s.size = size;
            s.font = font;
            s.align = align;
            s.leftIndent = leftIndent;
            s.firstLine = firstLine;
            s.outline = outline;
            s.uc = uc;
            return s;
        }
    }

    private final byte[] data;
    private int pos;
    private int chars;
    private State state = new State();
    private final Deque<State> stack = new ArrayDeque<>();
    private final DocContent content = new DocContent();
    private DocContent.Block block;
    private final StringBuilder runBuffer = new StringBuilder();
    private State runState;
    private int skipRemaining;
    private int ansicpg = 1252;
    private final Map<Integer, Charset> fontCharsets = new HashMap<>();
    private final Map<Integer, String> fontNames = new HashMap<>();

    private RtfParser(byte[] data) {
        this.data = data;
    }

    static DocContent parse(File file) throws IOException {
        long size = file.length();
        if (size > MAX_INPUT) throw new IOException("RTF file is too large");
        byte[] data = new byte[(int) size];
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
        RtfParser parser = new RtfParser(data);
        parser.parseGroup();
        parser.flushParagraph();
        parser.dropTrailingEmpty();
        return parser.content;
    }

    private void parseGroup() {
        while (pos < data.length) {
            int c = data[pos] & 0xFF;
            if (c == '{') {
                pos++;
                flushText();
                String destination = peekDestination();
                if ("*".equals(destination) || (destination != null
                        && SKIP_DESTINATIONS.contains(destination))) {
                    skipGroup();
                    continue;
                }
                if ("fonttbl".equals(destination)) {
                    parseFontTable();
                    continue;
                }
                stack.push(state.copy());
                parseGroup();
                flushText();
                if (!stack.isEmpty()) state = stack.pop();
            } else if (c == '}') {
                pos++;
                return;
            } else if (c == '\\') {
                parseControl();
            } else if (c == '\r' || c == '\n') {
                pos++;
            } else {
                int start = pos;
                while (pos < data.length) {
                    int n = data[pos] & 0xFF;
                    if (n == '{' || n == '}' || n == '\\' || n == '\r' || n == '\n') break;
                    pos++;
                }
                appendBytes(start, pos - start);
            }
        }
    }

    private String peekDestination() {
        int p = pos;
        while (p < data.length) {
            int c = data[p] & 0xFF;
            if (c == ' ' || c == '\r' || c == '\n' || c == '\t') {
                p++;
            } else {
                break;
            }
        }
        if (p >= data.length || data[p] != '\\') return null;
        p++;
        if (p < data.length && data[p] == '*') return "*";
        int start = p;
        while (p < data.length && isLetter(data[p] & 0xFF)) p++;
        if (p == start) return null;
        return new String(data, start, p - start, Charset.forName("US-ASCII"))
                .toLowerCase(Locale.ROOT);
    }

    private void skipGroup() {
        int depth = 1;
        while (pos < data.length && depth > 0) {
            int c = data[pos] & 0xFF;
            if (c == '{') {
                depth++;
                pos++;
            } else if (c == '}') {
                depth--;
                pos++;
            } else if (c == '\\') {
                pos++;
                if (pos < data.length) {
                    int n = data[pos] & 0xFF;
                    if (n == '\'') {
                        pos += 3;
                    } else if (isLetter(n)) {
                        while (pos < data.length && isLetter(data[pos] & 0xFF)) pos++;
                        if (pos < data.length && data[pos] == ' ') pos++;
                    } else {
                        pos++;
                    }
                }
            } else {
                pos++;
            }
        }
    }

    private void parseFontTable() {
        int depth = 1;
        int current = -1;
        int charset = -1;
        int cpg = -1;
        StringBuilder name = new StringBuilder();
        while (pos < data.length && depth > 0) {
            int c = data[pos] & 0xFF;
            if (c == '{') {
                depth++;
                pos++;
            } else if (c == '}') {
                depth--;
                pos++;
            } else if (c == '\\') {
                pos++;
                if (pos >= data.length) break;
                int n = data[pos] & 0xFF;
                if (n == '\'') {
                    pos += 3;
                } else if (!isLetter(n)) {
                    pos++;
                } else {
                    int start = pos;
                    while (pos < data.length && isLetter(data[pos] & 0xFF)) pos++;
                    String word = new String(data, start, pos - start,
                            Charset.forName("US-ASCII")).toLowerCase(Locale.ROOT);
                    int value = 0;
                    boolean has = false;
                    while (pos < data.length && Character.isDigit((char) (data[pos] & 0xFF))) {
                        value = value * 10 + (data[pos] - '0');
                        has = true;
                        pos++;
                    }
                    if (pos < data.length && data[pos] == ' ') pos++;
                    if ("f".equals(word) && has) {
                        if (current >= 0) commitFont(current, charset, cpg, name.toString());
                        current = value;
                        charset = -1;
                        cpg = -1;
                        name.setLength(0);
                    } else if ("fcharset".equals(word) && has) {
                        charset = value;
                    } else if ("cpg".equals(word) && has) {
                        cpg = value;
                    }
                }
            } else if (c == ';') {
                pos++;
                if (current >= 0) {
                    commitFont(current, charset, cpg, name.toString());
                    current = -1;
                    name.setLength(0);
                }
            } else {
                if (current >= 0 && name.length() < 120) name.append((char) c);
                pos++;
            }
        }
        if (current >= 0) commitFont(current, charset, cpg, name.toString());
    }

    private void commitFont(int index, int charset, int cpg, String name) {
        Charset cs = (charset > 0 || cpg > 0) ? charsetFor(charset, cpg) : null;
        if (cs != null) fontCharsets.put(index, cs);
        if (name != null) fontNames.put(index, name.trim());
    }

    private void parseControl() {
        pos++;
        if (pos >= data.length) return;
        int c = data[pos] & 0xFF;
        if (c == '\'') {
            pos++;
            int value = readHex();
            if (value < 0) return;
            if (skipRemaining > 0) {
                skipRemaining--;
                return;
            }
            appendBytes(new byte[]{(byte) value});
            return;
        }
        if (!isLetter(c)) {
            pos++;
            switch (c) {
                case '\\':
                case '{':
                case '}':
                    appendChar((char) c);
                    break;
                case '~':
                    appendChar('\u00A0');
                    break;
                case '_':
                    appendChar('-');
                    break;
                case '-':
                case '\r':
                case '\n':
                    break;
                case '*':
                    break;
                default:
                    break;
            }
            return;
        }

        int start = pos;
        while (pos < data.length && isLetter(data[pos] & 0xFF)) pos++;
        String word = new String(data, start, pos - start,
                Charset.forName("US-ASCII")).toLowerCase(Locale.ROOT);
        boolean negative = false;
        if (pos < data.length && data[pos] == '-') {
            negative = true;
            pos++;
        }
        int value = 0;
        boolean hasValue = false;
        while (pos < data.length && Character.isDigit((char) (data[pos] & 0xFF))) {
            value = value * 10 + (data[pos] - '0');
            hasValue = true;
            pos++;
        }
        if (pos < data.length && data[pos] == ' ') pos++;
        if (negative) value = -value;
        handleWord(word, hasValue, value);
    }

    private int readHex() {
        int value = 0;
        for (int i = 0; i < 2; i++) {
            if (pos >= data.length) return -1;
            int c = data[pos] & 0xFF;
            int digit;
            if (c >= '0' && c <= '9') digit = c - '0';
            else if (c >= 'a' && c <= 'f') digit = c - 'a' + 10;
            else if (c >= 'A' && c <= 'F') digit = c - 'A' + 10;
            else return -1;
            value = value * 16 + digit;
            pos++;
        }
        return value;
    }

    private void handleWord(String word, boolean hasValue, int value) {
        switch (word) {
            case "ansicpg":
                if (hasValue && value > 0) ansicpg = value;
                return;
            case "fonttbl":
                return;
            case "plain":
                changeStyle(() -> {
                    state.bold = false;
                    state.italic = false;
                    state.underline = false;
                    state.strike = false;
                    state.size = 12f;
                });
                return;
            case "b":
                changeStyle(() -> state.bold = !hasValue || value != 0);
                return;
            case "i":
                changeStyle(() -> state.italic = !hasValue || value != 0);
                return;
            case "ul":
                changeStyle(() -> state.underline = !hasValue || value != 0);
                return;
            case "ulnone":
                changeStyle(() -> state.underline = false);
                return;
            case "strike":
                changeStyle(() -> state.strike = !hasValue || value != 0);
                return;
            case "v":
                changeStyle(() -> state.hidden = hasValue && value != 0);
                return;
            case "fs":
                if (hasValue) changeStyle(() -> state.size = value / 2f);
                return;
            case "f":
                if (hasValue) changeStyle(() -> {
                    state.font = value;
                    String name = fontNames.get(value);
                    state.mono = name != null && isMonospace(name);
                });
                return;
            case "uc":
                if (hasValue) state.uc = Math.max(0, value);
                return;
            case "u":
                if (hasValue) {
                    int code = value < 0 ? value + 65536 : value;
                    if (skipRemaining == 0) appendCodePoint(code);
                    skipRemaining = state.uc;
                }
                return;
            case "par":
                flushParagraph();
                return;
            case "line":
                appendChar('\n');
                return;
            case "tab":
                appendChar('\t');
                return;
            case "cell":
                appendChar('\t');
                return;
            case "row":
                flushParagraph();
                return;
            case "page":
            case "sect":
                flushParagraph();
                return;
            case "pard":
                flushText();
                state.align = DocContent.ALIGN_LEFT;
                state.leftIndent = 0f;
                state.firstLine = 0f;
                state.outline = -1;
                return;
            case "ql":
                state.align = DocContent.ALIGN_LEFT;
                return;
            case "qc":
                state.align = DocContent.ALIGN_CENTER;
                return;
            case "qr":
                state.align = DocContent.ALIGN_RIGHT;
                return;
            case "qj":
                state.align = DocContent.ALIGN_LEFT;
                return;
            case "li":
                if (hasValue) state.leftIndent = value / 20f;
                return;
            case "fi":
                if (hasValue) state.firstLine = value / 20f;
                return;
            case "outlinelevel":
                state.outline = hasValue ? Math.min(5, Math.max(0, value)) : -1;
                return;
            default:
                break;
        }
    }

    private interface Change {
        void apply();
    }

    private void changeStyle(Change change) {
        flushText();
        change.apply();
    }

    private void appendCodePoint(int code) {
        if (code < 0 || code > 0x10FFFF) return;
        appendChar(new String(Character.toChars(code)));
    }

    private void appendChar(char c) {
        if (skipRemaining > 0) {
            skipRemaining--;
            return;
        }
        if (state.hidden) return;
        if (c == '\n' || c == '\t') {
            if (runState == null) runState = state.copy();
            runBuffer.append(c);
            chars++;
            return;
        }
        if (c < 0x20) return;
        if (runState == null) runState = state.copy();
        runBuffer.append(c);
        chars++;
    }

    private void appendChar(String s) {
        for (int i = 0; i < s.length(); i++) appendChar(s.charAt(i));
    }

    private void appendBytes(int start, int length) {
        if (length <= 0) return;
        byte[] slice = new byte[length];
        System.arraycopy(data, start, slice, 0, length);
        appendBytes(slice);
    }

    private void appendBytes(byte[] bytes) {
        String text = new String(bytes, charsetForCurrentFont());
        for (int i = 0; i < text.length(); i++) {
            appendChar(text.charAt(i));
        }
    }

    private Charset charsetForCurrentFont() {
        Charset cs = fontCharsets.get(state.font);
        if (cs != null) return cs;
        return charsetFor(-1, ansicpg);
    }

    private Charset charsetFor(int charset, int cpg) {
        int codePage = cpg;
        if (codePage <= 0) {
            switch (charset) {
                case 204:
                case 222:
                    codePage = 1251;
                    break;
                case 238:
                    codePage = 1250;
                    break;
                case 161:
                    codePage = 1253;
                    break;
                case 162:
                    codePage = 1254;
                    break;
                case 177:
                    codePage = 1255;
                    break;
                case 178:
                    codePage = 1256;
                    break;
                case 186:
                    codePage = 1257;
                    break;
                case 163:
                    codePage = 1258;
                    break;
                case 128:
                    return safeCharset("Shift_JIS");
                case 134:
                    return safeCharset("GBK");
                case 136:
                    return safeCharset("Big5");
                case 129:
                    return safeCharset("EUC-KR");
                default:
                    codePage = ansicpg;
                    break;
            }
        }
        if (codePage == 0) codePage = 1252;
        if (codePage == 65001) return Charset.forName("UTF-8");
        if (codePage == 10000) return Charset.forName("MacRoman");
        return safeCharset("windows-" + codePage);
    }

    private static Charset safeCharset(String name) {
        try {
            return Charset.forName(name);
        } catch (Throwable t) {
            return Charset.forName("windows-1252");
        }
    }

    private void flushText() {
        if (runBuffer.length() == 0) return;
        if (chars > MAX_CHARS) {
            runBuffer.setLength(0);
            runState = null;
            return;
        }
        DocContent.Block target = ensureBlock();
        DocContent.Run run = target.addRun();
        State style = runState != null ? runState : state;
        run.bold = style.bold;
        run.italic = style.italic;
        run.underline = style.underline;
        run.strike = style.strike;
        run.monospace = style.mono;
        run.size = style.size;
        run.text = runBuffer.toString();
        runBuffer.setLength(0);
        runState = null;
    }

    private void flushParagraph() {
        flushText();
        if (block == null) {
            block = content.newBlock();
        }
        block.align = state.align;
        block.indent = state.leftIndent;
        block.firstLine = state.firstLine;
        if (state.outline >= 0) block.heading = state.outline + 1;
        block = null;
    }

    private DocContent.Block ensureBlock() {
        if (block == null) {
            block = content.newBlock();
            block.align = state.align;
            block.indent = state.leftIndent;
            block.firstLine = state.firstLine;
            if (state.outline >= 0) block.heading = state.outline + 1;
        }
        return block;
    }

    private void dropTrailingEmpty() {
        while (!content.blocks.isEmpty()) {
            Object last = content.blocks.get(content.blocks.size() - 1);
            if (last instanceof DocContent.Block && ((DocContent.Block) last).isEmpty()) {
                content.blocks.remove(content.blocks.size() - 1);
            } else {
                break;
            }
        }
    }

    private static boolean isLetter(int c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    static boolean isMonospace(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.contains("courier") || n.contains("mono") || n.contains("consol")
                || n.contains("fixed");
    }
}
