package com.qlink.mobile;

/**
 * Safe JNI bridge to embedded EasyTier Rust FFI (libeasytier_ffi.so via libqlink_easytier_jni.so).
 */
public final class EasyTierNative {
    private static volatile boolean sLibraryLoaded = false;
    private static volatile String sLoadError = "";

    static {
        try {
            System.loadLibrary("qlink_easytier_jni");
            sLibraryLoaded = true;
        } catch (Throwable t) {
            sLibraryLoaded = false;
            sLoadError = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
        }
    }

    private EasyTierNative() {}

    public static boolean isAvailable() {
        if (!sLibraryLoaded) return false;
        try {
            return nativeIsAvailable();
        } catch (Throwable t) {
            sLoadError = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            return false;
        }
    }

    public static int runNetworkInstance(String tomlConfig) {
        if (!sLibraryLoaded) return -1;
        return nativeRunNetworkInstance(tomlConfig);
    }

    public static int setTunFd(String instanceName, int fd) {
        if (!sLibraryLoaded) return -1;
        return nativeSetTunFd(instanceName, fd);
    }

    public static int stopAllInstances() {
        if (!sLibraryLoaded) return -1;
        return nativeStopAllInstances();
    }

    public static String getLastError() {
        if (!sLibraryLoaded) return sLoadError;
        try {
            String err = nativeGetLastError();
            return err != null ? err : "";
        } catch (Throwable t) {
            return t.getMessage() != null ? t.getMessage() : "";
        }
    }

    private static native boolean nativeIsAvailable();
    private static native int nativeRunNetworkInstance(String tomlConfig);
    private static native int nativeSetTunFd(String instanceName, int fd);
    private static native int nativeStopAllInstances();
    private static native String nativeGetLastError();
}
