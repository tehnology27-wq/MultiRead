package com.opencode.pdfreader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

public final class MainActivity extends Activity {
    public static final String EXTRA_URI = "com.opencode.pdfreader.extra.URI";
    public static final String EXTRA_NAME = "com.opencode.pdfreader.extra.NAME";
    public static final String EXTRA_PAGE = "com.opencode.pdfreader.extra.PAGE";

    private static final int REQ_OPEN = 1001;

    private LinearLayout recentContainer;
    private TextView recentEmpty;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        recentContainer = findViewById(R.id.recent_container);
        recentEmpty = findViewById(R.id.recent_empty);
        findViewById(R.id.open_button).setOnClickListener(v -> openPicker());

        if (!handleViewIntent(getIntent())) {
            refreshRecents();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!handleViewIntent(intent)) {
            refreshRecents();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshRecents();
    }

    private boolean handleViewIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return false;
        Uri uri = intent.getData();
        if (uri == null) return false;
        Utils.takePersistableRead(this, uri);
        String name = Utils.displayName(this, uri);
        if (Utils.isArchiveName(name)) {
            openArchive(uri, name);
        } else {
            int page = RecentStore.pageFor(this, uri.toString());
            openViewer(uri, name, page);
        }
        finish();
        return true;
    }

    private void openPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        // Do not pass EXTRA_MIME_TYPES: some devices/providers report
        // .chm/.dwg/.html files with unexpected MIME types and grey them
        // out in DocumentsUI. Unsupported extensions are rejected right
        // after selection by Utils.isUnsupportedByName().
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQ_OPEN);
        } catch (Exception e) {
            Utils.toast(this, getString(R.string.error_open));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_OPEN && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri == null) return;
            String name = Utils.displayName(this, uri);
            if (Utils.isUnsupportedByName(name)) {
                Utils.showUnsupportedDialog(this, name);
                return;
            }
            Utils.takePersistableRead(this, uri);
            if (Utils.isArchiveName(name)) {
                openArchive(uri, name);
            } else {
                openViewer(uri, name, 0);
            }
        }
    }

    private void openArchive(Uri uri, String name) {
        Intent intent = new Intent(this, ArchiveActivity.class);
        intent.setData(uri);
        intent.putExtra(EXTRA_URI, uri.toString());
        intent.putExtra(EXTRA_NAME, name);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);
    }

    private void openViewer(Uri uri, String name, int page) {
        Intent intent = new Intent(this, ViewerActivity.class);
        intent.setData(uri);
        intent.putExtra(EXTRA_URI, uri.toString());
        intent.putExtra(EXTRA_NAME, name);
        intent.putExtra(EXTRA_PAGE, page);
        // Each document gets its own task/window; reopening the same
        // file brings its existing window forward (intoExisting).
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);
    }

    private void refreshRecents() {
        if (recentContainer == null) return;
        List<RecentStore.Entry> items = RecentStore.load(this);
        recentContainer.removeAllViews();
        if (items.isEmpty()) {
            recentEmpty.setVisibility(View.VISIBLE);
            return;
        }
        recentEmpty.setVisibility(View.GONE);
        for (RecentStore.Entry entry : items) {
            recentContainer.addView(createRecentRow(entry));
        }
    }

    private View createRecentRow(final RecentStore.Entry entry) {
        int pad = Utils.dp(this, 14);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(pad, pad, pad, pad);
        row.setBackgroundResource(R.drawable.bg_card);
        TypedValue tv = new TypedValue();
        if (getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) {
            row.setForeground(getDrawable(tv.resourceId));
        }
        row.setClickable(true);
        row.setFocusable(true);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.bottomMargin = Utils.dp(this, 10);
        row.setLayoutParams(rowLp);

        String formatLabel = DocumentConverter.label(entry.name);
        ImageView icon = new ImageView(this);
        icon.setImageResource("PDF".equals(formatLabel)
                ? R.drawable.ic_file_pdf : R.drawable.ic_file_text);
        icon.setColorFilter(getColor("PDF".equals(formatLabel) ? R.color.pdf_red : R.color.accent));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(
                Utils.dp(this, 34), Utils.dp(this, 34));
        iconLp.setMarginEnd(Utils.dp(this, 12));
        icon.setLayoutParams(iconLp);
        row.addView(icon);

        LinearLayout textColumn = new LinearLayout(this);
        textColumn.setOrientation(LinearLayout.VERTICAL);
        textColumn.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(textColumn);

        TextView title = new TextView(this);
        title.setText(entry.name == null || entry.name.isEmpty() ? "document.pdf" : entry.name);
        title.setTextColor(getColor(R.color.text));
        title.setTextSize(15);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        title.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                android.graphics.Typeface.NORMAL));
        textColumn.addView(title);

        TextView meta = new TextView(this);
        String sizeInfo = "";
        try {
            Uri uri = Uri.parse(entry.uri);
            long size = Utils.size(this, uri);
            sizeInfo = Utils.formatSize(size);
        } catch (Exception ignored) {
        }
        StringBuilder sb = new StringBuilder(formatLabel);
        if (entry.page > 0) {
            sb.append(" · ").append(getString(R.string.page_short, entry.page + 1));
        }
        if (!sizeInfo.isEmpty()) sb.append(" · ").append(sizeInfo);
        meta.setText(sb.toString());
        meta.setTextColor(getColor(R.color.text_secondary));
        meta.setTextSize(11.5f);
        meta.setSingleLine(true);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = Utils.dp(this, 2);
        textColumn.addView(meta, metaLp);

        row.setOnClickListener(v -> {
            Uri uri = Uri.parse(entry.uri);
            Utils.takePersistableRead(this, uri);
            openViewer(uri, entry.name, entry.page);
        });
        row.setOnLongClickListener(v -> {
            new AlertDialog.Builder(this)
                    .setMessage(getString(R.string.remove_recent,
                            entry.name == null ? "document.pdf" : entry.name))
                    .setPositiveButton(R.string.remove, (d, w) -> {
                        RecentStore.remove(this, entry.uri);
                        refreshRecents();
                    })
                    .setNegativeButton(R.string.cancel, null)
                    .show();
            return true;
        });
        return row;
    }
}
