#include "jni_env_scope.hpp"
#include "jni_pcm_stream.hpp"
#include "jni_stream_control.hpp"

#include "client/client_settings.hpp"
#include "client/controller.hpp"
#include "client/time_provider.hpp"
#include "common/aixlog.hpp"
#include "common/base64.h"
#include "common/sample_format.hpp"
#include "common/snap_exception.hpp"
#include "common/stream_uri.hpp"
#include "server/config.hpp"
#include "server/image_cache.hpp"
#include "server/server.hpp"
#include "server/server_settings.hpp"

#ifdef HAS_OBOE
#include <oboe/Oboe.h>
#endif

#include <boost/asio/executor_work_guard.hpp>
#include <boost/asio/io_context.hpp>
#include <boost/asio/ip/host_name.hpp>
#include <boost/asio/post.hpp>
#include <boost/asio/strand.hpp>

#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <optional>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

namespace
{

using namespace snapcast_jni;

static constexpr auto LOG_TAG = "SnapcastJNI";

template <typename T>
inline jlong ptrToHandle(T* ptr)
{
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(ptr));
}

template <typename T>
inline T* handleToPtr(jlong handle)
{
    return reinterpret_cast<T*>(static_cast<uintptr_t>(handle));
}

void configureAixLog(int min_level, const std::string& tag)
{
    if (min_level >= 7)
    {
        AixLog::Log::init<AixLog::SinkNull>();
        return;
    }

    AixLog::Severity sev = AixLog::Severity::info;
    switch (min_level)
    {
        case 0: sev = AixLog::Severity::trace; break;
        case 1: sev = AixLog::Severity::debug; break;
        case 2: sev = AixLog::Severity::info; break;
        case 3: sev = AixLog::Severity::notice; break;
        case 4: sev = AixLog::Severity::warning; break;
        case 5: sev = AixLog::Severity::error; break;
        case 6: sev = AixLog::Severity::fatal; break;
        default: sev = AixLog::Severity::info; break;
    }

    AixLog::Filter filter(sev);
#ifdef __ANDROID__
    AixLog::Log::init<AixLog::SinkNative>(tag.empty() ? "Snapcast" : tag, filter);
#else
    std::ignore = tag;
    AixLog::Log::init<AixLog::SinkCout>(filter, "%Y-%m-%d %H-%M-%S.#ms [#severity] (#tag_func)");
#endif
}

struct ServerHandle
{
    boost::asio::io_context io_context;
    std::optional<boost::asio::executor_work_guard<boost::asio::io_context::executor_type>> work_guard;
    std::unique_ptr<Server> server;
    std::vector<std::thread> threads;
    std::unordered_map<std::string, std::shared_ptr<JniPcmStream>> jni_streams;
    std::unordered_map<std::string, JniStreamControl*> controls;
    bool has_data_dir{false};
};

struct ClientCallbackState
{
    std::mutex mutex;
    bool stopped{false};
    jobject listener_ref{nullptr};
    jmethodID on_state_mid{nullptr};
    jmethodID on_stats_mid{nullptr};
    jmethodID on_time_synced_mid{nullptr};
    jobject tap_listener_ref{nullptr};
    jmethodID on_pcm_mid{nullptr};
};

struct ClientHandle
{
    boost::asio::io_context io_context;
    std::optional<boost::asio::executor_work_guard<boost::asio::io_context::executor_type>> work_guard;
    std::unique_ptr<Controller> controller;
    std::thread worker_thread;
    std::shared_ptr<ClientCallbackState> cb_state{std::make_shared<ClientCallbackState>()};

    ~ClientHandle()
    {
        shutdownCallbacks();
    }

    void notifyState(int state_ordinal, const std::string& message) const
    {
        JniEnvScope env;
        if (!env)
            return;

        jobject local_ref = nullptr;
        jmethodID mid = nullptr;
        {
            std::lock_guard<std::mutex> lock(cb_state->mutex);
            if (cb_state->stopped || cb_state->listener_ref == nullptr || cb_state->on_state_mid == nullptr)
                return;
            local_ref = env->NewLocalRef(cb_state->listener_ref);
            mid = cb_state->on_state_mid;
        }
        if (local_ref == nullptr)
            return;

        jstring jmsg = env->NewStringUTF(message.c_str());
        env->CallVoidMethod(local_ref, mid, static_cast<jint>(state_ordinal), jmsg);
        env.checkAndClearException("ClientHandle::notifyState");
        if (jmsg != nullptr)
            env->DeleteLocalRef(jmsg);
        env->DeleteLocalRef(local_ref);
    }

