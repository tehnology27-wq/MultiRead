/*
 * JNI bridge to CHMLib: opens a .chm (ITSF) archive, lists its files and
 * reads individual objects (HTML topics, images, #SYSTEM). Used by ChmParser.
 *
 * Paths are passed as raw byte arrays / ISO-8859-1 bytes so that legacy
 * (non-UTF-8) entry names survive unchanged.
 *
 * Build (Termux, aarch64-linux-android):
 *   clang -O2 -shared -fPIC -DCHM_USE_PREAD -DCHM_USE_IO64 \
 *     -I$PREFIX/include -o libchmjni.so chm_jni.c \
 *     chmlib/chm_lib.c chmlib/lzx.c
 */
#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "chmlib/chm_lib.h"

#define MAX_OBJECT (64u * 1024u * 1024u)

struct Buffer {
    unsigned char *data;
    size_t len;
    size_t cap;
    int failed;
};

static int buf_append(struct Buffer *b, const void *data, size_t n) {
    if (b->failed) return 0;
    if (b->len + n > b->cap) {
        size_t cap = b->cap ? b->cap : 4096;
        while (cap < b->len + n) {
            if (cap > (size_t) -1 / 2) {
                b->failed = 1;
                return 0;
            }
            cap *= 2;
        }
        unsigned char *p = (unsigned char *) realloc(b->data, cap);
        if (p == NULL) {
            b->failed = 1;
            return 0;
        }
        b->data = p;
        b->cap = cap;
    }
    memcpy(b->data + b->len, data, n);
    b->len += n;
    return 1;
}

static int list_callback(struct chmFile *h, struct chmUnitInfo *ui, void *context) {
    struct Buffer *out = (struct Buffer *) context;
    const char *path;
    size_t plen;
    char num[32];
    int nlen;
    size_t i;

    (void) h;
    if (!(ui->flags & CHM_ENUMERATE_FILES)) return CHM_ENUMERATOR_CONTINUE;
    path = ui->path;
    if (path == NULL || path[0] == '\0') return CHM_ENUMERATOR_CONTINUE;
    plen = strlen(path);
    for (i = 0; i < plen; i++) {
        unsigned char c = (unsigned char) path[i];
        if (c == '\n' || c == '\r' || c == '\t') return CHM_ENUMERATOR_CONTINUE;
    }
    nlen = snprintf(num, sizeof(num), "%llu", (unsigned long long) ui->length);
    if (nlen < 0) return CHM_ENUMERATOR_CONTINUE;
    if (!buf_append(out, path, plen)) return CHM_ENUMERATOR_FAILURE;
    if (!buf_append(out, "\t", 1)) return CHM_ENUMERATOR_FAILURE;
    if (!buf_append(out, num, (size_t) nlen)) return CHM_ENUMERATOR_FAILURE;
    if (!buf_append(out, "\n", 1)) return CHM_ENUMERATOR_FAILURE;
    return CHM_ENUMERATOR_CONTINUE;
}

JNIEXPORT jlong JNICALL
Java_com_opencode_pdfreader_ChmParser_nativeOpen(JNIEnv *env, jclass clazz,
                                                 jstring path) {
    const char *p;
    struct chmFile *h;

    (void) clazz;
    if (path == NULL) return 0;
    p = (*env)->GetStringUTFChars(env, path, NULL);
    if (p == NULL) return 0;
    h = chm_open(p);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return (jlong) (intptr_t) h;
}

JNIEXPORT void JNICALL
Java_com_opencode_pdfreader_ChmParser_nativeClose(JNIEnv *env, jclass clazz,
                                                  jlong handle) {
    (void) env;
    (void) clazz;
    if (handle != 0) chm_close((struct chmFile *) (intptr_t) handle);
}

JNIEXPORT jbyteArray JNICALL
Java_com_opencode_pdfreader_ChmParser_nativeList(JNIEnv *env, jclass clazz,
                                                 jlong handle) {
    struct chmFile *h = (struct chmFile *) (intptr_t) handle;
    struct Buffer out;
    jbyteArray result;

    (void) clazz;
    if (h == NULL) return NULL;
    memset(&out, 0, sizeof(out));
    chm_enumerate(h, CHM_ENUMERATE_FILES | CHM_ENUMERATE_NORMAL
                     | CHM_ENUMERATE_META | CHM_ENUMERATE_SPECIAL,
                  list_callback, &out);
    if (out.failed) {
        free(out.data);
        return NULL;
    }
    result = (*env)->NewByteArray(env, (jsize) out.len);
    if (result != NULL && out.len > 0) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize) out.len,
                                   (const jbyte *) out.data);
    }
    free(out.data);
    return result;
}

JNIEXPORT jbyteArray JNICALL
Java_com_opencode_pdfreader_ChmParser_nativeRead(JNIEnv *env, jclass clazz,
                                                 jlong handle, jbyteArray name) {
    struct chmFile *h = (struct chmFile *) (intptr_t) handle;
    struct chmUnitInfo ui;
    jbyte *nameBytes;
    jsize nameLen;
    char *path;
    unsigned char *buffer = NULL;
    jbyteArray result = NULL;
    LONGINT64 got;

    (void) clazz;
    if (h == NULL || name == NULL) return NULL;
    nameLen = (*env)->GetArrayLength(env, name);
    if (nameLen <= 0 || nameLen > 4096) return NULL;
    nameBytes = (*env)->GetByteArrayElements(env, name, NULL);
    if (nameBytes == NULL) return NULL;
    path = (char *) malloc((size_t) nameLen + 1);
    if (path == NULL) {
        (*env)->ReleaseByteArrayElements(env, name, nameBytes, JNI_ABORT);
        return NULL;
    }
    memcpy(path, nameBytes, (size_t) nameLen);
    path[nameLen] = '\0';
    (*env)->ReleaseByteArrayElements(env, name, nameBytes, JNI_ABORT);

    if (chm_resolve_object(h, path, &ui) != CHM_RESOLVE_SUCCESS
            || ui.length > (LONGUINT64) MAX_OBJECT) {
        free(path);
        return NULL;
    }
    free(path);

    size_t len = (size_t) ui.length;
    buffer = (unsigned char *) malloc(len > 0 ? len : 1);
    if (buffer == NULL) return NULL;
    if (len > 0) {
        got = chm_retrieve_object(h, &ui, buffer, 0, (LONGINT64) len);
        if (got < 0 || (LONGUINT64) got != ui.length) {
            free(buffer);
            return NULL;
        }
    }
    result = (*env)->NewByteArray(env, (jsize) len);
    if (result != NULL && len > 0) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize) len,
                                   (const jbyte *) buffer);
    }
    free(buffer);
    return result;
}
