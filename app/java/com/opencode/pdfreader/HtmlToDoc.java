package com.opencode.pdfreader;

import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight HTML reader used for CHM help topics: tolerant tag parser,
 * entity decoding, codepage detection and conversion into DocContent
 * (headings, paragraphs, lists, tables, links, formatted text, images).
 */
final class HtmlToDoc {
    interface ImageLoader {
        Bitmap load(String src);
    }

    private static final Charset ISO = Charset.forName("ISO-8859-1");
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Charset CP1251 = Charset.forName("windows-1251");
    private static final Charset CP1252 = Charset.forName("windows-1252");
    private static final Charset CP866 = Charset.forName("IBM866");
    private static final Charset KOI8R = Charset.forName("KOI8-R");
    private static final int MAX_NODES = 400_000;

    private static final Pattern CHARSET_EQ = Pattern.compile(
            "charset\\s*=\\s*[\"']?\\s*([a-zA-Z0-9_\\-:.]+)");
    private static final Pattern ENCODING_EQ = Pattern.compile(
            "encoding\\s*=\\s*[\"']?\\s*([a-zA-Z0-9_\\-:.]+)");

    private static final Set<String> VOID_TAGS = new HashSet<>();
    private static final Set<String> SKIP_TAGS = new HashSet<>();
    private static final Set<String> P_CLOSERS = new HashSet<>();
    private static final Set<String> BLOCK_BOUNDARIES = new HashSet<>();
    private static final Map<String, Integer> ENTITIES = new HashMap<>();

    static {
        addAll(VOID_TAGS, "area", "base", "basefont", "br", "col", "command", "embed",
                "frame", "hr", "img", "input", "isindex", "keygen", "link", "meta",
                "param", "source", "track", "wbr");
        addAll(SKIP_TAGS, "script", "style", "head", "title", "meta", "link", "base",
                "object", "embed", "applet", "iframe", "frame", "frameset", "noframes",
                "template", "svg", "canvas", "audio", "video", "map", "area",
                "input", "select", "textarea", "button", "option", "optgroup", "noscript");
        addAll(P_CLOSERS, "p", "div", "ul", "ol", "dl", "table", "h1", "h2", "h3",
                "h4", "h5", "h6", "pre", "blockquote", "hr", "form", "center",
                "section", "article", "header", "footer", "address", "fieldset",
                "figure", "figcaption", "main", "nav", "aside");
        addAll(BLOCK_BOUNDARIES, "body", "div", "td", "th", "li", "dd", "dt",
                "blockquote", "table", "ul", "ol", "dl", "section", "article",
                "header", "footer", "main", "nav", "aside", "form", "fieldset",
                "center", "h1", "h2", "h3", "h4", "h5", "h6", "pre");

        String[] latin1 = {"nbsp", "iexcl", "cent", "pound", "curren", "yen", "brvbar",
                "sect", "uml", "copy", "ordf", "laquo", "not", "shy", "reg", "macr",
                "deg", "plusmn", "sup2", "sup3", "acute", "micro", "para", "middot",
                "cedil", "sup1", "ordm", "raquo", "frac14", "frac12", "frac34", "iquest",
                "Agrave", "Aacute", "Acirc", "Atilde", "Auml", "Aring", "AElig", "Ccedil",
                "Egrave", "Eacute", "Ecirc", "Euml", "Igrave", "Iacute", "Icirc", "Iuml",
                "ETH", "Ntilde", "Ograve", "Oacute", "Ocirc", "Otilde", "Ouml", "times",
                "Oslash", "Ugrave", "Uacute", "Ucirc", "Uuml", "Yacute", "THORN", "szlig",
                "agrave", "aacute", "acirc", "atilde", "auml", "aring", "aelig", "ccedil",
                "egrave", "eacute", "ecirc", "euml", "igrave", "iacute", "icirc", "iuml",
                "eth", "ntilde", "ograve", "oacute", "ocirc", "otilde", "ouml", "divide",
                "oslash", "ugrave", "uacute", "ucirc", "uuml", "yacute", "thorn", "yuml"};
        for (int i = 0; i < latin1.length; i++) ENTITIES.put(latin1[i], 160 + i);
        Object[][] extra = {{"quot", 34}, {"amp", 38}, {"apos", 39}, {"lt", 60},
                {"gt", 62}, {"OElig", 338}, {"oelig", 339}, {"Scaron", 352},
                {"scaron", 353}, {"Yuml", 376}, {"fnof", 402}, {"circ", 710},
                {"tilde", 732}, {"ensp", 8194}, {"emsp", 8195}, {"thinsp", 8201},
                {"zwnj", 8204}, {"zwj", 8205}, {"lrm", 8206}, {"rlm", 8207},
                {"ndash", 8211}, {"mdash", 8212}, {"lsquo", 8216}, {"rsquo", 8217},
                {"sbquo", 8218}, {"ldquo", 8220}, {"rdquo", 8221}, {"bdquo", 8222},
                {"dagger", 8224}, {"Dagger", 8225}, {"bull", 8226}, {"hellip", 8230},
                {"permil", 8240}, {"prime", 8242}, {"Prime", 8243}, {"lsaquo", 8249},
                {"rsaquo", 8250}, {"oline", 8254}, {"frasl", 8260}, {"euro", 8364},
                {"trade", 8482}, {"larr", 8592}, {"uarr", 8593}, {"rarr", 8594},
                {"darr", 8595}, {"harr", 8596}, {"crarr", 8629}, {"lArr", 8656},
                {"uArr", 8657}, {"rArr", 8658}, {"dArr", 8659}, {"hArr", 8660},
                {"forall", 8704}, {"part", 8706}, {"exist", 8707}, {"empty", 8709},
                {"nabla", 8711}, {"isin", 8712}, {"notin", 8713}, {"ni", 8715},
                {"prod", 8719}, {"sum", 8721}, {"minus", 8722}, {"lowast", 8727},
                {"radic", 8730}, {"prop", 8733}, {"infin", 8734}, {"ang", 8736},
                {"and", 8743}, {"or", 8744}, {"cap", 8745}, {"cup", 8746},
                {"int", 8747}, {"there4", 8756}, {"sim", 8764}, {"cong", 8773},
                {"asymp", 8776}, {"ne", 8800}, {"equiv", 8801}, {"le", 8804},
                {"ge", 8805}, {"sub", 8834}, {"sup", 8835}, {"nsub", 8836},
                {"sube", 8838}, {"supe", 8839}, {"oplus", 8853}, {"otimes", 8855},
                {"perp", 8869}, {"sdot", 8901}, {"lceil", 8968}, {"rceil", 8969},
                {"lfloor", 8970}, {"rfloor", 8971}, {"lang", 9001}, {"rang", 9002},
                {"loz", 9674}, {"spades", 9824}, {"clubs", 9827}, {"hearts", 9829},
                {"diams", 9830}, {"alpha", 945}, {"beta", 946}, {"gamma", 947},
                {"delta", 948}, {"epsilon", 949}, {"zeta", 950}, {"eta", 951},
                {"theta", 952}, {"iota", 953}, {"kappa", 954}, {"lambda", 955},
                {"mu", 956}, {"nu", 957}, {"xi", 958}, {"omicron", 959}, {"pi", 960},
                {"rho", 961}, {"sigma", 963}, {"tau", 964}, {"upsilon", 965},
                {"phi", 966}, {"chi", 967}, {"psi", 968}, {"omega", 969},
                {"Alpha", 913}, {"Beta", 914}, {"Gamma", 915}, {"Delta", 916},
                {"Epsilon", 917}, {"Zeta", 918}, {"Eta", 919}, {"Theta", 920},
                {"Iota", 921}, {"Kappa", 922}, {"Lambda", 923}, {"Mu", 924},
                {"Nu", 925}, {"Xi", 926}, {"Omicron", 927}, {"Pi", 928},
                {"Rho", 929}, {"Sigma", 931}, {"Tau", 932}, {"Upsilon", 933},
                {"Phi", 934}, {"Chi", 935}, {"Psi", 936}, {"Omega", 937}};
        for (Object[] entry : extra) ENTITIES.put((String) entry[0], (Integer) entry[1]);
    }

