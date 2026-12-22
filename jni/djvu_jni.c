#include <jni.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <libdjvu/ddjvuapi.h>

typedef struct {
    ddjvu_context_t *ctx;
    ddjvu_document_t *doc;
} Session;

static void pump_messages(ddjvu_context_t *ctx, int wait_for_one) {
    if (wait_for_one) {
        ddjvu_message_wait(ctx);
    }
    while (ddjvu_message_peek(ctx) != NULL) {
        ddjvu_message_pop(ctx);
    }
}

static int wait_page_count(ddjvu_context_t *ctx, ddjvu_document_t *doc) {
    int guard = 0;
    while (guard++ < 100000) {
        if (ddjvu_document_decoding_done(doc)) break;
        if (ddjvu_document_decoding_error(doc)) break;
        pump_messages(ctx, 1);
    }
    int n = ddjvu_document_get_pagenum(doc);
    return n > 0 ? n : -1;
}

static Session *open_session(const char *path) {
    ddjvu_context_t *ctx = ddjvu_context_create("pdfreader");
    if (ctx == NULL) return NULL;
    ddjvu_document_t *doc = ddjvu_document_create_by_filename(ctx, path, 0);
    if (doc == NULL) {
        ddjvu_context_release(ctx);
        return NULL;
    }
    Session *s = (Session *) malloc(sizeof(Session));
    if (s == NULL) {
        ddjvu_document_release(doc);
        ddjvu_context_release(ctx);
        return NULL;
    }
    s->ctx = ctx;
    s->doc = doc;
    return s;
}

static void close_session(Session *s) {
    if (s == NULL) return;
    if (s->doc) ddjvu_document_release(s->doc);
    if (s->ctx) ddjvu_context_release(s->ctx);
    free(s);
}

static jintArray render_with_doc(JNIEnv *env, ddjvu_context_t *ctx,
                                 ddjvu_document_t *doc, jint pageNo,
                                 jint targetW) {
    jintArray result = NULL;
    ddjvu_page_t *page = NULL;
    ddjvu_format_t *fmt = NULL;
    unsigned char *rgb = NULL;
    jint *argb = NULL;
    ddjvu_pageinfo_t info;
    ddjvu_status_t r;
    int guard = 0;
    while ((r = ddjvu_document_get_pageinfo(doc, pageNo, &info)) < DDJVU_JOB_OK) {
        if (r >= DDJVU_JOB_FAILED || guard++ > 10000) goto done;
        pump_messages(ctx, 1);
    }
    if (info.width <= 0 || info.height <= 0) goto done;
    page = ddjvu_page_create_by_pageno(doc, pageNo);
    if (page == NULL) goto done;
    guard = 0;
    while (!ddjvu_page_decoding_done(page)) {
        if (ddjvu_page_decoding_error(page) || guard++ > 100000) goto done;
        pump_messages(ctx, 1);
    }
    if (ddjvu_page_decoding_error(page)) goto done;

    int pw = info.width;
    int ph = info.height;
    if (info.rotation == 1 || info.rotation == 3) {
        int t = pw; pw = ph; ph = t;
    }
    int tw = targetW > 0 ? targetW : pw;
    if (tw > 3600) tw = 3600;
    if (tw <= 0) tw = pw;
    int th = (int) ((double) ph * tw / pw + 0.5);
    if (th <= 0) th = 1;
    if ((long) tw * th > 40000000L) goto done;
    rgb = (unsigned char *) malloc((size_t) tw * th * 3);
    argb = (jint *) malloc((size_t) tw * th * sizeof(jint));
    if (rgb == NULL || argb == NULL) goto done;
    fmt = ddjvu_format_create(DDJVU_FORMAT_RGB24, 0, 0);
    if (fmt == NULL) goto done;
    ddjvu_format_set_row_order(fmt, 1);
    {
        ddjvu_rect_t rect;
        rect.x = 0;
        rect.y = 0;
        rect.w = (unsigned int) tw;
        rect.h = (unsigned int) th;
        ddjvu_page_render(page, DDJVU_RENDER_COLOR, &rect, &rect, fmt,
                          (unsigned long) tw * 3, (char *) rgb);
    }
    {
        long total = (long) tw * th;
        long i;
        for (i = 0; i < total; i++) {
            int r8 = rgb[i * 3];
            int g8 = rgb[i * 3 + 1];
            int b8 = rgb[i * 3 + 2];
            argb[i] = (jint) ((0xFF << 24) | (r8 << 16) | (g8 << 8) | b8);
        }
    }
    result = (*env)->NewIntArray(env, (jsize) ((long) tw * th));
    if (result != NULL) {
        (*env)->SetIntArrayRegion(env, result, 0,
                                  (jsize) ((long) tw * th), argb);
    }
done:
    if (fmt) ddjvu_format_release(fmt);
    if (rgb) free(rgb);
    if (argb) free(argb);
    if (page) ddjvu_page_release(page);
    return result;
}

JNIEXPORT jlong JNICALL
Java_com_opencode_pdfreader_DjvuParser_nativeOpen(JNIEnv *env, jclass clazz,
                                                  jstring jpath) {
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (path == NULL) return 0;
    Session *s = open_session(path);
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return (jlong) (uintptr_t) s;
}

JNIEXPORT void JNICALL
Java_com_opencode_pdfreader_DjvuParser_nativeClose(JNIEnv *env, jclass clazz,
                                                    jlong handle) {
    close_session((Session *) (uintptr_t) handle);
}

JNIEXPORT jint JNICALL
Java_com_opencode_pdfreader_DjvuParser_nativePageCountHandle(JNIEnv *env,
                                                             jclass clazz,
                                                             jlong handle) {
    Session *s = (Session *) (uintptr_t) handle;
    if (s == NULL || s->doc == NULL) return -1;
    return wait_page_count(s->ctx, s->doc);
}

JNIEXPORT jintArray JNICALL
Java_com_opencode_pdfreader_DjvuParser_nativeRenderPageHandle(
        JNIEnv *env, jclass clazz, jlong handle, jint pageNo, jint targetW) {
    Session *s = (Session *) (uintptr_t) handle;
    if (s == NULL || s->doc == NULL) return NULL;
    return render_with_doc(env, s->ctx, s->doc, pageNo, targetW);
}

JNIEXPORT jint JNICALL
Java_com_opencode_pdfreader_DjvuParser_nativePageCount(JNIEnv *env, jclass clazz,
                                                       jstring jpath) {
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (path == NULL) return -1;
    Session *s = open_session(path);
    int count = -1;
    if (s != NULL) {
        count = wait_page_count(s->ctx, s->doc);
        close_session(s);
    }
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return count;
}
