#include <jni.h>

// Stub for ABIs with no nodejs-mobile libnode.so (32-bit x86).
// Returns -2 so NodeService can log a clear "Node unavailable" error
// instead of crashing. Python and Java bots are unaffected.
extern "C" JNIEXPORT jint JNICALL
Java_com_j4k_leafhost_NodeBridge_startNodeWithArguments(
        JNIEnv * /*env*/, jclass /*clazz*/, jobjectArray /*arguments*/) {
    return -2;
}
