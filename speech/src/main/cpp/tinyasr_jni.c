#include <jni.h>
#include <ctype.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "tinyasr.h"

static void throw_illegal_state(JNIEnv *env, const char *message) {
    jclass cls = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, message != NULL && message[0] != '\0' ? message : "TinyASR native error");
    }
}

JNIEXPORT jint JNICALL
Java_me_rerere_asr_providers_TinyAsrNative_nativeVersion(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return (jint) tinyasr_version();
}

JNIEXPORT jlong JNICALL
Java_me_rerere_asr_providers_TinyAsrNative_nativeLoad(
        JNIEnv *env,
        jclass clazz,
        jstring asr_path,
        jstring vad_path,
        jint threads) {
    (void) clazz;
    if (asr_path == NULL || vad_path == NULL) return 0;

    const char *asr = (*env)->GetStringUTFChars(env, asr_path, NULL);
    const char *vad = (*env)->GetStringUTFChars(env, vad_path, NULL);
    if (asr == NULL || vad == NULL) {
        if (asr != NULL) (*env)->ReleaseStringUTFChars(env, asr_path, asr);
        if (vad != NULL) (*env)->ReleaseStringUTFChars(env, vad_path, vad);
        return 0;
    }

    char err[512];
    err[0] = '\0';
    tinyasr_models *models = tinyasr_load_file(asr, vad, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, asr_path, asr);
    (*env)->ReleaseStringUTFChars(env, vad_path, vad);

    if (models == NULL) {
        throw_illegal_state(env, err[0] != '\0' ? err : "TinyASR failed to load model files");
        return 0;
    }

    int n = threads < 1 ? 1 : (threads > 8 ? 8 : threads);
    tinyasr_set_threads(models, (uint32_t) n);
    return (jlong) (intptr_t) models;
}

JNIEXPORT void JNICALL
Java_me_rerere_asr_providers_TinyAsrNative_nativeFree(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    if (handle != 0) tinyasr_free((tinyasr_models *) (intptr_t) handle);
}

static int buffer_append(char **buffer, size_t *length, size_t *capacity, const char *data, size_t size) {
    if (*length + size + 1 > *capacity) {
        size_t next = *capacity == 0 ? 256 : *capacity;
        while (next < *length + size + 1) {
            if (next > SIZE_MAX / 2) return 0;
            next *= 2;
        }
        char *grown = (char *) realloc(*buffer, next);
        if (grown == NULL) return 0;
        *buffer = grown;
        *capacity = next;
    }
    memcpy(*buffer + *length, data, size);
    *length += size;
    (*buffer)[*length] = '\0';
    return 1;
}

JNIEXPORT jbyteArray JNICALL
Java_me_rerere_asr_providers_TinyAsrNative_nativeDecodeJson(
        JNIEnv *env,
        jclass clazz,
        jlong handle,
        jstring lang_code,
        jfloatArray pcm_array,
        jint beam) {
    (void) clazz;
    if (handle == 0 || lang_code == NULL || pcm_array == NULL) {
        throw_illegal_state(env, "TinyASR session is not ready");
        return NULL;
    }

    const char *lang = (*env)->GetStringUTFChars(env, lang_code, NULL);
    if (lang == NULL) return NULL;

    const jsize sample_count = (*env)->GetArrayLength(env, pcm_array);
    float *pcm = sample_count > 0 ? (float *) malloc((size_t) sample_count * sizeof(float)) : NULL;
    if (sample_count > 0 && pcm == NULL) {
        (*env)->ReleaseStringUTFChars(env, lang_code, lang);
        throw_illegal_state(env, "TinyASR out of memory");
        return NULL;
    }
    if (sample_count > 0) {
        (*env)->GetFloatArrayRegion(env, pcm_array, 0, sample_count, pcm);
    }

    char err[512];
    err[0] = '\0';
    tinyasr_file *file = tinyasr_file_new(
            (const tinyasr_models *) (intptr_t) handle,
            lang,
            (uint32_t) (beam < 1 ? 4 : beam),
            err,
            sizeof(err));
    (*env)->ReleaseStringUTFChars(env, lang_code, lang);

    if (file == NULL) {
        free(pcm);
        throw_illegal_state(env, err[0] != '\0' ? err : "TinyASR failed to create transcription");
        return NULL;
    }

    if (sample_count > 0) {
        tinyasr_file_push(file, pcm, (size_t) sample_count);
    }
    free(pcm);
    tinyasr_file_finish(file);

    char *buffer = NULL;
    size_t length = 0;
    size_t capacity = 0;
    if (!buffer_append(&buffer, &length, &capacity, "[", 1)) {
        tinyasr_file_free(file);
        throw_illegal_state(env, "TinyASR out of memory");
        return NULL;
    }

    int first = 1;
    for (;;) {
        const char *piece = tinyasr_file_next(file);
        if (piece == NULL) break;

        const char *start = piece;
        while (*start != '\0' && isspace((unsigned char) *start)) start++;
        const char *end = piece + strlen(piece);
        while (end > start && isspace((unsigned char) end[-1])) end--;
        if (end - start < 2 || *start != '[' || end[-1] != ']') continue;

        const char *inner_start = start + 1;
        const char *inner_end = end - 1;
        int non_empty = 0;
        for (const char *p = inner_start; p < inner_end; p++) {
            if (!isspace((unsigned char) *p)) {
                non_empty = 1;
                break;
            }
        }
        if (!non_empty) continue;

        if (!first) {
            if (!buffer_append(&buffer, &length, &capacity, ",", 1)) goto oom;
        }
        first = 0;
        if (!buffer_append(&buffer, &length, &capacity, inner_start, (size_t) (inner_end - inner_start))) goto oom;
    }

    if (!buffer_append(&buffer, &length, &capacity, "]", 1)) goto oom;
    tinyasr_file_free(file);

    jbyteArray result = (*env)->NewByteArray(env, (jsize) length);
    if (result != NULL) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize) length, (const jbyte *) buffer);
    }
    free(buffer);
    return result;

oom:
    tinyasr_file_free(file);
    free(buffer);
    throw_illegal_state(env, "TinyASR out of memory");
    return NULL;
}
