package com.opencode.pdfreader;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * DjVu rendering via the bundled libdjvulibre (JNI). Pages are rendered
 * on demand (one at a time) so large books do not exhaust memory; up to
 * three pages are prefetched in parallel, each on its own document
 * session (shared dictionaries are decoded once per session).
 */
final class DjvuParser {
    private static final String TAG = "DjvuParser";
    private static boolean loaded;
    private static volatile String loadError = "";

    static {
        tryLoad(null);
    }

    /**
     * Loads the DjVu native libraries, explicitly preloading
     * dependencies by absolute path first. A plain
     * loadLibrary("djvurender") can fail in an app process when the
     * linker resolves libdjvulibre's versioned dependencies
     * (libjpeg.so.8, libz.so.1) to incompatible system copies;
     * loading our bundled copies first registers them by SONAME so
     * the bundled libdjvulibre binds to them. Safe to call repeatedly.
     */
    static synchronized void ensureLoaded(Context context) {
        if (!loaded) tryLoad(context);
    }

    private static void tryLoad(Context context) {
        if (loaded) return;
        // Android's app linker namespace does not search the app lib
        // dir for transitive DT_NEEDED entries, and versioned sonames
        // (libjpeg.so.8, libz.so.1) cannot be found by loadLibrary
        // under their versioned file names. Bundled libraries are
        // therefore shipped under unversioned file names (their ELF
        // SONAMEs are unchanged) and preloaded here in dependency
        // order by base name, which registers them by SONAME for the
        // subsequent dependent loads.
        String[] preload = {"jpeg", "z", "c++_shared", "iconv", "djvulibre"};
        for (String name : preload) {
            try {
                System.loadLibrary(name);
            } catch (Throwable t) {
                loadError = String.valueOf(t);
            }
        }
        try {
            System.loadLibrary("djvurender");
            loaded = true;
            return;
        } catch (Throwable t) {
            loadError = String.valueOf(t);
            Log.w(TAG, "loadLibrary(djvurender) failed, retrying with explicit dependency load", t);
        }
        java.util.List<String> dirs = new java.util.ArrayList<>();
        if (context != null) {
            try {
                String dir = context.getApplicationInfo().nativeLibraryDir;
                if (dir != null && !dir.isEmpty()) dirs.add(dir);
            } catch (Throwable ignored) {
            }
        }
        String path = System.getProperty("java.library.path");
        if (path != null) {
            for (String d : path.split(java.io.File.pathSeparator)) {
                if (!d.isEmpty() && !dirs.contains(d)) dirs.add(d);
            }
        }
        String[] deps = {"libdjvulibre.so", "libjpeg.so", "libz.so", "libc++_shared.so"};
        for (String dir : dirs) {
            for (String dep : deps) {
                try {
                    System.load(new File(dir, dep).getAbsolutePath());
                } catch (Throwable ignored) {
                }
            }
            try {
                System.loadLibrary("djvurender");
                loaded = true;
                return;
            } catch (Throwable t) {
                loadError = String.valueOf(t);
                Log.w(TAG, "retry loadLibrary(djvurender) from " + dir + " failed", t);
            }
            try {
                File lib = new File(dir, "libdjvurender.so");
                if (lib.isFile()) {
                    System.load(lib.getAbsolutePath());
                    loaded = true;
                    return;
                }
            } catch (Throwable t) {
                loadError = String.valueOf(t);
                Log.w(TAG, "explicit load of libdjvurender.so from " + dir + " failed", t);
            }
        }
    }

    private DjvuParser() {
    }

    static native long nativeOpen(String path);

    static native void nativeClose(long handle);

    static native int nativePageCountHandle(long handle);

    static native int[] nativeRenderPageHandle(long handle, int page, int targetW);

    static native int nativePageCount(String path);

    static boolean isAvailable() {
        return loaded;
    }

    static String loadError() {
        return loadError;
    }

    static int pageCount(File file) {
        if (!loaded) return -1;
        try {
            return nativePageCount(file.getAbsolutePath());
        } catch (Throwable t) {
            return -1;
        }
    }

    static Bitmap renderPage(long handle, int page, int targetW) {
        int tw = Math.max(16, targetW);
        for (int attempt = 0; attempt < 3; attempt++) {
            int[] px;
            try {
                px = nativeRenderPageHandle(handle, page, tw);
            } catch (Throwable t) {
                return null;
            }
            if (px != null && px.length >= tw && px.length % tw == 0) {
                int h = px.length / tw;
                if (h <= 0 || h > 20000) return null;
                return Bitmap.createBitmap(px, tw, h, Bitmap.Config.ARGB_8888);
            }
            tw /= 2;
        }
        return null;
    }

    static final class PageIterator implements Iterator<Bitmap>, AutoCloseable {
        private final File file;
        private final int count;
        private final int targetW;
        private final ExecutorService pool;
        private final ArrayDeque<Future<Bitmap>> pending = new ArrayDeque<>();
        private final List<Long> handles =
                Collections.synchronizedList(new ArrayList<>());
        private final ThreadLocal<Long> threadHandles = new ThreadLocal<>();
        private int nextPage;
        private Bitmap prefetched;

        PageIterator(File file, int count, int targetW) {
            this.file = file;
            this.count = Math.max(0, count);
            this.targetW = targetW;
            this.pool = Executors.newFixedThreadPool(3);
        }

        boolean isOpen() {
            return loaded;
        }

        private Bitmap renderOnWorker(int page) {
            Long h = threadHandles.get();
            if (h == null || h == 0L) {
                long opened = 0;
                if (loaded) {
                    try {
                        opened = nativeOpen(file.getAbsolutePath());
                    } catch (Throwable ignored) {
                    }
                }
                threadHandles.set(opened);
                if (opened != 0) handles.add(opened);
                h = opened;
            }
            if (h == 0L) return null;
            return renderPage(h, page, targetW);
        }

        private void fillAhead() {
            while (pending.size() < 3 && nextPage < count) {
                final int page = nextPage++;
                pending.add(pool.submit(new Callable<Bitmap>() {
                    @Override
                    public Bitmap call() {
                        return renderOnWorker(page);
                    }
                }));
            }
        }

        @Override
        public boolean hasNext() {
            if (prefetched != null) return true;
            while (true) {
                fillAhead();
                if (pending.isEmpty()) return false;
                try {
                    Bitmap bmp = pending.poll().get();
                    if (bmp != null) {
                        prefetched = bmp;
                        return true;
                    }
                } catch (Exception e) {
                    // Missing/failed page: move on to the next one.
                }
            }
        }

        @Override
        public Bitmap next() {
            if (!hasNext()) throw new NoSuchElementException();
            Bitmap bmp = prefetched;
            prefetched = null;
            return bmp;
        }

        @Override
        public void close() {
            pool.shutdownNow();
            synchronized (handles) {
                for (Long h : handles) {
                    try {
                        nativeClose(h);
                    } catch (Throwable ignored) {
                    }
                }
                handles.clear();
            }
            if (prefetched != null) {
                prefetched.recycle();
                prefetched = null;
            }
        }
    }
}
