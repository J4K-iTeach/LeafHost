package com.j4k.leafhost;

/** JNI bridge to nodejs-mobile libnode.so (Node 18). Node starts once per
 *  process, so this is only called from NodeService in the :node process. */
public final class NodeBridge {
    private NodeBridge() {}
    private static boolean loaded;

    public static synchronized void load() {
        if (loaded) return;
        System.loadLibrary("node");
        System.loadLibrary("leafhost-node-bridge");
        loaded = true;
    }

    /** Blocks until Node exits. Call on a background thread only. */
    public static native int startNodeWithArguments(String[] arguments);
}
