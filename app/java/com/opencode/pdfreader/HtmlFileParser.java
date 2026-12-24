package com.opencode.pdfreader;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Standalone HTML (.html/.htm/.xhtml) reader. The file is decoded with
 * charset sniffing (BOM/meta/UTF-8/CP1251) and rendered through the same
 * tolerant HTML parser used for CHM topics. Relative pictures are loaded
 * from the document folder (also data: URIs, file: paths and case-insensitive
 * paths of Windows-authored HTML).
 */
final class HtmlFileParser {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Charset CP1251 = Charset.forName("windows-1251");
    private static final int MAX_HTML_BYTES = 64 * 1024 * 1024;
    private static final int MAX_IMAGE_BYTES = 24 * 1024 * 1024;
    private static final int MAX_IMAGE_DIM = 1600;
    private static final long MAX_TOTAL_PIXELS = 48L * 1024 * 1024;

    private final File baseDir;
    private final Map<String, Bitmap> imageCache = new HashMap<>();
    private long decodedPixels;

    private HtmlFileParser(File source) {
        this.baseDir = source.getAbsoluteFile().getParentFile();
    }

    static DocContent parse(File file, DocumentConverter.ProgressCallback progress)
            throws IOException {
        if (file == null || !file.isFile()) throw new IOException("Cannot read HTML file");
        if (progress != null && progress.isCancelled()) {
            throw new DocumentConverter.ConversionCancelledException();
        }
        if (progress != null) progress.onProgress(0, 1);
        byte[] data = readBytes(file, MAX_HTML_BYTES);
        if (data == null) throw new IOException("HTML file is too large");
        if (progress != null && progress.isCancelled()) {
            throw new DocumentConverter.ConversionCancelledException();
        }
        final HtmlFileParser parser = new HtmlFileParser(file);
        DocContent content = new DocContent();
        try {
            HtmlToDoc.ImageLoader loader = new HtmlToDoc.ImageLoader() {
                @Override
                public Bitmap load(String src) {
                    return parser.loadImage(src);
                }
            };
            HtmlToDoc.render(data, 0, loader, content, null);
        } catch (Throwable t) {
            parser.recycleImages();
            throw new IOException("Cannot parse HTML file", t);
        }
        if (progress != null && progress.isCancelled()) {
            parser.recycleImages();
            throw new DocumentConverter.ConversionCancelledException();
        }
        if (progress != null) progress.onProgress(1, 1);
        return content;
    }

