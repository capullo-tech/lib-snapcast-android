package tech.capullo.lib_snapcast_android

import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * In-process Snapcast server running inside the current JVM/Android process.
 *
 * Supports standard Snapserver URI sources, zero-copy [ByteBuffer] PCM streams (`JniPcmStream`),
 * and in-process JSON-RPC stream control (`JniStreamControl`) without spawning subprocesses.
 */
class SnapcastServer(val config: ServerConfig) : AutoCloseable {

    private val rwLock = ReentrantReadWriteLock()

    @Volatile
    private var nativeHandle: Long = 0L

    @Volatile
    private var stopping: Boolean = false

    val isRunning: Boolean
        get() = nativeHandle != 0L && !stopping

    /**
     * Starts the Snapserver asynchronously on native Boost.Asio worker threads.
     *
     * @throws IllegalStateException if the server is already running or fails to start.
     */
    fun start() {
        SnapcastNative.ensureLoaded()
        rwLock.write {
            check(nativeHandle == 0L) { "SnapcastServer is already running" }
            stopping = false
            val jniStreams = config.jniStreams
            val handle = SnapcastNative.startServer(
                dataDir = config.dataDir,
                tcpStreamEnabled = config.tcpStreamEnabled,
                streamPort = config.streamPort,
                streamBindAddresses = config.streamBindAddresses.toTypedArray(),
                tcpControlEnabled = config.tcpControlEnabled,
                controlPort = config.controlPort,
                controlBindAddresses = config.controlBindAddresses.toTypedArray(),
                httpEnabled = config.httpEnabled,
                httpPort = config.httpPort,
                httpBindAddresses = config.httpBindAddresses.toTypedArray(),
                httpDocRoot = config.httpDocRoot,
                httpHost = config.httpHost,
                httpUrlPrefix = config.httpUrlPrefix,
                httpsEnabled = config.httpsEnabled,
                httpsPort = config.httpsPort,
                httpsBindAddresses = config.httpsBindAddresses.toTypedArray(),
                sslCertificate = config.ssl.certificatePath,
                sslCertificateKey = config.ssl.certificateKeyPath,
                sslKeyPassword = config.ssl.keyPassword,
                codec = config.codec,
                sampleFormat = config.sampleFormat,
                chunkMs = config.chunkMs,
                bufferMs = config.bufferMs,
                sendToMuted = config.sendToMuted,
                initialVolume = config.initialVolume,
                threads = config.threads,
                clearMutedOnStart = config.clearMutedOnStart,
                sourceUris = config.sourceUris.toTypedArray(),
                jniStreamNames = jniStreams.map { it.name }.toTypedArray(),
                jniStreamCodecs = jniStreams.map { it.codec }.toTypedArray(),
                jniStreamSampleFormats = jniStreams.map { it.sampleFormat }.toTypedArray(),
                jniStreamChunkMs = jniStreams.map { it.chunkMs }.toIntArray(),
                jniStreamRingBufferMs = jniStreams.map { it.ringBufferMs }.toIntArray(),
                jniStreamIdleThresholdMs = jniStreams.map { it.idleThresholdMs }.toIntArray(),
                jniStreamControlCallbacks = jniStreams.map { it.controlCallback as Any? }.toTypedArray(),
            )
            check(handle != 0L) { "Failed to start SnapcastServer" }
            nativeHandle = handle
        }
    }

    /**
     * Stops the Snapserver, joins all worker threads, and releases native resources.
     * Safe to call multiple times.
     */
    fun stop() {
        stopping = true
        val handleToStop = rwLock.write {
            val h = nativeHandle
            nativeHandle = 0L
            h
        }
        if (handleToStop != 0L) {
            SnapcastNative.stopServer(handleToStop)
        }
    }

    /**
     * Writes raw PCM audio into a named `JniPcmStream`.
     *
     * When [buffer] is a direct [ByteBuffer] (`ByteBuffer.allocateDirect`), the native ring buffer
     * reads directly from native memory with zero JVM copies.
     *
     * @return number of bytes written into the ring buffer, or `-1` if the server/stream is unavailable.
     */
    fun writePcm(
        streamName: String,
        buffer: ByteBuffer,
        offset: Int = buffer.position(),
        length: Int = buffer.remaining(),
    ): Int {
        if (stopping || length == 0) return if (stopping) -1 else 0
        require(offset >= 0 && length >= 0 && offset + length <= buffer.capacity()) {
            "Invalid offset=$offset, length=$length for buffer capacity=${buffer.capacity()}"
        }
        return rwLock.read {
            val h = nativeHandle
            if (h == 0L || stopping) return@read -1
            if (buffer.isDirect) {
                SnapcastNative.writePcmDirect(h, streamName, buffer, offset, length)
            } else if (buffer.hasArray()) {
                SnapcastNative.writePcmBytes(h, streamName, buffer.array(), buffer.arrayOffset() + offset, length)
            } else {
                val copy = ByteArray(length)
                val dup = buffer.duplicate()
                dup.position(offset)
                dup.get(copy, 0, length)
                SnapcastNative.writePcmBytes(h, streamName, copy, 0, length)
            }
        }
    }

    /**
     * Writes raw PCM audio bytes from a [ByteArray] into a named `JniPcmStream`.
     */
    fun writePcm(
        streamName: String,
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    ): Int {
        if (stopping || length == 0) return if (stopping) -1 else 0
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "Invalid offset=$offset, length=$length for array size=${data.size}"
        }
        return rwLock.read {
            val h = nativeHandle
            if (h == 0L || stopping) return@read -1
            SnapcastNative.writePcmBytes(h, streamName, data, offset, length)
        }
    }

    /**
     * Sends a JSON-RPC notification or response from the host app into Snapserver's
     * [StreamControlCallback] channel for [streamName].
     *
     * Safe to invoke from any thread, including synchronously inside [StreamControlCallback.onStart]
     * or [StreamControlCallback.onCommand].
     */
    fun sendControlMessage(streamName: String, jsonMessage: String): Boolean {
        if (stopping) return false
        return rwLock.read {
            val h = nativeHandle
            if (h == 0L || stopping) return@read false
            SnapcastNative.sendControlMessage(h, streamName, jsonMessage)
        }
    }

    override fun close() {
        stop()
    }
}