    void notifyStats(const Stream::SyncStats& stats) const
    {
        JniEnvScope env;
        if (!env)
            return;

        jobject local_ref = nullptr;
        jmethodID mid = nullptr;
        {
            std::lock_guard<std::mutex> lock(cb_state->mutex);
            if (cb_state->stopped || cb_state->listener_ref == nullptr || cb_state->on_stats_mid == nullptr)
                return;
            local_ref = env->NewLocalRef(cb_state->listener_ref);
            mid = cb_state->on_stats_mid;
        }
        if (local_ref == nullptr)
            return;

        env->CallVoidMethod(local_ref, mid,
                            static_cast<jlong>(stats.chunk_age_us),
                            static_cast<jlong>(stats.mini_median_us),
                            static_cast<jlong>(stats.short_median_us),
                            static_cast<jlong>(stats.median_us),
                            static_cast<jlong>(stats.time_diff_us),
                            static_cast<jlong>(stats.dac_latency_us),
                            static_cast<jint>(stats.buffer_size),
                            static_cast<jint>(stats.frame_delta),
                            static_cast<jboolean>(stats.hard_sync ? JNI_TRUE : JNI_FALSE));
        env.checkAndClearException("ClientHandle::notifyStats");
        env->DeleteLocalRef(local_ref);
    }

    void notifyTimeSynced(double diff_ms) const
    {
        JniEnvScope env;
        if (!env)
            return;

        jobject local_ref = nullptr;
        jmethodID mid = nullptr;
        {
            std::lock_guard<std::mutex> lock(cb_state->mutex);
            if (cb_state->stopped || cb_state->listener_ref == nullptr || cb_state->on_time_synced_mid == nullptr)
                return;
            local_ref = env->NewLocalRef(cb_state->listener_ref);
            mid = cb_state->on_time_synced_mid;
        }
        if (local_ref == nullptr)
            return;

        env->CallVoidMethod(local_ref, mid, static_cast<jdouble>(diff_ms));
        env.checkAndClearException("ClientHandle::notifyTimeSynced");
        env->DeleteLocalRef(local_ref);
    }

    void notifyPcmTap(const uint8_t* data, size_t bytes, const SampleFormat& format) const
    {
        if (data == nullptr || bytes == 0)
            return;

        JniEnvScope env;
        if (!env)
            return;

        jobject local_ref = nullptr;
        jmethodID mid = nullptr;
        {
            std::lock_guard<std::mutex> lock(cb_state->mutex);
            if (cb_state->stopped || cb_state->tap_listener_ref == nullptr || cb_state->on_pcm_mid == nullptr)
                return;
            local_ref = env->NewLocalRef(cb_state->tap_listener_ref);
            mid = cb_state->on_pcm_mid;
        }
        if (local_ref == nullptr)
            return;

        const jsize jlen = static_cast<jsize>(bytes);
        jbyteArray jbuf = env->NewByteArray(jlen);
        if (jbuf != nullptr)
        {
            env->SetByteArrayRegion(jbuf, 0, jlen, reinterpret_cast<const jbyte*>(data));
            env->CallVoidMethod(local_ref, mid, jbuf, jlen,
                                static_cast<jint>(format.rate()),
                                static_cast<jint>(format.bits()),
                                static_cast<jint>(format.channels()));
            env.checkAndClearException("ClientHandle::notifyPcmTap");
            env->DeleteLocalRef(jbuf);
        }
        env->DeleteLocalRef(local_ref);
    }

    void shutdownCallbacks()
    {
        jobject ref_to_delete = nullptr;
        jobject tap_ref_to_delete = nullptr;
        {
            std::lock_guard<std::mutex> lock(cb_state->mutex);
            cb_state->stopped = true;
            ref_to_delete = cb_state->listener_ref;
            cb_state->listener_ref = nullptr;
            tap_ref_to_delete = cb_state->tap_listener_ref;
            cb_state->tap_listener_ref = nullptr;
            cb_state->on_pcm_mid = nullptr;
        }
        if (ref_to_delete != nullptr || tap_ref_to_delete != nullptr)
        {
            JniEnvScope env;
            if (env)
            {
                if (ref_to_delete != nullptr)
                    env->DeleteGlobalRef(ref_to_delete);
                if (tap_ref_to_delete != nullptr)
                    env->DeleteGlobalRef(tap_ref_to_delete);
            }
        }
    }
};

jobjectArray toJStringArray(JNIEnv* env, const std::vector<std::string>& items)
{
    jclass stringClass = env->FindClass("java/lang/String");
    if (stringClass == nullptr)
        return nullptr;
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(items.size()), stringClass, nullptr);
    if (result != nullptr)
    {
        for (size_t i = 0; i < items.size(); ++i)
        {
            jstring s = env->NewStringUTF(items[i].c_str());
            env->SetObjectArrayElement(result, static_cast<jsize>(i), s);
            env->DeleteLocalRef(s);
        }
    }
    env->DeleteLocalRef(stringClass);
    return result;
}

} // namespace

