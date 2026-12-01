#pragma once

#include "common/aixlog.hpp"

#include <jni.h>
#include <pthread.h>

#include <mutex>
#include <string>
#include <vector>

namespace snapcast_jni
{

inline JavaVM* g_jvm = nullptr;
inline pthread_key_t g_detach_key{};
inline std::once_flag g_key_once;

inline void detachCurrentThread(void* /*arg*/)
{
    if (g_jvm != nullptr)
    {
        g_jvm->DetachCurrentThread();
    }
}

inline void initJniVm(JavaVM* vm)
{
    g_jvm = vm;
    std::call_once(g_key_once, []() {
        pthread_key_create(&g_detach_key, detachCurrentThread);
    });
}

/// Acquires a JNIEnv* for the current thread, attaching Boost.Asio worker threads
/// lazily and relying on a pthread_key_t destructor to detach them on thread exit.
class JniEnvScope
{
public:
    JniEnvScope()
    {
        if (g_jvm == nullptr)
            return;

        jint res = g_jvm->GetEnv(reinterpret_cast<void**>(&env_), JNI_VERSION_1_6);
        if (res == JNI_EDETACHED)
        {
#ifdef __ANDROID__
            res = g_jvm->AttachCurrentThread(&env_, nullptr);
#else
            void* raw_env = nullptr;
            res = g_jvm->AttachCurrentThread(&raw_env, nullptr);
            env_ = static_cast<JNIEnv*>(raw_env);
#endif
            if (res == JNI_OK && env_ != nullptr)
            {
                pthread_setspecific(g_detach_key, reinterpret_cast<void*>(1));
            }
            else
            {
                env_ = nullptr;
            }
        }
        else if (res != JNI_OK)
        {
            env_ = nullptr;
        }
    }

    JniEnvScope(const JniEnvScope&) = delete;
    JniEnvScope& operator=(const JniEnvScope&) = delete;

    JNIEnv* get() const { return env_; }
    JNIEnv* operator->() const { return env_; }
    explicit operator bool() const { return env_ != nullptr; }

    bool checkAndClearException(const char* context) const
    {
        if (env_ == nullptr || !env_->ExceptionCheck())
            return false;
        jthrowable ex = env_->ExceptionOccurred();
        env_->ExceptionClear();
        if (ex != nullptr)
        {
            jclass throwableCls = env_->GetObjectClass(ex);
            jmethodID toStringMid = throwableCls ? env_->GetMethodID(throwableCls, "toString", "()Ljava/lang/String;") : nullptr;
            if (toStringMid != nullptr)
            {
                auto jmsg = static_cast<jstring>(env_->CallObjectMethod(ex, toStringMid));
                if (jmsg != nullptr)
                {
                    const char* chars = env_->GetStringUTFChars(jmsg, nullptr);
                    if (chars != nullptr)
                    {
                        LOG(ERROR, "JniEnvScope") << "Java exception in " << context << ": " << chars << "\n";
                        env_->ReleaseStringUTFChars(jmsg, chars);
                    }
                    env_->DeleteLocalRef(jmsg);
                }
            }
            if (throwableCls != nullptr)
                env_->DeleteLocalRef(throwableCls);
            env_->DeleteLocalRef(ex);
        }
        return true;
    }

private:
    JNIEnv* env_{nullptr};
};

inline std::string jstringToStdString(JNIEnv* env, jstring value)
{
    if (env == nullptr || value == nullptr)
        return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr)
        return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

inline std::vector<std::string> jstringArrayToVector(JNIEnv* env, jobjectArray array)
{
    std::vector<std::string> result;
    if (env == nullptr || array == nullptr)
        return result;
    jsize len = env->GetArrayLength(array);
    result.reserve(static_cast<size_t>(len));
    for (jsize i = 0; i < len; ++i)
    {
        auto elem = static_cast<jstring>(env->GetObjectArrayElement(array, i));
        if (elem != nullptr)
        {
            result.push_back(jstringToStdString(env, elem));
            env->DeleteLocalRef(elem);
        }
        else
        {
            result.emplace_back();
        }
    }
    return result;
}

inline void throwJavaException(JNIEnv* env, const char* className, const std::string& message)
{
    if (env == nullptr)
        return;
    if (env->ExceptionCheck())
        env->ExceptionClear();
    jclass cls = env->FindClass(className);
    if (cls == nullptr)
    {
        env->ExceptionClear();
        cls = env->FindClass("java/lang/RuntimeException");
    }
    if (cls != nullptr)
    {
        env->ThrowNew(cls, message.c_str());
        env->DeleteLocalRef(cls);
    }
}

} // namespace snapcast_jni
