#pragma once

#include "server/streamreader/stream_control.hpp"

#include <jni.h>

#include <memory>
#include <mutex>
#include <string>

namespace snapcast_jni
{

/// In-process StreamControl implementation bridging Snapserver JSON-RPC stream control
/// directly to a JVM callback object (replaces the standalone snapcontrol subprocess).
class JniStreamControl : public streamreader::StreamControl
{
public:
    JniStreamControl(const boost::asio::any_io_executor& executor,
                     jobject callback_global_ref,
                     jmethodID on_start_method,
                     jmethodID on_command_method);

    ~JniStreamControl() override;

    /// Deliver an inbound JSON-RPC message (notification or response) from JVM into Snapserver.
    /// Thread-safe; posts onto executor_.
    void receiveMessage(std::string json_message);

    /// Invalidate callback global ref and prevent further JNI callbacks.
    void shutdown();

protected:
    void doStart(const std::string& stream_id, const ServerSettings& server_settings) override;
    void doCommand(const jsonrpcpp::Request& request) override;

private:
    struct SharedState
    {
        std::mutex mutex;
        bool stopped{false};
        jobject callback_ref{nullptr};
        jmethodID on_start_mid{nullptr};
        jmethodID on_command_mid{nullptr};
        std::string stream_id;
    };

    std::shared_ptr<SharedState> state_;
};

} // namespace snapcast_jni
