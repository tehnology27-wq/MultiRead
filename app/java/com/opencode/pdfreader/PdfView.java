package com.opencode.pdfreader;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.pdf.PdfRenderer;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.VelocityTracker;
import android.view.animation.AccelerateInterpolator;
import android.widget.OverScroller;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Continuous vertical PDF viewer with pinch/double-tap zoom, search
 * highlight overlays and character-level text selection with drag handles.
 */
public final class PdfView extends View {
    public interface Listener {
        void onPageChanged(int page, int count);

        void onSelectionChanged(String text);

        void onSelectionCleared();

        void onToggleChrome();

        void onMessage(String message);
    }

    private static final int MAX_BITMAP_WIDTH = 4096;
    private static final int MAX_BITMAP_HEIGHT = 4096;
    private static final long MAX_BITMAP_PIXELS = 20_000_000L;
    private static final float DOUBLE_TAP_ZOOM = 2f;
    private static final long ZOOM_ANIMATION_MS = 250L;
    private static final long FAST_SCROLL_HIDE_DELAY = 1300L;

    private PdfDocumentModel doc;
    private Listener listener;

    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Paint pagePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint placeholderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint searchPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint currentSearchPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint selectionPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handleFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint handleStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fastScrollPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final int sideMargin;
    private final int pageGap;
    private final int topInset;
    private final int bottomInset;
    private final int handleRadius;
    private final int fastScrollWidth;
    private final int fastScrollThumbHeight;
    private final int fastScrollInset;
    private final int fastScrollTouchPad;
    private final RectF fastScrollRect = new RectF();

    private int pageCount;
    private int currentPage = -1;
    private int pendingInitialPage = 0;

    private float zoom = 1f;
    private static final float MIN_ZOOM = 0.35f;
    private static final float MAX_ZOOM = 8f;
    private float scrollX;
    private float scrollY;
    private float[] pageLefts = new float[0];
    private float[] pageTops = new float[0];
    private float[] pageWidths = new float[0];
    private float[] pageHeights = new float[0];
    private float contentWidth;
    private float contentHeight;

    private final LruCache<Integer, PageBitmap> bitmapCache;
    private final ExecutorService renderExecutor = Executors.newSingleThreadExecutor();
    private final Set<Integer> rendering = new HashSet<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile boolean released;
    private volatile int renderGeneration;

    private final GestureDetector gestureDetector;
    private final ScaleGestureDetector scaleDetector;
    private final OverScroller scroller;
    private VelocityTracker velocityTracker;
    private boolean scaling;
    private float scaleStartZoom = 1f;    private boolean sentInitialPage;

