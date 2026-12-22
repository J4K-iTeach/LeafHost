package com.j4k.leafhost;

import android.os.Build;

/** JNI bridge to nodejs-mobile libnode.so (Node 18). Node starts once per
 *  process, so this is only called from NodeService in the :node process.
 *  nodejs-mobile v18.20.4 has no 32-bit x86 libnode.so, so on x86 the
 *  bridge is a stub and Node bots report a clear unavailable error. */
public final class NodeBridge {
    private NodeBridge() {}
    private static boolean loaded;
    private static boolean nodeAvailable;

    /** True when this device ABI has a real libnode.so in the APK. */
    public static boolean isNodeAvailable() {
        String[] supported = Build.SUPPORTED_ABIS;
        if (supported == null || supported.length == 0) return false;
        String primary = supported[0];
        for (String abi : BuildConfig.NODE_ABIS.split(",")) {
            if (abi.equals(primary)) return true;
        }
        return false;
    }

    public static synchronized void load() {
        if (loaded) return;
        try {
            System.loadLibrary("node");
            nodeAvailable = true;
        } catch (UnsatisfiedLinkError e) {
            // x86 slice: no libnode.so (see CMakeLists stub bridge).
            nodeAvailable = false;
        }
        System.loadLibrary("leafhost-node-bridge");
        loaded = true;
    }

    public static boolean nodeAvailable() { return nodeAvailable; }

    /** Blocks until Node exits. Call on a background thread only.
     *  Returns -2 on ABIs without libnode.so (32-bit x86). */
    public static native int startNodeWithArguments(String[] arguments);
}
