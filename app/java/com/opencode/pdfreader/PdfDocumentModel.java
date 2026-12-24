package com.opencode.pdfreader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDResources;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.font.PDFont;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Owns the PDF renderer, the text document and all background work.
 */
public final class PdfDocumentModel {
    private static final String TAG = "PdfDocumentModel";
    private static final int MAX_MATCHES = 3000;
    /** Small documents are checked for missing fonts before the first frame. */
    private static final long SYNC_FONT_SCAN_BYTES = 8L * 1024 * 1024;

    public static final class SearchMatch {
        public final int page;
        public final int start;
        public final int end;
        public final String snippet;

        SearchMatch(int page, int start, int end, String snippet) {
            this.page = page;
            this.start = start;
            this.end = end;
            this.snippet = snippet;
        }
    }

    public interface SearchCallback {
        void onResult(List<SearchMatch> matches);
    }

    public interface PageTextCallback {
        void onResult(PdfPageText text);
    }

    public interface ProgressListener {
        void onProgress(int done, int total);
    }

    public interface ExportCallback {
        void onResult(boolean success);
    }

    public interface RenderModeListener {
        void onRenderModeChanged();
    }

    public static final class PasswordRequiredException extends IOException {
        public PasswordRequiredException() {
            super("Password required");
        }
    }

    private final Context appContext;
    private final String displayName;
    private final String formatLabel;
    private final long size;
    private final boolean encrypted;
    private final boolean ownedTemp;
    private final File sourceFile;
    /** Original (pre-conversion) file kept for save-as-original; may be null. */
    private final File originalFile;
    private final boolean ownOriginal;
    private final java.util.List<DocumentConverter.SheetMark> sheetMarks;
    private final PdfRenderer renderer;
    private final ParcelFileDescriptor pfd;
    private final int pageCount;
    private final float[] pageWidths;
    private final float[] pageHeights;

    // Android's PdfRenderer (PDFium) cannot substitute fonts which are not
    // embedded in the document, so Cyrillic and other glyphs disappear for
    // many Word-produced PDFs. Such pages are rendered with PDFBox instead.
    private volatile boolean[] pagePdfBox;
    private volatile RenderModeListener renderModeListener;
    private final Object renderDocLock = new Object();
    private PDDocument renderDoc;
    private com.tom_roush.pdfbox.rendering.PDFRenderer pdfBoxRenderer;

    private final ExecutorService indexExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService detailExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final Object textDocLock = new Object();
    private final Object detailDocLock = new Object();
    private PDDocument textDoc;
    private PDDocument detailDoc;