    private ValueAnimator zoomAnimator;
    private ValueAnimator fastScrollAnimator;
    private float fastScrollAlpha;
    private boolean fastScrollDragging;
    private final Runnable hideFastScrollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!fastScrollDragging && fastScrollAlpha > 0f) {
                animateFastScroll(0f);
            }
        }
    };

    private PdfPageText currentText;
    private int currentTextPage = -1;
    private int textRequestToken;
    private final Runnable loadTextRunnable = new Runnable() {
        @Override
        public void run() {
            loadCurrentPageText();
        }
    };

    private List<PdfDocumentModel.SearchMatch> searchMatches;
    private int currentMatchIndex = -1;
    private final List<MatchBox> matchBoxes = new ArrayList<>();
    private PdfDocumentModel.SearchMatch pendingCenterMatch;
    private float pendingSelectX;
    private float pendingSelectY;
    private boolean pendingSelection;

    private boolean selecting;
    private int selectionPage = -1;
    private int selectionStart;
    private int selectionEnd;
    private PdfPageText selectionText;
    private int dragMode; // 0 none, 1 start, 2 end
    private final List<RectF> tempRects = new ArrayList<>();
    private final RectF tempRect = new RectF();

    private static final class PageBitmap {
        final Bitmap bitmap;

        PageBitmap(Bitmap bitmap) {
            this.bitmap = bitmap;
        }
    }

    private static final class MatchBox {
        final int index;
        final List<RectF> rects;

        MatchBox(int index, List<RectF> rects) {
            this.index = index;
            this.rects = rects;
        }
    }

    public PdfView(Context context) {
        this(context, null);
    }

    public PdfView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public PdfView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        sideMargin = 0;
        pageGap = Utils.dp(context, 8);
        topInset = Utils.dp(context, 56);
        bottomInset = Utils.dp(context, 70);
        handleRadius = Utils.dp(context, 8);
        fastScrollWidth = Math.max(2, Utils.dp(context, 4));
        fastScrollThumbHeight = Utils.dp(context, 40);
        fastScrollInset = Utils.dp(context, 3);
        fastScrollTouchPad = Utils.dp(context, 16);

        pagePaint.setColor(Color.WHITE);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(1f, context.getResources().getDisplayMetrics().density));
        borderPaint.setColor(0x2AFFFFFF);
        placeholderPaint.setColor(0xFFBDBDBD);
        placeholderPaint.setTextAlign(Paint.Align.CENTER);
        placeholderPaint.setTextSize(Utils.dp(context, 14));
        placeholderPaint.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));

        searchPaint.setColor(0x66FFD54F);
        currentSearchPaint.setColor(0xCCFF9800);
        selectionPaint.setColor(0x553F8CFF);
        handleFill.setColor(Color.WHITE);
        handleFill.setStyle(Paint.Style.FILL);
        handleStroke.setColor(0xFF8AB4F8);
        handleStroke.setStyle(Paint.Style.STROKE);
        handleStroke.setStrokeWidth(Utils.dp(context, 2));
        handleStroke.setStrokeCap(Paint.Cap.ROUND);

        fastScrollPaint.setColor(0xFFBDBDBD);
        fastScrollPaint.setStyle(Paint.Style.FILL);

        setBackgroundColor(0xFF121212);
        setFocusable(true);
        setFocusableInTouchMode(true);

        int maxCache = (int) Math.min(160L * 1024 * 1024,
                Math.max(48L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 4));
        bitmapCache = new LruCache<Integer, PageBitmap>(maxCache) {
            @Override
            protected int sizeOf(Integer key, PageBitmap value) {
                return value.bitmap.getByteCount();
            }

            @Override
            protected void entryRemoved(boolean evicted, Integer key,
                                        PageBitmap oldValue, PageBitmap newValue) {
                if (oldValue != null && oldValue.bitmap != null
                        && !oldValue.bitmap.isRecycled()) {
                    oldValue.bitmap.recycle();
                }
            }
        };

        scroller = new OverScroller(context);
        gestureDetector = new GestureDetector(context, new GestureListener());
        gestureDetector.setIsLongpressEnabled(true);
        scaleDetector = new ScaleGestureDetector(context, new ScaleListener());
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setDocument(PdfDocumentModel model, int initialPage) {
        // Drop bitmaps rendered for the previous document and make any
        // in-flight renders stale, so a same-window navigation cannot
        // keep showing the previous file's pages.
        renderGeneration++;
        bitmapCache.evictAll();
        rendering.clear();
        cancelZoomAnimation();
        mainHandler.removeCallbacks(hideFastScrollRunnable);
        fastScrollAlpha = 0f;
        fastScrollDragging = false;
        this.doc = model;
        if (model != null) {
            model.setRenderModeListener(() -> {
                if (released || this.doc != model) return;
                onRenderModeChanged();
            });
        }
        this.pageCount = model == null ? 0 : model.getPageCount();
        this.pendingInitialPage = Math.max(0, Math.min(pageCount - 1, initialPage));
        this.zoom = 1f;
        this.currentPage = -1;
        this.currentText = null;
        this.currentTextPage = -1;
        this.selecting = false;
        this.searchMatches = null;
        this.matchBoxes.clear();
        this.scrollX = 0f;
        this.scrollY = 0f;
        this.sentInitialPage = false;
        if (getWidth() > 0 && getHeight() > 0) {
            computeLayout();
            scrollToPage(pendingInitialPage, false);
        }
        invalidate();
    }

    public void release() {
        released = true;
        if (doc != null) doc.setRenderModeListener(null);
        cancelZoomAnimation();
        if (fastScrollAnimator != null) {
            fastScrollAnimator.cancel();
            fastScrollAnimator = null;
        }
        mainHandler.removeCallbacks(loadTextRunnable);
        mainHandler.removeCallbacks(hideFastScrollRunnable);
        renderExecutor.shutdownNow();
        try {
            renderExecutor.awaitTermination(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        bitmapCache.evictAll();
    }

    /**
     * The document switched some pages from the platform renderer to PDFBox
     * because their fonts are not embedded. Drop the old pictures and draw
     * the visible pages again with the correct fonts.
     */
    private void onRenderModeChanged() {
        renderGeneration++;
        bitmapCache.evictAll();
        rendering.clear();
        scheduleVisibleRenders();
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (doc == null) return;

        // Keep the content point that was at the center of the viewport fixed
        // across rotation / window resizes, exactly like the Drive viewer.
        int anchor = -1;
        float anchorX = 0.5f;
        float anchorY = 0.5f;
        if (sentInitialPage && oldw > 0 && oldh > 0 && pageCount > 0) {
            float cx = scrollX + oldw / 2f;
            float cy = scrollY + oldh / 2f;
            anchor = pageAt(cx, cy);
            if (anchor >= 0) {
                anchorX = (cx - pageLefts[anchor]) / Math.max(1f, pageWidths[anchor]);
                anchorY = (cy - pageTops[anchor]) / Math.max(1f, pageHeights[anchor]);
                anchorX = Math.max(0f, Math.min(1f, anchorX));
                anchorY = Math.max(0f, Math.min(1f, anchorY));
            }
        }

        computeLayout();
        if (!sentInitialPage || anchor < 0) {
            scrollToPage(sentInitialPage && currentPage >= 0
                    ? currentPage : pendingInitialPage, false);
        } else {
            scrollX = pageLefts[anchor] + anchorX * pageWidths[anchor] - w / 2f;
            scrollY = pageTops[anchor] + anchorY * pageHeights[anchor] - h / 2f;
            clampScroll();
            updateCurrentPageFromScroll();
        }
        scheduleVisibleRenders();
        invalidate();
    }

    private void computeLayout() {
        if (doc == null) return;
        int n = pageCount;
        if (pageLefts.length != n) {
            pageLefts = new float[n];
            pageTops = new float[n];
            pageWidths = new float[n];
            pageHeights = new float[n];
        }
        int viewW = Math.max(1, getWidth());
        float fitWidth = Math.max(1f, viewW - 2f * sideMargin);
        float baseWidth = fitWidth * zoom;
        contentWidth = Math.max(viewW, baseWidth + 2f * sideMargin);
        float top = topInset + pageGap;
        for (int i = 0; i < n; i++) {
            float pw = baseWidth;
            float ph = doc.getPageHeightPts(i) / Math.max(1f, doc.getPageWidthPts(i)) * pw;
            if (ph < 1f) ph = 1f;
            pageWidths[i] = pw;
            pageHeights[i] = ph;
            pageLefts[i] = (contentWidth - pw) / 2f;
            pageTops[i] = top;
            top += ph + pageGap;
        }
        contentHeight = top + bottomInset;
        if (contentHeight < getHeight()) {
            // A short document is centered vertically, like Google Drive's viewer.
            float shift = (getHeight() - contentHeight) / 2f;
            for (int i = 0; i < n; i++) pageTops[i] += shift;
            contentHeight = getHeight();
        }
        maxScrollX = Math.max(0f, contentWidth - viewW);
        maxScrollY = Math.max(0f, contentHeight - getHeight());
        clampScroll();
        updateCurrentPageFromScroll();
    }

    private float maxScrollX;
    private float maxScrollY;

    private void clampScroll() {
        if (scrollX < 0f) scrollX = 0f;
        if (scrollX > maxScrollX) scrollX = maxScrollX;
        if (scrollY < 0f) scrollY = 0f;
        if (scrollY > maxScrollY) scrollY = maxScrollY;
    }

    public void scrollToPage(int page, boolean smooth) {
        if (doc == null || page < 0 || page >= pageCount) return;
        page = Math.max(0, Math.min(pageCount - 1, page));
        float targetY = pageTops[page] - topInset - pageGap;
        targetY = Math.max(0f, Math.min(maxScrollY, targetY));
        float targetX = Math.max(0f, Math.min(maxScrollX,
                (pageLefts[page] + pageWidths[page] / 2f) - getWidth() / 2f));
        if (smooth) {
            scroller.startScroll((int) scrollX, (int) scrollY,
                    (int) (targetX - scrollX), (int) (targetY - scrollY), 260);
            showFastScroll();
            postInvalidateOnAnimation();
        } else {
            scroller.forceFinished(true);
            scrollX = targetX;
            scrollY = targetY;
            clampScroll();
            setCurrentPage(page);
            scheduleVisibleRenders();
            invalidate();
        }
    }

    public void goToPage(int page) {
        if (doc == null) return;
        scrollToPage(page, false);
        if (listener != null) listener.onPageChanged(currentPage, pageCount);
    }

    public void resetZoom() {
        if (doc == null || getWidth() == 0 || getHeight() == 0) {
            if (doc == null) return;
            zoom = 1f;
            computeLayout();
            invalidate();
            return;
        }
        animateZoomTo(1f, getWidth() / 2f, getHeight() / 2f);
    }

    private void cancelZoomAnimation() {
        if (zoomAnimator != null) {
            zoomAnimator.cancel();
            zoomAnimator = null;
        }
    }

    /**
     * Animates the zoom level with a fixed screen focus point, mirroring the
     * Drive viewer's 250 ms double-tap zoom.
     */
    private void animateZoomTo(final float target, final float focusX, final float focusY) {
        if (doc == null) return;
        final float end = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, target));
        if (Math.abs(end - zoom) < 0.005f) return;
        cancelZoomAnimation();
        final float start = zoom;
        zoomAnimator = ValueAnimator.ofFloat(start, end);
        zoomAnimator.setDuration(ZOOM_ANIMATION_MS);
        zoomAnimator.setInterpolator(new AccelerateInterpolator());
        zoomAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                float value = (Float) animation.getAnimatedValue();
                setZoom(value, focusX, focusY, true);
            }
        });
        zoomAnimator.addListener(new AnimatorListenerAdapter() {
            private boolean canceled;

            @Override
            public void onAnimationCancel(Animator animation) {
                canceled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                zoomAnimator = null;
                if (!canceled) {
                    scheduleVisibleRenders();
                    invalidate();
                }
            }
        });
        zoomAnimator.start();
        showFastScroll();
    }

    private void setZoom(float newZoom, float focusX, float focusY, boolean fromGesture) {
        if (doc == null) return;
        newZoom = Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, newZoom));
        if (Math.abs(newZoom - zoom) < 0.0005f) return;

        float contentFocusX = scrollX + focusX;
        float contentFocusY = scrollY + focusY;
        int anchor = pageAt(contentFocusX, contentFocusY);
        if (anchor < 0) anchor = Math.max(0, currentPage);
        float fx = 0.5f;
        float fy = 0.5f;
        if (anchor >= 0 && anchor < pageCount) {
            if (pageWidths[anchor] > 0f) {
                fx = (contentFocusX - pageLefts[anchor]) / pageWidths[anchor];
            }
            if (pageHeights[anchor] > 0f) {
                fy = (contentFocusY - pageTops[anchor]) / pageHeights[anchor];
            }
        }

        zoom = newZoom;
        computeLayout();

        if (fx < 0f) fx = 0f;
        if (fx > 1f) fx = 1f;
        if (fy < 0f) fy = 0f;
        if (fy > 1f) fy = 1f;

        if (anchor >= 0 && anchor < pageCount) {
            scrollX = pageLefts[anchor] + fx * pageWidths[anchor] - focusX;
            scrollY = pageTops[anchor] + fy * pageHeights[anchor] - focusY;
        }
        clampScroll();
        updateCurrentPageFromScroll();
        if (!fromGesture) {
            scheduleVisibleRenders();
        }
        invalidate();
    }

    private int pageAt(float contentX, float contentY) {
        for (int i = 0; i < pageCount; i++) {
            if (contentY >= pageTops[i] && contentY <= pageTops[i] + pageHeights[i]
                    && contentX >= pageLefts[i] - sideMargin
                    && contentX <= pageLefts[i] + pageWidths[i] + sideMargin) {
                return i;
            }
        }
        // Nearest page by vertical distance.
        int best = -1;
        float bestDist = Float.MAX_VALUE;
        for (int i = 0; i < pageCount; i++) {
            float d;
            if (contentY < pageTops[i]) d = pageTops[i] - contentY;
            else if (contentY > pageTops[i] + pageHeights[i]) d = contentY - (pageTops[i] + pageHeights[i]);
            else d = 0f;
            if (d < bestDist) {
                bestDist = d;
                best = i;
            }
        }
        return best;
    }

    private void updateCurrentPageFromScroll() {
        if (doc == null || pageCount == 0) return;
        float centerY = scrollY + getHeight() / 2f;
        int page = pageAt(scrollX + getWidth() / 2f, centerY);
        if (page < 0) page = 0;
        setCurrentPage(page);
    }

    private void setCurrentPage(int page) {
        if (page == currentPage) return;
        boolean hadSelection = selecting;
        currentPage = page;
        currentText = null;
        currentTextPage = -1;
        matchBoxes.clear();
        if (hadSelection) {
            clearSelectionInternal();
        }
        mainHandler.removeCallbacks(loadTextRunnable);
        if (searchMatches != null) {
            loadCurrentPageText();
        } else {
            mainHandler.postDelayed(loadTextRunnable, 90);
        }
        if (listener != null) listener.onPageChanged(page, pageCount);
        if (!sentInitialPage) sentInitialPage = true;
        invalidate();
    }

    private void loadCurrentPageText() {
        if (doc == null || currentPage < 0 || released) return;
        if (currentText != null && currentTextPage == currentPage) {
            onPageTextReady(currentText);
            return;
        }
        final int token = ++textRequestToken;
        final int page = currentPage;
        doc.getPageText(page, text -> {
            if (released || token != textRequestToken || page != currentPage) return;
            currentText = text;
            currentTextPage = page;
            onPageTextReady(text);
            invalidate();
        });
    }

    private void onPageTextReady(PdfPageText text) {
        rebuildMatchBoxes();
        if (pendingCenterMatch != null && text != null
                && pendingCenterMatch.page == currentPage) {
            centerOnMatch(pendingCenterMatch);
            pendingCenterMatch = null;
        }
        if (pendingSelection) {
            pendingSelection = false;
            if (text == null || text.isEmpty()) {
                if (listener != null) listener.onMessage(getContext().getString(R.string.no_text_layer));
            } else {
                selectAt(pendingSelectX, pendingSelectY, true);
            }
        }
    }

    private void rebuildMatchBoxes() {
        matchBoxes.clear();
        if (searchMatches == null || currentText == null || currentText.isEmpty()) return;
        for (int i = 0; i < searchMatches.size(); i++) {
            PdfDocumentModel.SearchMatch m = searchMatches.get(i);
            if (m.page != currentText.pageIndex) continue;
            List<RectF> rects = new ArrayList<>();
            currentText.rectsForRange(m.start, m.end, rects);
            if (!rects.isEmpty()) matchBoxes.add(new MatchBox(i, rects));
        }
    }

    public void setSearchResults(List<PdfDocumentModel.SearchMatch> matches, int currentIndex) {
        searchMatches = matches;
        currentMatchIndex = currentIndex;
        pendingCenterMatch = null;
        rebuildMatchBoxes();
        if (searchMatches != null && currentMatchIndex >= 0
                && currentMatchIndex < searchMatches.size()) {
            PdfDocumentModel.SearchMatch m = searchMatches.get(currentMatchIndex);
            if (m.page != currentPage) {
                pendingCenterMatch = m;
                scrollToPage(m.page, false);
            } else if (currentText == null) {
                pendingCenterMatch = m;
                loadCurrentPageText();
            } else {
                centerOnMatch(m);
            }
        }
        invalidate();
    }

    public void showMatch(int index) {
        if (searchMatches == null || index < 0 || index >= searchMatches.size()) return;
        currentMatchIndex = index;
        PdfDocumentModel.SearchMatch m = searchMatches.get(index);
        if (m.page != currentPage) {
            pendingCenterMatch = m;
            scrollToPage(m.page, false);
        } else if (currentText == null) {
            pendingCenterMatch = m;
            loadCurrentPageText();
        } else {
            centerOnMatch(m);
        }
        invalidate();
    }

    public void clearSearch() {
        searchMatches = null;
        currentMatchIndex = -1;
        pendingCenterMatch = null;
        matchBoxes.clear();
        invalidate();
    }

    private void centerOnMatch(PdfDocumentModel.SearchMatch match) {
        if (currentText == null || match.page != currentPage) return;
        List<RectF> rects = new ArrayList<>();
        currentText.rectsForRange(match.start, match.end, rects);
        if (rects.isEmpty()) return;
        RectF r = rects.get(0);
        // Match rects are in page points; convert them to CONTENT
        // coordinates (pageLefts/pageTops) before deriving the scroll
        // offset. pageScreenRect() would give screen coordinates, which
        // already have the old scroll subtracted and must not be used
        // as the new scroll position directly.
        float sx = pageWidths[currentPage] / Math.max(1f, currentText.width);
        float sy = pageHeights[currentPage] / Math.max(1f, currentText.height);
        float cx = pageLefts[currentPage] + r.centerX() * sx;
        float cy = pageTops[currentPage] + r.centerY() * sy;
        scrollX = cx - getWidth() / 2f;
        scrollY = cy - getHeight() / 2f;
        clampScroll();
        invalidate();
        zoomToMatch(r, sx, sy);
    }

    /**
     * Zoom in on the just-centered match so that it is shown enlarged.
     * The target scale makes the match's cross-axis size (glyph height
     * for horizontal text) about 10dp on screen, at least the double-tap
     * zoom and at most 4x fit width. The current zoom is never reduced:
     * if the user already zoomed in further, only the centering above
     * applies. Zooming around the viewport center keeps the match
     * (which was just centered there) in the middle of the screen.
     */
    private void zoomToMatch(RectF r, float sx, float sy) {
        if (doc == null || getWidth() == 0 || getHeight() == 0) return;
        float crossPts = Math.min(r.width(), r.height());
        if (crossPts <= 0f) return;
        float scale = Math.min(sx, sy);
        float onScreen = crossPts * scale;
        if (onScreen <= 0f) return;
        float desired = Math.max(24f, Utils.dp(getContext(), 10f));
        float target = zoom * (desired / onScreen);
        if (target < DOUBLE_TAP_ZOOM) target = DOUBLE_TAP_ZOOM;
        if (target > 4f) target = 4f;
        if (target > zoom + 0.01f) {
            animateZoomTo(target, getWidth() / 2f, getHeight() / 2f);
        }
    }

    /**
     * Position at the center of the viewport as {page, charOffset}, with
     * charOffset = -1 when the page text is not loaded yet. Used to anchor
     * search navigation to what the user is currently looking at.
     */
    public int[] getViewportAnchor() {
        if (doc == null || pageCount == 0 || getWidth() == 0 || getHeight() == 0) {
            return null;
        }
        float cx = scrollX + getWidth() / 2f;
        float cy = scrollY + getHeight() / 2f;
        int page = pageAt(cx, cy);
        if (page < 0) page = Math.max(0, currentPage);
        int offset = -1;
        if (page >= 0 && page < pageCount && currentText != null
                && currentTextPage == page && !currentText.isEmpty()) {
            float px = (cx - pageLefts[page]) / Math.max(1f, pageWidths[page])
                    * currentText.width;
            float py = (cy - pageTops[page]) / Math.max(1f, pageHeights[page])
                    * currentText.height;
            offset = currentText.offsetAt(px, py);
        }
        return new int[]{page, offset};
    }

    private RectF pageScreenRect(int page) {
        return new RectF(pageLefts[page] - scrollX,
                pageTops[page] - scrollY,
                pageLefts[page] - scrollX + pageWidths[page],
                pageTops[page] - scrollY + pageHeights[page]);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (doc == null || pageCount == 0) return;

        for (int i = 0; i < pageCount; i++) {
            float top = pageTops[i] - scrollY;
            float bottom = top + pageHeights[i];
            if (bottom < -pageGap || top > getHeight() + pageGap) continue;
            float left = pageLefts[i] - scrollX;
            RectF rect = tempRect;
            rect.set(left, top, left + pageWidths[i], bottom);

            // A soft edge behind the page.
            canvas.drawRect(rect.left + 3, rect.top + 3, rect.right + 3, rect.bottom + 3,
                    shadowPaint());
            canvas.drawRect(rect, pagePaint);

            PageBitmap pb = bitmapCache.get(i);
            if (pb != null && !pb.bitmap.isRecycled()) {
                canvas.drawBitmap(pb.bitmap, null, rect, bitmapPaint);
            } else {
                canvas.drawText(String.valueOf(i + 1),
                        rect.centerX(), rect.centerY(), placeholderPaint);
                requestRender(i);
            }
            canvas.drawRect(rect, borderPaint);

            if (i == currentPage && currentText != null) {
                drawPageOverlays(canvas, rect);
            }
        }

        if (selecting) {
            drawSelectionHandles(canvas);
        }
        drawFastScroll(canvas);
    }

    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private Paint shadowPaint() {
        shadowPaint.setColor(0x55000000);
        return shadowPaint;
    }

    private void drawPageOverlays(Canvas canvas, RectF page) {
        float sx = page.width() / Math.max(1f, currentText.width);
        float sy = page.height() / Math.max(1f, currentText.height);

        if (!matchBoxes.isEmpty()) {
            for (MatchBox box : matchBoxes) {
                Paint paint = box.index == currentMatchIndex ? currentSearchPaint : searchPaint;
                for (RectF r : box.rects) {
                    canvas.drawRect(page.left + r.left * sx,
                            page.top + r.top * sy,
                            page.left + r.right * sx,
                            page.top + r.bottom * sy, paint);
                }
            }
        }

        if (selecting && selectionPage == currentPage && selectionText != null) {
            tempRects.clear();
            selectionText.rectsForRange(selectionStart, selectionEnd, tempRects);
            for (RectF r : tempRects) {
                canvas.drawRect(page.left + r.left * sx,
                        page.top + r.top * sy,
                        page.left + r.right * sx,
                        page.top + r.bottom * sy, selectionPaint);
            }
        }
    }

    private void drawSelectionHandles(Canvas canvas) {
        if (!selecting || selectionText == null || selectionPage != currentPage) return;
        tempRects.clear();
        selectionText.rectsForRange(selectionStart, selectionEnd, tempRects);
        if (tempRects.isEmpty()) return;
        RectF page = pageScreenRect(currentPage);
        float sx = page.width() / Math.max(1f, selectionText.width);
        float sy = page.height() / Math.max(1f, selectionText.height);
        RectF first = tempRects.get(0);
        RectF last = tempRects.get(tempRects.size() - 1);
        float startX = page.left + first.left * sx;
        float startY = page.top + first.top * sy;
        float endX = page.left + last.right * sx;
        float endY = page.top + last.bottom * sy;

        float r = handleRadius;
        canvas.drawLine(startX, startY, startX, startY - r * 1.4f, handleStroke);
        canvas.drawCircle(startX, startY - r * 1.4f, r, handleFill);
        canvas.drawCircle(startX, startY - r * 1.4f, r, handleStroke);

        canvas.drawLine(endX, endY, endX, endY + r * 1.4f, handleStroke);
        canvas.drawCircle(endX, endY + r * 1.4f, r, handleFill);
        canvas.drawCircle(endX, endY + r * 1.4f, r, handleStroke);
    }

    private boolean fastScrollGeometry() {
        if (pageCount == 0 || getWidth() <= 0 || getHeight() <= 0) return false;
        float thumbH = fastScrollThumbHeight;
        float top = topInset;
        float bottom = getHeight() - bottomInset;
        if (bottom - top < thumbH) return false;
        float frac = maxScrollY > 0f
                ? Math.max(0f, Math.min(1f, scrollY / maxScrollY)) : 0f;
        float cy = top + thumbH / 2f + frac * (bottom - top - thumbH);
        float left = getWidth() - fastScrollInset - fastScrollWidth;
        fastScrollRect.set(left, cy - thumbH / 2f,
                left + fastScrollWidth, cy + thumbH / 2f);
        return true;
    }

    private void drawFastScroll(Canvas canvas) {
        if (fastScrollAlpha <= 0.01f || !fastScrollGeometry()) return;
        fastScrollPaint.setAlpha((int) (220 * fastScrollAlpha));
        float radius = fastScrollWidth / 2f;
        canvas.drawRoundRect(fastScrollRect, radius, radius, fastScrollPaint);
    }

    private boolean hitFastScroll(float x, float y) {
        if (fastScrollAlpha < 0.2f || !fastScrollGeometry()) return false;
        float pad = fastScrollTouchPad;
        return x >= fastScrollRect.left - pad && x <= getWidth()
                && y >= fastScrollRect.top - pad
                && y <= fastScrollRect.bottom + pad;
    }

    private void handleFastScrollDrag(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            fastScrollDragging = false;
            scheduleFastScrollHide();
            return;
        }
        if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_MOVE) return;
        float thumbH = fastScrollThumbHeight;
        float trackTop = topInset + thumbH / 2f;
        float trackBottom = getHeight() - bottomInset - thumbH / 2f;
        if (trackBottom <= trackTop) return;
        float frac = (event.getY() - trackTop) / (trackBottom - trackTop);
        if (frac < 0f) frac = 0f;
        if (frac > 1f) frac = 1f;
        scrollY = frac * maxScrollY;
        clampScroll();
        updateCurrentPageFromScroll();
        scheduleVisibleRenders();
        invalidate();
    }

    private void showFastScroll() {
        if (fastScrollDragging) return;
        mainHandler.removeCallbacks(hideFastScrollRunnable);
        if (fastScrollAlpha < 0.99f && fastScrollAnimator == null) {
            animateFastScroll(1f);
        }
        mainHandler.postDelayed(hideFastScrollRunnable, FAST_SCROLL_HIDE_DELAY);
    }

    private void scheduleFastScrollHide() {
        mainHandler.removeCallbacks(hideFastScrollRunnable);
        mainHandler.postDelayed(hideFastScrollRunnable, FAST_SCROLL_HIDE_DELAY);
    }

    private void animateFastScroll(final float target) {
        if (fastScrollAnimator != null) fastScrollAnimator.cancel();
        fastScrollAnimator = ValueAnimator.ofFloat(fastScrollAlpha, target);
        fastScrollAnimator.setDuration(160);
        fastScrollAnimator.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                fastScrollAlpha = (Float) animation.getAnimatedValue();
                invalidate();
            }
        });
        fastScrollAnimator.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (fastScrollAnimator == animation) fastScrollAnimator = null;
            }
        });
        fastScrollAnimator.start();
    }

    private void requestRender(int page) {
        if (doc == null || released || page < 0 || page >= pageCount) return;
        if (rendering.contains(page)) return;
        PageBitmap cached = bitmapCache.get(page);
        float desiredWidth = Math.min(pageWidths[page], MAX_BITMAP_WIDTH);
        if (cached != null && cached.bitmap != null && !cached.bitmap.isRecycled()
                && cached.bitmap.getWidth() >= desiredWidth * 0.85f) {
            return;
        }
        rendering.add(page);
        final float desired = desiredWidth;
        renderExecutor.execute(() -> {
            Bitmap bitmap = null;
            final int generation = renderGeneration;
            try {
                if (released) return;
                boolean pdfBox = doc.usesPdfBox(page);
                PdfRenderer.Page pdfPage = null;
                float pw;
                float ph;
                try {
                    if (pdfBox) {
                        pw = Math.max(1f, doc.getPageWidthPts(page));
                        ph = Math.max(1f, doc.getPageHeightPts(page));
                    } else {
                        pdfPage = doc.getRenderer().openPage(page);
                        pw = Math.max(1f, pdfPage.getWidth());
                        ph = Math.max(1f, pdfPage.getHeight());
                    }
                    float scale = desired / pw;
                    long pixels = (long) (pw * scale) * (long) (ph * scale);
                    if (pixels > MAX_BITMAP_PIXELS) {
                        scale *= Math.sqrt((double) MAX_BITMAP_PIXELS / (double) pixels);
                    }
                    int w = Math.max(1, Math.round(pw * scale));
                    int h = Math.max(1, Math.round(ph * scale));
                    if (w > MAX_BITMAP_WIDTH) {
                        float k = MAX_BITMAP_WIDTH / (float) w;
                        w = MAX_BITMAP_WIDTH;
                        h = Math.max(1, Math.round(h * k));
                    }
                    if (h > MAX_BITMAP_HEIGHT) {
                        float k = MAX_BITMAP_HEIGHT / (float) h;
                        h = MAX_BITMAP_HEIGHT;
                        w = Math.max(1, Math.round(w * k));
                    }
                    bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    bitmap.eraseColor(Color.WHITE);
                    if (pdfBox) {
                        doc.renderPdfBoxPage(page, bitmap);
                    } else {
                        Matrix matrix = new Matrix();
                        matrix.setScale(w / pw, h / ph);
                        pdfPage.render(bitmap, null, matrix,
                                PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                    }
                } finally {
                    if (pdfPage != null) pdfPage.close();
                }
            } catch (Throwable t) {
                if (bitmap != null) {
                    bitmap.recycle();
                    bitmap = null;
                }
            }
            final Bitmap result = bitmap;
            mainHandler.post(() -> {
                boolean current = generation == renderGeneration;
                if (current) rendering.remove(page);
                if (released || !current) {
                    if (result != null) result.recycle();
                    return;
                }
                if (result != null) {
                    bitmapCache.put(page, new PageBitmap(result));
                }
                invalidate();
            });
        });
    }

    private void scheduleVisibleRenders() {
        if (doc == null) return;
        float margin = getHeight() * 0.5f;
        for (int i = 0; i < pageCount; i++) {
            float top = pageTops[i] - scrollY;
            float bottom = top + pageHeights[i];
            if (bottom >= -margin && top <= getHeight() + margin) {
                requestRender(i);
            }
        }
    }

    private void scrollBy(float dx, float dy) {
        scrollX += dx;
        scrollY += dy;
        clampScroll();
        int oldPage = currentPage;
        updateCurrentPageFromScroll();
        if (oldPage != currentPage) {
            scheduleVisibleRenders();
        }
        showFastScroll();
        invalidate();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (doc == null) return false;
        int action = event.getActionMasked();

        if (action == MotionEvent.ACTION_DOWN) {
            scroller.forceFinished(true);
            cancelZoomAnimation();
            if (velocityTracker != null) {
                velocityTracker.recycle();
                velocityTracker = null;
            }
            if (selecting && hitSelectionHandle(event.getX(), event.getY())) {
                return true;
            }
            if (hitFastScroll(event.getX(), event.getY())) {
                fastScrollDragging = true;
                mainHandler.removeCallbacks(hideFastScrollRunnable);
                animateFastScroll(1f);
                handleFastScrollDrag(event);
                return true;
            }
        }

        if (fastScrollDragging) {
            handleFastScrollDrag(event);
            return true;
        }

        if (dragMode != 0) {
            handleSelectionDrag(event);
            return true;
        }

        scaleDetector.onTouchEvent(event);
        if (scaleDetector.isInProgress()) {
            scaling = true;
            if (velocityTracker != null) {
                velocityTracker.recycle();
                velocityTracker = null;
            }
            return true;
        }
        if (scaling && action == MotionEvent.ACTION_UP) {
            scaling = false;
            scheduleVisibleRenders();
            invalidate();
        }

        gestureDetector.onTouchEvent(event);

        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (scaling) {
                scaling = false;
                scheduleVisibleRenders();
            }
            if (velocityTracker != null) {
                velocityTracker.recycle();
                velocityTracker = null;
            }
        }
        return true;
    }

    private boolean hitSelectionHandle(float screenX, float screenY) {
        if (!selecting || selectionText == null || selectionPage != currentPage) return false;
        tempRects.clear();
        selectionText.rectsForRange(selectionStart, selectionEnd, tempRects);
        if (tempRects.isEmpty()) return false;
        RectF page = pageScreenRect(currentPage);
        float sx = page.width() / Math.max(1f, selectionText.width);
        float sy = page.height() / Math.max(1f, selectionText.height);
        RectF first = tempRects.get(0);
        RectF last = tempRects.get(tempRects.size() - 1);
        float startX = page.left + first.left * sx;
        float startY = page.top + first.top * sy - handleRadius * 1.4f;
        float endX = page.left + last.right * sx;
        float endY = page.top + last.bottom * sy + handleRadius * 1.4f;
        float hit = handleRadius * 2.6f;
        if (Math.hypot(screenX - startX, screenY - startY) <= hit) {
            dragMode = 1;
            return true;
        }
        if (Math.hypot(screenX - endX, screenY - endY) <= hit) {
            dragMode = 2;
            return true;
        }
        return false;
    }

    private void handleSelectionDrag(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            dragMode = 0;
            return;
        }
        if (action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_DOWN) return;
        float y = event.getY();
        if (y < topInset + Utils.dp(getContext(), 36)) {
            scrollBy(0, -Utils.dp(getContext(), 6));
        } else if (y > getHeight() - bottomInset - Utils.dp(getContext(), 36)) {
            scrollBy(0, Utils.dp(getContext(), 6));
        }
        if (selectionText == null || selectionPage != currentPage) return;
        RectF page = pageScreenRect(currentPage);
        float sx = page.width() / Math.max(1f, selectionText.width);
        float sy = page.height() / Math.max(1f, selectionText.height);
        float px = (event.getX() - page.left) / sx;
        float py = (event.getY() - page.top) / sy;
        int offset = selectionText.offsetAt(px, py);
        if (dragMode == 1) {
            selectionStart = offset;
            if (selectionStart > selectionEnd) {
                int t = selectionStart;
                selectionStart = selectionEnd;
                selectionEnd = t;
                dragMode = 2;
            }
        } else if (dragMode == 2) {
            selectionEnd = offset;
            if (selectionEnd < selectionStart) {
                int t = selectionEnd;
                selectionEnd = selectionStart;
                selectionStart = t;
                dragMode = 1;
            }
        }
        if (selectionStart == selectionEnd && selectionEnd < selectionText.text.length()) {
            selectionEnd++;
        }
        notifySelection();
        invalidate();
    }

    private void selectAt(float screenX, float screenY, boolean fromLongPress) {
        if (currentText == null || currentText.isEmpty()) {
            if (listener != null) {
                listener.onMessage(getContext().getString(R.string.no_text_layer));
            }
            return;
        }
        RectF page = pageScreenRect(currentPage);
        if (screenX < page.left || screenX > page.right
                || screenY < page.top || screenY > page.bottom) {
            return;
        }
        float sx = page.width() / Math.max(1f, currentText.width);
        float sy = page.height() / Math.max(1f, currentText.height);
        float px = (screenX - page.left) / sx;
        float py = (screenY - page.top) / sy;
        int offset = currentText.offsetAt(px, py);
        int[] range = currentText.wordRangeAt(offset);
        if (range == null) {
            clearSelectionInternal();
            return;
        }
        selecting = true;
        selectionPage = currentPage;
        selectionText = currentText;
        selectionStart = range[0];
        selectionEnd = range[1];
        if (fromLongPress) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        notifySelection();
        invalidate();
    }

    private boolean selectionActionShown;

    private void notifySelection() {
        if (selectionText == null) return;
        String text = selectionText.substring(selectionStart, selectionEnd);
        if (text.isEmpty()) {
            clearSelectionInternal();
            return;
        }
        selectionActionShown = true;
        if (listener != null) listener.onSelectionChanged(text);
    }

    private void clearSelectionInternal() {
        boolean was = selecting;
        selecting = false;
        selectionPage = -1;
        selectionStart = 0;
        selectionEnd = 0;
        selectionText = null;
        dragMode = 0;
        if (was && selectionActionShown && listener != null) {
            listener.onSelectionCleared();
        }
        selectionActionShown = false;
        invalidate();
    }

    public void clearSelection() {
        clearSelectionInternal();
    }

    public void selectAll() {
        if (currentText == null || currentText.isEmpty()) {
            if (listener != null) {
                listener.onMessage(getContext().getString(R.string.no_text_layer));
            }
            return;
        }
        selecting = true;
        selectionPage = currentPage;
        selectionText = currentText;
        selectionStart = 0;
        selectionEnd = currentText.text.length();
        notifySelection();
        invalidate();
    }

    public String getSelectedText() {
        if (!selecting || selectionText == null) return "";
        return selectionText.substring(selectionStart, selectionEnd);
    }

    public int getCurrentPage() {
        return Math.max(0, currentPage);
    }

    private final class GestureListener extends GestureDetector.SimpleOnGestureListener {
        @Override
        public boolean onDown(MotionEvent e) {
            return true;
        }

        @Override
        public boolean onScroll(MotionEvent e1, MotionEvent e2, float distanceX, float distanceY) {
            if (scaling || scaleDetector.isInProgress()) return false;
            scrollBy(distanceX, distanceY);
            return true;
        }

        @Override
        public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
            if (scaling) return false;
            if (scrollY <= 0 && velocityY > 0) return false;
            if (scrollY >= maxScrollY && velocityY < 0) return false;
            scroller.fling((int) scrollX, (int) scrollY,
                    (int) -velocityX, (int) -velocityY,
                    0, (int) maxScrollX, 0, (int) maxScrollY);
            showFastScroll();
            postInvalidateOnAnimation();
            return true;
        }

        @Override
        public void onLongPress(MotionEvent e) {
            if (scaling) return;
            if (currentText == null) {
                pendingSelection = true;
                pendingSelectX = e.getX();
                pendingSelectY = e.getY();
                if (currentPage < 0) return;
                if (listener != null) {
                    listener.onMessage(getContext().getString(R.string.text_loading));
                }
                loadCurrentPageText();
            } else {
                selectAt(e.getX(), e.getY(), true);
            }
        }

        @Override
        public boolean onSingleTapConfirmed(MotionEvent e) {
            if (selecting) {
                clearSelectionInternal();
                return true;
            }
            if (listener != null) listener.onToggleChrome();
            return true;
        }

        @Override
        public boolean onDoubleTap(MotionEvent e) {
            if (doc == null) return false;
            // Drive: tap from fit width zooms to 2x fit width; tapping again
            // (or from any other zoom level) returns to fit width.
            float target = 1f;
            if (Math.abs(1f - zoom) < 0.25f) target = DOUBLE_TAP_ZOOM;
            if (Math.abs(target - zoom) < 0.25f) target = 1f;
            animateZoomTo(target, e.getX(), e.getY());
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            return true;
        }
    }

    private final class ScaleListener extends ScaleGestureDetector.SimpleOnScaleGestureListener {
        @Override
        public boolean onScaleBegin(ScaleGestureDetector detector) {
            scaling = true;
            scaleStartZoom = zoom;
            cancelZoomAnimation();
            scroller.forceFinished(true);
            showFastScroll();
            return true;
        }

        @Override
        public boolean onScale(ScaleGestureDetector detector) {
            float factor = detector.getScaleFactor();
            if (!Float.isNaN(factor) && factor > 0f) {
                setZoom(zoom * factor, detector.getFocusX(), detector.getFocusY(), true);
                showFastScroll();
            }
            return true;
        }

        @Override
        public void onScaleEnd(ScaleGestureDetector detector) {
            scaling = false;
            scheduleVisibleRenders();
            invalidate();
        }
    }

    @Override
    public void computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollX = scroller.getCurrX();
            scrollY = scroller.getCurrY();
            int oldPage = currentPage;
            updateCurrentPageFromScroll();
            if (oldPage != currentPage) scheduleVisibleRenders();
            showFastScroll();
            postInvalidateOnAnimation();
        }
    }

    public boolean isAtFitWidth() {
        return Math.abs(zoom - 1f) < 0.01f;
    }
}
