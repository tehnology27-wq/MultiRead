/*
 * JNI bridge to libarchive: lists ZIP/RAR entries and extracts one
 * entry to a file. Used by ArchiveActivity to browse archives.
 *
 * Build (Termux, aarch64-linux-android):
 *   clang -O1 -shared -fPIC -o libarchivejni.so archive_jni.c \
 *     -I$PREFIX/include -L$PREFIX/lib -larchive -llog
 */
#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "archive.h"
#include "archive_entry.h"

struct strbuf {
    char *data;
    size_t len;
    size_t cap;
};

static int buf_put(struct strbuf *b, const char *s, size_t n) {
    if (b->len + n + 1 > b->cap) {
        size_t cap = b->cap ? b->cap : 4096;
        while (cap < b->len + n + 1) cap *= 2;
        char *p = (char *) realloc(b->data, cap);
        if (p == NULL) return -1;
        b->data = p;
        b->cap = cap;
    }
    memcpy(b->data + b->len, s, n);
    b->len += n;
    b->data[b->len] = '\0';
    return 0;
}

static struct archive *open_archive(const char *path) {
    struct archive *a = archive_read_new();
    if (a == NULL) return NULL;
    archive_read_support_format_zip(a);
    archive_read_support_format_rar(a);
    archive_read_support_format_rar5(a);
    archive_read_support_filter_none(a);
    archive_read_set_options(a, "zip:charset=CP866");
    archive_read_set_options(a, "rar:charset=CP866");
    archive_read_add_passphrase(a, "");
    if (archive_read_open_filename(a, path, 10240) != ARCHIVE_OK) {
        archive_read_free(a);
        return NULL;
    }
    return a;
}

JNIEXPORT jstring JNICALL
Java_com_opencode_pdfreader_ArchiveActivity_nativeList(JNIEnv *env,
                                                       jclass clazz,
                                                       jstring path) {
    const char *p = NULL;
    struct archive *a = NULL;
    struct strbuf out;
    struct archive_entry *entry;
    int r;

    (void) clazz;
    memset(&out, 0, sizeof(out));
    if (path == NULL) return NULL;
    p = (*env)->GetStringUTFChars(env, path, NULL);
    if (p == NULL) return NULL;
    a = open_archive(p);
    (*env)->ReleaseStringUTFChars(env, path, p);
    if (a == NULL) return NULL;
    while ((r = archive_read_next_header(a, &entry)) == ARCHIVE_OK) {
        mode_t type = archive_entry_filetype(entry);
        if (type == AE_IFREG) {
            const char *name = archive_entry_pathname(entry);
            char num[32];
            int numlen;
            if (name == NULL) continue;
            /* Replace separators that would break our line protocol. */
            size_t i;
            for (i = 0; name[i] != '\0'; i++) {
                if (name[i] == '\n' || name[i] == '\r' || name[i] == '\t') break;
            }
            if (name[i] != '\0') continue;
            if (buf_put(&out, name, strlen(name)) != 0) break;
            if (buf_put(&out, "\t", 1) != 0) break;
            numlen = snprintf(num, sizeof(num), "%lld",
                              (long long) archive_entry_size(entry));
            if (numlen < 0 || buf_put(&out, num, strlen(num)) != 0) break;
            if (buf_put(&out, "\n", 1) != 0) break;
        }
    }
    archive_read_free(a);
    if (out.data == NULL) return (*env)->NewStringUTF(env, "");
    jstring result = (*env)->NewStringUTF(env, out.data);
    free(out.data);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_opencode_pdfreader_ArchiveActivity_nativeExtract(JNIEnv *env,
                                                          jclass clazz,
                                                          jstring path,
                                                          jint index,
                                                          jstring out_path) {
    const char *p = NULL, *dst = NULL;
    struct archive *a = NULL;
    struct archive_entry *entry;
    int r;
    int current = -1;
    jboolean ok = JNI_FALSE;

    (void) clazz;
    if (path == NULL || out_path == NULL || index < 0) return JNI_FALSE;
    p = (*env)->GetStringUTFChars(env, path, NULL);
    if (p == NULL) return JNI_FALSE;
    dst = (*env)->GetStringUTFChars(env, out_path, NULL);
    if (dst == NULL) {
        (*env)->ReleaseStringUTFChars(env, path, p);
        return JNI_FALSE;
    }
    a = open_archive(p);
    if (a != NULL) {
        while ((r = archive_read_next_header(a, &entry)) == ARCHIVE_OK) {
            if (archive_entry_filetype(entry) != AE_IFREG) continue;
            current++;
            if (current != (int) index) continue;
            FILE *f = fopen(dst, "wb");
            if (f == NULL) break;
            char buf[65536];
            long long total = 0;
            int failed = 0;
            for (;;) {
                la_ssize_t n = archive_read_data(a, buf, sizeof(buf));
                if (n == 0) break;
                if (n < 0) {
                    failed = 1;
                    break;
                }
                if (fwrite(buf, 1, (size_t) n, f) != (size_t) n) {
                    failed = 1;
                    break;
                }
                total += n;
            }
            fclose(f);
            if (failed) {
                remove(dst);
            } else {
                long long expected = archive_entry_size(entry);
                if (expected < 0 || total == expected) ok = JNI_TRUE;
                else remove(dst);
            }
            break;
        }
        archive_read_free(a);
    }
    (*env)->ReleaseStringUTFChars(env, out_path, dst);
    (*env)->ReleaseStringUTFChars(env, path, p);
    return ok;
}
