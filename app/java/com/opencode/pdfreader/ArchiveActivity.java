package com.opencode.pdfreader;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Browses a ZIP/RAR archive (via libarchive) and opens entries in the
 * viewer. Entries are extracted to a private cache folder first.
 */
public final class ArchiveActivity extends Activity {
    private static boolean loaded;

    static {
        // Preload versioned-SONAME dependencies by base name (see
        // DjvuParser): the app linker namespace does not resolve
        // transitive DT_NEEDED entries from the app lib dir.
        String[] preload = {"iconv", "crypto", "bz2", "z", "lzma", "xml2", "archive"};
        for (String name : preload) {
            try {
                System.loadLibrary(name);
            } catch (Throwable ignored) {
            }
        }
        try {
            System.loadLibrary("archivejni");
            loaded = true;
        } catch (Throwable t) {
            loaded = false;
        }
    }

    static native String nativeList(String path);

    static native boolean nativeExtract(String path, int index, String outPath);

    private volatile boolean destroyed;
    private File archiveFile;
    private boolean ownedTemp;
    private String archiveName = "archive.zip";
    private final List<String> entryNames = new ArrayList<>();
    private ProgressBar progressBar;
    private ListView listView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        cleanupOldExtracts();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getResources().getColor(R.color.bg));
        setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        TextView title = new TextView(this);
        title.setTextSize(16f);
        title.setPadding(dp(16), dp(14), dp(16), dp(10));
        title.setTextColor(getResources().getColor(R.color.text));
        root.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        progressBar = new ProgressBar(this);
        LinearLayout.LayoutParams progParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        progParams.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        progParams.topMargin = dp(24);
        root.addView(progressBar, progParams);

        listView = new ListView(this);
        listView.setVisibility(View.GONE);
        root.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < entryNames.size()) {
                openEntry(position);
            }
        });

        Intent intent = getIntent();
        Uri data = intent == null ? null : intent.getData();
        String uriString = intent == null ? null
                : intent.getStringExtra(MainActivity.EXTRA_URI);
        if (uriString == null && data != null) uriString = data.toString();
        String name = intent == null ? null
                : intent.getStringExtra(MainActivity.EXTRA_NAME);
        if (name != null && !name.trim().isEmpty()) archiveName = name;
        title.setText(archiveName);

        if (uriString == null || !loaded) {
            Utils.toast(this, getString(R.string.error_archive));
            finish();
            return;
        }
        Uri uri = Uri.parse(uriString);
        try {
            archiveFile = resolveFile(uri);
        } catch (Throwable t) {
            Utils.toast(this, getString(R.string.error_archive));
            finish();
            return;
        }
        if (archiveFile == null) {
            Utils.toast(this, getString(R.string.error_archive));
            finish();
            return;
        }
        if (name == null || name.trim().isEmpty()) {
            archiveName = archiveFile.getName();
            title.setText(archiveName);
        }
        loadEntries();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private File resolveFile(Uri uri) throws IOException {
        String scheme = uri.getScheme();
        if ("file".equals(scheme)) {
            File f = new File(uri.getPath());
            if (f.isFile() && f.canRead()) return f;
            throw new IOException("Cannot read " + uri.getPath());
        }
        File dir = new File(getCacheDir(), "archive");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create cache");
        String ext = DocumentConverter.extension(archiveName);
        File tmp = new File(dir, "src-" + UUID.randomUUID().toString()
                + (ext.isEmpty() ? ".bin" : "." + ext));
        Utils.copyUriToFile(this, uri, tmp);
        ownedTemp = true;
        return tmp;
    }

    private void loadEntries() {
        final File file = archiveFile;
        new Thread(() -> {
            String raw = null;
            try {
                raw = nativeList(file.getAbsolutePath());
            } catch (Throwable ignored) {
            }
            final String listing = raw;
            runOnUiThread(() -> {
                if (destroyed) return;
                progressBar.setVisibility(View.GONE);
                if (listing == null) {
                    Utils.toast(ArchiveActivity.this, getString(R.string.error_archive));
                    finish();
                    return;
                }
                List<String> display = new ArrayList<>();
                entryNames.clear();
                for (String line : listing.split("\n")) {
                    if (line.isEmpty()) continue;
                    int tab = line.indexOf('\t');
                    if (tab <= 0) continue;
                    String entry = line.substring(0, tab);
                    long size = -1;
                    try {
                        size = Long.parseLong(line.substring(tab + 1).trim());
                    } catch (Throwable ignored) {
                    }
                    entryNames.add(entry);
                    display.add(displayName(entry, size));
                }
                if (display.isEmpty()) {
                    Utils.toast(ArchiveActivity.this, getString(R.string.archive_empty));
                    finish();
                    return;
                }
                ArrayAdapter<String> adapter = new ArrayAdapter<>(
                        ArchiveActivity.this,
                        android.R.layout.simple_list_item_2,
                        android.R.id.text1, display);
                listView.setAdapter(adapter);
                listView.setVisibility(View.VISIBLE);
            });
        }).start();
    }

    private String displayName(String entry, long size) {
        int slash = entry.lastIndexOf('/');
        String base = slash >= 0 ? entry.substring(slash + 1) : entry;
        String folder = slash > 0 ? entry.substring(0, slash + 1) : "";
        String sizeText = size >= 0
                ? Formatter.formatFileSize(this, size) : "";
        return folder.isEmpty() ? base + "\n" + sizeText
                : base + "\n" + folder + "  ·  " + sizeText;
    }

    private void openEntry(final int index) {
        final String entry = entryNames.get(index);
        final String base = entry.substring(entry.lastIndexOf('/') + 1);
        if (!Utils.isArchiveName(base) && Utils.isUnsupportedByName(base)) {
            Utils.showUnsupportedDialog(this, base);
            return;
        }
        progressBar.setVisibility(View.VISIBLE);
        listView.setEnabled(false);
        final File archive = archiveFile;
        new Thread(() -> {
            File out = null;
            boolean ok = false;
            try {
                File dir = new File(getCacheDir(), "archive");
                if (!dir.exists()) dir.mkdirs();
                File session = new File(dir, UUID.randomUUID().toString());
                session.mkdirs();
                out = new File(session, sanitize(base));
                ok = nativeExtract(archive.getAbsolutePath(), index,
                        out.getAbsolutePath());
                if (!ok || !out.isFile()) ok = false;
            } catch (Throwable ignored) {
                ok = false;
            }
            final File result = out;
            final boolean success = ok;
            runOnUiThread(() -> {
                if (destroyed) return;
                progressBar.setVisibility(View.GONE);
                listView.setEnabled(true);
                if (!success || result == null) {
                    Utils.toast(ArchiveActivity.this, getString(R.string.error_open));
                    return;
                }
                if (Utils.isArchiveName(base)) {
                    openArchive(result, base);
                } else {
                    openDocument(result, base);
                }
            });
        }).start();
    }

    private void openArchive(File file, String name) {
        Intent intent = new Intent(this, ArchiveActivity.class);
        Uri uri = Uri.fromFile(file);
        intent.setData(uri);
        intent.putExtra(MainActivity.EXTRA_URI, uri.toString());
        intent.putExtra(MainActivity.EXTRA_NAME, name);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);
    }

    private void openDocument(File file, String name) {
        Intent intent = new Intent(this, ViewerActivity.class);
        Uri uri = Uri.fromFile(file);
        intent.setData(uri);
        intent.putExtra(MainActivity.EXTRA_URI, uri.toString());
        intent.putExtra(MainActivity.EXTRA_NAME, name);
        intent.putExtra(MainActivity.EXTRA_PAGE, 0);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);
    }

    private static String sanitize(String base) {
        String clean = base.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
        if (clean.isEmpty() || clean.equals(".") || clean.equals("..")) {
            return "file";
        }
        return clean;
    }

    private void cleanupOldExtracts() {
        try {
            File dir = new File(getCacheDir(), "archive");
            File[] children = dir.listFiles();
            if (children == null) return;
            long cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000;
            for (File child : children) {
                if (child.lastModified() < cutoff) deleteRecursively(child);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursively(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (ownedTemp && archiveFile != null) archiveFile.delete();
        super.onDestroy();
    }
}
