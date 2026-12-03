package tech.capullo.lib_snapcast_android

import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * In-process Snapcast client running inside the current JVM/Android process.
 *
 * Supports `tcp://`, `ws://`, and `wss://` (when built with SSL), live [ChannelMode] switching,
 * structured lifecycle state callbacks, and 1 Hz lock-free [SyncStats].
 */
class SnapcastClient(
    val config: ClientConfig,
    private val listener: SnapcastClientListener? = null,
) : AutoCloseable {

    private val rwLock = ReentrantReadWriteLock()

    @Volatile
    private var nativeHandle: Long = 0L

    @Volatile
    private var stopping: Boolean = false

    @Volatile
    private var currentState: ClientState = ClientState.DISCONNECTED

    @Volatile
    private var pcmTapListener: SnapcastPcmTapListener? = null

    val isRunning: Boolean
        get() = nativeHandle != 0L && !stopping

    val state: ClientState
        get() = currentState

    /**
     * Starts the Snapclient non-blockingly on its own Boost.Asio worker thread.
     *
     * @throws IllegalStateException if the client is already running or fails to initialize.
     */
    fun start() {
        SnapcastNative.ensureLoaded()
        rwLock.write {
            check(nativeHandle == 0L) { "SnapcastClient is already running" }
            stopping = false
            val bridge = object : SnapcastNative.NativeClientCallback {
                override fun onStateChanged(stateOrdinal: Int, message: String) {
                    val mapped = ClientState.fromNative(stateOrdinal)
                    currentState = mapped
                    listener?.onStateChanged(mapped, message)
                }

                override fun onSyncStats(
                    chunkAgeUs: Long,
                    miniMedianUs: Long,
                    shortMedianUs: Long,
                    medianUs: Long,
                    timeDiffUs: Long,
                    dacLatencyUs: Long,
                    bufferSize: Int,
                    frameDelta: Int,
                    hardSync: Boolean,
                ) {
                    listener?.onSyncStats(
                        SyncStats(
                            chunkAgeUs = chunkAgeUs,
                            miniMedianUs = miniMedianUs,
                            shortMedianUs = shortMedianUs,
                            medianUs = medianUs,
                            timeDiffUs = timeDiffUs,
                            dacLatencyUs = dacLatencyUs,
                            bufferSize = bufferSize,
                            frameDelta = frameDelta,
                            hardSync = hardSync,
                        ),
                    )
                }

                override fun onTimeSynced(diffToServerMs: Double) {
                    listener?.onTimeSynced(diffToServerMs)
                }
            }

            val handle = SnapcastNative.startClient(
                uri = config.uri,
                hostId = config.hostId,
                instance = config.instance,
                playerName = config.playerName,
                playerParam = config.playerParameter,
                latencyMs = config.latencyMs,
                sampleFormat = config.sampleFormat,
                sharingMode = config.sharingMode.nativeValue,
                mixerMode = config.mixerMode.nativeValue,
                mixerParam = config.mixerParameter,
                channelMode = config.channelMode.nativeValue,
                sampleRateHint = config.sampleRateHint,
                framesPerBurstHint = config.framesPerBurstHint,
                serverCertPath = config.ssl.serverCertificatePath,
                clientCertPath = config.ssl.clientCertificatePath,
                clientKeyPath = config.ssl.clientCertificateKeyPath,
                clientKeyPassword = config.ssl.keyPassword,
                listener = bridge,
            )
            check(handle != 0L) { "Failed to start SnapcastClient" }
            nativeHandle = handle
            pcmTapListener?.let { SnapcastNative.setPcmTapListener(handle, it) }
        }
    }

    /**
     * Stops the Snapclient cleanly, joins its worker thread, and releases native resources.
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
            SnapcastNative.stopClient(handleToStop)
        }
        currentState = ClientState.DISCONNECTED
    }

    /**
     * Switches the playback channel mode (`STEREO`, `LEFT`, `RIGHT`) at runtime without restarting
     * the audio stream.
     */
    fun setChannelMode(mode: ChannelMode) {
        if (stopping) return
        rwLock.read {
            val h = nativeHandle
            if (h != 0L && !stopping) {
                SnapcastNative.setChannelMode(h, mode.nativeValue)
            }
        }
    }

    /**
     * Arms or disarms (pass `null`) a wait-free pre-volume PCM tap on this client's playback stream.
     * Can be toggled dynamically while playing without restarting audio output.
     */
    fun setPcmTapListener(listener: SnapcastPcmTapListener?) {
        pcmTapListener = listener
        if (stopping) return
        rwLock.read {
            val h = nativeHandle
            if (h != 0L && !stopping) {
                SnapcastNative.setPcmTapListener(h, listener)
            }
        }
    }

    override fun close() {
        stop()
    }
}
