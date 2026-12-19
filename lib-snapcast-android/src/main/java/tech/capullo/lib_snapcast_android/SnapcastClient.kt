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

    @Volatile
    private var outputLatencyHintMs: Int = -1

    @Volatile
    private var clientStateJson: String? = null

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
            if (outputLatencyHintMs >= 0) SnapcastNative.setOutputLatencyHint(handle, outputLatencyHintMs)
            clientStateJson?.let { SnapcastNative.setClientState(handle, it) }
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
     * Output latency of the current route after the platform mixer, in ms, or -1 for unknown.
     *
     * Only the Oboe player on OpenSL ES (Android 8.0 and below) reads it: it has no presentation
     * timestamp, so without this it assumes a fixed 50 ms and plays late by the rest. A Bluetooth
     * route adds its codec and link delay here (223 ms on an Android 6 phone on A2DP). The value
     * is Android's per-stream output latency (the hidden `AudioManager.getOutputLatency`); set it
     * again when the route changes. Kept across [start].
     */
    fun setOutputLatencyHint(latencyMs: Int) {
        outputLatencyHintMs = if (latencyMs < 0) -1 else latencyMs
        if (stopping) return
        rwLock.read {
            val h = nativeHandle
            if (h != 0L && !stopping) {
                SnapcastNative.setOutputLatencyHint(h, outputLatencyHintMs)
            }
        }
    }

    /**
     * Tells the server what this device is doing: [stateJson] is a JSON object, for example
     * `{"outputVolume":0,"output":{"type":"speaker"}}`. The server keeps it for this client
     * without reading it, shows it as `state` in the client's JSON (`Server.GetStatus`) and
     * sends `Client.OnStateChanged` to its controllers. It is the device's own report: it sets
     * no volume and changes nothing on the server but that field.
     *
     * Kept across [start] and sent again after every reconnect. A server that does not announce
     * that it takes a state (an older snapserver) is sent none. A [stateJson] that is not a JSON
     * object, or one over 2048 bytes, is dropped. `"{}"` reports nothing.
     */
    fun setClientState(stateJson: String) {
        clientStateJson = stateJson
        if (stopping) return
        rwLock.read {
            val h = nativeHandle
            if (h != 0L && !stopping) {
                SnapcastNative.setClientState(h, stateJson)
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
