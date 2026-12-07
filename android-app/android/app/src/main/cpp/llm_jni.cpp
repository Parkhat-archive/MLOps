// JNI bridge for com.parkhat.voicereader.LocalLlm
#include <jni.h>
#include <android/log.h>
#include <unistd.h>
#include "llm_core.h"
#include "llama.h"

static std::atomic<bool> g_cancel(false);
#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "LocalLlm", __VA_ARGS__)

static std::string jstr(JNIEnv * env, jstring s) {
    if (!s) return "";
    const char * c = env->GetStringUTFChars(s, nullptr);
    std::string r(c); env->ReleaseStringUTFChars(s, c); return r;
}

static void log_cb(ggml_log_level level, const char * text, void *) {
    if (level >= GGML_LOG_LEVEL_WARN) __android_log_print(ANDROID_LOG_WARN, "llama", "%s", text);
}

extern "C" JNIEXPORT void JNICALL
Java_com_parkhat_voicereader_LocalLlm_nativeInit(JNIEnv * env, jclass, jstring dir) {
    llama_log_set(log_cb, nullptr);
    llm::init(jstr(env, dir));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_parkhat_voicereader_LocalLlm_nativeLoad(JNIEnv * env, jclass, jstring path, jint threads, jint nctx) {
    std::string err;
    if (!llm::load(jstr(env, path), threads, nctx, err)) return env->NewStringUTF(err.c_str());
    LOG("loaded %s", llm::model_desc().c_str());
    return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_parkhat_voicereader_LocalLlm_nativeUnload(JNIEnv *, jclass) { llm::unload(); }

extern "C" JNIEXPORT jstring JNICALL
Java_com_parkhat_voicereader_LocalLlm_nativeDesc(JNIEnv * env, jclass) { return env->NewStringUTF(llm::model_desc().c_str()); }

extern "C" JNIEXPORT void JNICALL
Java_com_parkhat_voicereader_LocalLlm_nativeCancel(JNIEnv *, jclass) { g_cancel = true; }

// Returns String[2]: {text, error-or-null}. listener.onPiece(String) is called with partial text.
extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_parkhat_voicereader_LocalLlm_nativeGenerate(JNIEnv * env, jclass, jstring sys, jstring user, jint maxTok,
                                                    jfloat temp, jobject listener) {
    g_cancel = false;
    jmethodID onPiece = nullptr;
    if (listener) onPiece = env->GetMethodID(env->GetObjectClass(listener), "onPiece", "(Ljava/lang/String;)V");
    std::string err;
    std::string out = llm::generate(jstr(env, sys), jstr(env, user), maxTok, temp,
        [&](const std::string & piece) {
            if (!onPiece) return;
            jstring js = env->NewStringUTF(piece.c_str());
            env->CallVoidMethod(listener, onPiece, js);
            env->DeleteLocalRef(js);
        }, g_cancel, err);
    jobjectArray arr = env->NewObjectArray(2, env->FindClass("java/lang/String"), nullptr);
    env->SetObjectArrayElement(arr, 0, env->NewStringUTF(out.c_str()));
    if (!err.empty()) env->SetObjectArrayElement(arr, 1, env->NewStringUTF(err.c_str()));
    return arr;
}
