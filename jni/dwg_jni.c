/*
 * JNI bridge to LibreDWG (GPLv3): converts a DWG file to an ASCII DXF
 * file using dwg_read_file() + dwg_write_dxf(). The Java side renders
 * the resulting DXF with the built-in DXF geometry renderer.
 *
 * Build (Termux, aarch64-linux-android):
 *   clang -O2 -shared -fPIC -o libdwgrender.so dwg_jni.c \
 *     -I<libredwg>/include -I<libredwg>/src -I<libredwg-build>/src \
 *     -I$PREFIX/include <libredwg>/build-host/libredwg.a \
 *     -liconv -llog -lm
 */
#include <jni.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "dwg.h"
#include "out_dxf.h"

/* LibreDWG is not documented thread-safe; serialize conversions. */
static pthread_mutex_t convert_lock = PTHREAD_MUTEX_INITIALIZER;

JNIEXPORT jboolean JNICALL
Java_com_opencode_pdfreader_DwgParser_nativeConvertToDxf(JNIEnv *env,
                                                         jclass clazz,
                                                         jstring in_path,
                                                         jstring out_path) {
    const char *in = NULL;
    const char *out = NULL;
    Dwg_Data dwg;
    Bit_Chain dat;
    int error;
    jboolean ok = JNI_FALSE;

    (void) clazz;
    if (in_path == NULL || out_path == NULL) return JNI_FALSE;
    in = (*env)->GetStringUTFChars(env, in_path, NULL);
    if (in == NULL) return JNI_FALSE;
    out = (*env)->GetStringUTFChars(env, out_path, NULL);
    if (out == NULL) {
        (*env)->ReleaseStringUTFChars(env, in_path, in);
        return JNI_FALSE;
    }

    pthread_mutex_lock(&convert_lock);
    memset(&dwg, 0, sizeof(Dwg_Data));
    dwg.opts = 0;
    error = dwg_read_file(in, &dwg);
    if (error < DWG_ERR_CRITICAL) {
        memset(&dat, 0, sizeof(Bit_Chain));
        dat.version = dwg.header.version;
        dat.from_version = dwg.header.from_version;
        dat.fh = fopen(out, "wb");
        if (dat.fh != NULL) {
            error = dwg_write_dxf(&dat, &dwg);
            fclose(dat.fh);
            dat.fh = NULL;
            if (error < DWG_ERR_CRITICAL) ok = JNI_TRUE;
        }
    }
    dwg_free(&dwg);
    pthread_mutex_unlock(&convert_lock);

    (*env)->ReleaseStringUTFChars(env, out_path, out);
    (*env)->ReleaseStringUTFChars(env, in_path, in);
    return ok;
}
