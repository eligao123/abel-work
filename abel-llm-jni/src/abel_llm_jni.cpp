#include <jni.h>

#include "abel_llm_core.hpp"
#include "utf8_stream.hpp"

#include <string>

namespace {

abel_llm::AbelLlmCore& shared_core() {
    static abel_llm::AbelLlmCore instance;
    return instance;
}

std::string jstring_to_utf8(JNIEnv* env, jstring jstr) {
    if (env == nullptr || jstr == nullptr) {
        return {};
    }
    const jsize len = env->GetStringLength(jstr);
    if (len <= 0) {
        return {};
    }
    const jchar* chars = env->GetStringChars(jstr, nullptr);
    if (chars == nullptr) {
        return {};
    }
    std::string out = abel_llm::utf16_to_utf8(
        reinterpret_cast<const char16_t*>(chars), static_cast<std::size_t>(len));
    env->ReleaseStringChars(jstr, chars);
    return out;
}

jstring utf16_to_jstring(JNIEnv* env, const std::u16string& text) {
    if (env == nullptr) {
        return nullptr;
    }
    return env->NewString(
        reinterpret_cast<const jchar*>(text.data()),
        static_cast<jsize>(text.size()));
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_org_mobileagent_v2_app_offline_llm_NativeLlamaJniBridge_nativeAvailableBackend(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    try {
        return abel_llm::AbelLlmCore::backend_available() ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL
Java_org_mobileagent_v2_app_offline_llm_NativeLlamaJniBridge_nativeLoad(
    JNIEnv* env, jclass /*clazz*/, jstring model_path, jint context_tokens) {
    try {
        const std::string path = jstring_to_utf8(env, model_path);
        return shared_core().load(path, static_cast<int32_t>(context_tokens)) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL
Java_org_mobileagent_v2_app_offline_llm_NativeLlamaJniBridge_nativeUnload(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    try {
        shared_core().unload();
    } catch (...) {
        // Never propagate exceptions across JNI.
    }
}

JNIEXPORT jstring JNICALL
Java_org_mobileagent_v2_app_offline_llm_NativeLlamaJniBridge_nativeGenerateStreaming(
    JNIEnv* env,
    jclass /*clazz*/,
    jstring prompt,
    jint max_tokens,
    jfloat temperature,
    jlong deadline_nanos,
    jobject callback) {
    try {
        const std::string prompt_utf8 = jstring_to_utf8(env, prompt);

        jmethodID on_token_mid = nullptr;
        if (callback != nullptr) {
            jclass cb_cls = env->GetObjectClass(callback);
            if (cb_cls != nullptr) {
                on_token_mid = env->GetMethodID(cb_cls, "onToken", "(Ljava/lang/String;)V");
                env->DeleteLocalRef(cb_cls);
            }
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                on_token_mid = nullptr;
            }
        }

        const auto full_utf16 = shared_core().generate_streaming(
            prompt_utf8,
            static_cast<int32_t>(max_tokens),
            static_cast<float>(temperature),
            static_cast<int64_t>(deadline_nanos),
            [env, callback, on_token_mid](const std::u16string& chunk) -> bool {
                if (callback == nullptr || on_token_mid == nullptr || chunk.empty()) {
                    return true;
                }
                jstring jtok = utf16_to_jstring(env, chunk);
                if (jtok == nullptr) {
                    if (env->ExceptionCheck()) {
                        env->ExceptionClear();
                    }
                    return false;
                }
                env->CallVoidMethod(callback, on_token_mid, jtok);
                env->DeleteLocalRef(jtok);
                if (env->ExceptionCheck()) {
                    env->ExceptionClear();
                    return false;
                }
                return true;
            });

        return utf16_to_jstring(env, full_utf16);
    } catch (...) {
        return utf16_to_jstring(env, u"");
    }
}

} // extern "C"
