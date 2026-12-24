package com.opencode.pdfreader;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Compiled HTML Help (.chm / ITSF) reader. CHMLib (via JNI) opens the
 * archive and retrieves objects; #SYSTEM and the .hhc table of contents give
 * the topic order; every HTML topic is parsed into DocContent.
 */
final class ChmParser {
    private static final Charset ISO = Charset.forName("ISO-8859-1");
    private static final Charset CP1251 = Charset.forName("windows-1251");
    private static final Charset CP1252 = Charset.forName("windows-1252");
    private static final Charset CP866 = Charset.forName("IBM866");

    private static boolean loaded;

    static {
        try {
            System.loadLibrary("chmjni");
            loaded = true;
        } catch (Throwable t) {
            loaded = false;
        }
    }

    private static native long nativeOpen(String path);

    private static native void nativeClose(long handle);

    private static native byte[] nativeList(long handle);

    private static native byte[] nativeRead(long handle, byte[] name);

    private static final int MAX_HTML_BYTES = 8 * 1024 * 1024;
    private static final int MAX_SYSTEM_BYTES = 2 * 1024 * 1024;
    private static final int MAX_TOC_BYTES = 8 * 1024 * 1024;
    private static final int MAX_IMAGE_BYTES = 24 * 1024 * 1024;
    private static final int MAX_TOPICS = 2000;
    private static final int MAX_IMAGE_DIM = 1600;
    private static final long MAX_TOTAL_PIXELS = 48L * 1024 * 1024;
    private static final Pattern PARAM_TAG = Pattern.compile("(?is)<param\\b([^>]*)>");

    private static final class Entry {
        final byte[] rawBytes;
        final String raw;
        final String path;
        final long size;

        Entry(byte[] rawBytes, String raw, String path, long size) {
            this.rawBytes = rawBytes;
            this.raw = raw;
            this.path = path;
            this.size = size;
        }
    }

    private static final class Topic {
        final Entry entry;
        final String title;

        Topic(Entry entry, String title) {
            this.entry = entry;
            this.title = title;
        }
    }

    private final long handle;
    private final File source;
    private final List<Entry> entries = new ArrayList<>();
    private final Map<String, Entry> byPath = new HashMap<>();
    private final Map<String, Entry> byRaw = new HashMap<>();
    private final Map<String, Entry> byBase = new HashMap<>();
    private final List<Entry> tocEntries = new ArrayList<>();
    private final Map<String, String> tocTitles = new HashMap<>();
    private final Map<String, Bitmap> imageCache = new HashMap<>();
    private long decodedPixels;
    private int localeId;
    private String tocPath;
    private String defaultTopic;
    private String systemTitle = "";
    private Entry currentTopic;

    private ChmParser(long handle, File source) {
        this.handle = handle;
        this.source = source;
    }

    static DocContent parse(File file, DocumentConverter.ProgressCallback progress)
            throws IOException {
        if (!loaded) throw new IOException("CHM decoder unavailable");
        long handle = nativeOpen(file.getAbsolutePath());
        if (handle == 0) throw new IOException("Cannot open CHM archive");
        ChmParser parser = new ChmParser(handle, file);
        try {
            return parser.convert(progress);
        } catch (DocumentConverter.ConversionCancelledException e) {
            parser.recycleImages();
            throw e;
        } catch (IOException e) {
            parser.recycleImages();
            throw e;
        } catch (Throwable t) {
            parser.recycleImages();
            throw new IOException("Cannot read CHM archive", t);
        } finally {
            nativeClose(handle);
        }
    }

