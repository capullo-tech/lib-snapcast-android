#include "jni_pcm_stream.hpp"

#include "common/aixlog.hpp"
#include "common/str_compat.hpp"

#include <boost/asio/post.hpp>

#include <algorithm>
#include <cstring>

namespace snapcast_jni
{

using namespace std::chrono_literals;

static constexpr auto LOG_TAG = "JniPcmStream";
static constexpr auto kPollInterval = 5ms;
static constexpr auto kIdlePollInterval = 20ms;

JniPcmStream::JniPcmStream(streamreader::PcmStream::Listener* pcmListener,
                           boost::asio::io_context& ioc,
                           const ServerSettings& server_settings,
                           const StreamUri& uri,
                           streamreader::PcmStream::Source source,
                           size_t ring_buffer_ms)
    : streamreader::PcmStream(pcmListener, ioc, server_settings, uri, source),
      pace_timer_(strand_)
{
    idle_threshold_ = std::chrono::milliseconds(std::max(cpt::stoi(uri_.getQuery("idle_threshold", "100")), 10));

    size_t effective_ring_ms = std::max<size_t>(ring_buffer_ms, 100);
    size_t frames_capacity = static_cast<size_t>(sampleFormat_.msRate() * static_cast<double>(effective_ring_ms));
    size_t bytes_capacity = std::max<size_t>(frames_capacity * sampleFormat_.frameSize(), chunk_->payloadSize * 4);
    ring_.resize(bytes_capacity);

    LOG(INFO, LOG_TAG) << "JniPcmStream \"" << name_ << "\" format=" << sampleFormat_.toString()
                       << ", chunk_bytes=" << chunk_->payloadSize
                       << ", ring_bytes=" << ring_.size() << "\n";
}

JniPcmStream::~JniPcmStream()
{
    stop();
}

void JniPcmStream::start()
{
    streamreader::PcmStream::start();
    first_ = true;
    silence_ = 0ms;
    underrun_elapsed_ = 0ms;

    auto self = std::static_pointer_cast<JniPcmStream>(shared_from_this());
    boost::asio::post(strand_, [this, self]() {
        if (active_)
            onTick();
    });
}

void JniPcmStream::stop()
{
    active_ = false;
    pace_timer_.cancel();
    clearBuffer();
    streamreader::PcmStream::stop();
}

void JniPcmStream::clearBuffer()
{
    std::lock_guard<std::mutex> lock(ring_mutex_);
    read_pos_ = 0;
    write_pos_ = 0;
    available_ = 0;
}

size_t JniPcmStream::writePcm(const uint8_t* data, size_t len)
{
    if (data == nullptr || len == 0 || !active_)
        return 0;

    std::lock_guard<std::mutex> lock(ring_mutex_);
    const size_t capacity = ring_.size();
    const size_t free_space = capacity - available_;
    const size_t to_write = std::min(len, free_space);
    if (to_write == 0)
        return 0;

    const size_t first_part = std::min(to_write, capacity - write_pos_);
    std::memcpy(ring_.data() + write_pos_, data, first_part);
    const size_t second_part = to_write - first_part;
    if (second_part > 0)
        std::memcpy(ring_.data(), data + first_part, second_part);

    write_pos_ = (write_pos_ + to_write) % capacity;
    available_ += to_write;
    return to_write;
}

bool JniPcmStream::popChunk(char* dst, size_t len)
{
    std::lock_guard<std::mutex> lock(ring_mutex_);
    if (available_ < len)
        return false;

    const size_t capacity = ring_.size();
    const size_t first_part = std::min(len, capacity - read_pos_);
    std::memcpy(dst, ring_.data() + read_pos_, first_part);
    const size_t second_part = len - first_part;
    if (second_part > 0)
        std::memcpy(dst + first_part, ring_.data(), second_part);

    read_pos_ = (read_pos_ + len) % capacity;
    available_ -= len;
    return true;
}

void JniPcmStream::scheduleTick(std::chrono::steady_clock::duration delay)
{
    auto self = std::static_pointer_cast<JniPcmStream>(shared_from_this());
    pace_timer_.expires_after(delay);
    pace_timer_.async_wait([this, self](const boost::system::error_code& ec) {
        if (!ec && active_)
            onTick();
    });
}

void JniPcmStream::scheduleTickAt(std::chrono::steady_clock::time_point target)
{
    auto self = std::static_pointer_cast<JniPcmStream>(shared_from_this());
    pace_timer_.expires_at(target);
    pace_timer_.async_wait([this, self](const boost::system::error_code& ec) {
        if (!ec && active_)
            onTick();
    });
}

void JniPcmStream::onTick()
{
    if (!active_)
        return;

    if (!popChunk(chunk_->payload, chunk_->payloadSize))
    {
        const auto poll = (state_ == streamreader::ReaderState::kIdle) ? kIdlePollInterval : kPollInterval;
        underrun_elapsed_ += poll;
        if (underrun_elapsed_ >= idle_threshold_)
        {
            setState(streamreader::ReaderState::kIdle);
            underrun_elapsed_ = idle_threshold_;
            first_ = true;
        }
        scheduleTick(poll);
        return;
    }

    underrun_elapsed_ = 0ms;

    if (isSilent(*chunk_))
    {
        silence_ += chunk_->duration<std::chrono::microseconds>();
        if (silence_ >= idle_threshold_)
        {
            setState(streamreader::ReaderState::kIdle);
            silence_ = idle_threshold_;
        }
    }
    else
    {
        silence_ = 0ms;
        setState(streamreader::ReaderState::kPlaying);
    }

    const auto chunk_dur = chunk_->duration<std::chrono::nanoseconds>();
    if (first_)
    {
        first_ = false;
        auto now = std::chrono::steady_clock::now();
        tvEncodedChunk_ = now - chunk_dur;
        nextTick_ = now;
    }

    chunkRead(*chunk_);
    nextTick_ += chunk_dur;
    auto now = std::chrono::steady_clock::now();
    if (nextTick_ >= now)
    {
        scheduleTickAt(nextTick_);
    }
    else
    {
        resync(std::chrono::duration_cast<std::chrono::nanoseconds>(now - nextTick_));
        first_ = true;
        scheduleTick(0ms);
    }
}

} // namespace snapcast_jni