extern "C"
{

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /*reserved*/)
{
    initJniVm(vm);
    configureAixLog(2 /* INFO */, "Snapcast");
    return JNI_VERSION_1_6;
}

JNIEXPORT jstring JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeGetVersion(JNIEnv* env, jclass /*clazz*/)
{
    return env->NewStringUTF(VERSION);
}

JNIEXPORT jobjectArray JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeGetSupportedPlayers(JNIEnv* env, jclass /*clazz*/)
{
    return toJStringArray(env, Controller::getSupportedPlayerNames());
}

JNIEXPORT jobjectArray JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeGetSupportedCodecs(JNIEnv* env, jclass /*clazz*/)
{
    std::vector<std::string> codecs{"pcm", "null"};
#ifdef HAS_FLAC
    codecs.emplace_back("flac");
#endif
#if defined(HAS_OGG) && (defined(HAS_VORBIS) || defined(HAS_TREMOR))
    codecs.emplace_back("ogg");
#endif
#ifdef HAS_OPUS
    codecs.emplace_back("opus");
#endif
    return toJStringArray(env, codecs);
}

JNIEXPORT jobjectArray JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeGetSupportedServerCodecs(JNIEnv* env, jclass /*clazz*/)
{
    std::vector<std::string> codecs{"pcm", "null"};
#ifdef HAS_FLAC
    codecs.emplace_back("flac");
#endif
#if defined(HAS_OGG) && defined(HAS_VORBIS) && defined(HAS_VORBIS_ENC)
    codecs.emplace_back("ogg");
#endif
#ifdef HAS_OPUS
    codecs.emplace_back("opus");
#endif
    return toJStringArray(env, codecs);
}

