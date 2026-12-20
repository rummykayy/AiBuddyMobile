#ifndef BUDDY_LLAMA_JNI_H
#define BUDDY_LLAMA_JNI_H

#include <jni.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Native JNI bridge for pinned llama.cpp (b9999) GGUF inference on Android arm64-v8a.
 */

JNIEXPORT void JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeInitializeBackend(
    JNIEnv *env,
    jobject thiz,
    jstring native_lib_dir
);

JNIEXPORT jlong JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeInitializeModel(
    JNIEnv *env,
    jobject thiz,
    jstring model_path,
    jint context_size,
    jint threads
);

JNIEXPORT jstring JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeGenerateResponse(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jstring prompt,
    jint max_tokens
);

JNIEXPORT jint JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeGenerateStreaming(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jstring prompt,
    jint max_tokens,
    jobject callback
);

JNIEXPORT void JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeStopGeneration(
    JNIEnv *env,
    jobject thiz,
    jlong handle
);

JNIEXPORT void JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeClearKvCache(
    JNIEnv *env,
    jobject thiz,
    jlong handle
);

JNIEXPORT void JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeUnloadModel(
    JNIEnv *env,
    jobject thiz,
    jlong handle
);

JNIEXPORT jstring JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeGetModelInformation(
    JNIEnv *env,
    jobject thiz,
    jlong handle
);

JNIEXPORT jlong JNICALL
Java_com_buddy_mobile_llama_BuddyLlama_nativeGetNativeMemoryUsage(
    JNIEnv *env,
    jobject thiz
);

#ifdef __cplusplus
}
#endif

#endif // BUDDY_LLAMA_JNI_H