    private static void addAll(Set<String> set, String... values) {
        for (String v : values) set.add(v);
    }

    // ------------------------------------------------------------- encoding

    static String decodeHtml(byte[] data, int localeId) {
        if (data == null || data.length == 0) return "";
        int len = data.length;
        if (len >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB
                && (data[2] & 0xFF) == 0xBF) {
            return new String(data, 3, len - 3, UTF8);
        }
        if (len >= 2 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xFE) {
            return new String(data, 2, len - 2, Charset.forName("UTF-16LE"));
        }
        if (len >= 2 && (data[0] & 0xFF) == 0xFE && (data[1] & 0xFF) == 0xFF) {
            return new String(data, 2, len - 2, Charset.forName("UTF-16BE"));
        }
        String label = findCharsetLabel(data);
        if (label != null) {
            Charset cs = charsetForLabel(label);
            if (cs != null) return new String(data, cs);
        }
        boolean ascii = true;
        int high = 0;
        int cyr = 0;
        for (byte b : data) {
            int v = b & 0xFF;
            if (v >= 0x80) {
                ascii = false;
                high++;
                if (v >= 0xC0 || v == 0xA8 || v == 0xB8) cyr++;
            }
        }
        if (ascii) return new String(data, ISO);
        String utf8 = strictUtf8(data);
        if (utf8 != null) return utf8;
        int lang = localeId & 0x3FF;
        boolean cyrLocale = lang == 0x19 || lang == 0x22 || lang == 0x23
                || lang == 0x3F || lang == 0x44;
        if (cyrLocale) return new String(data, CP1251);
        if (localeId != 0) return new String(data, CP1252);
        if (cyr >= 6 && cyr * 3 >= high) return new String(data, CP1251);
        return new String(data, CP1252);
    }

    private static String findCharsetLabel(byte[] data) {
        int n = Math.min(data.length, 8192);
        String head = new String(data, 0, n, ISO).toLowerCase(Locale.ROOT);
        Matcher m = CHARSET_EQ.matcher(head);
        if (m.find()) return m.group(1);
        m = ENCODING_EQ.matcher(head);
        if (m.find()) return m.group(1);
        return null;
    }

    private static Charset charsetForLabel(String label) {
        if (label == null) return null;
        String l = label.trim().toLowerCase(Locale.ROOT).replace("\"", "")
                .replace("'", "");
        if (l.isEmpty() || l.equals("x-user-defined")) return null;
        if (l.equals("utf-8") || l.equals("utf8") || l.equals("unicode-1-1-utf-8")) {
            return UTF8;
        }
        if (l.equals("utf-16") || l.equals("utf-16le") || l.equals("utf-16be")
                || l.equals("unicode")) {
            return Charset.forName(l.equals("utf-16be") ? "UTF-16BE" : "UTF-16LE");
        }
        if (l.contains("1251") || l.equals("x-cp1251")) return CP1251;
        if (l.contains("1252") || l.equals("x-cp1252") || l.equals("iso-8859-1")
                || l.equals("iso8859-1") || l.equals("iso_8859-1") || l.equals("latin1")
                || l.equals("latin-1") || l.equals("l1") || l.equals("us-ascii")
                || l.equals("ascii")) {
            return CP1252;
        }
        if (l.startsWith("koi8")) return KOI8R;
        if (l.equals("cp866") || l.equals("ibm866") || l.equals("866")) return CP866;
        if (l.equals("cp1250") || l.equals("windows-1250")) return charsetOrNull("windows-1250");
        if (l.equals("cp1253") || l.equals("windows-1253")) return charsetOrNull("windows-1253");
        if (l.equals("cp1254") || l.equals("windows-1254")) return charsetOrNull("windows-1254");
        if (l.equals("cp1255") || l.equals("windows-1255")) return charsetOrNull("windows-1255");
        if (l.equals("cp1256") || l.equals("windows-1256")) return charsetOrNull("windows-1256");
        if (l.equals("cp1257") || l.equals("windows-1257")) return charsetOrNull("windows-1257");
        if (l.equals("cp1258") || l.equals("windows-1258")) return charsetOrNull("windows-1258");
        if (l.equals("gb2312") || l.equals("gbk") || l.equals("gb18030")) {
            return charsetOrNull(l.equals("gb2312") ? "GBK" : l);
        }
        if (l.equals("shift_jis") || l.equals("shift-jis") || l.equals("sjis")) {
            return charsetOrNull("Shift_JIS");
        }
        if (l.equals("euc-kr") || l.equals("ks_c_5601-1987")) return charsetOrNull("EUC-KR");
        return charsetOrNull(l);
    }

