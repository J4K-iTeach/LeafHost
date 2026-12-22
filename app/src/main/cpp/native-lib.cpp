#include <jni.h>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

// nodejs-mobile embedding API (headers downloaded in CI to app/libnode/include).
#include "node.h"

extern "C" JNIEXPORT jint JNICALL
Java_com_j4k_leafhost_NodeBridge_startNodeWithArguments(
        JNIEnv *env, jclass /*clazz*/, jobjectArray arguments) {
    jsize argc = env->GetArrayLength(arguments);
    std::vector<std::string> storage;
    storage.reserve(argc);
    for (jsize i = 0; i < argc; i++) {
        auto arg = (jstring) env->GetObjectArrayElement(arguments, i);
        const char *chars = env->GetStringUTFChars(arg, nullptr);
        storage.emplace_back(chars == nullptr ? "" : chars);
        if (chars != nullptr) env->ReleaseStringUTFChars(arg, chars);
        env->DeleteLocalRef(arg);
    }
    std::vector<char *> argv;
    argv.reserve(argc + 1);
    for (auto &s : storage) argv.push_back(const_cast<char *>(s.c_str()));
    argv.push_back(nullptr);
    // libuv expects argv to be writable/contiguous enough for its title hack;
    // node::Start copies what it needs. This blocks until Node exits.
    return node::Start(static_cast<int>(argc), argv.data());
}
