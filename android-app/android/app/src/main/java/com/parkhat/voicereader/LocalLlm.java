package com.parkhat.voicereader;

/** JNI entry points of libvoicellm.so (llama.cpp). All calls must come from one thread. */
final class LocalLlm {
    interface Listener { void onPiece(String piece); }

    private static boolean ready;
    private static String loadedPath;

    static synchronized void ensureInit(String nativeLibDir) {
        if (ready) return;
        System.loadLibrary("voicellm");
        nativeInit(nativeLibDir);
        ready = true;
    }

    /** Loads the model if it is not the one already in memory. Returns an error text or null. */
    static String load(String path, int threads) {
        if (path.equals(loadedPath)) return null;
        loadedPath = null;
        String err = nativeLoad(path, threads, 2048);
        if (err == null) loadedPath = path;
        return err;
    }

    static void unload() { nativeUnload(); loadedPath = null; }
    static String loadedPath() { return loadedPath; }

    static native void nativeInit(String backendDir);
    static native String nativeLoad(String path, int threads, int nCtx);
    static native void nativeUnload();
    static native String nativeDesc();
    static native void nativeCancel();
    static native String[] nativeGenerate(String system, String user, int maxTokens, float temp, Listener listener);
}