JNIEXPORT jboolean JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeHasSsl(JNIEnv* /*env*/, jclass /*clazz*/)
{
#ifdef HAS_OPENSSL
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

JNIEXPORT void JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeConfigureLogging(JNIEnv* env, jclass /*clazz*/, jint minLevel, jstring tag)
{
    configureAixLog(static_cast<int>(minLevel), jstringToStdString(env, tag));
}

JNIEXPORT jlong JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeStartServer(
    JNIEnv* env, jclass /*clazz*/,
    jstring jDataDir,
    jboolean tcpStreamEnabled, jint streamPort, jobjectArray jStreamBindAddresses,
    jboolean tcpControlEnabled, jint controlPort, jobjectArray jControlBindAddresses,
    jboolean httpEnabled, jint httpPort, jobjectArray jHttpBindAddresses,
    jstring jHttpDocRoot, jstring jHttpHost, jstring jHttpUrlPrefix,
    jboolean httpsEnabled, jint httpsPort, jobjectArray jHttpsBindAddresses,
    jstring jSslCertificate, jstring jSslCertificateKey, jstring jSslKeyPassword,
    jstring jCodec, jstring jSampleFormat, jint chunkMs, jint bufferMs,
    jboolean sendToMuted, jint initialVolume, jint threads, jboolean clearMutedOnStart,
    jobjectArray jSourceUris,
    jobjectArray jJniStreamNames, jobjectArray jJniStreamCodecs, jobjectArray jJniStreamSampleFormats,
    jintArray jJniStreamChunkMs, jintArray jJniStreamRingBufferMs, jintArray jJniStreamIdleThresholdMs,
    jobjectArray jJniStreamControlCallbacks)
{
    try
    {
        ServerSettings settings;
        const std::string dataDir = jstringToStdString(env, jDataDir);
        settings.server.data_dir = dataDir;
        settings.server.mdns_enabled = false;
        settings.server.threads = (threads > 0)
            ? static_cast<int>(threads)
            : std::max(2, std::min(4, static_cast<int>(std::thread::hardware_concurrency())));

        settings.tcp_stream.enabled = (tcpStreamEnabled == JNI_TRUE);
        settings.tcp_stream.port = static_cast<size_t>(streamPort);
        settings.tcp_stream.bind_to_address = jstringArrayToVector(env, jStreamBindAddresses);
        if (settings.tcp_stream.bind_to_address.empty())
            settings.tcp_stream.bind_to_address.emplace_back("::");
        settings.tcp_stream.publish = false;

        settings.tcp_control.enabled = (tcpControlEnabled == JNI_TRUE);
        settings.tcp_control.port = static_cast<size_t>(controlPort);
        settings.tcp_control.bind_to_address = jstringArrayToVector(env, jControlBindAddresses);
        if (settings.tcp_control.bind_to_address.empty())
            settings.tcp_control.bind_to_address.emplace_back("::");
        settings.tcp_control.publish = false;

        settings.http.enabled = (httpEnabled == JNI_TRUE);
        settings.http.port = static_cast<size_t>(httpPort);
        settings.http.bind_to_address = jstringArrayToVector(env, jHttpBindAddresses);
        if (settings.http.bind_to_address.empty())
            settings.http.bind_to_address.emplace_back("::");
        settings.http.doc_root = jstringToStdString(env, jHttpDocRoot);
        settings.http.host = jstringToStdString(env, jHttpHost);
        settings.http.url_prefix = jstringToStdString(env, jHttpUrlPrefix);
        settings.http.publish_http = false;
        settings.http.publish_https = false;

        settings.http.ssl_enabled = (httpsEnabled == JNI_TRUE);
        settings.http.ssl_port = static_cast<size_t>(httpsPort);
        settings.http.ssl_bind_to_address = jstringArrayToVector(env, jHttpsBindAddresses);
        if (settings.http.ssl_bind_to_address.empty())
            settings.http.ssl_bind_to_address.emplace_back("::");

        const std::string sslCert = jstringToStdString(env, jSslCertificate);
        const std::string sslKey = jstringToStdString(env, jSslCertificateKey);
        if (!sslCert.empty())
            settings.ssl.certificate = sslCert;
        if (!sslKey.empty())
            settings.ssl.certificate_key = sslKey;
        settings.ssl.key_password = jstringToStdString(env, jSslKeyPassword);

#ifndef HAS_OPENSSL
        if (settings.http.ssl_enabled)
            throw SnapException("HTTPS enabled, but libsnapcast_jni was built without SSL support");
#endif
        if (settings.http.ssl_enabled && !settings.ssl.enabled())
            throw SnapException("HTTPS enabled, but SSL certificate and key were not both provided");

        if ((settings.http.enabled || settings.http.ssl_enabled) &&
            (settings.http.host.empty() || settings.http.host == "<hostname>"))
        {
            boost::system::error_code ec;
            settings.http.host = boost::asio::ip::host_name(ec);
        }

        const std::string codecStr = jstringToStdString(env, jCodec);
        const std::string sampleFmtStr = jstringToStdString(env, jSampleFormat);
        if (!codecStr.empty())
            settings.stream.codec = codecStr;
        if (!sampleFmtStr.empty())
            settings.stream.sampleFormat = sampleFmtStr;
        settings.stream.streamChunkMs = std::max<size_t>(10, static_cast<size_t>(chunkMs));
        settings.stream.bufferMs = std::max<int32_t>(20, static_cast<int32_t>(bufferMs));
        settings.stream.sendAudioToMutedClients = (sendToMuted == JNI_TRUE);
        settings.streamingclient.initialVolume = static_cast<uint16_t>(std::clamp<int>(initialVolume, 0, 100));
        settings.stream.sources = jstringArrayToVector(env, jSourceUris);

        ImageCache::instance().clearAll();
        if (!dataDir.empty())
        {
            Config::instance().init(dataDir);
            if (clearMutedOnStart == JNI_TRUE)
                Config::instance().clearMutedFlags();
        }
        else
        {
            Config::instance().reset();
        }

        auto handle = std::make_unique<ServerHandle>();
        handle->has_data_dir = !dataDir.empty();
        handle->server = std::make_unique<Server>(handle->io_context, settings);

        // Register custom in-process JNI PCM streams
        const auto jniNames = jstringArrayToVector(env, jJniStreamNames);
        const auto jniCodecs = jstringArrayToVector(env, jJniStreamCodecs);
        const auto jniFormats = jstringArrayToVector(env, jJniStreamSampleFormats);

        std::vector<jint> jniChunks;
        if (jJniStreamChunkMs != nullptr)
        {
            jsize len = env->GetArrayLength(jJniStreamChunkMs);
            jniChunks.resize(static_cast<size_t>(len));
            if (len > 0)
                env->GetIntArrayRegion(jJniStreamChunkMs, 0, len, jniChunks.data());
        }
        std::vector<jint> jniRings;
        if (jJniStreamRingBufferMs != nullptr)
        {
            jsize len = env->GetArrayLength(jJniStreamRingBufferMs);
            jniRings.resize(static_cast<size_t>(len));
            if (len > 0)
                env->GetIntArrayRegion(jJniStreamRingBufferMs, 0, len, jniRings.data());
        }
        std::vector<jint> jniIdleThresholds;
        if (jJniStreamIdleThresholdMs != nullptr)
        {
            jsize len = env->GetArrayLength(jJniStreamIdleThresholdMs);
            jniIdleThresholds.resize(static_cast<size_t>(len));
            if (len > 0)
                env->GetIntArrayRegion(jJniStreamIdleThresholdMs, 0, len, jniIdleThresholds.data());
        }

        for (size_t i = 0; i < jniNames.size(); ++i)
        {
            const std::string& name = jniNames[i];
            if (name.empty())
                throw SnapException("JNI stream name must not be empty");

            const std::string stCodec = (i < jniCodecs.size() && !jniCodecs[i].empty()) ? jniCodecs[i] : settings.stream.codec;
            const std::string stFmt = (i < jniFormats.size() && !jniFormats[i].empty()) ? jniFormats[i] : settings.stream.sampleFormat;
            const size_t stChunkMs = (i < jniChunks.size() && jniChunks[i] > 0)
                ? static_cast<size_t>(jniChunks[i])
                : settings.stream.streamChunkMs;
            const size_t stRingMs = (i < jniRings.size() && jniRings[i] > 0)
                ? static_cast<size_t>(jniRings[i])
                : 1000;
            const int stIdleMs = (i < jniIdleThresholds.size() && jniIdleThresholds[i] > 0)
                ? static_cast<int>(jniIdleThresholds[i])
                : 100;

            StreamUri uri;
            uri.scheme = "jni";
            uri.path = "/" + name;
            uri.query[streamreader::kUriName] = name;
            uri.query[streamreader::kUriCodec] = stCodec;
            uri.query[streamreader::kUriSampleFormat] = stFmt;
            uri.query[streamreader::kUriChunkMs] = std::to_string(stChunkMs);
            uri.query["idle_threshold"] = std::to_string(stIdleMs);
            uri.uri = "jni:///" + name + "?name=" + name + "&codec=" + stCodec + "&sampleformat=" + stFmt +
                      "&chunk_ms=" + std::to_string(stChunkMs) + "&idle_threshold=" + std::to_string(stIdleMs);

            auto jniStream = std::make_shared<JniPcmStream>(
                handle->server->asPcmListener(), handle->io_context, settings, uri,
                streamreader::PcmStream::Source::config, stRingMs);

            if (jJniStreamControlCallbacks != nullptr &&
                static_cast<jsize>(i) < env->GetArrayLength(jJniStreamControlCallbacks))
            {
                jobject cbObj = env->GetObjectArrayElement(jJniStreamControlCallbacks, static_cast<jsize>(i));
                if (cbObj != nullptr)
                {
                    jclass cbCls = env->GetObjectClass(cbObj);
                    jmethodID onStartMid = env->GetMethodID(cbCls, "onStart", "(Ljava/lang/String;)V");
                    jmethodID onCommandMid = env->GetMethodID(cbCls, "onCommand", "(Ljava/lang/String;Ljava/lang/String;)V");
                    env->DeleteLocalRef(cbCls);
                    if (env->ExceptionCheck() || onStartMid == nullptr || onCommandMid == nullptr)
                    {
                        env->DeleteLocalRef(cbObj);
                        throw SnapException("StreamControlCallback is missing onStart or onCommand method");
                    }
                    jobject cbGlobal = env->NewGlobalRef(cbObj);
                    env->DeleteLocalRef(cbObj);
                    auto ctrl = std::make_unique<JniStreamControl>(
                        boost::asio::make_strand(handle->io_context.get_executor()),
                        cbGlobal, onStartMid, onCommandMid);
                    handle->controls[name] = ctrl.get();
                    jniStream->setStreamControl(std::move(ctrl));
                }
            }

            handle->jni_streams[name] = jniStream;
            handle->server->addCustomStream(jniStream);
        }

        handle->work_guard.emplace(boost::asio::make_work_guard(handle->io_context));
        handle->server->start();

        ServerHandle* raw = handle.get();
        handle->threads.reserve(static_cast<size_t>(settings.server.threads));
        for (int n = 0; n < settings.server.threads; ++n)
        {
            handle->threads.emplace_back([raw]() {
                try
                {
                    raw->io_context.run();
                }
                catch (const std::exception& e)
                {
                    LOG(ERROR, LOG_TAG) << "Server worker exception: " << e.what() << "\n";
                }
            });
        }

        return ptrToHandle(handle.release());
    }
    catch (const std::exception& e)
    {
        LOG(ERROR, LOG_TAG) << "nativeStartServer failed: " << e.what() << "\n";
        throwJavaException(env, "java/lang/IllegalStateException", e.what());
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeStopServer(JNIEnv* /*env*/, jclass /*clazz*/, jlong handlePtr)
{
    if (handlePtr == 0)
        return;

    auto* handle = handleToPtr<ServerHandle>(handlePtr);
    handle->work_guard.reset();
    handle->io_context.stop();

    for (auto& t : handle->threads)
    {
        if (t.joinable())
            t.join();
    }
    handle->threads.clear();

    for (auto& kv : handle->controls)
    {
        if (kv.second != nullptr)
            kv.second->shutdown();
    }
    handle->controls.clear();

    if (handle->server)
        handle->server->stop();

    handle->jni_streams.clear();

    if (handle->has_data_dir)
        Config::instance().save();
    Config::instance().reset();
    ImageCache::instance().clearAll();

    delete handle;
}

JNIEXPORT jint JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeWritePcmDirect(
    JNIEnv* env, jclass /*clazz*/, jlong handlePtr, jstring jStreamName, jobject byteBuffer, jint offset, jint length)
{
    if (handlePtr == 0 || byteBuffer == nullptr || offset < 0 || length < 0)
        return -1;
    if (length == 0)
        return 0;

    auto* handle = handleToPtr<ServerHandle>(handlePtr);
    const std::string name = jstringToStdString(env, jStreamName);
    auto iter = handle->jni_streams.find(name);
    if (iter == handle->jni_streams.end() || !iter->second)
        return -1;

    void* addr = env->GetDirectBufferAddress(byteBuffer);
    jlong cap = env->GetDirectBufferCapacity(byteBuffer);
    if (addr == nullptr || cap < 0 || static_cast<jlong>(offset) + static_cast<jlong>(length) > cap)
        return -1;

    const auto* bytes = static_cast<const uint8_t*>(addr) + offset;
    return static_cast<jint>(iter->second->writePcm(bytes, static_cast<size_t>(length)));
}

JNIEXPORT jint JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeWritePcmBytes(
    JNIEnv* env, jclass /*clazz*/, jlong handlePtr, jstring jStreamName, jbyteArray data, jint offset, jint length)
{
    if (handlePtr == 0 || data == nullptr || offset < 0 || length < 0)
        return -1;
    if (length == 0)
        return 0;

    jsize arrLen = env->GetArrayLength(data);
    if (offset + length > arrLen)
        return -1;

    auto* handle = handleToPtr<ServerHandle>(handlePtr);
    const std::string name = jstringToStdString(env, jStreamName);
    auto iter = handle->jni_streams.find(name);
    if (iter == handle->jni_streams.end() || !iter->second)
        return -1;

    std::vector<uint8_t> tmp(static_cast<size_t>(length));
    env->GetByteArrayRegion(data, offset, length, reinterpret_cast<jbyte*>(tmp.data()));
    if (env->ExceptionCheck())
    {
        env->ExceptionClear();
        return -1;
    }

    return static_cast<jint>(iter->second->writePcm(tmp.data(), tmp.size()));
}

JNIEXPORT jboolean JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeSendControlMessage(
    JNIEnv* env, jclass /*clazz*/, jlong handlePtr, jstring jStreamName, jstring jJsonMessage)
{
    if (handlePtr == 0)
        return JNI_FALSE;

    auto* handle = handleToPtr<ServerHandle>(handlePtr);
    const std::string name = jstringToStdString(env, jStreamName);
    auto iter = handle->controls.find(name);
    if (iter == handle->controls.end() || iter->second == nullptr)
        return JNI_FALSE;

    iter->second->receiveMessage(jstringToStdString(env, jJsonMessage));
    return JNI_TRUE;
}

JNIEXPORT jlong JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeStartClient(
    JNIEnv* env, jclass /*clazz*/,
    jstring jUri, jstring jHostId, jint instance,
    jstring jPlayerName, jstring jPlayerParam, jint latencyMs, jstring jSampleFormat,
    jint sharingMode, jint mixerMode, jstring jMixerParam,
    jint channelMode, jint sampleRateHint, jint framesPerBurstHint,
    jstring jServerCertPath, jstring jClientCertPath, jstring jClientKeyPath, jstring jClientKeyPassword,
    jobject jListener)
{
    try
    {
        ClientSettings settings;
        const std::string uriStr = jstringToStdString(env, jUri);
        if (uriStr.empty())
            throw SnapException("Client server URI must not be empty");

        settings.server.uri.parse(uriStr);
        if (settings.server.uri.scheme.empty())
            settings.server.uri.scheme = "tcp";

        const bool validScheme = (settings.server.uri.scheme == "tcp") ||
                                 (settings.server.uri.scheme == "ws")
#ifdef HAS_OPENSSL
                                 || (settings.server.uri.scheme == "wss")
#endif
            ;
        if (!validScheme)
            throw SnapException("Unsupported protocol scheme: " + settings.server.uri.scheme);

        if (!settings.server.uri.port.has_value())
        {
            if (settings.server.uri.scheme == "ws")
                settings.server.uri.port = 1780;
            else if (settings.server.uri.scheme == "wss")
                settings.server.uri.port = 1788;
            else
                settings.server.uri.port = 1704;
        }

        if (!settings.server.uri.user.empty() || !settings.server.uri.password.empty())
        {
            ClientSettings::Server::Auth auth;
            auth.scheme = "Basic";
            auth.param = base64_encode(settings.server.uri.user + ":" + settings.server.uri.password);
            settings.server.auth = auth;
        }

        settings.host_id = jstringToStdString(env, jHostId);
        settings.instance = static_cast<size_t>(std::max<int>(1, static_cast<int>(instance)));

        settings.player.player_name = jstringToStdString(env, jPlayerName);
        settings.player.parameter = jstringToStdString(env, jPlayerParam);
        settings.player.latency = static_cast<int>(latencyMs);

        const std::string fmtStr = jstringToStdString(env, jSampleFormat);
        if (!fmtStr.empty())
            settings.player.sample_format = SampleFormat(fmtStr);

        switch (sharingMode)
        {
            case 1: settings.player.sharing_mode = ClientSettings::SharingMode::shared; break;
            case 2: settings.player.sharing_mode = ClientSettings::SharingMode::exclusive; break;
            default: settings.player.sharing_mode = ClientSettings::SharingMode::unspecified; break;
        }

        switch (mixerMode)
        {
            case 1: settings.player.mixer.mode = ClientSettings::Mixer::Mode::hardware; break;
            case 2: settings.player.mixer.mode = ClientSettings::Mixer::Mode::none; break;
            default: settings.player.mixer.mode = ClientSettings::Mixer::Mode::software; break;
        }
        settings.player.mixer.parameter = jstringToStdString(env, jMixerParam);

        if (channelMode == 1)
            settings.player.channel = "left";
        else if (channelMode == 2)
            settings.player.channel = "right";
        else
            settings.player.channel = "stereo";
        settings.player.channel_count = 2;

#ifdef HAS_OBOE
        if (sampleRateHint > 0)
            oboe::DefaultStreamValues::SampleRate = static_cast<int32_t>(sampleRateHint);
        if (framesPerBurstHint > 0)
            oboe::DefaultStreamValues::FramesPerBurst = static_cast<int32_t>(framesPerBurstHint);
#else
        std::ignore = sampleRateHint;
        std::ignore = framesPerBurstHint;
#endif

        const std::string serverCert = jstringToStdString(env, jServerCertPath);
        if (!serverCert.empty())
        {
            if (serverCert == "default")
                settings.server.server_certificate = "";
            else
                settings.server.server_certificate = serverCert;
        }

        const std::string clientCert = jstringToStdString(env, jClientCertPath);
        const std::string clientKey = jstringToStdString(env, jClientKeyPath);
        if (!clientCert.empty())
            settings.server.certificate = clientCert;
        if (!clientKey.empty())
            settings.server.certificate_key = clientKey;
        settings.server.key_password = jstringToStdString(env, jClientKeyPassword);

        TimeProvider::getInstance().reset();

        auto handle = std::make_unique<ClientHandle>();
        if (jListener != nullptr)
        {
            jclass cls = env->GetObjectClass(jListener);
            jmethodID onStateMid = env->GetMethodID(cls, "onStateChanged", "(ILjava/lang/String;)V");
            jmethodID onStatsMid = env->GetMethodID(cls, "onSyncStats", "(JJJJJJIIZ)V");
            jmethodID onTimeSyncedMid = env->GetMethodID(cls, "onTimeSynced", "(D)V");
            env->DeleteLocalRef(cls);
            if (env->ExceptionCheck() || onStateMid == nullptr || onStatsMid == nullptr || onTimeSyncedMid == nullptr)
                throw SnapException("NativeClientCallback is missing onStateChanged, onSyncStats, or onTimeSynced method");

            handle->cb_state->listener_ref = env->NewGlobalRef(jListener);
            handle->cb_state->on_state_mid = onStateMid;
            handle->cb_state->on_stats_mid = onStatsMid;
            handle->cb_state->on_time_synced_mid = onTimeSyncedMid;
        }

        handle->controller = std::make_unique<Controller>(handle->io_context, settings);

        ClientHandle* raw = handle.get();
        handle->controller->setStateCallback([raw](Controller::State state, const std::string& message) {
            raw->notifyState(static_cast<int>(state), message);
        });
        handle->controller->setStatsCallback([raw](const Stream::SyncStats& stats) {
            raw->notifyStats(stats);
        });
        handle->controller->setTimeSyncCallback([raw](double diff_ms) {
            raw->notifyTimeSynced(diff_ms);
        });

        handle->work_guard.emplace(boost::asio::make_work_guard(handle->io_context));

        // Post Controller::start() onto io_context before launching the worker thread so
        // startClient() returns immediately and resolver_.resolve / socket_.connect never block the caller.
        boost::asio::post(raw->io_context, [raw]() {
            try
            {
                raw->controller->start();
            }
            catch (const std::exception& e)
            {
                LOG(ERROR, LOG_TAG) << "Controller::start failed: " << e.what() << "\n";
                raw->notifyState(static_cast<int>(Controller::State::kError), e.what());
            }
        });

        handle->worker_thread = std::thread([raw]() {
            try
            {
                raw->io_context.run();
            }
            catch (const std::exception& e)
            {
                LOG(ERROR, LOG_TAG) << "Client worker exception: " << e.what() << "\n";
                raw->notifyState(static_cast<int>(Controller::State::kError), e.what());
            }
        });

        return ptrToHandle(handle.release());
    }
    catch (const std::exception& e)
    {
        LOG(ERROR, LOG_TAG) << "nativeStartClient failed: " << e.what() << "\n";
        throwJavaException(env, "java/lang/IllegalStateException", e.what());
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeStopClient(JNIEnv* /*env*/, jclass /*clazz*/, jlong handlePtr)
{
    if (handlePtr == 0)
        return;

    auto* handle = handleToPtr<ClientHandle>(handlePtr);
    handle->work_guard.reset();
    handle->io_context.stop();

    if (handle->worker_thread.joinable())
        handle->worker_thread.join();

    if (handle->controller)
        handle->controller->stop();

    handle->shutdownCallbacks();
    TimeProvider::getInstance().reset();

    delete handle;
}

JNIEXPORT void JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeSetChannelMode(JNIEnv* /*env*/, jclass /*clazz*/, jlong handlePtr, jint mode)
{
    if (handlePtr == 0)
        return;

    auto* handle = handleToPtr<ClientHandle>(handlePtr);
    if (handle->controller)
        handle->controller->setChannelMode(static_cast<int>(mode));
}

JNIEXPORT void JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeSetOutputLatencyHint(JNIEnv* /*env*/, jclass /*clazz*/, jlong handlePtr, jint latencyMs)
{
    if (handlePtr == 0)
        return;

    auto* handle = handleToPtr<ClientHandle>(handlePtr);
    if (handle->controller)
        handle->controller->setOutputLatencyHint(static_cast<int>(latencyMs));
}

JNIEXPORT jboolean JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeSetClientState(JNIEnv* env, jclass /*clazz*/, jlong handlePtr, jstring jStateJson)
{
    if (handlePtr == 0 || jStateJson == nullptr)
        return JNI_FALSE;

    auto* handle = handleToPtr<ClientHandle>(handlePtr);
    if (!handle->controller)
        return JNI_FALSE;
    return handle->controller->setClientState(jstringToStdString(env, jStateJson)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_tech_capullo_lib_1snapcast_1android_SnapcastNative_nativeSetPcmTapListener(JNIEnv* env, jclass /*clazz*/, jlong handlePtr, jobject jTapListener)
{
    if (handlePtr == 0)
        return;

    auto* handle = handleToPtr<ClientHandle>(handlePtr);
    if (!handle->controller)
        return;

    jobject new_ref = nullptr;
    jmethodID new_mid = nullptr;
    if (jTapListener != nullptr)
    {
        jclass cls = env->GetObjectClass(jTapListener);
        new_mid = env->GetMethodID(cls, "onPcm", "([BIIII)V");
        env->DeleteLocalRef(cls);
        if (env->ExceptionCheck() || new_mid == nullptr)
        {
            env->ExceptionClear();
            throwJavaException(env, "java/lang/IllegalArgumentException",
                               "SnapcastPcmTapListener is missing onPcm([BIIII)V");
            return;
        }
        new_ref = env->NewGlobalRef(jTapListener);
    }

    jobject old_ref = nullptr;
    bool stopped = false;
    {
        std::lock_guard<std::mutex> lock(handle->cb_state->mutex);
        stopped = handle->cb_state->stopped;
        if (!stopped)
        {
            old_ref = handle->cb_state->tap_listener_ref;
            handle->cb_state->tap_listener_ref = new_ref;
            handle->cb_state->on_pcm_mid = new_mid;
        }
    }

    if (stopped)
    {
        if (new_ref != nullptr)
            env->DeleteGlobalRef(new_ref);
        return;
    }

    if (old_ref != nullptr)
        env->DeleteGlobalRef(old_ref);

    if (new_ref != nullptr)
    {
        handle->controller->setPcmTapCallback([handle](const uint8_t* data, size_t bytes, const SampleFormat& format) {
            handle->notifyPcmTap(data, bytes, format);
        });
    }
    else
    {
        handle->controller->setPcmTapCallback(nullptr);
    }
}

} // extern "C"