    private static Charset charsetOrNull(String name) {
        try {
            return Charset.forName(name);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String strictUtf8(byte[] data) {
        try {
            return UTF8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException e) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------- entities

    static String decodeEntities(String s) {
        if (s == null || s.indexOf('&') < 0) return s;
        StringBuilder out = new StringBuilder(s.length());
        int n = s.length();
        int i = 0;
        while (i < n) {
            char c = s.charAt(i);
            if (c != '&') {
                out.append(c);
                i++;
                continue;
            }
            int semi = s.indexOf(';', i + 1);
            if (semi < 0 || semi - i > 14) {
                out.append('&');
                i++;
                continue;
            }
            String body = s.substring(i + 1, semi);
            boolean ok = false;
            if (body.length() >= 2 && body.charAt(0) == '#') {
                int cp = -1;
                try {
                    if (body.length() >= 3 && (body.charAt(1) == 'x' || body.charAt(1) == 'X')) {
                        cp = Integer.parseInt(body.substring(2), 16);
                    } else {
                        cp = Integer.parseInt(body.substring(1));
                    }
                } catch (NumberFormatException ignored) {
                }
                if (cp >= 0 && cp <= 0x10FFFF && !(cp >= 0xD800 && cp <= 0xDFFF)) {
                    if (cp > 0) out.appendCodePoint(cp);
                    ok = true;
                }
            } else if (!body.isEmpty()) {
                Integer cp = ENTITIES.get(body);
                if (cp != null) {
                    out.appendCodePoint(cp);
                    ok = true;
                }
            }
            if (ok) {
                i = semi + 1;
            } else {
                out.append('&');
                i++;
            }
        }
        return out.toString();
    }

    static Map<String, String> parseAttributes(String s) {
        Map<String, String> attrs = new HashMap<>();
        if (s == null) return attrs;
        int i = 0;
        int n = s.length();
        while (i < n) {
            while (i < n && (Character.isWhitespace(s.charAt(i)) || s.charAt(i) == '/')) i++;
            if (i >= n) break;
            int start = i;
            while (i < n) {
                char c = s.charAt(i);
                if (Character.isWhitespace(c) || c == '=' || c == '>' || c == '/') break;
                i++;
            }
            if (start == i) {
                i++;
                continue;
            }
            String name = s.substring(start, i).toLowerCase(Locale.ROOT);
            while (i < n && Character.isWhitespace(s.charAt(i))) i++;
            String value = "";
            if (i < n && s.charAt(i) == '=') {
                i++;
                while (i < n && Character.isWhitespace(s.charAt(i))) i++;
                if (i < n && (s.charAt(i) == '"' || s.charAt(i) == '\'')) {
                    char q = s.charAt(i++);
                    int vs = i;
                    while (i < n && s.charAt(i) != q) i++;
                    value = s.substring(vs, Math.min(i, n));
                    if (i < n) i++;
                } else {
                    int vs = i;
                    while (i < n && !Character.isWhitespace(s.charAt(i))
                            && s.charAt(i) != '>') i++;
                    value = s.substring(vs, i);
                }
                value = decodeEntities(value);
            }
            if (!attrs.containsKey(name)) attrs.put(name, value);
        }
        return attrs;
    }

    // ------------------------------------------------------------ DOM parser

    private static final class Node {
        final String tag; // null for a text node
        String text;
        final Map<String, String> attrs;
        final List<Node> children = new ArrayList<>();

        Node(String tag, String text, Map<String, String> attrs) {
            this.tag = tag;
            this.text = text;
            this.attrs = attrs;
        }

        boolean isText() {
            return tag == null;
        }
    }

    private static final class Parser {
        private static final Set<String> HEAD_ALLOWED = new HashSet<>();
        private final String s;
        private final int n;
        private final List<Node> stack = new ArrayList<>();
        private final Node root = new Node("#root", null, new HashMap<String, String>());
        private int nodes;
        private int pos;

        Parser(String s) {
            this.s = s;
            this.n = s.length();
        }

        private Node top() {
            return stack.get(stack.size() - 1);
        }

        private void popThrough(int index) {
            while (stack.size() > index) stack.remove(stack.size() - 1);
        }

        private void closeOpenTag(String tag) {
            for (int k = stack.size() - 1; k >= 1; k--) {
                if (tag.equals(stack.get(k).tag)) {
                    popThrough(k);
                    return;
                }
            }
        }

        private void closeTargets(String[] targets, String[] boundaries) {
            for (int k = stack.size() - 1; k >= 1; k--) {
                String t = stack.get(k).tag;
                for (String target : targets) {
                    if (target.equals(t)) {
                        popThrough(k);
                        return;
                    }
                }
                for (String boundary : boundaries) {
                    if (boundary.equals(t)) return;
                }
            }
        }

        private void addText(String raw) {
            if (raw == null || raw.isEmpty()) return;
            String text = decodeEntities(raw);
            if (text.isEmpty()) return;
            Node parent = top();
            if (!parent.children.isEmpty()) {
                Node last = parent.children.get(parent.children.size() - 1);
                if (last.isText()) {
                    last.text = last.text + text;
                    return;
                }
            }
            if (++nodes > MAX_NODES) return;
            parent.children.add(new Node(null, text, null));
        }

        private void handleStart(String tag, Map<String, String> attrs, boolean selfClosing) {
            // Omitted </head>: close it as soon as body content begins.
            if (!HEAD_ALLOWED.contains(tag)) {
                for (int k = stack.size() - 1; k >= 1; k--) {
                    if ("head".equals(stack.get(k).tag)) {
                        popThrough(k);
                        break;
                    }
                }
            }
            if (P_CLOSERS.contains(tag)) closeOpenTagP();
            if ("li".equals(tag)) {
                closeTargets(new String[]{"li"}, new String[]{"ul", "ol", "body", "table", "td", "div"});
            } else if ("dt".equals(tag) || "dd".equals(tag)) {
                closeTargets(new String[]{"dt", "dd"}, new String[]{"dl", "body", "table", "td", "div"});
            } else if ("tr".equals(tag)) {
                closeTargets(new String[]{"tr"}, new String[]{"table", "tbody", "thead", "tfoot", "body"});
            } else if ("td".equals(tag) || "th".equals(tag)) {
                closeTargets(new String[]{"td", "th"}, new String[]{"tr", "table", "body"});
            } else if ("thead".equals(tag) || "tbody".equals(tag) || "tfoot".equals(tag)) {
                closeTargets(new String[]{"thead", "tbody", "tfoot"}, new String[]{"table", "body"});
            } else if ("option".equals(tag)) {
                closeTargets(new String[]{"option"}, new String[]{"select", "body"});
            }
            if (nodes >= MAX_NODES) return;
            Node node = new Node(tag, null, attrs);
            top().children.add(node);
            nodes++;
            if (!selfClosing && !VOID_TAGS.contains(tag)) stack.add(node);
        }

        private void closeOpenTagP() {
            for (int k = stack.size() - 1; k >= 1; k--) {
                String t = stack.get(k).tag;
                if ("p".equals(t)) {
                    popThrough(k);
                    return;
                }
                if (BLOCK_BOUNDARIES.contains(t)) return;
            }
        }

        private void handleEnd(String tag) {
            for (int k = stack.size() - 1; k >= 1; k--) {
                if (tag.equals(stack.get(k).tag)) {
                    popThrough(k);
                    return;
                }
            }
        }

        private static int indexOfIgnoreCase(String s, String needle, int from) {
            int limit = s.length() - needle.length();
            for (int i = Math.max(0, from); i <= limit; i++) {
                if (s.regionMatches(true, i, needle, 0, needle.length())) return i;
            }
            return -1;
        }

        private static boolean isNameChar(char c) {
            return Character.isLetterOrDigit(c) || c == ':' || c == '-' || c == '_'
                    || c == '.' || c > 0x7F;
        }

        Node parse() {
            stack.add(root);
            StringBuilder text = new StringBuilder();
            while (pos < n) {
                char c = s.charAt(pos);
                if (c != '<') {
                    text.append(c);
                    pos++;
                    continue;
                }
                if (text.length() > 0) {
                    addText(text.toString());
                    text.setLength(0);
                }
                if (s.startsWith("<!--", pos)) {
                    int end = s.indexOf("-->", pos + 4);
                    pos = end < 0 ? n : end + 3;
                    continue;
                }
                if (s.startsWith("<![CDATA[", pos)) {
                    int end = s.indexOf("]]>", pos + 9);
                    if (end < 0) end = n;
                    addRawText(s.substring(pos + 9, end));
                    pos = Math.min(n, end + 3);
                    continue;
                }
                if (pos + 1 < n && (s.charAt(pos + 1) == '!' || s.charAt(pos + 1) == '?')) {
                    int end = s.indexOf('>', pos + 2);
                    pos = end < 0 ? n : end + 1;
                    continue;
                }
                if (pos + 1 < n && s.charAt(pos + 1) == '/') {
                    int j = pos + 2;
                    int start = j;
                    while (j < n && isNameChar(s.charAt(j))) j++;
                    String tag = s.substring(start, j).toLowerCase(Locale.ROOT);
                    int end = s.indexOf('>', j);
                    pos = end < 0 ? n : end + 1;
                    if (!tag.isEmpty()) handleEnd(tag);
                    continue;
                }
                if (pos + 1 < n && Character.isLetter(s.charAt(pos + 1))) {
                    int j = pos + 1;
                    int start = j;
                    while (j < n && isNameChar(s.charAt(j))) j++;
                    String tag = s.substring(start, j).toLowerCase(Locale.ROOT);
                    // Parse attributes.
                    Map<String, String> attrs = new HashMap<>();
                    boolean selfClosing = false;
                    while (j < n) {
                        char ch = s.charAt(j);
                        if (ch == '>') {
                            j++;
                            break;
                        }
                        if (ch == '/' && j + 1 < n && s.charAt(j + 1) == '>') {
                            selfClosing = true;
                            j += 2;
                            break;
                        }
                        if (Character.isWhitespace(ch) || ch == '/') {
                            j++;
                            continue;
                        }
                        int ns = j;
                        while (j < n) {
                            char nc = s.charAt(j);
                            if (Character.isWhitespace(nc) || nc == '=' || nc == '>'
                                    || nc == '/') break;
                            j++;
                        }
                        if (ns == j) {
                            j++;
                            continue;
                        }
                        String aname = s.substring(ns, j).toLowerCase(Locale.ROOT);
                        while (j < n && Character.isWhitespace(s.charAt(j))) j++;
                        String aval = "";
                        if (j < n && s.charAt(j) == '=') {
                            j++;
                            while (j < n && Character.isWhitespace(s.charAt(j))) j++;
                            if (j < n && (s.charAt(j) == '"' || s.charAt(j) == '\'')) {
                                char q = s.charAt(j++);
                                int vs = j;
                                while (j < n && s.charAt(j) != q) j++;
                                aval = s.substring(vs, Math.min(j, n));
                                if (j < n) j++;
                            } else {
                                int vs = j;
                                while (j < n && !Character.isWhitespace(s.charAt(j))
                                        && s.charAt(j) != '>') j++;
                                aval = s.substring(vs, j);
                            }
                            aval = decodeEntities(aval);
                        }
                        if (!attrs.containsKey(aname)) attrs.put(aname, aval);
                    }
                    pos = j;
                    handleStart(tag, attrs, selfClosing);
                    if (!selfClosing && ("script".equals(tag) || "style".equals(tag))) {
                        int close = indexOfIgnoreCase(s, "</" + tag, pos);
                        if (close < 0) {
                            pos = n;
                        } else {
                            int end = s.indexOf('>', close);
                            pos = end < 0 ? n : end + 1;
                        }
                        handleEnd(tag);
                    }
                    continue;
                }
                text.append('<');
                pos++;
            }
            if (text.length() > 0) addText(text.toString());
            return root;
        }

        private void addRawText(String raw) {
            if (raw == null || raw.isEmpty()) return;
            Node parent = top();
            if (++nodes > MAX_NODES) return;
            parent.children.add(new Node(null, raw, null));
        }

        static {
            addAll(HEAD_ALLOWED, "title", "meta", "link", "style", "script", "base");
        }
    }

    // -------------------------------------------------------------- renderer

    private static final class TextStyle {
        boolean bold;
        boolean italic;
        boolean underline;
        boolean strike;
        boolean sup;
        boolean sub;
        boolean mono;
        float size;
        int align = DocContent.ALIGN_LEFT;

        TextStyle copy() {
            TextStyle s = new TextStyle();
            s.bold = bold;
            s.italic = italic;
            s.underline = underline;
            s.strike = strike;
            s.sup = sup;
            s.sub = sub;
            s.mono = mono;
            s.size = size;
            s.align = align;
            return s;
        }
    }

    private static final class ListState {
        final boolean ordered;
        int counter;

        ListState(boolean ordered) {
            this.ordered = ordered;
        }
    }

    static void render(byte[] htmlBytes, int localeId, ImageLoader images,
                       DocContent out, String fallbackTitle) {
        String html = decodeHtml(htmlBytes, localeId);
        Node root = new Parser(html).parse();
        Renderer renderer = new Renderer(out, images);
        int start = out.blocks.size();
        // Some HTML Help generators (Drexplain) keep the real topic body in
        // a hidden container which their JavaScript injects into the page;
        // everything outside it is viewer chrome (search, tree, breadcrumbs).
        Node scope = findHiddenContent(root);
        renderer.walk(scope != null ? scope : root, new TextStyle());
        renderer.flush();

        String title = findTitle(root);
        if (title.isEmpty() && fallbackTitle != null) title = fallbackTitle.trim();
        if (!title.isEmpty()) {
            boolean firstIsHeading = false;
            boolean sawMeaningful = false;
            for (int i = start; i < out.blocks.size(); i++) {
                Object block = out.blocks.get(i);
                if (block instanceof DocContent.Block) {
                    DocContent.Block b = (DocContent.Block) block;
                    if (b.isEmpty()) continue;
                    firstIsHeading = b.heading > 0;
                    sawMeaningful = true;
                    break;
                } else if (block instanceof DocContent.Table) {
                    DocContent.Table t = (DocContent.Table) block;
                    if (t.rows.isEmpty()) continue;
                    firstIsHeading = false;
                    sawMeaningful = true;
                    break;
                }
            }
            if (!sawMeaningful || !firstIsHeading) {
                DocContent.Block h = new DocContent.Block();
                h.heading = 2;
                h.spaceBefore = start == 0 ? 0f : 14f;
                h.spaceAfter = 6f;
                DocContent.Run run = h.addRun();
                run.text = title;
                out.blocks.add(Math.min(start, out.blocks.size()), h);
            }
        }
    }

    private static boolean isSpaceChar(char c) {
        return c == '\u00A0' || Character.isWhitespace(c);
    }

    private static String collapseWhitespace(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        int n = raw.length();
        boolean startsWs = isSpaceChar(raw.charAt(0));
        boolean endsWs = isSpaceChar(raw.charAt(n - 1));
        StringBuilder sb = new StringBuilder(n);
        boolean pending = false;
        for (int i = 0; i < n; i++) {
            char c = raw.charAt(i);
            if (isSpaceChar(c)) {
                pending = true;
                continue;
            }
            if (c < 0x20) continue;
            if (pending && sb.length() > 0) sb.append(' ');
            pending = false;
            sb.append(c);
        }
        if (sb.length() == 0) return (startsWs || endsWs) ? " " : "";
        if (startsWs) sb.insert(0, ' ');
        if (endsWs) sb.append(' ');
        return sb.toString();
    }

    private static Node findHiddenContent(Node node) {
        if (node == null) return null;
        if (!node.isText() && node.attrs != null) {
            String id = node.attrs.get("id");
            if (id != null && "hiddencontent".equalsIgnoreCase(id.trim())) return node;
        }
        for (Node child : node.children) {
            Node found = findHiddenContent(child);
            if (found != null) return found;
        }
        return null;
    }

    private static String findTitle(Node root) {
        Node title = findFirst(root, "title");
        if (title == null) return "";
        StringBuilder sb = new StringBuilder();
        appendPlain(title, sb);
        return collapseWhitespace(sb.toString()).trim();
    }

    private static Node findFirst(Node node, String tag) {
        for (Node child : node.children) {
            if (!child.isText() && tag.equals(child.tag)) return child;
            Node found = findFirst(child, tag);
            if (found != null) return found;
        }
        return null;
    }

    private static void appendPlain(Node node, StringBuilder sb) {
        if (node.isText()) {
            if (node.text != null) sb.append(node.text);
            return;
        }
        if (node.tag != null && ("script".equals(node.tag) || "style".equals(node.tag))) {
            return;
        }
        for (Node child : node.children) appendPlain(child, sb);
    }

    private static final class Renderer {
        private final DocContent content;
        private final ImageLoader images;
        private final List<ListState> lists = new ArrayList<>();
        private DocContent.Block block;
        private float indent;

        Renderer(DocContent content, ImageLoader images) {
            this.content = content;
            this.images = images;
        }

        private float baseIndent() {
            return Math.max(0f, indent + Math.max(0, lists.size() - 1) * 18f);
        }

        void flush() {
            if (block != null) {
                if (!block.isEmpty()) content.blocks.add(block);
                block = null;
            }
        }

        private DocContent.Block ensureBlock(TextStyle style) {
            if (block == null) {
                block = new DocContent.Block();
                block.indent = baseIndent();
                block.align = style.align;
            }
            return block;
        }

        private static boolean isWs(char c) {
            return c == '\u00A0' || Character.isWhitespace(c);
        }

        private static String collapseWhitespace(String raw) {
            if (raw == null || raw.isEmpty()) return "";
            int n = raw.length();
            boolean startsWs = isWs(raw.charAt(0));
            boolean endsWs = isWs(raw.charAt(n - 1));
            StringBuilder sb = new StringBuilder(n);
            boolean pending = false;
            for (int i = 0; i < n; i++) {
                char c = raw.charAt(i);
                if (isWs(c)) {
                    pending = true;
                    continue;
                }
                if (c < 0x20) continue;
                if (pending && sb.length() > 0) sb.append(' ');
                pending = false;
                sb.append(c);
            }
            if (sb.length() == 0) return (startsWs || endsWs) ? " " : "";
            if (startsWs) sb.insert(0, ' ');
            if (endsWs) sb.append(' ');
            return sb.toString();
        }

        private void appendTextRun(TextStyle style, String text) {
            if (text == null || text.isEmpty()) return;
            DocContent.Block b = ensureBlock(style);
            if (!b.runs.isEmpty()) {
                DocContent.Run last = b.runs.get(b.runs.size() - 1);
                if (last.image == null && sameStyle(last, style)) {
                    last.text = (last.text == null ? "" : last.text) + text;
                    return;
                }
            }
            DocContent.Run run = b.addRun();
            applyStyle(run, style);
            run.text = text;
        }

        private static boolean sameStyle(DocContent.Run run, TextStyle style) {
            return run.bold == style.bold && run.italic == style.italic
                    && run.underline == style.underline && run.strike == style.strike
                    && run.superscript == style.sup && run.subscript == style.sub
                    && run.monospace == style.mono && run.size == style.size;
        }

        private static void applyStyle(DocContent.Run run, TextStyle style) {
            run.bold = style.bold;
            run.italic = style.italic;
            run.underline = style.underline;
            run.strike = style.strike;
            run.superscript = style.sup;
            run.subscript = style.sub;
            run.monospace = style.mono;
            run.size = style.size;
        }

        private void addText(String raw, TextStyle style) {
            if (raw == null || raw.isEmpty()) return;
            if (block != null && block.preformatted) {
                appendTextRun(style, raw.replace("\r\n", "\n").replace('\r', '\n'));
                return;
            }
            String text = collapseWhitespace(raw);
            if (text.isEmpty()) return;
            if (block == null) {
                if (text.trim().isEmpty()) return;
                ensureBlock(style);
            }
            if (text.startsWith(" ")) {
                if (block.runs.isEmpty()) {
                    text = text.substring(1);
                } else {
                    DocContent.Run last = block.runs.get(block.runs.size() - 1);
                    if (last.image != null || last.text == null || last.text.endsWith("\n")) {
                        text = text.substring(1);
                    }
                }
            }
            if (text.isEmpty()) return;
            appendTextRun(style, text);
        }

        private static String attr(Node node, String name) {
            if (node == null || node.attrs == null) return null;
            return node.attrs.get(name);
        }

        private static boolean isHidden(Node node) {
            if (node == null || node.attrs == null) return false;
            if (node.attrs.containsKey("hidden")) return true;
            String css = node.attrs.get("style");
            if (css != null) {
                String l = css.toLowerCase(Locale.ROOT);
                if (l.contains("display:none") || l.contains("display: none")
                        || l.contains("visibility:hidden")
                        || l.contains("visibility: hidden")) {
                    return true;
                }
            }
            return false;
        }

        private static int parseAlign(String value) {
            if (value == null) return -1;
            String v = value.toLowerCase(Locale.ROOT);
            if (v.contains("center")) return DocContent.ALIGN_CENTER;
            if (v.contains("right")) return DocContent.ALIGN_RIGHT;
            if (v.contains("left") || v.contains("justify")) return DocContent.ALIGN_LEFT;
            return -1;
        }

        private static int cssAlign(String css) {
            if (css == null) return -1;
            String[] declarations = css.split(";");
            for (String decl : declarations) {
                int colon = decl.indexOf(':');
                if (colon < 0) continue;
                String key = decl.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                if ("text-align".equals(key)) {
                    return parseAlign(decl.substring(colon + 1));
                }
            }
            return -1;
        }

        private static void applyCss(String css, TextStyle style) {
            if (css == null) return;
            String[] declarations = css.split(";");
            for (String decl : declarations) {
                int colon = decl.indexOf(':');
                if (colon < 0) continue;
                String key = decl.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = decl.substring(colon + 1).trim().toLowerCase(Locale.ROOT);
                if ("font-weight".equals(key)) {
                    if (value.contains("bold")) style.bold = true;
                    else if (value.contains("normal")) style.bold = false;
                    else {
                        try {
                            int weight = Integer.parseInt(value.replaceAll("[^0-9]", ""));
                            style.bold = weight >= 600;
                        } catch (NumberFormatException ignored) {
                        }
                    }
                } else if ("font-style".equals(key)) {
                    if (value.contains("italic") || value.contains("oblique")) style.italic = true;
                    else if (value.contains("normal")) style.italic = false;
                } else if (key.startsWith("text-decoration")) {
                    if (value.contains("underline")) style.underline = true;
                    if (value.contains("line-through")) style.strike = true;
                } else if ("font-size".equals(key)) {
                    float size = parseCssFontSize(value, style.size > 0 ? style.size : 11f);
                    if (size > 0) style.size = size;
                }
            }
        }

        private static float parseCssFontSize(String value, float base) {
            try {
                String v = value.trim();
                if (v.endsWith("px")) return clampSize(Float.parseFloat(v.substring(0, v.length() - 2)) * 0.75f);
                if (v.endsWith("pt")) return clampSize(Float.parseFloat(v.substring(0, v.length() - 2)));
                if (v.endsWith("%")) return clampSize(base * Float.parseFloat(v.substring(0, v.length() - 1)) / 100f);
                if (v.endsWith("em")) return clampSize(base * Float.parseFloat(v.substring(0, v.length() - 2)));
                if (v.endsWith("rem")) return clampSize(11f * Float.parseFloat(v.substring(0, v.length() - 3)));
            } catch (RuntimeException ignored) {
            }
            return 0f;
        }

        private static float clampSize(float size) {
            if (size < 5f) return 5f;
            if (size > 48f) return 48f;
            return size;
        }

        private static void applyFont(Node node, TextStyle style) {
            String sizeAttr = attr(node, "size");
            if (sizeAttr == null) return;
            String v = sizeAttr.trim();
            try {
                if (v.startsWith("+") || v.startsWith("-")) {
                    int delta = Integer.parseInt(v);
                    float base = style.size > 0 ? style.size : 11f;
                    style.size = clampSize(base + delta * 1.5f);
                } else {
                    int sv = Integer.parseInt(v);
                    float[] sizes = {0f, 7.5f, 9.5f, 11.5f, 13.5f, 15.5f, 17.5f, 19.5f};
                    if (sv >= 1 && sv <= 7) style.size = sizes[sv];
                }
            } catch (NumberFormatException ignored) {
            }
        }

        private TextStyle blockStyle(Node node, TextStyle inherited) {
            TextStyle s = inherited.copy();
            String css = attr(node, "style");
            if (css != null) applyCss(css, s);
            int align = parseAlign(attr(node, "align"));
            if (align < 0) align = cssAlign(css);
            if (align >= 0) s.align = align;
            return s;
        }

        private TextStyle inlineStyle(String tag, Node node, TextStyle inherited) {
            TextStyle s = inherited.copy();
            if ("b".equals(tag) || "strong".equals(tag)) {
                s.bold = true;
            } else if ("i".equals(tag) || "em".equals(tag) || "cite".equals(tag)
                    || "var".equals(tag) || "dfn".equals(tag)) {
                s.italic = true;
            } else if ("u".equals(tag) || "ins".equals(tag) || "a".equals(tag)) {
                s.underline = true;
            } else if ("s".equals(tag) || "strike".equals(tag) || "del".equals(tag)) {
                s.strike = true;
            } else if ("sup".equals(tag)) {
                s.sup = true;
                s.sub = false;
            } else if ("sub".equals(tag)) {
                s.sub = true;
                s.sup = false;
            } else if ("code".equals(tag) || "tt".equals(tag) || "kbd".equals(tag)
                    || "samp".equals(tag)) {
                s.mono = true;
            } else if ("small".equals(tag)) {
                s.size = s.size > 0 ? s.size * 0.85f : 9.5f;
            } else if ("big".equals(tag)) {
                s.size = s.size > 0 ? s.size * 1.2f : 13.5f;
            } else if ("font".equals(tag)) {
                applyFont(node, s);
            }
            String css = attr(node, "style");
            if (css != null) applyCss(css, s);
            return s;
        }

        void walk(Node node, TextStyle style) {
            if (node == null) return;
            if (node.isText()) {
                addText(node.text, style);
                return;
            }
            String tag = node.tag;
            if (tag == null || SKIP_TAGS.contains(tag)) return;
            if (isHidden(node)) return;
            if ("html".equals(tag) || "body".equals(tag) || "#root".equals(tag)) {
                for (Node child : node.children) walk(child, style);
                return;
            }
            switch (tag) {
                case "p": {
                    flush();
                    TextStyle s = blockStyle(node, style);
                    block = new DocContent.Block();
                    block.indent = baseIndent();
                    block.align = s.align;
                    for (Node child : node.children) walk(child, s);
                    flush();
                    return;
                }
                case "div":
                case "section":
                case "article":
                case "header":
                case "footer":
                case "main":
                case "aside":
                case "nav":
                case "address":
                case "form":
                case "fieldset":
                case "figure":
                case "figcaption":
                case "hgroup": {
                    flush();
                    TextStyle s = blockStyle(node, style);
                    for (Node child : node.children) walk(child, s);
                    flush();
                    return;
                }
                case "h1":
                case "h2":
                case "h3":
                case "h4":
                case "h5":
                case "h6": {
                    flush();
                    TextStyle s = blockStyle(node, style);
                    DocContent.Block h = new DocContent.Block();
                    h.indent = baseIndent();
                    h.align = s.align;
                    h.heading = tag.charAt(1) - '0';
                    block = h;
                    for (Node child : node.children) walk(child, s);
                    flush();
                    return;
                }
                case "br": {
                    if (block != null && block.preformatted) {
                        appendTextRun(style, "\n");
                    } else {
                        ensureBlock(style);
                        appendTextRun(style, "\n");
                    }
                    return;
                }
                case "hr": {
                    flush();
                    content.blocks.add(new DocContent.Block());
                    return;
                }
                case "img": {
                    addImage(node, style);
                    return;
                }
                case "ul":
                case "ol": {
                    flush();
                    lists.add(new ListState("ol".equals(tag)));
                    for (Node child : node.children) walk(child, style);
                    if (!lists.isEmpty()) lists.remove(lists.size() - 1);
                    flush();
                    return;
                }
                case "li": {
                    flush();
                    ListState ls = lists.isEmpty() ? null : lists.get(lists.size() - 1);
                    String marker = "\u2022";
                    if (ls != null && ls.ordered) marker = (++ls.counter) + ".";
                    block = new DocContent.Block();
                    block.indent = baseIndent();
                    block.marker = marker;
                    block.spaceBefore = 1f;
                    block.spaceAfter = 1f;
                    block.align = style.align;
                    for (Node child : node.children) walk(child, style);
                    flush();
                    return;
                }
                case "dl": {
                    flush();
                    for (Node child : node.children) walk(child, style);
                    flush();
                    return;
                }
                case "dt": {
                    flush();
                    TextStyle s = blockStyle(node, style);
                    s.bold = true;
                    block = new DocContent.Block();
                    block.indent = baseIndent();
                    block.align = s.align;
                    block.spaceBefore = 3f;
                    block.spaceAfter = 1f;
                    for (Node child : node.children) walk(child, s);
                    flush();
                    return;
                }
                case "dd": {
                    flush();
                    TextStyle s = blockStyle(node, style);
                    block = new DocContent.Block();
                    block.indent = baseIndent() + 18f;
                    block.align = s.align;
                    block.spaceAfter = 2f;
                    for (Node child : node.children) walk(child, s);
                    flush();
                    return;
                }
                case "blockquote": {
                    flush();
                    indent += 18f;
                    for (Node child : node.children) walk(child, style);
                    flush();
                    indent = Math.max(0f, indent - 18f);
                    return;
                }
                case "center": {
                    flush();
                    TextStyle s = style.copy();
                    s.align = DocContent.ALIGN_CENTER;
                    for (Node child : node.children) walk(child, s);
                    flush();
                    return;
                }
                case "pre":
                case "xmp":
                case "listing": {
                    flush();
                    TextStyle s = blockStyle(node, style);
                    DocContent.Block pre = new DocContent.Block();
                    pre.preformatted = true;
                    pre.indent = baseIndent();
                    pre.align = s.align;
                    pre.spaceBefore = 4f;
                    pre.spaceAfter = 4f;
                    block = pre;
                    StringBuilder sb = new StringBuilder();
                    appendPre(node, sb);
                    if (sb.length() > 0) {
                        DocContent.Run run = pre.addRun();
                        run.text = sb.toString().replace("\r\n", "\n").replace('\r', '\n');
                        run.size = 9.5f;
                        run.bold = s.bold;
                        run.italic = s.italic;
                        run.underline = s.underline;
                        run.strike = s.strike;
                    }
                    flush();
                    return;
                }
                case "table": {
                    flush();
                    if (isLayoutTable(node)) {
                        walkLayoutTable(node, style);
                        flush();
                    } else {
                        DocContent.Table table = parseTable(node);
                        if (table != null) content.blocks.add(table);
                    }
                    return;
                }
                case "caption":
                case "colgroup":
                case "col":
                case "thead":
                case "tbody":
                case "tfoot":
                case "tr":
                case "td":
                case "th":
                    return;
                default: {
                    TextStyle s = inlineStyle(tag, node, style);
                    for (Node child : node.children) walk(child, s);
                }
            }
        }

        private void appendPre(Node node, StringBuilder sb) {
            if (node.isText()) {
                if (node.text != null) sb.append(node.text);
                return;
            }
            String tag = node.tag;
            if (tag == null) return;
            if ("br".equals(tag)) {
                sb.append('\n');
                return;
            }
            if ("img".equals(tag)) {
                String alt = attr(node, "alt");
                if (alt != null) sb.append(alt);
                return;
            }
            if (SKIP_TAGS.contains(tag)) return;
            for (Node child : node.children) appendPre(child, sb);
        }

        private void addImage(Node node, TextStyle style) {
            String src = attr(node, "src");
            if (src == null || src.trim().isEmpty()) src = attr(node, "data");
            if (src == null || src.trim().isEmpty()) src = attr(node, "data-src");
            if (src == null || src.trim().isEmpty()) src = attr(node, "data-original");
            if (src == null || src.trim().isEmpty()) src = attr(node, "data-lazy-src");
            Bitmap bmp = src == null ? null : images.load(src);
            if (bmp == null) {
                String alt = attr(node, "alt");
                if (alt != null && !alt.trim().isEmpty()) {
                    if (block == null) ensureBlock(style);
                    appendTextRun(style, alt.trim());
                }
                return;
            }
            if (block == null) ensureBlock(style);
            if (block.preformatted) return;
            DocContent.Run run = block.addRun();
            run.image = bmp;
            float wPx = parseDimension(attr(node, "width"));
            float hPx = parseDimension(attr(node, "height"));
            String css = attr(node, "style");
            if (wPx <= 0) wPx = cssLengthPx(css, "width");
            if (hPx <= 0) hPx = cssLengthPx(css, "height");
            int bw = Math.max(1, bmp.getWidth());
            int bh = Math.max(1, bmp.getHeight());
            if (wPx > 0) run.imageWidth = wPx * 0.75f;
            else run.imageWidth = bw * 0.75f;
            if (hPx > 0) run.imageHeight = hPx * 0.75f;
            else if (wPx > 0) run.imageHeight = run.imageWidth * bh / bw;
            else run.imageHeight = bh * 0.75f;
            if (run.imageWidth <= 0) run.imageWidth = bw * 0.75f;
            if (run.imageHeight <= 0) run.imageHeight = bh * 0.75f;
            // Skip hairline spacers/dividers (e.g. 1x750 px decorative lines).
            if (run.imageWidth < 2.5f || run.imageHeight < 2.5f) {
                block.runs.remove(run);
            }
        }

        private static float parseDimension(String value) {
            if (value == null) return -1f;
            String v = value.trim().toLowerCase(Locale.ROOT);
            if (v.isEmpty() || v.endsWith("%")) return -1f;
            if (v.endsWith("px")) v = v.substring(0, v.length() - 2).trim();
            else if (v.endsWith("pt")) {
                try {
                    return Float.parseFloat(v.substring(0, v.length() - 2).trim()) / 0.75f;
                } catch (NumberFormatException e) {
                    return -1f;
                }
            }
            try {
                float f = Float.parseFloat(v);
                return f > 0 ? f : -1f;
            } catch (NumberFormatException e) {
                return -1f;
            }
        }

        private static float cssLengthPx(String css, String property) {
            if (css == null) return -1f;
            String[] declarations = css.split(";");
            for (String decl : declarations) {
                int colon = decl.indexOf(':');
                if (colon < 0) continue;
                String key = decl.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                if (property.equals(key)) {
                    String v = decl.substring(colon + 1).trim().toLowerCase(Locale.ROOT);
                    if (v.endsWith("%")) return -1f;
                    if (v.endsWith("px")) {
                        return parseDimension(v);
                    }
                    if (v.endsWith("pt")) {
                        try {
                            return Float.parseFloat(v.substring(0, v.length() - 2).trim()) / 0.75f;
                        } catch (NumberFormatException e) {
                            return -1f;
                        }
                    }
                    return parseDimension(v);
                }
            }
            return -1f;
        }

        // ------------------------------------------------------------- tables

        private DocContent.Table parseTable(Node table) {
            List<Node> rows = new ArrayList<>();
            collectRows(table, rows);
            if (rows.isEmpty()) return null;
            DocContent.Table out = new DocContent.Table();
            boolean firstHeader = false;
            int rowCount = 0;
            for (Node tr : rows) {
                if (rowCount++ >= 20000) break;
                List<Node> cells = new ArrayList<>();
                collectCells(tr, cells);
                if (cells.isEmpty()) continue;
                List<String> row = new ArrayList<>();
                boolean anyTh = false;
                for (Node cell : cells) {
                    if ("th".equals(cell.tag)) anyTh = true;
                    int span = parseSpan(attr(cell, "colspan"));
                    String text = cellText(cell);
                    row.add(text);
                    for (int k = 1; k < span && row.size() < 60; k++) row.add("");
                    if (row.size() >= 60) break;
                }
                if (out.rows.isEmpty() && anyTh) firstHeader = true;
                out.rows.add(row);
            }
            if (out.rows.isEmpty()) return null;
            out.header = firstHeader;
            return out;
        }

        /**
         * Layout tables wrap paragraphs, headings, images or nested tables
         * for positioning. Converting them into a grid of plain strings
         * loses formatting and images, so they are walked as normal blocks.
         */
        private static boolean isLayoutTable(Node table) {
            int[] counts = new int[4]; // cells, th, paragraphs, rich
            scanTableLayout(table, table, counts);
            if (counts[1] > 0) return false;       // real header cells
            if (counts[0] <= 1) return true;       // single-cell wrapper
            if (counts[3] > 0) return true;        // images/headings/lists/nested tables
            return counts[2] > 0;                  // paragraphs inside cells
        }

        private static void scanTableLayout(Node table, Node node, int[] counts) {
            for (Node child : node.children) {
                if (child.isText() || child.tag == null) continue;
                String t = child.tag;
                if ("table".equals(t)) {
                    counts[3]++;
                    continue;
                }
                if ("td".equals(t) || "th".equals(t)) {
                    counts[0]++;
                    if ("th".equals(t)) counts[1]++;
                } else if ("img".equals(t) || "ul".equals(t) || "ol".equals(t)
                        || "dl".equals(t) || "pre".equals(t) || "blockquote".equals(t)
                        || "hr".equals(t) || "form".equals(t)
                        || "h1".equals(t) || "h2".equals(t) || "h3".equals(t)
                        || "h4".equals(t) || "h5".equals(t) || "h6".equals(t)) {
                    counts[3]++;
                } else if ("p".equals(t)) {
                    counts[2]++;
                }
                scanTableLayout(table, child, counts);
            }
        }

        private void walkLayoutTable(Node node, TextStyle style) {
            for (Node child : node.children) {
                if (child.isText()) {
                    addText(child.text, style);
                    continue;
                }
                String t = child.tag;
                if (t == null) continue;
                if ("td".equals(t) || "th".equals(t) || "tr".equals(t)
                        || "tbody".equals(t) || "thead".equals(t) || "tfoot".equals(t)) {
                    if ("td".equals(t) || "th".equals(t)) flush();
                    walkLayoutTable(child, style);
                    if ("td".equals(t) || "th".equals(t)) flush();
                    continue;
                }
                if ("colgroup".equals(t) || "col".equals(t) || "caption".equals(t)) continue;
                walk(child, style);
            }
        }

        private void collectRows(Node node, List<Node> rows) {
            for (Node child : node.children) {
                if (child.isText()) continue;
                if ("tr".equals(child.tag)) {
                    rows.add(child);
                    continue;
                }
                if ("table".equals(child.tag)) continue;
                collectRows(child, rows);
            }
        }

        private void collectCells(Node node, List<Node> cells) {
            for (Node child : node.children) {
                if (child.isText()) continue;
                if ("td".equals(child.tag) || "th".equals(child.tag)) {
                    cells.add(child);
                    continue;
                }
                if ("table".equals(child.tag)) continue;
                collectCells(child, cells);
            }
        }

        private static int parseSpan(String value) {
            if (value == null) return 1;
            try {
                int span = Integer.parseInt(value.trim());
                if (span < 1) return 1;
                return Math.min(span, 50);
            } catch (NumberFormatException e) {
                return 1;
            }
        }

        private String cellText(Node cell) {
            StringBuilder sb = new StringBuilder();
            appendCellText(cell, sb);
            String raw = sb.toString().replace('\u00A0', ' ');
            String[] lines = raw.split("\n", -1);
            StringBuilder out = new StringBuilder();
            boolean lastBlank = true;
            for (String line : lines) {
                String t = collapseSpaces(line).trim();
                if (t.isEmpty()) {
                    if (!lastBlank && out.length() > 0) {
                        out.append('\n');
                        lastBlank = true;
                    }
                    continue;
                }
                if (out.length() > 0) out.append('\n');
                out.append(t);
                lastBlank = false;
                if (out.length() > 2000) break;
            }
            String result = out.toString();
            if (result.length() > 2000) result = result.substring(0, 2000);
            return result;
        }

        private static String collapseSpaces(String line) {
            StringBuilder sb = new StringBuilder(line.length());
            boolean pending = false;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (c == '\t' || c == ' ' || c == '\u00A0') {
                    pending = true;
                    continue;
                }
                if (pending && sb.length() > 0) sb.append(' ');
                pending = false;
                if (c >= 0x20) sb.append(c);
            }
            return sb.toString();
        }

        private void appendCellText(Node node, StringBuilder sb) {
            if (node.isText()) {
                if (node.text != null) sb.append(collapseWhitespace(node.text));
                return;
            }
            String tag = node.tag;
            if (tag == null || SKIP_TAGS.contains(tag)) return;
            if ("br".equals(tag)) {
                sb.append('\n');
                return;
            }
            if ("img".equals(tag)) {
                String alt = attr(node, "alt");
                if (alt != null) sb.append(alt);
                return;
            }
            if ("pre".equals(tag) || "xmp".equals(tag) || "listing".equals(tag)) {
                ensureNewline(sb);
                appendPre(node, sb);
                ensureNewline(sb);
                return;
            }
            boolean blockish = "p".equals(tag) || "div".equals(tag) || "li".equals(tag)
                    || "tr".equals(tag) || "dt".equals(tag) || "dd".equals(tag)
                    || "h1".equals(tag) || "h2".equals(tag) || "h3".equals(tag)
                    || "h4".equals(tag) || "h5".equals(tag) || "h6".equals(tag)
                    || "blockquote".equals(tag) || "table".equals(tag)
                    || "ul".equals(tag) || "ol".equals(tag);
            if (blockish) ensureNewline(sb);
            for (Node child : node.children) appendCellText(child, sb);
            if (blockish) ensureNewline(sb);
        }

        private static void ensureNewline(StringBuilder sb) {
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
        }
    }
}