    private static byte[] readBytes(File file, int max) throws IOException {
        long len = file.length();
        if (len <= 0) return new byte[0];
        int limit = (int) Math.min(len, max);
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, 1 << 20));
        FileInputStream in = new FileInputStream(file);
        try {
            byte[] buf = new byte[16384];
            int remaining = limit;
            while (remaining > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, remaining));
                if (n < 0) break;
                out.write(buf, 0, n);
                remaining -= n;
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
        return out.toByteArray();
    }

    private void recycleImages() {
        for (Bitmap bmp : imageCache.values()) {
            if (bmp != null) {
                try {
                    bmp.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
        imageCache.clear();
    }

    // --------------------------------------------------------------- images

    private Bitmap loadImage(String src) {
        if (src == null) return null;
        String s = src.trim();
        if (s.isEmpty()) return null;
        if (s.regionMatches(true, 0, "data:", 0, 5)) return loadDataUri(s);

        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http:") || lower.startsWith("https:") || lower.startsWith("//")
                || lower.startsWith("ftp:") || lower.startsWith("mailto:")
                || lower.startsWith("javascript:") || lower.startsWith("about:")
                || lower.startsWith("cid:") || lower.startsWith("blob:")) {
            return null;
        }
        if (lower.startsWith("file:")) {
            String path = s.substring(5);
            if (path.startsWith("//")) {
                path = path.substring(2);
                int slash = path.indexOf('/');
                if (slash < 0) return null;
                String host = path.substring(0, slash);
                if (!host.isEmpty() && !"localhost".equalsIgnoreCase(host)) return null;
                path = path.substring(slash);
            }
            s = path;
        } else {
            int colon = s.indexOf(':');
            if (colon > 1 && !looksLikeDrivePath(s)) return null;
        }

        int hash = s.indexOf('#');
        if (hash >= 0) s = s.substring(0, hash);
        int query = s.indexOf('?');
        if (query >= 0) s = s.substring(0, query);
        if (s.trim().isEmpty()) return null;
        s = percentDecode(s.trim().replace('\\', '/'));

        String cacheKey = s;
        if (imageCache.containsKey(cacheKey)) return imageCache.get(cacheKey);
        File imageFile = resolveLocal(s);
        Bitmap bitmap = null;
        if (imageFile != null) {
            byte[] data = null;
            try {
                if (imageFile.length() > 0 && imageFile.length() <= MAX_IMAGE_BYTES) {
                    data = readBytes(imageFile, MAX_IMAGE_BYTES);
                }
            } catch (Throwable ignored) {
            }
            if (data != null) bitmap = decodeImage(data);
        }
        imageCache.put(cacheKey, bitmap);
        return bitmap;
    }

    private Bitmap loadDataUri(String s) {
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

    private static boolean looksLikeDrivePath(String s) {
        return s.length() >= 3 && Character.isLetter(s.charAt(0))
                && s.charAt(1) == ':' && (s.charAt(2) == '/' || s.charAt(2) == '\\');
    }

    private File resolveLocal(String path) {
        if (path == null || path.isEmpty()) return null;
        if (looksLikeDrivePath(path)) {
            int slash = path.lastIndexOf('/');
            String name = slash >= 0 ? path.substring(slash + 1) : path.substring(2);
            return resolveRelative(name);
        }
        if (path.startsWith("/")) {
            File direct = new File(path);
            if (direct.isFile() && direct.canRead()) return direct;
            // Root-relative URL path from a saved website; try inside the page folder.
            if (baseDir != null) {
                String rel = path.substring(1);
                File inBase = resolveRelative(rel);
                if (inBase != null) return inBase;
                File ci = caseInsensitiveResolve(baseDir, rel);
                if (ci != null) return ci;
            }
            return caseInsensitiveResolve(new File("/"), path.substring(1));
        }
        return resolveRelative(path);
    }

    private File resolveRelative(String rel) {
        if (baseDir == null || rel == null || rel.isEmpty()) return null;
        File direct = new File(baseDir, rel);
        if (direct.isFile() && direct.canRead()) return direct;
        File ci = caseInsensitiveResolve(baseDir, rel);
        if (ci != null) return ci;
        // Flattened folders (HTML copied next to images, or vice versa).
        int slash = rel.lastIndexOf('/');
        String name = slash >= 0 ? rel.substring(slash + 1) : rel;
        if (!name.isEmpty()) return caseInsensitiveResolve(baseDir, name);
        return null;
    }

    private static File caseInsensitiveResolve(File base, String relPath) {
        if (base == null || relPath == null) return null;
        File cur = base;
        String[] parts = relPath.split("/");
        for (String seg : parts) {
            if (seg.isEmpty() || ".".equals(seg)) continue;
            if ("..".equals(seg)) {
                cur = cur.getParentFile();
                if (cur == null) return null;
                continue;
            }
            File next = new File(cur, seg);
            if (!next.exists()) {
                File found = null;
                File[] list = cur.listFiles();
                if (list != null) {
                    for (File child : list) {
                        if (child.getName().equalsIgnoreCase(seg)) {
                            found = child;
                            break;
                        }
                    }
                }
                if (found == null) return null;
                next = found;
            }
            cur = next;
        }
        return cur.isFile() && cur.canRead() ? cur : null;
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
            byte[] bytes = new String(Character.toChars(cp)).getBytes(UTF8);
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
