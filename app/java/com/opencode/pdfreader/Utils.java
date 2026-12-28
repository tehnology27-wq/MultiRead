package com.opencode.pdfreader;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Locale;

public final class Utils {
    private Utils() {
    }

    public static String displayName(Context context, Uri uri) {
        if (uri == null) return "document.pdf";
        String scheme = uri.getScheme();
        if ("file".equals(scheme)) {
            String path = uri.getPath();
            if (path != null) {
                File f = new File(path);
                if (f.getName().length() > 0) return f.getName();
            }
        }
        if ("content".equals(scheme)) {
            Cursor c = null;
            try {
                c = context.getContentResolver().query(uri,
                        new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
                if (c != null && c.moveToFirst()) {
                    int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0) {
                        String name = c.getString(idx);
                        if (name != null && name.length() > 0) return name;
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.close();
            }
        }
        String last = uri.getLastPathSegment();
        if (last != null && last.length() > 0) {
            int slash = last.lastIndexOf('/');
            if (slash >= 0) last = last.substring(slash + 1);
            return last;
        }
        return "document.pdf";
    }

    public static long size(Context context, Uri uri) {
        if (uri == null) return -1;
        String scheme = uri.getScheme();
        if ("file".equals(scheme)) {
            try {
                return new File(uri.getPath()).length();
            } catch (Exception e) {
                return -1;
            }
        }
        Cursor c = null;
        try {
            c = context.getContentResolver().query(uri,
                    new String[]{OpenableColumns.SIZE}, null, null, null);
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx);
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.close();
        }
        return -1;
    }

    /**
     * Best-effort raw filesystem path for a SAF document URI. Needed for
     * standalone HTML files so relative pictures next to the page can be
     * loaded; returns null when the provider path is not directly readable.
     */
    public static File resolveDirectFile(Context context, Uri uri) {
        if (uri == null) return null;
        try {
            String scheme = uri.getScheme();
            if ("file".equals(scheme)) {
                String path = uri.getPath();
                if (path == null) return null;
                File f = new File(path);
                return f.isFile() && f.canRead() ? f : null;
            }
            if (!"content".equals(scheme)) return null;
            String authority = uri.getAuthority();
            if (authority == null) return null;
            String path = null;
            if ("com.android.externalstorage.documents".equals(authority)
                    || "com.android.providers.media.documents".equals(authority)) {
                String docId = android.provider.DocumentsContract.getDocumentId(uri);
                if (docId != null) {
                    int colon = docId.indexOf(':');
                    if (colon > 0) {
                        String vol = docId.substring(0, colon);
                        String rel = docId.substring(colon + 1);
                        if (!rel.isEmpty()) {
                            String root;
                            if ("primary".equalsIgnoreCase(vol)) {
                                root = android.os.Environment.getExternalStorageDirectory()
                                        .getAbsolutePath();
                            } else if ("com.android.providers.media.documents".equals(authority)) {
                                // MediaStore document ids are numeric or "images:..." style.
                                root = null;
                            } else {
                                root = "/storage/" + vol;
                            }
                            if (root != null) path = root + "/" + rel;
                        }
                    }
                }
            } else if ("com.android.providers.downloads.documents".equals(authority)) {
                String docId = android.provider.DocumentsContract.getDocumentId(uri);
                if (docId != null && docId.startsWith("raw:")) {
                    path = docId.substring(4);
                }
            }
            if (path == null) return null;
            File f = new File(path);
            return f.isFile() && f.canRead() ? f : null;
        } catch (Throwable t) {
            return null;
        }
    }

    public static void copyUriToFile(Context context, Uri uri, File destination) throws IOException {
        InputStream in;
        String scheme = uri.getScheme();
        if ("file".equals(scheme)) {
            in = new FileInputStream(new File(uri.getPath()));
        } else {
            in = context.getContentResolver().openInputStream(uri);
        }
        if (in == null) throw new IOException("Cannot open input stream");
        File parent = destination.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Cannot create cache directory");
        }
        OutputStream out = new FileOutputStream(destination);
        try {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            out.flush();
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
            }
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    public static void copyFile(File source, OutputStream out) throws IOException {
        InputStream in = new FileInputStream(source);
        try {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            out.flush();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    public static void takePersistableRead(Context context, Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme())) return;
        try {
            context.getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Exception ignored) {
        }
    }

    public static boolean hasPersistedRead(Context context, Uri uri) {
        if (uri == null) return false;
        List<UriPermission> permissions = context.getContentResolver().getPersistedUriPermissions();
        for (UriPermission p : permissions) {
            if (p.isReadPermission() && p.getUri().equals(uri)) return true;
        }
        return false;
    }

    public static String formatSize(long bytes) {
        if (bytes < 0) return "—";
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.US, "%.0f KB", kb);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb);
        return String.format(Locale.US, "%.2f GB", mb / 1024.0);
    }

    public static String safeFileName(String name) {
        if (name == null || name.trim().isEmpty()) name = "document.pdf";
        name = name.trim();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == ':' || c == '*' || c == '?' || c == '"'
                    || c == '<' || c == '>' || c == '|' || c == '\n' || c == '\r') {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        String result = sb.toString();
        if (result.length() > 120) result = result.substring(0, 120);
        if (result.isEmpty()) result = "document.pdf";
        return result;
    }

    public static String textFileName(String pdfName) {
        String base = pdfName;
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        if (base.isEmpty()) base = "document";
        return base + ".txt";
    }

    /** MIME types accepted by the document picker. */
    public static final String[] OPEN_MIME_TYPES = {
            "application/pdf",
            "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.ms-word.document.macroEnabled.12",
            "application/rtf",
            "text/rtf",
            "text/plain",
            "application/vnd.ms-excel",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.ms-excel.sheet.macroEnabled.12",
            "application/vnd.ms-powerpoint",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "application/vnd.ms-powerpoint.presentation.macroEnabled.12",
            "application/vnd.openxmlformats-officedocument.presentationml.slideshow",
            "application/vnd.ms-powerpoint.slideshow.macroEnabled.12",
            "application/vnd.openxmlformats-officedocument.presentationml.template",
            "application/vnd.ms-powerpoint.template.macroEnabled.12",
            "text/csv",
            "image/jpeg",
            "image/png",
            "image/tiff",
            "image/bmp",
            "image/x-bmp",
            "image/svg+xml",
            "application/acad",
            "image/vnd.dwg",
            // Android has no MIME mapping for .dwg/.dwt/.dxf, so the
            // picker presents those files as octet-stream.
            "application/octet-stream",
            "application/dxf",
            "image/vnd.dxf",
            "image/vnd.djvu",
            "text/markdown",
            "application/zip",
            "application/x-zip-compressed",
            "application/x-rar-compressed",
            "application/vnd.rar",
            "application/vnd.ms-htmlhelp",
            "application/x-chm",
            "text/html",
            "application/xhtml+xml"
    };

    /** MIME type for a supported document name (by extension). */
    public static String mimeForFileName(String name) {
        switch (DocumentConverter.extension(name)) {
            case "doc":
                return "application/msword";
            case "docx":
                return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
            case "docm":
                return "application/vnd.ms-word.document.macroEnabled.12";
            case "rtf":
                return "application/rtf";
            case "xls":
                return "application/vnd.ms-excel";
            case "xlsx":
                return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            case "xlsm":
                return "application/vnd.ms-excel.sheet.macroEnabled.12";
            case "ppt":
            case "pps":
            case "pot":
                return "application/vnd.ms-powerpoint";
            case "pptx":
                return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
            case "pptm":
                return "application/vnd.ms-powerpoint.presentation.macroEnabled.12";
            case "ppsx":
                return "application/vnd.openxmlformats-officedocument.presentationml.slideshow";
            case "ppsm":
                return "application/vnd.ms-powerpoint.slideshow.macroEnabled.12";
            case "potx":
                return "application/vnd.openxmlformats-officedocument.presentationml.template";
            case "potm":
                return "application/vnd.ms-powerpoint.template.macroEnabled.12";
            case "csv":
            case "tsv":
                return "text/csv";
            case "txt":
            case "text":
                return "text/plain";
            case "jpg":
            case "jpeg":
                return "image/jpeg";
            case "png":
                return "image/png";
            case "tif":
            case "tiff":
                return "image/tiff";
            case "bmp":
                return "image/bmp";
            case "svg":
                return "image/svg+xml";
            case "dwg":
            case "dwt":
                return "application/acad";
            case "dxf":
                return "application/dxf";
            case "djvu":
            case "djv":
                return "image/vnd.djvu";
            case "md":
            case "markdown":
                return "text/markdown";
            case "chm":
                return "application/vnd.ms-htmlhelp";
            case "frf":
                return "application/octet-stream";
            case "html":
            case "htm":
            case "shtml":
                return "text/html";
            case "xhtml":
            case "xht":
                return "application/xhtml+xml";
            default:
                return "application/pdf";
        }
    }

    /**
     * Builds a PDF file name from any supported document name:
     * "letter.docx" becomes "letter.pdf" instead of "letter.docx.pdf".
     */
    public static String pdfFileName(String name) {
        if (name == null || name.trim().isEmpty()) return "document.pdf";
        String safe = safeFileName(name);
        int dot = safe.lastIndexOf('.');
        if (dot > 0) {
            String extension = safe.substring(dot + 1).toLowerCase(Locale.ROOT);
            switch (extension) {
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
                    safe = safe.substring(0, dot);
                    break;
                default:
                    break;
            }
        }
        if (safe.isEmpty()) safe = "document";
        return safe + ".pdf";
    }

    public static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    public static void toast(Context context, String message) {
        if (context == null) return;
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
    }

    public static boolean isArchiveName(String name) {
        String ext = DocumentConverter.extension(name);
        return "zip".equals(ext) || "rar".equals(ext);
    }

    /** True when the file name has an extension the app cannot open. */
    public static boolean isUnsupportedByName(String name) {
        String ext = DocumentConverter.extension(name);
        return !ext.isEmpty() && !DocumentConverter.isSupportedName(name);
    }

    public static String unsupportedMessage(Context context, String name) {
        String safe = name == null || name.trim().isEmpty() ? "document" : name;
        String ext = DocumentConverter.extension(safe).toUpperCase(Locale.ROOT);
        String extText = ext.isEmpty() ? "?" : "." + ext;
        return context.getString(R.string.error_unsupported_file, safe, extText);
    }

    public static void showUnsupportedDialog(Context context, String name) {
        new AlertDialog.Builder(context)
                .setTitle(R.string.error_unsupported_title)
                .setMessage(unsupportedMessage(context, name))
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }
}
