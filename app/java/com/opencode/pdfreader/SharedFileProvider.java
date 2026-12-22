package com.opencode.pdfreader;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

public final class SharedFileProvider extends ContentProvider {
    public static final String AUTHORITY_SUFFIX = ".files";

    public static Uri getUriForFile(Context context, File file) {
        return new Uri.Builder()
                .scheme("content")
                .authority(context.getPackageName() + AUTHORITY_SUFFIX)
                .appendPath("shared")
                .appendPath(file.getName())
                .build();
    }

    private File resolve(Uri uri) throws FileNotFoundException {
        java.util.List<String> segments = uri.getPathSegments();
        if (segments == null || segments.size() != 2 || !"shared".equals(segments.get(0))) {
            throw new FileNotFoundException("Invalid URI");
        }
        String name = segments.get(1);
        if (name == null || name.contains("/") || name.contains("..")) {
            throw new FileNotFoundException("Invalid file name");
        }
        Context ctx = getContext();
        if (ctx == null) throw new FileNotFoundException("No context");
        File dir = new File(ctx.getCacheDir(), "shared");
        File file = new File(dir, name);
        try {
            String canonical = file.getCanonicalPath();
            if (!canonical.startsWith(dir.getCanonicalPath() + File.separator)) {
                throw new FileNotFoundException("Outside shared directory");
            }
        } catch (java.io.IOException e) {
            throw new FileNotFoundException("Invalid path");
        }
        if (!file.exists() || !file.isFile()) throw new FileNotFoundException("File not found");
        return file;
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs,
                        String sortOrder) {
        File file;
        try {
            file = resolve(uri);
        } catch (FileNotFoundException e) {
            return null;
        }
        String[] cols = projection != null ? projection
                : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = file.getName();
            else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = file.length();
            else row[i] = null;
        }
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public String getType(Uri uri) {
        return "application/pdf";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
