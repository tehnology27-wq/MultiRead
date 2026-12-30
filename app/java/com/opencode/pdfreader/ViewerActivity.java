package com.opencode.pdfreader;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.provider.DocumentsContract;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.print.PrintManager;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException;

import java.io.File;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class ViewerActivity extends Activity implements PdfView.Listener {
    private static final int REQ_SAVE_COPY = 3001;
    private static final int REQ_EXPORT_TEXT = 3002;
    private static final int REQ_OPEN_OTHER = 3003;
    private static final int REQ_OPEN_TREE = 3004;
    private static final String PREFS_NAME = "viewer_settings";
    private static final String PREF_OPEN_FILES_NEW_WINDOW = "open_files_new_window";

    private PdfView pdfView;
    private PdfDocumentModel model;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AtomicInteger loadGeneration = new AtomicInteger();
    private final AtomicBoolean loadCancelled = new AtomicBoolean(false);
    private volatile boolean destroyed;

    private String uriString;
    private String documentName;
    private int initialPage;
    private int currentPage;
    private int pageCount;
    private String passwordUsed;

    private LinearLayout topBar;
    private LinearLayout searchBar;
    private LinearLayout bottomBar;
    private LinearLayout selectionBar;
    private TextView titleView;
    private TextView subtitleView;
    private TextView pageIndicator;
    private android.widget.ImageButton prevPageButton;
    private android.widget.ImageButton nextPageButton;
    private android.widget.ImageButton prevFileButton;
    private android.widget.ImageButton nextFileButton;
    private int currentSheetIndex = -1;

    private static final class SiblingFile {
        final String name;
        final Uri uri;
        /** Absolute path (file://) or document id (SAF); matches the current file. */
        final String id;

        SiblingFile(String name, Uri uri, String id) {
            this.name = name;
            this.uri = uri;
            this.id = id;
        }
    }

    private static final class SiblingList {
        final java.util.List<SiblingFile> files;
        final int index;

        SiblingList(java.util.List<SiblingFile> files, int index) {
            this.files = files;
            this.index = index;
        }
    }

    private java.util.List<SiblingFile> siblingFiles;
    private int siblingIndex = -1;
    private Uri currentSourceUri;
    private Uri treeGrantUri;
    private boolean folderNavPossible;
    private int pendingFileDelta;
    private boolean siblingLoading;
    private TextView searchCount;
    private TextView loadingText;
    private TextView loadingPercent;
    private ProgressBar loadingProgress;
    private Button loadingCancel;
    private ProgressBar searchProgress;
    private EditText searchInput;
    private View loadingOverlay;
    private View errorView;
    private TextView errorTitle;
    private TextView errorMessage;

    private boolean chromeVisible = true;
    private boolean searchOpen;
    private String query = "";
    private int searchToken;
    private List<PdfDocumentModel.SearchMatch> searchMatches = new ArrayList<>();
    private int currentMatch = -1;
    private final Runnable searchRunnable = new Runnable() {
        @Override
        public void run() {
            performSearch(searchInput == null ? "" : searchInput.getText().toString());
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_viewer);

        pdfView = findViewById(R.id.pdf_view);
        topBar = findViewById(R.id.top_bar);
        searchBar = findViewById(R.id.search_bar);
        bottomBar = findViewById(R.id.bottom_bar);
        selectionBar = findViewById(R.id.selection_bar);
        titleView = findViewById(R.id.doc_title);
        subtitleView = findViewById(R.id.doc_subtitle);
        pageIndicator = findViewById(R.id.page_indicator);
        searchCount = findViewById(R.id.search_count);
        loadingText = findViewById(R.id.loading_text);
        loadingPercent = findViewById(R.id.loading_percent);
        loadingProgress = findViewById(R.id.loading_progress);
        loadingCancel = findViewById(R.id.loading_cancel);
        loadingCancel.setOnClickListener(v -> {
            loadCancelled.set(true);
            loadingCancel.setEnabled(false);
        });
        searchProgress = findViewById(R.id.search_progress);
        searchInput = findViewById(R.id.search_input);
        loadingOverlay = findViewById(R.id.loading_overlay);
        errorView = findViewById(R.id.error_view);
        errorTitle = findViewById(R.id.error_title);
        errorMessage = findViewById(R.id.error_message);

        bottomBar.setVisibility(View.GONE);
        setupListeners();

        Intent intent = getIntent();
        Uri data = intent == null ? null : intent.getData();
        uriString = intent == null ? null : intent.getStringExtra(MainActivity.EXTRA_URI);
        if (uriString == null && data != null) uriString = data.toString();
        documentName = intent == null ? null : intent.getStringExtra(MainActivity.EXTRA_NAME);
        initialPage = intent == null ? 0 : intent.getIntExtra(MainActivity.EXTRA_PAGE, 0);
        if (documentName == null && data != null) documentName = Utils.displayName(this, data);
        if (documentName == null) documentName = "document.pdf";
        if (uriString != null && Utils.isArchiveName(documentName)) {
            Intent archive = new Intent(this, ArchiveActivity.class);
            archive.setData(Uri.parse(uriString));
            archive.putExtra(MainActivity.EXTRA_URI, uriString);
            archive.putExtra(MainActivity.EXTRA_NAME, documentName);
            archive.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(archive);
            finish();
            return;
        }
        titleView.setText(documentName);
        subtitleView.setText(R.string.unknown_pages);
        if (uriString == null) {
            showError(getString(R.string.error_open), getString(R.string.error_no_access));
            return;
        }
        Uri uri = Uri.parse(uriString);
        Utils.takePersistableRead(this, uri);
        startLoad(uri, documentName, initialPage, null);
    }

    private void setupListeners() {
        findViewById(R.id.btn_back).setOnClickListener(v -> onBackPressed());
        findViewById(R.id.btn_search).setOnClickListener(v -> openSearch());
        findViewById(R.id.btn_more).setOnClickListener(v -> showOverflow(v));
        findViewById(R.id.btn_search_close).setOnClickListener(v -> closeSearch());
        findViewById(R.id.btn_prev_match).setOnClickListener(v -> moveMatch(-1));
        findViewById(R.id.btn_next_match).setOnClickListener(v -> moveMatch(1));
        prevPageButton = findViewById(R.id.btn_prev_page);
        nextPageButton = findViewById(R.id.btn_next_page);
        prevPageButton.setOnClickListener(v -> movePage(-1));
        nextPageButton.setOnClickListener(v -> movePage(1));
        prevFileButton = findViewById(R.id.btn_prev_file);
        nextFileButton = findViewById(R.id.btn_next_file);
        prevFileButton.setOnClickListener(v -> moveFile(-1));
        nextFileButton.setOnClickListener(v -> moveFile(1));
        prevFileButton.setEnabled(false);
        nextFileButton.setEnabled(false);
        pageIndicator.setOnClickListener(v -> {
            if (model != null && !model.getSheetMarks().isEmpty()) {
                showSheetPicker();
            } else {
                showGoToPage();
            }
        });
        findViewById(R.id.btn_open_other).setOnClickListener(v -> openPicker());

        findViewById(R.id.action_copy).setOnClickListener(v -> copySelection());
        findViewById(R.id.action_select_all).setOnClickListener(v -> pdfView.selectAll());
        findViewById(R.id.action_share).setOnClickListener(v -> shareSelection());

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                handler.removeCallbacks(searchRunnable);
                final String q = s == null ? "" : s.toString();
                if (q.trim().isEmpty()) {
                    query = "";
                    searchToken++;
                    searchMatches = new ArrayList<>();
                    currentMatch = -1;
                    if (model != null) model.cancelSearch();
                    pdfView.clearSearch();
                    updateSearchCount();
                } else {
                    handler.postDelayed(searchRunnable, 260);
                }
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });
        searchInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                handler.removeCallbacks(searchRunnable);
                performSearch(searchInput.getText().toString());
                hideKeyboard();
                return true;
            }
            return false;
        });

        pdfView.setListener(this);
    }

    private void startLoad(Uri uri, String name, int page, String password) {
        if (uri == null) {
            showError(getString(R.string.error_open), getString(R.string.error_no_access));
            return;
        }
        final int generation = loadGeneration.incrementAndGet();
        final String requestedName = name;
        passwordUsed = password;
        loadCancelled.set(false);
        showLoading(getString(R.string.loading_file), true);
        hideError();
        final DocumentConverter.ProgressCallback conversionProgress =
                new DocumentConverter.ProgressCallback() {
                    @Override
                    public void onProgress(int done, int total) {
                        if (total > 0) {
                            runOnUiThread(() ->
                                    updateConversionProgress(done, total, generation));
                        }
                    }

                    @Override
                    public boolean isCancelled() {
                        return loadCancelled.get()
                                || generation != loadGeneration.get();
                    }
                };
        loader.execute(() -> {
            try {
                PdfDocumentModel m = PdfDocumentModel.open(getApplicationContext(), uri,
                        requestedName, password, conversionProgress);
                runOnUiThread(() -> {
                    if (destroyed || generation != loadGeneration.get()) {
                        m.close();
                        return;
                    }
                    onDocumentReady(m, uri, page);
                });
            } catch (PdfDocumentModel.PasswordRequiredException e) {
                runOnUiThread(() -> {
                    if (destroyed || generation != loadGeneration.get()) return;
                    hideLoading();
                    showPasswordDialog(uri, requestedName, page, null, false);
                });
            } catch (InvalidPasswordException e) {
                runOnUiThread(() -> {
                    if (destroyed || generation != loadGeneration.get()) return;
                    hideLoading();
                    showPasswordDialog(uri, requestedName, page, password, true);
                });
            } catch (DocumentConverter.ConversionCancelledException e) {
                runOnUiThread(() -> {
                    if (destroyed || generation != loadGeneration.get()) return;
                    hideLoading();
                    finish();
                });
            } catch (Throwable t) {
                runOnUiThread(() -> {
                    if (destroyed || generation != loadGeneration.get()) return;
                    hideLoading();
                    if (t instanceof DocumentConverter.UnsupportedFormatException) {
                        String unsupportedMsg = Utils.unsupportedMessage(this, requestedName);
                        String detail = t.getMessage();
                        if (detail != null
                                && (detail.contains("DjVu decoder")
                                || detail.contains("ext="))) {
                            unsupportedMsg += "\n" + detail;
                        }
                        showError(getString(R.string.error_unsupported_title),
                                unsupportedMsg);
                    } else {
                        showError(getString(R.string.error_open), errorText(t));
                    }
                });
            }
        });
    }

    private String errorText(Throwable t) {
        if (t instanceof DocumentConverter.UnsupportedFormatException) {
            return getString(R.string.error_unsupported);
        }
        if (t instanceof DocumentConverter.ConversionException) {
            return getString(R.string.error_convert);
        }
        String message = t == null ? null : t.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return getString(R.string.error_corrupt);
        }
        if (message.toLowerCase(Locale.ROOT).contains("password")) {
            return getString(R.string.password_required);
        }
        return message;
    }

    private void onDocumentReady(PdfDocumentModel newModel, Uri uri, int page) {
        if (model != null) {
            model.close();
        }
        model = newModel;
        documentName = model.getDisplayName();
        uriString = uri.toString();
        pageCount = model.getPageCount();
        currentPage = Math.max(0, Math.min(pageCount - 1, page));
        titleView.setText(documentName);
        subtitleView.setText(getString(R.string.subtitle_pages, model.getFormatLabel(), pageCount));
        hideLoading();
        hideError();
        pdfView.setDocument(model, currentPage);
        model.setProgressListener((done, total) -> {
            if (!searchOpen || query.trim().isEmpty()) return;
            searchProgress.setVisibility(View.VISIBLE);
            searchProgress.setMax(Math.max(1, total));
            searchProgress.setProgress(done);
            if (done >= total) {
                searchProgress.setVisibility(View.GONE);
            }
        });
        model.startIndexing();
        loadSiblingFiles(uri);
        updatePageIndicator(currentPage);
        bottomBar.setVisibility(chromeVisible ? View.VISIBLE : View.GONE);
        RecentStore.upsert(this, uriString, documentName, currentPage);
    }

    private void showPasswordDialog(final Uri uri, final String name, final int page,
                                    final String previousPassword, final boolean wrong) {
        final EditText input = new EditText(this);
        input.setHint(R.string.password_hint);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        int pad = Utils.dp(this, 20);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(pad, Utils.dp(this, 6), pad, 0);
        wrap.addView(input, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(R.string.password_title)
                .setMessage(wrong ? R.string.password_wrong : R.string.password_message)
                .setView(wrap)
                .setPositiveButton(R.string.ok, null)
                .setNegativeButton(R.string.cancel, (d, w) -> finish());
        final AlertDialog dialog = builder.create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String pwd = input.getText().toString();
                    dialog.dismiss();
                    startLoad(uri, name, page, pwd);
                }));
        dialog.setOnCancelListener(d -> finish());
        dialog.show();
    }

    private void openSearch() {
        searchOpen = true;
        query = "";
        searchMatches = new ArrayList<>();
        currentMatch = -1;
        if (pdfView != null) pdfView.clearSelection();
        searchBar.setVisibility(View.VISIBLE);
        topBar.setVisibility(View.GONE);
        searchInput.setText("");
        searchInput.requestFocus();
        searchCount.setText("");
        searchProgress.setVisibility(View.GONE);
        postShowKeyboard(searchInput);
        if (model != null && !model.isIndexed()) {
            searchProgress.setVisibility(View.VISIBLE);
            searchProgress.setProgress(0);
        }
    }

    private void closeSearch() {
        searchOpen = false;
        query = "";
        searchToken++;
        handler.removeCallbacks(searchRunnable);
        searchInput.setText("");
        searchBar.setVisibility(View.GONE);
        topBar.setVisibility(chromeVisible ? View.VISIBLE : View.GONE);
        searchCount.setText("");
        searchProgress.setVisibility(View.GONE);
        searchMatches = new ArrayList<>();
        currentMatch = -1;
        if (model != null) model.cancelSearch();
        if (pdfView != null) pdfView.clearSearch();
        hideKeyboard();
    }

    private void performSearch(String raw) {
        final String q = raw == null ? "" : raw.trim();
        query = q;
        final int token = ++searchToken;
        if (q.isEmpty()) {
            searchMatches = new ArrayList<>();
            currentMatch = -1;
            if (pdfView != null) pdfView.clearSearch();
            updateSearchCount();
            return;
        }
        if (model == null) return;
        searchCount.setText("…");
        if (!model.isIndexed()) {
            searchProgress.setVisibility(View.VISIBLE);
            searchProgress.setProgress(0);
        }
        model.search(q, matches -> {
            if (token != searchToken || !q.equals(query)) return;
            searchMatches = matches != null ? matches : new ArrayList<>();
            // Start from the first match at/after the visible position,
            // not always from the first match in the document.
            currentMatch = searchMatches.isEmpty() ? -1
                    : firstMatchAtOrAfter(pdfView == null ? null
                            : pdfView.getViewportAnchor());
            if (pdfView != null) {
                if (searchMatches.isEmpty()) {
                    pdfView.clearSearch();
                } else {
                    pdfView.setSearchResults(searchMatches, currentMatch);
                }
            }
            updateSearchCount();
            searchProgress.setVisibility(View.GONE);
            if (searchMatches.isEmpty() && model != null
                    && model.isIndexed() && !model.hasTextLayer()) {
                Utils.toast(this, getString(R.string.search_no_text));
            }
        });
    }

    private void updateSearchCount() {
        if (!searchOpen) return;
        if (searchMatches == null || searchMatches.isEmpty()) {
            searchCount.setText("0/0");
            return;
        }
        int index = Math.max(0, currentMatch);
        searchCount.setText(getString(R.string.match_count, index + 1, searchMatches.size()));
    }

    /** First match containing or following the anchor {page, offset}. */
    private int firstMatchAtOrAfter(int[] anchor) {
        if (anchor == null) return 0;
        for (int i = 0; i < searchMatches.size(); i++) {
            PdfDocumentModel.SearchMatch m = searchMatches.get(i);
            if (m.page > anchor[0]) return i;
            if (m.page == anchor[0] && (anchor[1] < 0 || m.end > anchor[1])) return i;
        }
        return 0;
    }

    /** First match strictly after the anchor, wrapping to the first match. */
    private int firstMatchAfter(int[] anchor) {
        for (int i = 0; i < searchMatches.size(); i++) {
            PdfDocumentModel.SearchMatch m = searchMatches.get(i);
            if (m.page > anchor[0]) return i;
            if (m.page == anchor[0] && anchor[1] >= 0 && m.start > anchor[1]) return i;
        }
        return 0;
    }

    /** Last match strictly before the anchor, wrapping to the last match. */
    private int lastMatchBefore(int[] anchor) {
        for (int i = searchMatches.size() - 1; i >= 0; i--) {
            PdfDocumentModel.SearchMatch m = searchMatches.get(i);
            if (m.page < anchor[0]) return i;
            if (m.page == anchor[0] && anchor[1] >= 0 && m.end <= anchor[1]) return i;
        }
        return searchMatches.size() - 1;
    }

    private void moveMatch(int delta) {
        if (searchMatches == null || searchMatches.isEmpty()) return;
        int size = searchMatches.size();
        int target;
        int[] anchor = pdfView == null ? null : pdfView.getViewportAnchor();
        boolean anchorOnCurrent = false;
        if (anchor != null && currentMatch >= 0 && currentMatch < size) {
            PdfDocumentModel.SearchMatch cur = searchMatches.get(currentMatch);
            anchorOnCurrent = anchor[0] == cur.page && anchor[1] >= cur.start
                    && anchor[1] <= cur.end;
        }
        if (anchor == null || anchor[1] < 0 || anchorOnCurrent) {
            // The viewport is centered on the current match (or the page
            // text is not loaded yet): step sequentially from it.
            target = currentMatch < 0
                    ? (delta > 0 ? 0 : size - 1)
                    : ((currentMatch + delta) % size + size) % size;
        } else if (delta > 0) {
            // The user scrolled away manually: go to the next match after
            // what is currently visible instead of after the old match.
            target = firstMatchAfter(anchor);
        } else {
            target = lastMatchBefore(anchor);
        }
        currentMatch = target;
        pdfView.showMatch(currentMatch);
        updateSearchCount();
    }

    // ----------------------------------------------------- folder navigation

    private void loadSiblingFiles(final Uri uri) {
        currentSourceUri = uri;
        siblingFiles = null;
        siblingIndex = -1;
        siblingLoading = true;
        updateFileNavButtons();
        loader.execute(() -> {
            final SiblingList result = computeSiblings(uri);
            runOnUiThread(() -> {
                if (destroyed) return;
                siblingLoading = false;
                siblingFiles = result.files.isEmpty() ? null : result.files;
                siblingIndex = result.index;
                folderNavPossible = computeFolderNavPossible(uri);
                updateFileNavButtons();
                if (pendingFileDelta != 0) {
                    int delta = pendingFileDelta;
                    pendingFileDelta = 0;
                    moveFile(delta);
                }
            });
        });
    }

    private boolean computeFolderNavPossible(Uri uri) {
        try {
            String scheme = uri.getScheme();
            if ("file".equals(scheme)) {
                String path = uri.getPath();
                return path != null && new File(path).exists();
            }
            if ("content".equals(scheme)) {
                String docId = DocumentsContract.getDocumentId(uri);
                return docId != null && docId.indexOf(':') > 0;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static String parentDocIdOf(Uri uri) {
        try {
            String docId = DocumentsContract.getDocumentId(uri);
            if (docId == null) return null;
            int colon = docId.indexOf(':');
            if (colon < 0) return null;
            String rel = docId.substring(colon + 1);
            int slash = rel.lastIndexOf('/');
            String parentRel = slash >= 0 ? rel.substring(0, slash) : "";
            return docId.substring(0, colon) + ":" + parentRel;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean requestFolderAccess() {
        Uri src = currentSourceUri;
        if (src == null || !"content".equals(src.getScheme())) return false;
        try {
            String authority = src.getAuthority();
            String parentDocId = parentDocIdOf(src);
            if (authority == null || parentDocId == null) return false;
            Uri treeUri = DocumentsContract.buildTreeDocumentUri(authority, parentDocId);
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, treeUri);
            startActivityForResult(intent, REQ_OPEN_TREE);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private SiblingList computeSiblings(Uri uri) {
        try {
            File direct = null;
            String scheme = uri.getScheme();
            if ("file".equals(scheme)) {
                String path = uri.getPath();
                if (path != null) direct = new File(path);
            } else {
                direct = Utils.resolveDirectFile(this, uri);
            }
            if (direct != null && direct.isFile()) {
                SiblingList fromDir = siblingsFromDir(direct);
                if (!fromDir.files.isEmpty()) return fromDir;
            }
            if ("content".equals(scheme)) {
                SiblingList fromSaf = siblingsFromSaf(uri);
                if (!fromSaf.files.isEmpty()) return fromSaf;
            }
        } catch (Throwable ignored) {
        }
        return new SiblingList(java.util.Collections.<SiblingFile>emptyList(), -1);
    }

    private static boolean isFrfName(String name) {
        return "frf".equals(DocumentConverter.extension(name));
    }

    private static boolean hasCompanionTiff(String name, java.util.Set<String> lowerNames) {
        int dot = name.lastIndexOf('.');
        if (dot < 0) return false;
        String base = name.substring(0, dot).toLowerCase(Locale.ROOT);
        return lowerNames.contains(base + ".tif") || lowerNames.contains(base + ".tiff");
    }

    private SiblingList siblingsFromDir(File current) {
        File dir = current.getParentFile();
        if (dir == null) return new SiblingList(java.util.Collections.<SiblingFile>emptyList(), -1);
        File[] files = dir.listFiles();
        if (files == null) return new SiblingList(java.util.Collections.<SiblingFile>emptyList(), -1);
        java.util.List<File> matched = new ArrayList<>();
        for (File f : files) {
            if (f.isFile() && DocumentConverter.isSupportedName(f.getName())) {
                matched.add(f);
            }
        }
        java.util.Set<String> lowerNames = new java.util.HashSet<>();
        for (File f : matched) lowerNames.add(f.getName().toLowerCase(Locale.ROOT));
        java.util.List<File> filtered = new ArrayList<>();
        for (File f : matched) {
            if (isFrfName(f.getName()) && hasCompanionTiff(f.getName(), lowerNames)) continue;
            filtered.add(f);
        }
        java.util.Collections.sort(filtered, (a, b) -> naturalCompare(a.getName(), b.getName()));
        java.util.List<SiblingFile> out = new ArrayList<>();
        int index = -1;
        String curPath = current.getAbsolutePath();
        for (File f : filtered) {
            if (f.getAbsolutePath().equals(curPath)) index = out.size();
            out.add(new SiblingFile(f.getName(), Uri.fromFile(f), f.getAbsolutePath()));
        }
        if (index < 0) {
            for (int i = 0; i < out.size(); i++) {
                if (out.get(i).name.equals(current.getName())) {
                    index = i;
                    break;
                }
            }
        }
        if (index < 0 && isFrfName(current.getName())) {
            int dot = current.getName().lastIndexOf('.');
            String base = dot > 0 ? current.getName().substring(0, dot) : current.getName();
            for (int i = 0; i < out.size(); i++) {
                String n = out.get(i).name;
                if (n.equalsIgnoreCase(base + ".tif") || n.equalsIgnoreCase(base + ".tiff")) {
                    index = i;
                    break;
                }
            }
        }
        return new SiblingList(out, index);
    }

    private SiblingList siblingsFromSaf(Uri uri) {
        String authority = uri.getAuthority();
        if (authority == null) return new SiblingList(java.util.Collections.<SiblingFile>emptyList(), -1);
        String docId = DocumentsContract.getDocumentId(uri);
        if (docId == null) return new SiblingList(java.util.Collections.<SiblingFile>emptyList(), -1);
        int colon = docId.indexOf(':');
        if (colon < 0) return new SiblingList(java.util.Collections.<SiblingFile>emptyList(), -1);
        String parentDocId = parentDocIdOf(uri);
        if (parentDocId == null) {
            return new SiblingList(java.util.Collections.<SiblingFile>emptyList(), -1);
        }
        java.util.List<Uri> treeCandidates = new ArrayList<>();
        if (treeGrantUri != null) {
            try {
                String treeDocId = DocumentsContract.getTreeDocumentId(treeGrantUri);
                String prefix = treeDocId.endsWith(":") ? treeDocId : treeDocId + "/";
                if (parentDocId.equals(treeDocId) || parentDocId.startsWith(prefix)) {
                    treeCandidates.add(treeGrantUri);
                }
            } catch (Throwable ignored) {
            }
        }
        Uri derivedTree = DocumentsContract.buildTreeDocumentUri(authority, parentDocId);
        if (!treeCandidates.contains(derivedTree)) treeCandidates.add(derivedTree);
        Uri treeUri = treeCandidates.get(0);
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId);
        java.util.List<SiblingFile> out = new ArrayList<>();
        Cursor c = null;
        try {
            c = getContentResolver().query(children,
                    new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    null, null, null);
            if (c == null) return new SiblingList(java.util.Collections.<SiblingFile>emptyList(), -1);
            int idCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID);
            int nameCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME);
            if (idCol < 0 || nameCol < 0) {
                return new SiblingList(java.util.Collections.<SiblingFile>emptyList(), -1);
            }
            while (c.moveToNext()) {
                String childId = c.getString(idCol);
                String name = c.getString(nameCol);
                if (childId == null || name == null) continue;
                if (!DocumentConverter.isSupportedName(name)) continue;
                Uri childUri = DocumentsContract.buildDocumentUriUsingTree(
                        treeUri, childId);
                out.add(new SiblingFile(name, childUri, childId));
            }
        } catch (Throwable ignored) {
            return new SiblingList(java.util.Collections.<SiblingFile>emptyList(), -1);
        } finally {
            if (c != null) c.close();
        }
        java.util.Set<String> lowerNames = new java.util.HashSet<>();
        for (SiblingFile sf : out) lowerNames.add(sf.name.toLowerCase(Locale.ROOT));
        java.util.List<SiblingFile> filtered = new ArrayList<>();
        for (SiblingFile sf : out) {
            if (isFrfName(sf.name) && hasCompanionTiff(sf.name, lowerNames)) continue;
            filtered.add(sf);
        }
        out = filtered;
        java.util.Collections.sort(out, (a, b) -> naturalCompare(a.name, b.name));
        int index = -1;
        for (int i = 0; i < out.size(); i++) {
            if (docId.equals(out.get(i).id)) {
                index = i;
                break;
            }
        }
        if (index < 0 && documentName != null) {
            for (int i = 0; i < out.size(); i++) {
                if (documentName.equals(out.get(i).name)) {
                    index = i;
                    break;
                }
            }
        }
        if (index < 0 && documentName != null && isFrfName(documentName)) {
            int dot = documentName.lastIndexOf('.');
            String base = dot > 0 ? documentName.substring(0, dot) : documentName;
            for (int i = 0; i < out.size(); i++) {
                String n = out.get(i).name;
                if (n.equalsIgnoreCase(base + ".tif") || n.equalsIgnoreCase(base + ".tiff")) {
                    index = i;
                    break;
                }
            }
        }
        return new SiblingList(out, index);
    }

    private void updateFileNavButtons() {
        if (prevFileButton == null || nextFileButton == null) return;
        boolean hasList = siblingFiles != null && !siblingFiles.isEmpty() && siblingIndex >= 0;
        boolean canPrev = hasList ? siblingIndex > 0 : folderNavPossible;
        boolean canNext = hasList ? siblingIndex < siblingFiles.size() - 1 : folderNavPossible;
        prevFileButton.setEnabled(canPrev);
        nextFileButton.setEnabled(canNext);
        prevFileButton.setAlpha(canPrev ? 1f : 0.35f);
        nextFileButton.setAlpha(canNext ? 1f : 0.35f);
        prevFileButton.setContentDescription(getString(R.string.cd_prev_file));
        nextFileButton.setContentDescription(getString(R.string.cd_next_file));
    }

    private int findCurrentSiblingIndex() {
        if (siblingFiles == null || currentSourceUri == null) return -1;
        for (int i = 0; i < siblingFiles.size(); i++) {
            if (currentSourceUri.equals(siblingFiles.get(i).uri)) return i;
        }
        try {
            String docId = DocumentsContract.getDocumentId(currentSourceUri);
            if (docId != null) {
                for (int i = 0; i < siblingFiles.size(); i++) {
                    if (docId.equals(siblingFiles.get(i).id)) return i;
                }
            }
        } catch (Throwable ignored) {
        }
        if (documentName != null) {
            for (int i = 0; i < siblingFiles.size(); i++) {
                if (documentName.equals(siblingFiles.get(i).name)) return i;
            }
            if (isFrfName(documentName)) {
                int dot = documentName.lastIndexOf('.');
                String base = dot > 0 ? documentName.substring(0, dot) : documentName;
                for (int i = 0; i < siblingFiles.size(); i++) {
                    String n = siblingFiles.get(i).name;
                    if (n.equalsIgnoreCase(base + ".tif")
                            || n.equalsIgnoreCase(base + ".tiff")) return i;
                }
            }
        }
        return -1;
    }

    private void moveFile(int delta) {
        // Temporary diagnostic: overwritten by onDocumentReady on success.
        subtitleView.setText("moveFile d=" + delta
                + " list=" + (siblingFiles == null ? "null" : siblingFiles.size())
                + " idx=" + siblingIndex
                + " loading=" + siblingLoading
                + " newWin=" + isOpenFilesNewWindow()
                + " poss=" + folderNavPossible);
        if (siblingLoading) {
            // Sibling list is being recomputed (e.g. right after a
            // same-window navigation); apply the step when it lands.
            pendingFileDelta = delta;
            return;
        }
        if (siblingFiles == null || siblingFiles.isEmpty()) {
            // No sibling list (yet): a single-document SAF grant does
            // not include the parent folder, so ask the user for tree
            // access to it and continue once granted.
            pendingFileDelta = delta;
            if (!requestFolderAccess()) pendingFileDelta = 0;
            return;
        }
        if (siblingIndex < 0) siblingIndex = findCurrentSiblingIndex();
        int target;
        if (siblingIndex < 0) {
            // Current file is not in the list (e.g. it was filtered
            // out): jump to the first/last sibling instead of
            // re-requesting folder access in a loop.
            target = delta > 0 ? 0 : siblingFiles.size() - 1;
        } else {
            target = siblingIndex + delta;
            if (target < 0 || target >= siblingFiles.size()) return;
        }
        SiblingFile sibling = siblingFiles.get(target);
        Utils.takePersistableRead(this, sibling.uri);
        if (Utils.isArchiveName(sibling.name)) {
            Intent archive = new Intent(this, ArchiveActivity.class);
            archive.setData(sibling.uri);
            archive.putExtra(MainActivity.EXTRA_URI, sibling.uri.toString());
            archive.putExtra(MainActivity.EXTRA_NAME, sibling.name);
            archive.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(archive);
            return;
        }
        if (!isOpenFilesNewWindow()) {
            siblingIndex = target;
            openSiblingInCurrentWindow(sibling);
            return;
        }
        Intent viewer = new Intent(this, ViewerActivity.class);
        viewer.setData(sibling.uri);
        viewer.putExtra(MainActivity.EXTRA_URI, sibling.uri.toString());
        viewer.putExtra(MainActivity.EXTRA_NAME, sibling.name);
        viewer.putExtra(MainActivity.EXTRA_PAGE, 0);
        viewer.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(viewer);
    }

    /**
     * Replaces the current document with a sibling file in this same
     * window/activity (used when "browse files in new window" is off).
     * Archives still open in ArchiveActivity as before.
     */
    private void openSiblingInCurrentWindow(SiblingFile sibling) {
        if (searchOpen) closeSearch();
        Intent intent = getIntent();
        if (intent != null) {
            intent.setData(sibling.uri);
            intent.putExtra(MainActivity.EXTRA_URI, sibling.uri.toString());
            intent.putExtra(MainActivity.EXTRA_NAME, sibling.name);
            intent.putExtra(MainActivity.EXTRA_PAGE, 0);
            setIntent(intent);
        }
        uriString = sibling.uri.toString();
        documentName = sibling.name;
        initialPage = 0;
        currentPage = 0;
        titleView.setText(sibling.name);
        startLoad(sibling.uri, sibling.name, 0, null);
    }

    private static int naturalCompare(String a, String b) {
        String la = a.toLowerCase(Locale.ROOT);
        String lb = b.toLowerCase(Locale.ROOT);
        int i = 0;
        int j = 0;
        while (i < la.length() && j < lb.length()) {
            char ca = la.charAt(i);
            char cb = lb.charAt(j);
            if (Character.isDigit(ca) && Character.isDigit(cb)) {
                int si = i;
                int sj = j;
                while (i < la.length() && Character.isDigit(la.charAt(i))) i++;
                while (j < lb.length() && Character.isDigit(lb.charAt(j))) j++;
                String da = la.substring(si, i).replaceFirst("^0+", "");
                String db = lb.substring(sj, j).replaceFirst("^0+", "");
                if (da.length() != db.length()) return da.length() - db.length();
                int cmp = da.compareTo(db);
                if (cmp != 0) return cmp;
            } else {
                if (ca != cb) return ca - cb;
                i++;
                j++;
            }
        }
        return (la.length() - i) - (lb.length() - j);
    }

    private void movePage(int delta) {
        if (model == null) return;
        if (!model.getSheetMarks().isEmpty()) {
            int target = currentSheetIndex + delta;
            if (target < 0) target = 0;
            if (target >= model.getSheetMarks().size()) {
                target = model.getSheetMarks().size() - 1;
            }
            goToSheet(target);
            return;
        }
        int target = pdfView.getCurrentPage() + delta;
        if (target < 0) target = 0;
        if (target >= pageCount) target = pageCount - 1;
        pdfView.goToPage(target);
        updatePageIndicator(target);
    }

    private int sheetIndexForPage(int page) {
        java.util.List<DocumentConverter.SheetMark> marks = model.getSheetMarks();
        int idx = 0;
        for (int i = 0; i < marks.size(); i++) {
            if (marks.get(i).page <= page) idx = i;
            else break;
        }
        return idx;
    }

    private void goToSheet(int index) {
        if (model == null || model.getSheetMarks().isEmpty()) return;
        int clamped = Math.max(0, Math.min(model.getSheetMarks().size() - 1, index));
        int page = model.getSheetMarks().get(clamped).page;
        pdfView.goToPage(page);
        updatePageIndicator(page);
    }

    private void showSheetPicker() {
        if (model == null || model.getSheetMarks().isEmpty()) return;
        java.util.List<DocumentConverter.SheetMark> marks = model.getSheetMarks();
        String[] names = new String[marks.size()];
        for (int i = 0; i < marks.size(); i++) names[i] = marks.get(i).name;
        new AlertDialog.Builder(this)
                .setTitle(R.string.sheet_title)
                .setSingleChoiceItems(names, Math.max(0, currentSheetIndex),
                        (dialog, which) -> {
                            dialog.dismiss();
                            goToSheet(which);
                        })
                .setNegativeButton(R.string.cancel_short, null)
                .show();
    }

    private void showGoToPage() {
        if (model == null) return;
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint(getString(R.string.go_to_page_hint, pageCount));
        input.setSingleLine(true);
        int pad = Utils.dp(this, 20);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(pad, Utils.dp(this, 6), pad, 0);
        wrap.addView(input, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.go_to_page)
                .setView(wrap)
                .setPositiveButton(R.string.go, null)
                .setNegativeButton(R.string.cancel_short, null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    int page;
                    try {
                        page = Integer.parseInt(input.getText().toString().trim());
                    } catch (Exception e) {
                        Utils.toast(this, getString(R.string.page_number_invalid));
                        return;
                    }
                    if (page < 1 || page > pageCount) {
                        Utils.toast(this, getString(R.string.page_number_invalid));
                        return;
                    }
                    dialog.dismiss();
                    pdfView.goToPage(page - 1);
                    updatePageIndicator(page - 1);
                }));
        dialog.show();
    }

    private void copySelection() {
        String text = pdfView.getSelectedText();
        if (text == null || text.isEmpty()) {
            Utils.toast(this, getString(R.string.nothing_selected));
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text));
        Utils.toast(this, getString(R.string.copied));
    }

    private final Runnable autoCopyRunnable = () -> {
        String text = pdfView == null ? null : pdfView.getSelectedText();
        if (text == null || text.isEmpty()) return;
        try {
            ClipboardManager cm = (ClipboardManager)
                    getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(
                        getString(R.string.app_name), text));
            }
        } catch (Exception ignored) {
        }
    };

    private void shareSelection() {
        String text = pdfView.getSelectedText();
        if (text == null || text.isEmpty()) {
            Utils.toast(this, getString(R.string.nothing_selected));
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(send, getString(R.string.share)));
    }

    private boolean isOpenFilesNewWindow() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
                .getBoolean(PREF_OPEN_FILES_NEW_WINDOW, true);
    }

    private void setOpenFilesNewWindow(boolean value) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putBoolean(PREF_OPEN_FILES_NEW_WINDOW, value).apply();
    }

    private void showOverflow(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.setGravity(Gravity.END);
        menu.inflate(R.menu.viewer_menu);
        android.view.MenuItem newWindowItem =
                menu.getMenu().findItem(R.id.action_open_files_new_window);
        if (newWindowItem != null) {
            newWindowItem.setChecked(isOpenFilesNewWindow());
        }
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.action_open_files_new_window) {
                boolean newValue = !isOpenFilesNewWindow();
                setOpenFilesNewWindow(newValue);
                item.setChecked(newValue);
                return true;
            }
            if (id == R.id.action_save_copy) {
                requestSaveCopy();
                return true;
            } else if (id == R.id.action_save_downloads) {
                saveToDownloads();
                return true;
            } else if (id == R.id.action_export_text) {
                requestExportText();
                return true;
            } else if (id == R.id.action_share) {
                sharePdf();
                return true;
            } else if (id == R.id.action_print) {
                printPdf();
                return true;
            } else if (id == R.id.action_open_with) {
                openWith();
                return true;
            } else if (id == R.id.action_info) {
                showInfo();
                return true;
            }
            return false;
        });
        menu.show();
    }

    private void requestSaveCopy() {
        if (model == null) return;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        if (model.hasRetainedOriginal()) {
            // Suggest the original name/extension; the user can still type
            // a .pdf name to get the converted PDF instead.
            intent.setType(Utils.mimeForFileName(documentName));
            intent.putExtra(Intent.EXTRA_TITLE, Utils.safeFileName(documentName));
        } else {
            intent.setType("application/pdf");
            intent.putExtra(Intent.EXTRA_TITLE, Utils.pdfFileName(documentName));
        }
        startActivityForResult(intent, REQ_SAVE_COPY);
    }

    private void requestExportText() {
        if (model == null) return;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TITLE, Utils.textFileName(documentName));
        startActivityForResult(intent, REQ_EXPORT_TEXT);
    }

    private void saveToDownloads() {
        if (model == null) return;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            requestSaveCopy();
            return;
        }
        final PdfDocumentModel m = model;
        final String name = documentName;
        showLoading(getString(R.string.loading_copy));
        loader.execute(() -> {
            final String saved = m.hasRetainedOriginal()
                    ? DownloadsSaver.save(this, m.getOriginalFile(), name,
                            Utils.mimeForFileName(name))
                    : DownloadsSaver.save(this, m.getSourceFile(), name);
            runOnUiThread(() -> {
                if (destroyed) return;
                hideLoading();
                Utils.toast(this, saved != null
                        ? getString(R.string.saved_to_downloads, saved)
                        : getString(R.string.save_failed));
            });
        });
    }

    private void saveCopyTo(Uri destination) {
        final PdfDocumentModel m = model;
        if (m == null) return;
        // Keep the original extension the user accepted in the picker:
        // only a name ending in the original extension gets the original
        // bytes, anything else (e.g. renamed to .pdf) gets the PDF.
        File source = m.getSourceFile();
        if (m.hasRetainedOriginal()) {
            String chosen = Utils.displayName(this, destination);
            String chosenExt = DocumentConverter.extension(chosen);
            String originalExt = DocumentConverter.extension(documentName);
            if (!originalExt.isEmpty() && originalExt.equals(chosenExt)) {
                source = m.getOriginalFile();
            }
        }
        final File saveSource = source;
        showLoading(getString(R.string.loading_copy));
        loader.execute(() -> {
            boolean ok = false;
            OutputStream out = null;
            try {
                out = getContentResolver().openOutputStream(destination, "w");
                if (out != null) {
                    Utils.copyFile(saveSource, out);
                    ok = true;
                }
            } catch (Exception ignored) {
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (Exception ignored) {
                    }
                }
            }
            final boolean success = ok;
            runOnUiThread(() -> {
                if (destroyed) return;
                hideLoading();
                Utils.toast(this, getString(success ? R.string.save_success : R.string.save_failed));
            });
        });
    }

    private void exportTextTo(Uri destination) {
        final PdfDocumentModel m = model;
        if (m == null) return;
        final ProgressDialog dialog = new ProgressDialog(this);
        dialog.setMessage(getString(R.string.loading_text));
        dialog.setCancelable(false);
        dialog.show();
        m.exportText(documentName, destination, success -> {
            if (isFinishing() || destroyed) return;
            if (dialog.isShowing()) dialog.dismiss();
            if (!success) {
                Utils.toast(this, getString(R.string.export_failed));
                return;
            }
            if (!m.hasTextLayer()) {
                Utils.toast(this, getString(R.string.export_no_text));
            } else {
                Utils.toast(this, getString(R.string.export_success));
            }
        });
    }

    private void sharePdf() {
        if (model == null) return;
        prepareSharedCopy(true);
    }

    private void openWith() {
        if (model == null) return;
        prepareSharedCopy(false);
    }

    private void prepareSharedCopy(final boolean share) {
        final PdfDocumentModel m = model;
        if (m == null) return;
        Utils.toast(this, getString(R.string.loading_copy));
        loader.execute(() -> {
            File shared = null;
            try {
                File dir = new File(getCacheDir(), "shared");
                if (!dir.exists() && !dir.mkdirs()) throw new Exception("cache");
                String safe = Utils.pdfFileName(documentName);
                shared = new File(dir, safe);
                OutputStream out = new java.io.FileOutputStream(shared);
                try {
                    Utils.copyFile(m.getSourceFile(), out);
                } finally {
                    out.close();
                }
            } catch (Exception ignored) {
                shared = null;
            }
            final File result = shared;
            runOnUiThread(() -> {
                if (destroyed) return;
                if (result == null) {
                    Utils.toast(this, getString(R.string.save_failed));
                    return;
                }
                Uri contentUri = SharedFileProvider.getUriForFile(this, result);
                if (share) {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("application/pdf");
                    send.putExtra(Intent.EXTRA_STREAM, contentUri);
                    send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(Intent.createChooser(send, getString(R.string.share_chooser)));
                } else {
                    Intent view = new Intent(Intent.ACTION_VIEW);
                    view.setDataAndType(contentUri, "application/pdf");
                    view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    try {
                        startActivity(Intent.createChooser(view, getString(R.string.open_with_chooser)));
                    } catch (Exception e) {
                        Utils.toast(this, getString(R.string.error_open));
                    }
                }
            });
        });
    }

    private void printPdf() {
        if (model == null) return;
        try {
            PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
            String job = documentName + " — " + getString(R.string.print_job);
            PdfPrintAdapter adapter = new PdfPrintAdapter(this, model.getSourceFile(), job,
                    model.getPageCount());
            pm.print(job, adapter, null);
        } catch (Exception e) {
            Utils.toast(this, getString(R.string.print_failed));
        }
    }

    private void showInfo() {
        if (model == null) return;
        String textState = model.describeTextLayer(this);
        String encrypted = getString(model.isEncrypted()
                ? R.string.details_encrypted : R.string.details_not_encrypted);
        String message = getString(R.string.details_message,
                documentName,
                model.getFormatLabel(),
                model.getPageCount(),
                Utils.formatSize(model.getSize()),
                encrypted,
                textState);
        TextView infoView = new TextView(this);
        infoView.setText(message);
        infoView.setTextIsSelectable(true);
        infoView.setTextSize(15f);
        infoView.setTextColor(getColor(R.color.text));
        int pad = Utils.dp(this, 20);
        infoView.setPadding(pad, pad / 2, pad, pad / 2);
        new AlertDialog.Builder(this)
                .setTitle(R.string.details_title)
                .setView(infoView)
                .setPositiveButton(R.string.ok, null)
                .show();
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
            startActivityForResult(intent, REQ_OPEN_OTHER);
        } catch (Exception e) {
            Utils.toast(this, getString(R.string.error_open));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        if (requestCode == REQ_SAVE_COPY) {
            saveCopyTo(uri);
        } else if (requestCode == REQ_EXPORT_TEXT) {
            exportTextTo(uri);
        } else if (requestCode == REQ_OPEN_TREE) {
            Uri treeUri = data.getData();
            if (treeUri != null) {
                Utils.takePersistableRead(this, treeUri);
                treeGrantUri = treeUri;
                if (currentSourceUri != null) loadSiblingFiles(currentSourceUri);
            }
        } else if (requestCode == REQ_OPEN_OTHER) {
            String name = Utils.displayName(this, uri);
            if (Utils.isUnsupportedByName(name)) {
                Utils.showUnsupportedDialog(this, name);
                return;
            }
            Utils.takePersistableRead(this, uri);
            if (Utils.isArchiveName(name)) {
                Intent archive = new Intent(this, ArchiveActivity.class);
                archive.setData(uri);
                archive.putExtra(MainActivity.EXTRA_URI, uri.toString());
                archive.putExtra(MainActivity.EXTRA_NAME, name);
                archive.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                        | Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(archive);
                return;
            }
            // Open in a new viewer window; this document stays underneath.
            Intent viewer = new Intent(this, ViewerActivity.class);
            viewer.setData(uri);
            viewer.putExtra(MainActivity.EXTRA_URI, uri.toString());
            viewer.putExtra(MainActivity.EXTRA_NAME, name);
            viewer.putExtra(MainActivity.EXTRA_PAGE, 0);
            viewer.addFlags(Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(viewer);
        }
    }

    @Override
    public void onPageChanged(int page, int count) {
        currentPage = page;
        pageCount = count;
        updatePageIndicator(page);
    }

    private void updatePageIndicator(int page) {
        if (pageCount <= 0) {
            pageIndicator.setText("");
            return;
        }
        int p = Math.max(0, Math.min(pageCount - 1, page));
        if (model != null && !model.getSheetMarks().isEmpty()) {
            int idx = sheetIndexForPage(p);
            currentSheetIndex = idx;
            String name = model.getSheetMarks().get(idx).name;
            pageIndicator.setText(name);
            pageIndicator.setContentDescription(name);
            if (prevPageButton != null) {
                prevPageButton.setEnabled(idx > 0);
                prevPageButton.setContentDescription(getString(R.string.prev_sheet));
            }
            if (nextPageButton != null) {
                nextPageButton.setEnabled(idx < model.getSheetMarks().size() - 1);
                nextPageButton.setContentDescription(getString(R.string.next_sheet));
            }
            return;
        }
        currentSheetIndex = -1;
        pageIndicator.setText(getString(R.string.page_of, p + 1, pageCount));
        pageIndicator.setContentDescription(getString(R.string.page_of_desc, p + 1, pageCount));
    }

    @Override
    public void onSelectionChanged(String text) {
        selectionBar.setVisibility(View.VISIBLE);
        bottomBar.setVisibility(View.GONE);
        if (searchOpen) hideKeyboard();
        // Copy automatically once the selection settles (handles stop
        // moving), instead of requiring the Copy button.
        handler.removeCallbacks(autoCopyRunnable);
        handler.postDelayed(autoCopyRunnable, 350);
    }

    @Override
    public void onSelectionCleared() {
        handler.removeCallbacks(autoCopyRunnable);
        selectionBar.setVisibility(View.GONE);
        if (chromeVisible) bottomBar.setVisibility(View.VISIBLE);
    }

    @Override
    public void onToggleChrome() {
        if (searchOpen) {
            hideKeyboard();
            return;
        }
        setChromeVisible(!chromeVisible);
    }

    private void setChromeVisible(boolean visible) {
        chromeVisible = visible;
        topBar.animate().alpha(visible ? 1f : 0f)
                .translationY(visible ? 0f : -Utils.dp(this, 12))
                .setDuration(180)
                .withEndAction(() -> topBar.setVisibility(visible ? View.VISIBLE : View.GONE))
                .start();
        if (!selectionBar.isShown()) {
            bottomBar.animate().alpha(visible ? 1f : 0f)
                    .translationY(visible ? 0f : Utils.dp(this, 12))
                    .setDuration(180)
                    .withEndAction(() -> {
                        if (!selectionBar.isShown()) {
                            bottomBar.setVisibility(visible ? View.VISIBLE : View.GONE);
                        }
                    })
                    .start();
        }
    }

    private void showLoading(String message) {
        showLoading(message, false);
    }

    private void showLoading(String message, boolean cancellable) {
        loadingText.setText(message);
        if (loadingProgress != null) {
            loadingProgress.setIndeterminate(true);
        }
        if (loadingPercent != null) {
            loadingPercent.setVisibility(View.GONE);
        }
        if (loadingCancel != null) {
            loadingCancel.setEnabled(true);
            loadingCancel.setVisibility(cancellable ? View.VISIBLE : View.GONE);
        }
        loadingOverlay.setVisibility(View.VISIBLE);
    }

    private void updateConversionProgress(int done, int total, int generation) {
        if (destroyed || generation != loadGeneration.get()) return;
        if (loadingProgress == null || loadingPercent == null || total <= 0) return;
        loadingProgress.setIndeterminate(false);
        loadingProgress.setMax(total);
        loadingProgress.setProgress(done);
        int percent = Math.round(done * 100f / total);
        loadingPercent.setText(percent + "%");
        loadingPercent.setVisibility(View.VISIBLE);
    }

    private void hideLoading() {
        loadingOverlay.setVisibility(View.GONE);
    }

    private void showError(String title, String message) {
        loadingOverlay.setVisibility(View.GONE);
        errorTitle.setText(title);
        errorMessage.setText(message);
        errorView.setVisibility(View.VISIBLE);
        bottomBar.setVisibility(View.GONE);
    }

    private void hideError() {
        errorView.setVisibility(View.GONE);
    }

    private void postShowKeyboard(final View view) {
        view.postDelayed(() -> {
            try {
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT);
            } catch (Exception ignored) {
            }
        }, 80);
    }

    private void hideKeyboard() {
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            View focus = getCurrentFocus();
            if (focus != null) imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onMessage(String message) {
        if (message != null && !message.isEmpty()) Utils.toast(this, message);
    }

    @Override
    public void onBackPressed() {
        if (searchOpen) {
            closeSearch();
            return;
        }
        if (pdfView != null && pdfView.getSelectedText() != null
                && !pdfView.getSelectedText().isEmpty()) {
            pdfView.clearSelection();
            return;
        }
        if (!chromeVisible) {
            setChromeVisible(true);
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (model != null && uriString != null) {
            RecentStore.upsert(this, uriString, documentName, currentPage);
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        loadGeneration.incrementAndGet();
        handler.removeCallbacks(searchRunnable);
        if (pdfView != null) pdfView.release();
        if (model != null) model.close();
        loader.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (pdfView != null) pdfView.postInvalidateOnAnimation();
    }
}
