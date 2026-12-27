package com.opencode.pdfreader;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * DWG rendering: convert to DXF with the bundled LibreDWG (native) and
 * draw the DXF geometry. Falls back to the embedded preview image when
 * the native converter is unavailable or yields no geometry.
 */
final class DwgParser {
    private static boolean loaded;

    static {
        try {
            System.loadLibrary("iconv");
        } catch (Throwable ignored) {
        }
        try {
            System.loadLibrary("dwgrender");
            loaded = true;
        } catch (Throwable t) {
            loaded = false;
        }
    }

    private DwgParser() {
    }

    /** Converts inPath (DWG) to outPath (ASCII DXF). Returns success. */
    static native boolean nativeConvertToDxf(String inPath, String outPath);

    static boolean isAvailable() {
        return loaded;
    }

    static DocContent parse(File file) throws IOException {
        return parse(file, null);
    }

    static DocContent parse(File file, DocumentConverter.ProgressCallback progress)
            throws IOException {
        if (progress != null && progress.isCancelled()) {
            throw new DocumentConverter.ConversionCancelledException();
        }
        DocContent content = tryNative(file, progress);
        if (content != null && !content.isEmpty()) {
            return content;
        }
        return DwgPreviewParser.parse(file);
    }

    /**
     * Converts the DWG to a temporary DXF file (caller deletes it), or
     * returns null when the native converter is unavailable, fails, or
     * the drawing contains no geometry of its own (only a frame, a text
     * label or an external block reference).
     */
    static File tryConvertToDxf(File file,
                                DocumentConverter.ProgressCallback progress)
            throws IOException {
        if (!loaded) return null;
        if (progress != null && progress.isCancelled()) {
            throw new DocumentConverter.ConversionCancelledException();
        }
        File tmp = createTempDxf(file);
        if (tmp == null) return null;
        boolean ok = false;
        try {
            ok = nativeConvertToDxf(file.getAbsolutePath(),
                    tmp.getAbsolutePath());
        } catch (Throwable t) {
            ok = false;
        }
        if (!ok || tmp.length() <= 0) {
            tmp.delete();
            return null;
        }
        if (progress != null && progress.isCancelled()) {
            tmp.delete();
            throw new DocumentConverter.ConversionCancelledException();
        }
        if (countGeometry(tmp) == 0) {
            tmp.delete();
            return null;
        }
        return tmp;
    }

    private static DocContent tryNative(File file,
                                        DocumentConverter.ProgressCallback progress)
            throws IOException {
        File tmp = tryConvertToDxf(file, progress);
        if (tmp == null) return null;
        try {
            return DxfParser.parse(tmp, true, progress);
        } catch (DocumentConverter.ConversionCancelledException e) {
            throw e;
        } catch (Throwable t) {
            return null;
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static final Set<String> GEOMETRY_TYPES;

    static {
        Set<String> types = new HashSet<>();
        Collections.addAll(types, "LINE", "LWPOLYLINE", "POLYLINE", "ARC",
                "CIRCLE", "ELLIPSE", "SPLINE", "SOLID", "TRACE", "HATCH",
                "DIMENSION", "LEADER", "MULTILEADER", "POINT", "3DFACE",
                "3DSOLID", "MESH", "RAY", "XLINE");
        GEOMETRY_TYPES = Collections.unmodifiableSet(types);
    }

    /** Counts geometry entities (group 0 values) in a DXF stream. */
    private static int countGeometry(File dxf) {
        int count = 0;
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new InputStreamReader(
                    new FileInputStream(dxf), Charset.forName("ISO-8859-1")));
            String prev = null;
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if ("0".equals(prev) && GEOMETRY_TYPES.contains(trimmed)) {
                    count++;
                }
                prev = trimmed;
            }
        } catch (Throwable t) {
            return -1;
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return count;
    }

    private static File createTempDxf(File source) {
        List<File> dirs = new ArrayList<>();
        File parent = source.getParentFile();
        if (parent != null) dirs.add(parent);
        String tmpDir = System.getProperty("java.io.tmpdir");
        if (tmpDir != null) dirs.add(new File(tmpDir));
        dirs.add(new File("/data/data/com.termux/files/usr/tmp"));
        for (File dir : dirs) {
            if (dir == null || !dir.isDirectory()) continue;
            try {
                return File.createTempFile("dwgconv-", ".dxf", dir);
            } catch (Throwable ignored) {
                // try next candidate directory
            }
        }
        return null;
    }
}