    private void recycleImages() {
        for (Bitmap bmp : imageCache.values()) {
            if (bmp != null && !bmp.isRecycled()) {
                try {
                    bmp.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
        imageCache.clear();
    }

    private DocContent convert(DocumentConverter.ProgressCallback progress) throws IOException {
        loadEntries();
        byte[] sys = readEntry(findEntry("#SYSTEM"), MAX_SYSTEM_BYTES);
        parseSystem(sys);
        List<Topic> topics = buildTopics();
        DocContent content = new DocContent();
        if (topics.isEmpty()) {
            if (!systemTitle.isEmpty()) {
                DocContent.Block block = content.newBlock();
                block.heading = 2;
                DocContent.Run run = block.addRun();
                run.text = systemTitle;
            }
            return content;
        }
        final HtmlToDoc.ImageLoader loader = new HtmlToDoc.ImageLoader() {
            @Override
            public Bitmap load(String src) {
                return loadImage(src, currentTopic);
            }
        };
        int total = topics.size();
        if (progress != null) progress.onProgress(0, total);
        for (int i = 0; i < total; i++) {
            if (progress != null && progress.isCancelled()) {
                throw new DocumentConverter.ConversionCancelledException();
            }
            Topic topic = topics.get(i);
            currentTopic = topic.entry;
            byte[] html = readEntry(topic.entry, MAX_HTML_BYTES);
            if (html != null) {
                try {
                    HtmlToDoc.render(html, localeId, loader, content, topic.title);
                } catch (Throwable ignored) {
                }
            }
            if (progress != null) progress.onProgress(i + 1, total);
        }
        return content;
    }

    // --------------------------------------------------------------- entries

    private void loadEntries() throws IOException {
        byte[] list = nativeList(handle);
        if (list == null) throw new IOException("Cannot list CHM archive");
        int start = 0;
        for (int i = 0; i <= list.length; i++) {
            if (i < list.length && list[i] != '\n') continue;
            int end = i;
            if (end > start) {
                int tab = -1;
                for (int k = start; k < end; k++) {
                    if (list[k] == '\t') {
                        tab = k;
                        break;
                    }
                }
                int nameEnd = tab >= 0 ? tab : end;
                int nameLen = nameEnd - start;
                if (nameLen > 0) {
                    byte[] rawBytes = new byte[nameLen];
                    System.arraycopy(list, start, rawBytes, 0, nameLen);
                    long size = -1;
                    if (tab >= 0) {
                        try {
                            size = Long.parseLong(new String(list, tab + 1, end - tab - 1,
                                    ISO));
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    String raw = new String(rawBytes, ISO);
                    String path = normalizePath(decodeEntryName(rawBytes));
                    if (!path.isEmpty()) {
                        Entry entry = new Entry(rawBytes, raw, path, size);
                        entries.add(entry);
                        String pathKey = path.toLowerCase(Locale.ROOT);
                        if (!byPath.containsKey(pathKey)) byPath.put(pathKey, entry);
                        String rawNorm = normalizePath(raw);
                        String rawKey = rawNorm.toLowerCase(Locale.ROOT);
                        if (!byRaw.containsKey(rawKey)) byRaw.put(rawKey, entry);
                        int slash = pathKey.lastIndexOf('/');
                        String base = slash >= 0 ? pathKey.substring(slash + 1) : pathKey;
                        if (!base.isEmpty()) {
                            if (byBase.containsKey(base)) byBase.put(base, null);
                            else byBase.put(base, entry);
                        }
                    }
                }
            }
            start = i + 1;
        }
    }

    private static String decodeEntryName(byte[] bytes) {
        String utf8 = strictUtf8(bytes);
        if (utf8 != null) return utf8;
        return new String(bytes, CP1251);
    }

    private static String strictUtf8(byte[] bytes) {
        try {
            return Charset.forName("UTF-8").newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String normalizePath(String path) {
        if (path == null) return "";
        path = path.replace('\\', '/');
        String[] parts = path.split("/", -1);
        List<String> out = new ArrayList<>();
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) continue;
            if ("..".equals(part)) {
                if (!out.isEmpty()) out.remove(out.size() - 1);
                continue;
            }
            out.add(part);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < out.size(); i++) {
            if (i > 0) sb.append('/');
            sb.append(out.get(i));
        }
        return sb.toString();
    }

    private Entry findEntry(String candidate) {
        if (candidate == null) return null;
        String norm = normalizePath(candidate);
        if (norm.isEmpty()) return null;
        String lower = norm.toLowerCase(Locale.ROOT);
        Entry e = byPath.get(lower);
        if (e != null) return e;
        e = byRaw.get(lower);
        if (e != null) return e;
        // Candidate may already be a raw (ISO-8859-1) legacy path.
        boolean latin = true;
        for (int i = 0; i < norm.length(); i++) {
            if (norm.charAt(i) > 0xFF) {
                latin = false;
                break;
            }
        }
        if (latin) {
            String rawKey = new String(norm.getBytes(ISO), ISO).toLowerCase(Locale.ROOT);
            e = byRaw.get(rawKey);
            if (e != null) return e;
        }
        for (Charset cs : new Charset[]{CP1251, Charset.forName("UTF-8"), CP866}) {
            try {
                String rawKey = normalizePath(new String(norm.getBytes(cs), ISO))
                        .toLowerCase(Locale.ROOT);
                e = byRaw.get(rawKey);
                if (e != null) return e;
            } catch (RuntimeException ignored) {
            }
        }
        int slash = lower.lastIndexOf('/');
        String base = slash >= 0 ? lower.substring(slash + 1) : lower;
        if (!base.isEmpty()) {
            e = byBase.get(base);
            if (e != null) return e;
        }
        return null;
    }

    private byte[] readEntry(Entry entry, int max) {
        if (entry == null || entry.rawBytes == null) return null;
        if (entry.size > max) return null;
        byte[] data = nativeRead(handle, entry.rawBytes);
        if (data == null || data.length > max) return null;
        return data;
    }

    // ---------------------------------------------------------------- system

    private void parseSystem(byte[] data) {
        if (data == null || data.length < 4) return;
        byte[] tocRaw = null;
        byte[] defaultRaw = null;
        byte[] titleRaw = null;
        int i = 4;
        while (i + 4 <= data.length) {
            int code = (data[i] & 0xFF) | ((data[i + 1] & 0xFF) << 8);
            int len = (data[i + 2] & 0xFF) | ((data[i + 3] & 0xFF) << 8);
            i += 4;
            if (len < 0 || i + len > data.length) break;
            if (code == 0 && tocRaw == null) {
                tocRaw = copyOf(data, i, len);
            } else if (code == 2 && defaultRaw == null) {
                defaultRaw = copyOf(data, i, len);
            } else if (code == 3 && titleRaw == null) {
                titleRaw = copyOf(data, i, len);
            } else if (code == 4 && len >= 4) {
                localeId = (data[i] & 0xFF) | ((data[i + 1] & 0xFF) << 8)
                        | ((data[i + 2] & 0xFF) << 16) | ((data[i + 3] & 0xFF) << 24);
            }
            i += len;
        }
        if (tocRaw != null) tocPath = decodeLegacy(trimNul(tocRaw));
        if (defaultRaw != null) defaultTopic = decodeLegacy(trimNul(defaultRaw));
        if (titleRaw != null) systemTitle = decodeLegacy(trimNul(titleRaw)).trim();
    }

    private static byte[] copyOf(byte[] data, int off, int len) {
        byte[] out = new byte[len];
        System.arraycopy(data, off, out, 0, len);
        return out;
    }

    private static byte[] trimNul(byte[] data) {
        int len = data.length;
        while (len > 0 && data[len - 1] == 0) len--;
        return len == data.length ? data : copyOf(data, 0, len);
    }

    private String decodeLegacy(byte[] data) {
        if (data == null || data.length == 0) return "";
        for (byte b : data) {
            if ((b & 0xFF) >= 0x80) {
                String utf8 = strictUtf8(data);
                if (utf8 != null) return utf8;
                return new String(data, usesCyrillic() ? CP1251 : CP1252);
            }
        }
        return new String(data, ISO);
    }

    private boolean usesCyrillic() {
        int lang = localeId & 0x3FF;
        return lang == 0x19 || lang == 0x22 || lang == 0x23 || lang == 0x3F || lang == 0x44;
    }

    // ------------------------------------------------------------------- TOC

    private List<Topic> buildTopics() {
        Entry tocEntry = tocPath != null && !tocPath.isEmpty() ? findEntry(tocPath) : null;
        if (tocEntry == null || !isTocFile(tocEntry)) tocEntry = findBestToc();
        if (tocEntry != null) readToc(tocEntry);

        LinkedHashMap<String, Entry> selected = new LinkedHashMap<>();
        Entry def = defaultTopic != null ? findEntry(defaultTopic) : null;
        if (def != null && isHtml(def)) selected.put(def.raw, def);
        for (Entry e : tocEntries) {
            if (isHtml(e) && !selected.containsKey(e.raw)) selected.put(e.raw, e);
        }
        List<Entry> htmlEntries = new ArrayList<>();
        for (Entry e : entries) {
            if (isHtml(e)) htmlEntries.add(e);
        }
        Collections.sort(htmlEntries, new Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                return naturalCompare(a.path.toLowerCase(Locale.ROOT),
                        b.path.toLowerCase(Locale.ROOT));
            }
        });
        for (Entry e : htmlEntries) {
            if (!selected.containsKey(e.raw)) selected.put(e.raw, e);
        }
        List<Topic> topics = new ArrayList<>();
        for (Entry e : selected.values()) {
            if (topics.size() >= MAX_TOPICS) break;
            topics.add(new Topic(e, tocTitles.get(e.raw)));
        }
        return topics;
    }

    private Entry findBestToc() {
        List<Entry> candidates = new ArrayList<>();
        for (Entry e : entries) {
            if (isTocFile(e)) candidates.add(e);
        }
        if (candidates.isEmpty()) return null;
        Collections.sort(candidates, new Comparator<Entry>() {
            @Override
            public int compare(Entry a, Entry b) {
                return naturalCompare(a.path.toLowerCase(Locale.ROOT),
                        b.path.toLowerCase(Locale.ROOT));
            }
        });
        String base = source.getName().toLowerCase(Locale.ROOT);
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        for (Entry e : candidates) {
            String p = e.path.toLowerCase(Locale.ROOT);
            if (p.equals(base + ".hhc")) return e;
        }
        for (Entry e : candidates) {
            String p = e.path.toLowerCase(Locale.ROOT);
            if (p.contains("toc") || p.endsWith("/toc.hhc")) return e;
        }
        return candidates.get(0);
    }

    private static boolean isTocFile(Entry e) {
        return !e.path.isEmpty() && e.path.toLowerCase(Locale.ROOT).endsWith(".hhc");
    }

    private static boolean isHtml(Entry e) {
        String lower = e.path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".htm") || lower.endsWith(".html")
                || lower.endsWith(".xhtml");
    }

    private void readToc(Entry toc) {
        byte[] data = readEntry(toc, MAX_TOC_BYTES);
        if (data == null) return;
        String html = HtmlToDoc.decodeHtml(data, localeId);
        Matcher m = PARAM_TAG.matcher(html);
        String lastName = null;
        while (m.find()) {
            Map<String, String> attrs = HtmlToDoc.parseAttributes(m.group(1));
            String name = attrs.get("name");
            if (name == null) continue;
            name = name.trim();
            if ("name".equalsIgnoreCase(name)) {
                String value = attrs.get("value");
                lastName = value == null ? null : value.trim();
            } else if ("local".equalsIgnoreCase(name)) {
                String local = attrs.get("value");
                String title = lastName;
                lastName = null;
                if (local == null || local.trim().isEmpty()) continue;
                Entry e = resolveLocal(local);
                if (e != null && isHtml(e)) {
                    tocEntries.add(e);
                    if (title != null && !title.isEmpty() && !tocTitles.containsKey(e.raw)) {
                        tocTitles.put(e.raw, title);
                    }
                }
            }
        }
    }

    private Entry resolveLocal(String local) {
        String s = local.trim();
        String lower = s.toLowerCase(Locale.ROOT);
        int mk = lower.indexOf("::/");
        if (mk >= 0) {
            s = s.substring(mk + 3);
        } else {
            int mk2 = lower.indexOf("::");
            if (mk2 >= 0 && (lower.startsWith("mk:") || lower.contains("@msitstore"))) {
                s = s.substring(mk2 + 2);
            }
        }
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash);
        int query = s.indexOf('?');
        if (query >= 0) s = s.substring(0, query);
        s = percentDecode(s.replace('\\', '/'));
        return findEntry(s);
    }

    private static String percentDecode(String s) {
        if (s.indexOf('%') < 0) return s;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int i = 0;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == '%' && i + 2 < n) {
                int hi = hexVal(s.charAt(i + 1));
                int lo = hexVal(s.charAt(i + 2));
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 3;
                    continue;
                }
            }
            int cp = s.codePointAt(i);
            int count = Character.charCount(cp);
            byte[] bytes = new String(Character.toChars(cp)).getBytes(
                    Charset.forName("UTF-8"));
            out.write(bytes, 0, bytes.length);
            i += count;
        }
        byte[] bytes = out.toByteArray();
        String utf8 = strictUtf8(bytes);
        return utf8 != null ? utf8 : new String(bytes, CP1251);
    }

    private static int hexVal(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static int naturalCompare(String a, String b) {
        int i = 0;
        int j = 0;
        int na = a.length();
        int nb = b.length();
        while (i < na && j < nb) {
            char ca = a.charAt(i);
            char cb = b.charAt(j);
            if (ca >= '0' && ca <= '9' && cb >= '0' && cb <= '9') {
                int si = i;
                int sj = j;
                while (i < na && a.charAt(i) >= '0' && a.charAt(i) <= '9') i++;
                while (j < nb && b.charAt(j) >= '0' && b.charAt(j) <= '9') j++;
                String da = a.substring(si, i);
                String db = b.substring(sj, j);
                String ta = da.replaceFirst("^0+", "");
                String tb = db.replaceFirst("^0+", "");
                if (ta.length() != tb.length()) return ta.length() - tb.length();
                int cmp = ta.compareTo(tb);
                if (cmp != 0) return cmp;
                if (da.length() != db.length()) return da.length() - db.length();
            } else {
                if (ca != cb) return ca - cb;
                i++;
                j++;
            }
        }
        return (na - i) - (nb - j);
    }

    // ---------------------------------------------------------------- images

    private Bitmap loadImage(String src, Entry topic) {
        if (src == null) return null;
        String s = src.trim();
        if (s.isEmpty()) return null;
        if (s.regionMatches(true, 0, "data:", 0, 5)) {
            int comma = s.indexOf(',');
            if (comma < 0) return null;
            String meta = s.substring(5, comma).toLowerCase(Locale.ROOT);
            if (!meta.contains("base64")) return null;
            try {
                byte[] bytes = Base64.decode(s.substring(comma + 1), Base64.DEFAULT);
                return decodeImage(bytes);
            } catch (Throwable t) {
                return null;
            }
        }
        String lower = s.toLowerCase(Locale.ROOT);
        int mk = lower.indexOf("::/");
        if (mk >= 0) {
            s = s.substring(mk + 3);
        } else {
            int mk2 = lower.indexOf("::");
            if (mk2 >= 0 && (lower.startsWith("mk:") || lower.contains("@msitstore"))) {
                s = s.substring(mk2 + 2);
            }
        }
        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash);
        int query = s.indexOf('?');
        if (query >= 0) s = s.substring(0, query);
        s = percentDecode(s.replace('\\', '/'));
        if (s.startsWith("/")) s = s.substring(1);
        Entry entry = null;
        if (topic != null) {
            String tp = topic.path;
            int slash = tp.lastIndexOf('/');
            String base = slash >= 0 ? tp.substring(0, slash + 1) : "";
            entry = findEntry(base + s);
        }
        if (entry == null) entry = findEntry(s);
        if (entry == null) return null;
        String cacheKey = entry.raw;
        if (imageCache.containsKey(cacheKey)) return imageCache.get(cacheKey);
        Bitmap bitmap = null;
        byte[] data = readEntry(entry, MAX_IMAGE_BYTES);
        if (data != null) bitmap = decodeImage(data);
        imageCache.put(cacheKey, bitmap);
        return bitmap;
    }

    private Bitmap decodeImage(byte[] data) {
        if (data == null || data.length == 0) return null;
        Bitmap bitmap = null;
        try {
            if (EmfWmfRenderer.isEmfOrWmf(data)) {
                bitmap = EmfWmfRenderer.decode(data, MAX_IMAGE_DIM);
            } else {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    int sample = 1;
                    while (bounds.outWidth / (sample * 2) >= MAX_IMAGE_DIM
                            || bounds.outHeight / (sample * 2) >= MAX_IMAGE_DIM) {
                        sample *= 2;
                    }
                    long pixels = (long) Math.max(1, bounds.outWidth / sample)
                            * (long) Math.max(1, bounds.outHeight / sample);
                    if (decodedPixels + pixels <= MAX_TOTAL_PIXELS) {
                        BitmapFactory.Options options = new BitmapFactory.Options();
                        options.inSampleSize = sample;
                        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                        bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
                        if (bitmap != null) {
                            long actual = (long) bitmap.getWidth() * bitmap.getHeight();
                            if (decodedPixels + actual > MAX_TOTAL_PIXELS) {
                                bitmap.recycle();
                                bitmap = null;
                            } else {
                                decodedPixels += actual;
                            }
                        }
                    }
                }
            }
        } catch (Throwable t) {
            if (bitmap != null) {
                try {
                    bitmap.recycle();
                } catch (Throwable ignored) {
                }
            }
            bitmap = null;
        }
        if (bitmap != null) {
            long pixels = (long) bitmap.getWidth() * bitmap.getHeight();
            if (pixels > MAX_TOTAL_PIXELS / 2) {
                bitmap.recycle();
                return null;
            }
        }
        return bitmap;
    }
}