    private final Object cacheLock = new Object();
    private final LinkedHashMap<Integer, PdfPageText> detailCache =
            new LinkedHashMap<Integer, PdfPageText>(4, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Integer, PdfPageText> eldest) {
                    return size() > 4;
                }
            };

    private final CountDownLatch indexLatch = new CountDownLatch(1);
    private volatile boolean indexStarted;
    private volatile boolean indexed;
    private volatile boolean indexFailed;
    private volatile boolean textLayerFound;
    private volatile String[] pageTexts;
    private volatile int indexDone;
    private volatile boolean closed;
    private volatile ProgressListener progressListener;
    private final AtomicInteger searchGeneration = new AtomicInteger();

    private PdfDocumentModel(Context appContext, String displayName, String formatLabel,
                             long size, boolean encrypted,
                             boolean ownedTemp, File sourceFile, File originalFile,
                             boolean ownOriginal,
                             java.util.List<DocumentConverter.SheetMark> sheetMarks,
                             PdfRenderer renderer,
                             ParcelFileDescriptor pfd, int pageCount,
                             float[] pageWidths, float[] pageHeights) {
        this.appContext = appContext;
        this.displayName = displayName;
        this.formatLabel = formatLabel;
        this.size = size;
        this.encrypted = encrypted;
        this.ownedTemp = ownedTemp;
        this.sourceFile = sourceFile;
        this.originalFile = originalFile;
        this.ownOriginal = ownOriginal;
        this.sheetMarks = sheetMarks != null
                ? java.util.Collections.unmodifiableList(sheetMarks)
                : java.util.Collections.emptyList();
        this.renderer = renderer;
        this.pfd = pfd;
        this.pageCount = pageCount;
        this.pageWidths = pageWidths;
        this.pageHeights = pageHeights;
    }

    public static PdfDocumentModel open(Context context, Uri uri, String nameHint, String password)
            throws IOException {
        return open(context, uri, nameHint, password, null);
    }

    public static PdfDocumentModel open(Context context, Uri uri, String nameHint,
                                        String password,
                                        DocumentConverter.ProgressCallback conversionProgress)
            throws IOException {
        Context app = context.getApplicationContext();
        if (uri == null) throw new FileNotFoundException("No URI");
        cleanupOldFiles(app);

        String name = nameHint;
        if (name == null || name.trim().isEmpty()) name = Utils.displayName(app, uri);
        long declaredSize = Utils.size(app, uri);

        File file;
        boolean owned = false;
        String scheme = uri.getScheme();
        if ("file".equals(scheme)) {
            String path = uri.getPath();
            if (path == null) throw new FileNotFoundException("No path");
            file = new File(path);
            if (!file.isFile() || !file.canRead()) {
                throw new FileNotFoundException("Cannot read " + path);
            }
        } else if ("content".equals(scheme) || scheme == null) {
            // Local HTML pages may reference pictures in sibling folders;
            // use the real file path when the provider exposes it.
            File direct = DocumentConverter.isHtmlName(name)
                    ? Utils.resolveDirectFile(app, uri) : null;
            if (direct != null) {
                file = direct;
            } else {
                File dir = new File(app.getCacheDir(), "pdf");
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create cache");
                file = new File(dir, "open-" + UUID.randomUUID().toString() + ".pdf");
                Utils.copyUriToFile(app, uri, file);
                owned = true;
            }
        } else {
            throw new FileNotFoundException("Unsupported URI scheme: " + scheme);
        }

        boolean encrypted = false;
        String formatLabel = "PDF";
        java.util.List<DocumentConverter.SheetMark> sheetMarks =
                java.util.Collections.emptyList();
        File retainedOriginal = null;
        boolean retainedOwned = false;
        DocumentConverter.Format format = DocumentConverter.detect(file, name);
        if (format != DocumentConverter.Format.PDF) {
            if (format == DocumentConverter.Format.UNKNOWN) {
                if (owned) file.delete();
                throw new DocumentConverter.UnsupportedFormatException(
                        "Unsupported document format");
            }
            File dir = new File(app.getCacheDir(), "pdf");
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create cache");
            File converted = new File(dir, "conv-" + UUID.randomUUID().toString() + ".pdf");
            PDFBoxResourceLoader.init(app);
            try {
                sheetMarks = DocumentConverter.convert(file, name, converted,
                        fileName -> app.getAssets().open("fonts/" + fileName),
                        app.getString(R.string.doc_no_text), conversionProgress);
            } catch (IOException e) {
                converted.delete();
                if (owned) file.delete();
                throw e;
            }
            retainedOriginal = file;
            retainedOwned = owned;
            file = converted;
            owned = true;
            formatLabel = DocumentConverter.label(format);
        }
        File source = file;
        PdfRenderer renderer = null;
        ParcelFileDescriptor pfd = null;
        try {
            pfd = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY);
            try {
                renderer = new PdfRenderer(pfd);
            } catch (SecurityException se) {
                // Android's renderer cannot open encrypted documents. Decrypt a copy.
                closeQuietly(pfd);
                pfd = null;
                encrypted = true;
                if (password == null) {
                    if (owned) source.delete();
                    throw new PasswordRequiredException();
                }
                File decrypted = decryptToCache(app, source, password);
                if (owned) source.delete();
                source = decrypted;
                owned = true;
                pfd = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY);
                renderer = new PdfRenderer(pfd);
            }

            int count = renderer.getPageCount();
            if (count <= 0) throw new IOException("Document has no pages");
            float[] widths = new float[count];
            float[] heights = new float[count];
            for (int i = 0; i < count; i++) {
                PdfRenderer.Page page = null;
                try {
                    page = renderer.openPage(i);
                    int w = page.getWidth();
                    int h = page.getHeight();
                    if (w <= 0 || h <= 0) {
                        w = 595;
                        h = 842;
                    }
                    widths[i] = w;
                    heights[i] = h;
                } catch (Exception e) {
                    widths[i] = 595;
                    heights[i] = 842;
                } finally {
                    if (page != null) page.close();
                }
            }

            long actualSize = source.length();
            if (actualSize <= 0) actualSize = declaredSize;
            PdfDocumentModel model = new PdfDocumentModel(app, name, formatLabel, actualSize,
                    encrypted, owned, source, retainedOriginal, retainedOwned, sheetMarks,
                    renderer, pfd,
                    count, widths, heights);
            if (actualSize <= SYNC_FONT_SCAN_BYTES) {
                model.scanFontsNow();
            }
            return model;
        } catch (IOException e) {
            if (renderer != null) {
                try {
                    renderer.close();
                } catch (Exception ignored) {
                }
            }
            closeQuietly(pfd);
            if (owned) source.delete();
            if (retainedOwned && retainedOriginal != null) retainedOriginal.delete();
            throw e;
        } catch (RuntimeException e) {
            if (renderer != null) {
                try {
                    renderer.close();
                } catch (Exception ignored) {
                }
            }
            closeQuietly(pfd);
            if (owned) source.delete();
            if (retainedOwned && retainedOriginal != null) retainedOriginal.delete();
            throw new IOException("Cannot open PDF", e);
        }
    }

    private static File decryptToCache(Context app, File source, String password) throws IOException {
        PDFBoxResourceLoader.init(app);
        PDDocument doc = null;
        try {
            doc = PDDocument.load(source, password);
            doc.setAllSecurityToBeRemoved(true);
            File dir = new File(app.getCacheDir(), "pdf");
            if (!dir.exists() && !dir.mkdirs()) throw new IOException("Cannot create cache");
            File out = new File(dir, "dec-" + UUID.randomUUID().toString() + ".pdf");
            doc.save(out);
            return out;
        } finally {
            if (doc != null) {
                try {
                    doc.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void cleanupOldFiles(Context app) {
        File pdfDir = new File(app.getCacheDir(), "pdf");
        File[] files = pdfDir.listFiles();
        if (files != null) {
            long cutoff = System.currentTimeMillis() - 2L * 24 * 60 * 60 * 1000;
            for (File f : files) {
                if (f.isFile() && f.lastModified() < cutoff) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
        File sharedDir = new File(app.getCacheDir(), "shared");
        File[] shared = sharedDir.listFiles();
        if (shared != null) {
            long cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
            for (File f : shared) {
                if (f.isFile() && f.lastModified() < cutoff) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd != null) {
            try {
                pfd.close();
            } catch (IOException ignored) {
            }
        }
    }

    public int getPageCount() {
        return pageCount;
    }

    public String getDisplayName() {
        return displayName;
    }

    public String getFormatLabel() {
        return formatLabel;
    }

    public long getSize() {
        return size;
    }

    public boolean isEncrypted() {
        return encrypted;
    }

    public File getSourceFile() {
        return sourceFile;
    }

    /** Pre-conversion file with the original bytes, if one was retained. */
    public File getOriginalFile() {
        return originalFile != null ? originalFile : sourceFile;
    }

    public boolean hasRetainedOriginal() {
        return originalFile != null && originalFile.isFile();
    }

    /** Spreadsheet sheet start pages (empty for non-spreadsheet documents). */
    public java.util.List<DocumentConverter.SheetMark> getSheetMarks() {
        return sheetMarks;
    }

    public float getPageWidthPts(int page) {
        return pageWidths[Math.max(0, Math.min(pageCount - 1, page))];
    }

    public float getPageHeightPts(int page) {
        return pageHeights[Math.max(0, Math.min(pageCount - 1, page))];
    }

    PdfRenderer getRenderer() {
        return renderer;
    }

    public void setRenderModeListener(RenderModeListener listener) {
        renderModeListener = listener;
    }

    /**
     * Whether the page must be drawn with PDFBox because the platform
     * renderer would not render its (non-embedded) fonts correctly.
     */
    public boolean usesPdfBox(int page) {
        boolean[] flags = pagePdfBox;
        return flags != null && page >= 0 && page < flags.length && flags[page];
    }

    /**
     * Draws a page into an existing ARGB bitmap using PDFBox. PDFBox's font
     * substitution is used for fonts which are not embedded in the PDF, which
     * makes Cyrillic documents produced by Word/ LibreOffice readable.
     */
    public void renderPdfBoxPage(int page, Bitmap bitmap) throws IOException {
        synchronized (renderDocLock) {
            if (closed) throw new IOException("Document closed");
            if (pdfBoxRenderer == null) {
                PDFBoxResourceLoader.init(appContext);
                renderDoc = PDDocument.load(sourceFile);
                pdfBoxRenderer = new com.tom_roush.pdfbox.rendering.PDFRenderer(renderDoc);
            }
            PDPage pdPage = renderDoc.getPage(page);
            PDRectangle box = pdPage.getCropBox();
            float pageWidth = Math.max(1f, box.getWidth());
            float pageHeight = Math.max(1f, box.getHeight());
            int rotation = ((pdPage.getRotation() % 360) + 360) % 360;
            if (rotation == 90 || rotation == 270) {
                float swap = pageWidth;
                pageWidth = pageHeight;
                pageHeight = swap;
            }
            float scaleX = bitmap.getWidth() / pageWidth;
            float scaleY = bitmap.getHeight() / pageHeight;
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG
                    | Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
            // renderPageToGraphics paints the page rectangle with this color,
            // so it has to be opaque white instead of Paint's default black.
            paint.setColor(Color.WHITE);
            paint.setStyle(Paint.Style.FILL);
            pdfBoxRenderer.renderPageToGraphics(page, paint, new Canvas(bitmap), scaleX, scaleY);
        }
    }

    public void setProgressListener(ProgressListener listener) {
        progressListener = listener;
        if (indexed) {
            mainHandler.post(() -> {
                ProgressListener l = progressListener;
                if (l != null) l.onProgress(pageCount, pageCount);
            });
        }
    }

    public boolean isIndexing() {
        return indexStarted && !indexed;
    }

    public boolean isIndexed() {
        return indexed;
    }

    public boolean hasTextLayer() {
        return textLayerFound;
    }

    public boolean indexFailed() {
        return indexFailed;
    }

    public void startIndexing() {
        synchronized (this) {
            if (indexStarted || closed) return;
            indexStarted = true;
        }
        indexExecutor.execute(() -> {
            String[] texts = new String[pageCount];
            boolean found = false;
            try {
                PDDocument doc = ensureTextDoc();
                if (pagePdfBox == null && scanFontSupport(doc)) {
                    mainHandler.post(() -> {
                        RenderModeListener listener = renderModeListener;
                        if (listener != null) listener.onRenderModeChanged();
                    });
                }
                texts = PdfPageText.extractAll(doc, pageCount, index -> {
                    if (closed) return;
                    indexDone = index + 1;
                    final int done = indexDone;
                    mainHandler.post(() -> {
                        ProgressListener l = progressListener;
                        if (l != null) l.onProgress(done, pageCount);
                    });
                });
                for (String pageText : texts) {
                    if (pageText != null && !pageText.trim().isEmpty()) {
                        found = true;
                        break;
                    }
                }
                textLayerFound = found;
            } catch (Throwable t) {
                Log.w(TAG, "Indexing failed", t);
                indexFailed = true;
            } finally {
                pageTexts = texts;
                indexed = true;
                indexLatch.countDown();
                mainHandler.post(() -> {
                    ProgressListener l = progressListener;
                    if (l != null) l.onProgress(pageCount, pageCount);
                });
            }
        });
    }

    private void awaitIndex() {
        try {
            indexLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public void search(String query, SearchCallback callback) {
        final String q = query == null ? "" : query.trim();
        final int generation = searchGeneration.incrementAndGet();
        if (q.isEmpty()) {
            mainHandler.post(() -> callback.onResult(Collections.<SearchMatch>emptyList()));
            return;
        }
        startIndexing();
        indexExecutor.execute(() -> {
            awaitIndex();
            List<SearchMatch> matches = new ArrayList<>();
            String[] texts = pageTexts;
            if (texts != null) {
                for (int p = 0; p < texts.length && matches.size() < MAX_MATCHES; p++) {
                    String pageText = texts[p];
                    if (pageText == null || pageText.isEmpty()) continue;
                    int from = 0;
                    int qLen = q.length();
                    while (from <= pageText.length() - qLen && matches.size() < MAX_MATCHES) {
                        int found = indexOfIgnoreCase(pageText, q, from);
                        if (found < 0) break;
                        int end = found + qLen;
                        matches.add(new SearchMatch(p, found, end, makeSnippet(pageText, found, end)));
                        from = found + Math.max(1, qLen);
                    }
                }
            }
            final List<SearchMatch> result = matches;
            mainHandler.post(() -> {
                if (generation == searchGeneration.get()) {
                    callback.onResult(result);
                }
            });
        });
    }

    public void cancelSearch() {
        searchGeneration.incrementAndGet();
    }

    private static int indexOfIgnoreCase(String text, String query, int from) {        int max = text.length() - query.length();
        for (int i = Math.max(0, from); i <= max; i++) {
            if (text.regionMatches(true, i, query, 0, query.length())) return i;
        }
        return -1;
    }

    private static String makeSnippet(String text, int start, int end) {
        int from = Math.max(0, start - 42);
        int to = Math.min(text.length(), end + 42);
        String s = text.substring(from, to).replaceAll("\\s+", " ").trim();
        if (from > 0) s = "…" + s;
        if (to < text.length()) s = s + "…";
        return s;
    }

    public void getPageText(int page, PageTextCallback callback) {
        if (page < 0 || page >= pageCount) {
            mainHandler.post(() -> callback.onResult(null));
            return;
        }
        synchronized (cacheLock) {
            PdfPageText cached = detailCache.get(page);
            if (cached != null) {
                mainHandler.post(() -> callback.onResult(cached));
                return;
            }
        }
        detailExecutor.execute(() -> {
            PdfPageText result = null;
            try {
                if (closed) return;
                PDDocument doc = ensureDetailDoc();
                result = PdfPageText.extract(doc, page);
            } catch (Throwable t) {
                Log.w(TAG, "Detail extraction failed on page " + (page + 1), t);
            }
            if (result != null) {
                synchronized (cacheLock) {
                    detailCache.put(page, result);
                }
            }
            final PdfPageText value = result;
            mainHandler.post(() -> callback.onResult(value));
        });
    }

    public void exportText(String name, Uri destination, ExportCallback callback) {
        startIndexing();
        indexExecutor.execute(() -> {
            awaitIndex();
            boolean success = false;
            OutputStream out = null;
            try {
                out = appContext.getContentResolver().openOutputStream(destination, "w");
                if (out == null) throw new IOException("Cannot open destination");
                OutputStreamWriter writer = new OutputStreamWriter(out, StandardCharsets.UTF_8);
                String[] texts = pageTexts;
                if (texts == null) texts = new String[0];
                boolean wroteAny = false;
                for (int i = 0; i < texts.length; i++) {
                    String t = texts[i];
                    if (t == null || t.isEmpty()) continue;
                    if (wroteAny) writer.write("\n\n");
                    writer.write("--- " + (i + 1) + " ---\n\n");
                    writer.write(t);
                    wroteAny = true;
                }
                writer.flush();
                success = true;
            } catch (Throwable t) {
                Log.w(TAG, "Export failed", t);
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            final boolean ok = success;
            mainHandler.post(() -> callback.onResult(ok));
        });
    }

    public String pageText(int page) {
        String[] texts = pageTexts;
        if (texts == null || page < 0 || page >= texts.length) return "";
        String t = texts[page];
        return t == null ? "" : t;
    }

    private void scanFontsNow() {
        try {
            scanFontSupport(ensureTextDoc());
        } catch (Throwable t) {
            Log.w(TAG, "Font scan failed", t);
        }
    }

    /**
     * Checks every page for fonts which the platform renderer cannot
     * substitute. Returns true when at least one page needs PDFBox rendering.
     */
    private boolean scanFontSupport(PDDocument doc) {
        int count = Math.min(pageCount, doc.getNumberOfPages());
        boolean[] flags = new boolean[count];
        boolean any = false;
        for (int i = 0; i < count; i++) {
            try {
                PDPage page = doc.getPage(i);
                PDResources resources = page.getResources();
                if (resources == null) continue;
                for (COSName fontName : resources.getFontNames()) {
                    PDFont font;
                    try {
                        font = resources.getFont(fontName);
                    } catch (Throwable t) {
                        font = null;
                    }
                    if (fontNeedsPdfBox(font)) {
                        flags[i] = true;
                        any = true;
                        break;
                    }
                }
            } catch (Throwable ignored) {
                // A broken page must not stop the scan for the whole document.
            }
        }
        pagePdfBox = flags;
        return any;
    }

    private static boolean fontNeedsPdfBox(PDFont font) {
        if (font == null) return false;
        try {
            if (font.isEmbedded()) return false;
        } catch (Throwable t) {
            return false;
        }
        String name = font.getName();
        if (name == null || name.trim().isEmpty()) return true;
        String base = name.trim();
        int plus = base.indexOf('+');
        if (plus >= 0 && plus <= 6) base = base.substring(plus + 1);
        base = base.replace(',', '-').toLowerCase(Locale.ROOT);
        return !isStandard14FontName(base);
    }

    private static boolean isStandard14FontName(String name) {
        switch (name) {
            case "courier":
            case "courier-bold":
            case "courier-oblique":
            case "courier-boldoblique":
            case "helvetica":
            case "helvetica-bold":
            case "helvetica-oblique":
            case "helvetica-boldoblique":
            case "times-roman":
            case "times-bold":
            case "times-italic":
            case "times-bolditalic":
            case "symbol":
            case "zapfdingbats":
                return true;
            default:
                return false;
        }
    }

    private PDDocument ensureTextDoc() throws IOException {
        synchronized (textDocLock) {
            if (textDoc == null) {
                PDFBoxResourceLoader.init(appContext);
                textDoc = PDDocument.load(sourceFile);
            }
            return textDoc;
        }
    }

    private PDDocument ensureDetailDoc() throws IOException {
        synchronized (detailDocLock) {
            if (detailDoc == null) {
                PDFBoxResourceLoader.init(appContext);
                detailDoc = PDDocument.load(sourceFile);
            }
            return detailDoc;
        }
    }

    public void close() {
        closed = true;
        searchGeneration.incrementAndGet();
        indexExecutor.shutdownNow();
        detailExecutor.shutdownNow();
        try {
            indexExecutor.awaitTermination(300, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        try {
            detailExecutor.awaitTermination(300, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        try {
            renderer.close();
        } catch (Exception ignored) {
        }
        synchronized (renderDocLock) {
            if (renderDoc != null) {
                try {
                    renderDoc.close();
                } catch (IOException ignored) {
                }
                renderDoc = null;
                pdfBoxRenderer = null;
            }
        }
        closeQuietly(pfd);
        synchronized (textDocLock) {
            if (textDoc != null) {
                try {
                    textDoc.close();
                } catch (IOException ignored) {
                }
                textDoc = null;
            }
        }
        synchronized (detailDocLock) {
            if (detailDoc != null) {
                try {
                    detailDoc.close();
                } catch (IOException ignored) {
                }
                detailDoc = null;
            }
        }
        if (ownedTemp) {
            //noinspection ResultOfMethodCallIgnored
            sourceFile.delete();
        }
        if (ownOriginal && originalFile != null) {
            //noinspection ResultOfMethodCallIgnored
            originalFile.delete();
        }
    }

    public String describeTextLayer(Context context) {
        if (indexFailed) return context.getString(R.string.details_text_no);
        if (!indexed) return context.getString(R.string.details_text_processing);
        return textLayerFound ? context.getString(R.string.details_text_yes)
                : context.getString(R.string.details_text_no);
    }

    public static String formatPdfExportName(String name) {
        return name == null ? "document.pdf" : name;
    }

    public boolean hasAnyText() {
        return textLayerFound;
    }
}
