package com.opencode.pdfreader;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;

/**
 * Saves a PDF into the public Downloads collection using MediaStore (API 29+).
 * Kept in a separate class so older devices never load the API 29 types.
 */
public final class DownloadsSaver {
    private DownloadsSaver() {
    }

    public static String save(Context context, File source, String displayName) {
        return save(context, source, displayName, "application/pdf", true);
    }

    public static String save(Context context, File source, String displayName,
                              String mimeType) {
        return save(context, source, displayName, mimeType, false);
    }

    private static String save(Context context, File source, String displayName,
                               String mimeType, boolean forcePdf) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null;
        ContentResolver resolver = context.getContentResolver();
        String name = forcePdf ? ensurePdf(displayName) : Utils.safeFileName(displayName);
        Uri uri = null;
        try {
            String unique = uniqueName(resolver, name);
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, unique);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) throw new IOException("MediaStore insert failed");
            OutputStream out = resolver.openOutputStream(uri, "w");
            if (out == null) throw new IOException("Cannot open destination");
            try {
                Utils.copyFile(source, out);
            } finally {
                out.close();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            return unique;
        } catch (Throwable t) {
            if (uri != null) {
                try {
                    resolver.delete(uri, null, null);
                } catch (Exception ignored) {
                }
            }
            return null;
        }
    }

    private static String uniqueName(ContentResolver resolver, String name) {
        String base = name;
        String ext = ".pdf";
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot < name.length() - 1 && name.length() - dot <= 8) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 0; i < 100; i++) {
            String candidate = i == 0 ? base + ext : base + " (" + i + ")" + ext;
            Cursor c = null;
            try {
                c = resolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        new String[]{MediaStore.MediaColumns._ID},
                        MediaStore.MediaColumns.DISPLAY_NAME + "=?",
                        new String[]{candidate}, null);
                if (c == null || !c.moveToFirst()) return candidate;
            } catch (Exception ignored) {
                return candidate;
            } finally {
                if (c != null) c.close();
            }
        }
        return base + "-" + System.currentTimeMillis() + ext;
    }

    private static String ensurePdf(String name) {
        return Utils.pdfFileName(name);
    }
}
