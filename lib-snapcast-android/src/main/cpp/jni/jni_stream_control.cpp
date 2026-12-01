#include "jni_stream_control.hpp"

#include "jni_env_scope.hpp"

#include "common/aixlog.hpp"

#include <boost/asio/post.hpp>

namespace snapcast_jni
{

static constexpr auto LOG_TAG = "JniStreamControl";

JniStreamControl::JniStreamControl(const boost::asio::any_io_executor& executor,
                                   jobject callback_global_ref,
                                   jmethodID on_start_method,
                                   jmethodID on_command_method)
    : streamreader::StreamControl(executor),
      state_(std::make_shared<SharedState>())
{
    state_->callback_ref = callback_global_ref;
    state_->on_start_mid = on_start_method;
    state_->on_command_mid = on_command_method;
}

JniStreamControl::~JniStreamControl()
{
    shutdown();
}

void JniStreamControl::shutdown()
{
    jobject ref_to_delete = nullptr;
    {
        std::lock_guard<std::mutex> lock(state_->mutex);
        state_->stopped = true;
        ref_to_delete = state_->callback_ref;
        state_->callback_ref = nullptr;
    }
    if (ref_to_delete != nullptr)
    {
        JniEnvScope env;
        if (env)
            env->DeleteGlobalRef(ref_to_delete);
    }
}

void JniStreamControl::doStart(const std::string& stream_id, const ServerSettings& /*server_settings*/)
{
    {
        std::lock_guard<std::mutex> lock(state_->mutex);
        state_->stream_id = stream_id;
    }

    // Post onStart onto executor_ so Kotlin callers can safely call sendControlMessage()
    // inside onStart without deadlocking on SnapcastServer's lock or seeing a zero nativeHandle.
    auto state = state_;
    boost::asio::post(executor_, [state, stream_id]() {
        JniEnvScope env;
        if (!env)
            return;

        jobject local_cb = nullptr;
        jmethodID mid = nullptr;
        {
            std::lock_guard<std::mutex> lock(state->mutex);
            if (state->stopped || state->callback_ref == nullptr || state->on_start_mid == nullptr)
                return;
            local_cb = env->NewLocalRef(state->callback_ref);
            mid = state->on_start_mid;
        }
        if (local_cb == nullptr)
            return;

        jstring jStreamId = env->NewStringUTF(stream_id.c_str());
        env->CallVoidMethod(local_cb, mid, jStreamId);
        env.checkAndClearException("JniStreamControl::onStart");
        if (jStreamId != nullptr)
            env->DeleteLocalRef(jStreamId);
        env->DeleteLocalRef(local_cb);
    });
}

void JniStreamControl::doCommand(const jsonrpcpp::Request& request)
{
    const std::string json_str = request.to_json().dump();
    LOG(DEBUG, LOG_TAG) << "Sending control command: " << json_str << "\n";

    JniEnvScope env;
    if (!env)
        return;

    jobject local_cb = nullptr;
    jmethodID mid = nullptr;
    std::string stream_id;
    {
        std::lock_guard<std::mutex> lock(state_->mutex);
        if (state_->stopped || state_->callback_ref == nullptr || state_->on_command_mid == nullptr)
            return;
        local_cb = env->NewLocalRef(state_->callback_ref);
        mid = state_->on_command_mid;
        stream_id = state_->stream_id;
    }
    if (local_cb == nullptr)
        return;

    jstring jStreamId = env->NewStringUTF(stream_id.c_str());
    jstring jJson = env->NewStringUTF(json_str.c_str());
    env->CallVoidMethod(local_cb, mid, jStreamId, jJson);
    env.checkAndClearException("JniStreamControl::onCommand");
    if (jJson != nullptr)
        env->DeleteLocalRef(jJson);
    if (jStreamId != nullptr)
        env->DeleteLocalRef(jStreamId);
    env->DeleteLocalRef(local_cb);
}

void JniStreamControl::receiveMessage(std::string json_message)
{
    auto state = state_;
    boost::asio::post(executor_, [this, state, msg = std::move(json_message)]() {
        {
            std::lock_guard<std::mutex> lock(state->mutex);
            if (state->stopped)
                return;
        }
        onReceive(msg);
    });
}

} // namespace snapcast_jni
