#pragma once

#include "server/streamreader/pcm_stream.hpp"

#include <boost/asio/io_context.hpp>
#include <boost/asio/steady_timer.hpp>

#include <chrono>
#include <cstddef>
#include <cstdint>
#include <mutex>
#include <vector>

namespace snapcast_jni
{

/// In-process PCM stream backed by a bounded ring buffer fed from JVM (zero-copy DirectByteBuffer)
/// and paced onto the Snapserver encoder by a chunk-duration steady_timer.
class JniPcmStream : public streamreader::PcmStream
{
public:
    JniPcmStream(streamreader::PcmStream::Listener* pcmListener,
                 boost::asio::io_context& ioc,
                 const ServerSettings& server_settings,
                 const StreamUri& uri,
                 streamreader::PcmStream::Source source,
                 size_t ring_buffer_ms = 1000);

    ~JniPcmStream() override;

    void start() override;
    void stop() override;

    /// Non-blocking write into the bounded ring buffer.
    /// @return number of bytes written (may be less than @p len if buffer is full)
    size_t writePcm(const uint8_t* data, size_t len);

    /// Clear any buffered PCM bytes.
    void clearBuffer();

private:
    void scheduleTick(std::chrono::steady_clock::duration delay);
    void scheduleTickAt(std::chrono::steady_clock::time_point target);
    void onTick();
    bool popChunk(char* dst, size_t len);

    boost::asio::steady_timer pace_timer_;
    std::chrono::time_point<std::chrono::steady_clock> nextTick_;
    bool first_{true};

    std::chrono::microseconds silence_{0};
    std::chrono::milliseconds idle_threshold_{100};
    std::chrono::milliseconds underrun_elapsed_{0};

    mutable std::mutex ring_mutex_;
    std::vector<uint8_t> ring_;
    size_t read_pos_{0};
    size_t write_pos_{0};
    size_t available_{0};
};

} // namespace snapcast_jni
