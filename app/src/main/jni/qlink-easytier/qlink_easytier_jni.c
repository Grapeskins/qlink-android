#include <jni.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdint.h>
#include <stddef.h>
#include <string.h>
#include <android/log.h>

#define LOG_TAG "QLinkEasyTierJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef int32_t (*fn_run_network_instance)(const char* cfg_str);
typedef int32_t (*fn_retain_network_instance)(const char** inst_names, uintptr_t length);
typedef int32_t (*fn_set_tun_fd)(const char* inst_name, int32_t fd);
typedef void (*fn_get_error_msg)(const char** out);
typedef void (*fn_free_string)(char* s);

static void* g_handle = NULL;
static fn_run_network_instance p_run = NULL;
static fn_retain_network_instance p_retain = NULL;
static fn_set_tun_fd p_set_tun_fd = NULL;
static fn_get_error_msg p_get_err = NULL;
static fn_free_string p_free_str = NULL;
static char g_load_err[256] = {0};

static int ensure_loaded(void) {
    if (g_handle != NULL && p_run != NULL && p_retain != NULL) {
        return 1;
    }
    g_handle = dlopen("libeasytier_ffi.so", RTLD_NOW);
    if (!g_handle) {
        const char* err = dlerror();
        snprintf(g_load_err, sizeof(g_load_err), "dlopen libeasytier_ffi.so failed: %s", err ? err : "unknown");
        LOGE("%s", g_load_err);
        return 0;
    }
    p_run = (fn_run_network_instance)dlsym(g_handle, "run_network_instance");
    p_retain = (fn_retain_network_instance)dlsym(g_handle, "retain_network_instance");
    p_set_tun_fd = (fn_set_tun_fd)dlsym(g_handle, "set_tun_fd");
    p_get_err = (fn_get_error_msg)dlsym(g_handle, "get_error_msg");
    p_free_str = (fn_free_string)dlsym(g_handle, "free_string");

    if (!p_run || !p_retain) {
        snprintf(g_load_err, sizeof(g_load_err), "missing required symbols in libeasytier_ffi.so");
        LOGE("%s", g_load_err);
        return 0;
    }
    LOGI("Loaded libeasytier_ffi.so successfully (set_tun_fd=%s)", p_set_tun_fd ? "yes" : "no");
    g_load_err[0] = '\0';
    return 1;
}

JNIEXPORT jboolean JNICALL
Java_com_qlink_mobile_EasyTierNative_nativeIsAvailable(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    return ensure_loaded() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_qlink_mobile_EasyTierNative_nativeRunNetworkInstance(JNIEnv* env, jclass clazz, jstring cfgStr) {
    (void)clazz;
    if (!ensure_loaded() || !cfgStr) return -1;
    const char* c_cfg = (*env)->GetStringUTFChars(env, cfgStr, NULL);
    if (!c_cfg) return -2;
    int32_t ret = p_run(c_cfg);
    (*env)->ReleaseStringUTFChars(env, cfgStr, c_cfg);
    return (jint)ret;
}

JNIEXPORT jint JNICALL
Java_com_qlink_mobile_EasyTierNative_nativeSetTunFd(JNIEnv* env, jclass clazz, jstring instName, jint fd) {
    (void)clazz;
    if (!ensure_loaded() || !instName) return -1;
    if (!p_set_tun_fd) {
        // Older FFI builds without set_tun_fd: rely on tun_fd in TOML config
        return 0;
    }
    const char* c_name = (*env)->GetStringUTFChars(env, instName, NULL);
    if (!c_name) return -2;
    int32_t ret = p_set_tun_fd(c_name, (int32_t)fd);
    (*env)->ReleaseStringUTFChars(env, instName, c_name);
    return (jint)ret;
}

JNIEXPORT jint JNICALL
Java_com_qlink_mobile_EasyTierNative_nativeStopAllInstances(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    if (!ensure_loaded()) return -1;
    return (jint)p_retain(NULL, 0);
}

JNIEXPORT jstring JNICALL
Java_com_qlink_mobile_EasyTierNative_nativeGetLastError(JNIEnv* env, jclass clazz) {
    (void)clazz;
    if (!ensure_loaded()) {
        return (*env)->NewStringUTF(env, g_load_err[0] ? g_load_err : "EasyTier native library unavailable");
    }
    if (!p_get_err) {
        return (*env)->NewStringUTF(env, "");
    }
    const char* msg = NULL;
    p_get_err(&msg);
    if (!msg) {
        return (*env)->NewStringUTF(env, "");
    }
    jstring out = (*env)->NewStringUTF(env, msg);
    if (p_free_str) {
        p_free_str((char*)msg);
    }
    return out;
}
