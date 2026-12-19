package tech.capullo.lib_snapcast_android

import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-level JNI bindings to the unified in-process `libsnapcast_jni.so` library.
 *
 * Most callers should use [SnapcastServer], [SnapcastClient], and [SnapcastAndroid] instead of
 * invoking these native entry points directly.
 */
object SnapcastNative {
    const val LIBRARY_NAME: String = "snapcast_jni"
    const val LIBRARY_PATH_PROPERTY: String = "snapcast.jni.library.path"

    private val loaded = AtomicBoolean(false)

    /**
     * Ensures `libsnapcast_jni.so` is loaded into the current JVM/ART process.
     *
     * On desktop JVM tests, setting `-Dsnapcast.jni.library.path=/abs/path/to/libsnapcast_jni.so`
     * loads the library directly via [System.load]; otherwise [System.loadLibrary] is used.
     */
    fun ensureLoaded() {
        if (loaded.get()) return
        synchronized(loaded) {
            if (loaded.get()) return
            val explicitPath = System.getProperty(LIBRARY_PATH_PROPERTY)
            if (!explicitPath.isNullOrBlank()) {
                System.load(explicitPath)
            } else {
                System.loadLibrary(LIBRARY_NAME)
            }
            loaded.set(true)
        }
    }

    /**
     * Explicitly loads the JNI library from an absolute path (useful in host JVM tests).
     */
    fun loadFromPath(absolutePath: String) {
        synchronized(loaded) {
            if (!loaded.get()) {
                System.load(absolutePath)
                loaded.set(true)
            }
        }
    }

    fun version(): String {
        ensureLoaded()
        return nativeGetVersion()
    }

    fun supportedPlayers(): List<String> {
        ensureLoaded()
        return nativeGetSupportedPlayers().toList()
    }

    fun supportedCodecs(): List<String> {
        ensureLoaded()
        return nativeGetSupportedCodecs().toList()
    }

    fun supportedServerCodecs(): List<String> {
        ensureLoaded()
        return nativeGetSupportedServerCodecs().toList()
    }

    fun hasSsl(): Boolean {
        ensureLoaded()
        return nativeHasSsl()
    }

    fun configureLogging(level: LogLevel, tag: String = "Snapcast") {
        ensureLoaded()
        nativeConfigureLogging(level.nativeValue, tag)
    }

    internal interface NativeClientCallback {
        fun onStateChanged(stateOrdinal: Int, message: String)
        fun onSyncStats(
            chunkAgeUs: Long,
            miniMedianUs: Long,
            shortMedianUs: Long,
            medianUs: Long,
            timeDiffUs: Long,
            dacLatencyUs: Long,
            bufferSize: Int,
            frameDelta: Int,
            hardSync: Boolean,
        )
        fun onTimeSynced(diffToServerMs: Double)
    }

    internal fun startServer(
        dataDir: String,
        tcpStreamEnabled: Boolean,
        streamPort: Int,
        streamBindAddresses: Array<String>,
        tcpControlEnabled: Boolean,
        controlPort: Int,
        controlBindAddresses: Array<String>,
        httpEnabled: Boolean,
        httpPort: Int,
        httpBindAddresses: Array<String>,
        httpDocRoot: String,
        httpHost: String,
        httpUrlPrefix: String,
        httpsEnabled: Boolean,
        httpsPort: Int,
        httpsBindAddresses: Array<String>,
        sslCertificate: String,
        sslCertificateKey: String,
        sslKeyPassword: String,
        codec: String,
        sampleFormat: String,
        chunkMs: Int,
        bufferMs: Int,
        sendToMuted: Boolean,
        initialVolume: Int,
        threads: Int,
        clearMutedOnStart: Boolean,
        sourceUris: Array<String>,
        jniStreamNames: Array<String>,
        jniStreamCodecs: Array<String>,
        jniStreamSampleFormats: Array<String>,
        jniStreamChunkMs: IntArray,
        jniStreamRingBufferMs: IntArray,
        jniStreamIdleThresholdMs: IntArray,
        jniStreamControlCallbacks: Array<Any?>,
    ): Long = nativeStartServer(
        dataDir,
        tcpStreamEnabled,
        streamPort,
        streamBindAddresses,
        tcpControlEnabled,
        controlPort,
        controlBindAddresses,
        httpEnabled,
        httpPort,
        httpBindAddresses,
        httpDocRoot,
        httpHost,
        httpUrlPrefix,
        httpsEnabled,
        httpsPort,
        httpsBindAddresses,
        sslCertificate,
        sslCertificateKey,
        sslKeyPassword,
        codec,
        sampleFormat,
        chunkMs,
        bufferMs,
        sendToMuted,
        initialVolume,
        threads,
        clearMutedOnStart,
        sourceUris,
        jniStreamNames,
        jniStreamCodecs,
        jniStreamSampleFormats,
        jniStreamChunkMs,
        jniStreamRingBufferMs,
        jniStreamIdleThresholdMs,
        jniStreamControlCallbacks,
    )

    internal fun stopServer(handle: Long) = nativeStopServer(handle)

    internal fun writePcmDirect(
        handle: Long,
        streamName: String,
        buffer: ByteBuffer,
        offset: Int,
        length: Int,
    ): Int = nativeWritePcmDirect(handle, streamName, buffer, offset, length)

    internal fun writePcmBytes(
        handle: Long,
        streamName: String,
        data: ByteArray,
        offset: Int,
        length: Int,
    ): Int = nativeWritePcmBytes(handle, streamName, data, offset, length)

    internal fun sendControlMessage(
        handle: Long,
        streamName: String,
        jsonMessage: String,
    ): Boolean = nativeSendControlMessage(handle, streamName, jsonMessage)

    internal fun startClient(
        uri: String,
        hostId: String,
        instance: Int,
        playerName: String,
        playerParam: String,
        latencyMs: Int,
        sampleFormat: String,
        sharingMode: Int,
        mixerMode: Int,
        mixerParam: String,
        channelMode: Int,
        sampleRateHint: Int,
        framesPerBurstHint: Int,
        serverCertPath: String,
        clientCertPath: String,
        clientKeyPath: String,
        clientKeyPassword: String,
        listener: Any?,
    ): Long = nativeStartClient(
        uri,
        hostId,
        instance,
        playerName,
        playerParam,
        latencyMs,
        sampleFormat,
        sharingMode,
        mixerMode,
        mixerParam,
        channelMode,
        sampleRateHint,
        framesPerBurstHint,
        serverCertPath,
        clientCertPath,
        clientKeyPath,
        clientKeyPassword,
        listener,
    )

    internal fun stopClient(handle: Long) = nativeStopClient(handle)

    internal fun setChannelMode(handle: Long, mode: Int) = nativeSetChannelMode(handle, mode)

    internal fun setOutputLatencyHint(handle: Long, latencyMs: Int) = nativeSetOutputLatencyHint(handle, latencyMs)

    internal fun setClientState(handle: Long, stateJson: String): Boolean = nativeSetClientState(handle, stateJson)

    internal fun setPcmTapListener(handle: Long, listener: SnapcastPcmTapListener?) =
        nativeSetPcmTapListener(handle, listener)

    // Note: Keep all external JNI methods private (never `internal`) so Kotlin never mangles
    // their JVM names with `$<module_name>`.

    @JvmStatic
    private external fun nativeGetVersion(): String

    @JvmStatic
    private external fun nativeGetSupportedPlayers(): Array<String>

    @JvmStatic
    private external fun nativeGetSupportedCodecs(): Array<String>

    @JvmStatic
    private external fun nativeGetSupportedServerCodecs(): Array<String>

    @JvmStatic
    private external fun nativeHasSsl(): Boolean

    @JvmStatic
    private external fun nativeConfigureLogging(minLevel: Int, tag: String)

    @JvmStatic
    private external fun nativeStartServer(
        dataDir: String,
        tcpStreamEnabled: Boolean,
        streamPort: Int,
        streamBindAddresses: Array<String>,
        tcpControlEnabled: Boolean,
        controlPort: Int,
        controlBindAddresses: Array<String>,
        httpEnabled: Boolean,
        httpPort: Int,
        httpBindAddresses: Array<String>,
        httpDocRoot: String,
        httpHost: String,
        httpUrlPrefix: String,
        httpsEnabled: Boolean,
        httpsPort: Int,
        httpsBindAddresses: Array<String>,
        sslCertificate: String,
        sslCertificateKey: String,
        sslKeyPassword: String,
        codec: String,
        sampleFormat: String,
        chunkMs: Int,
        bufferMs: Int,
        sendToMuted: Boolean,
        initialVolume: Int,
        threads: Int,
        clearMutedOnStart: Boolean,
        sourceUris: Array<String>,
        jniStreamNames: Array<String>,
        jniStreamCodecs: Array<String>,
        jniStreamSampleFormats: Array<String>,
        jniStreamChunkMs: IntArray,
        jniStreamRingBufferMs: IntArray,
        jniStreamIdleThresholdMs: IntArray,
        jniStreamControlCallbacks: Array<Any?>,
    ): Long

    @JvmStatic
    private external fun nativeStopServer(handle: Long)

    @JvmStatic
    private external fun nativeWritePcmDirect(
        handle: Long,
        streamName: String,
        buffer: ByteBuffer,
        offset: Int,
        length: Int,
    ): Int

    @JvmStatic
    private external fun nativeWritePcmBytes(
        handle: Long,
        streamName: String,
        data: ByteArray,
        offset: Int,
        length: Int,
    ): Int

    @JvmStatic
    private external fun nativeSendControlMessage(
        handle: Long,
        streamName: String,
        jsonMessage: String,
    ): Boolean

    @JvmStatic
    private external fun nativeStartClient(
        uri: String,
        hostId: String,
        instance: Int,
        playerName: String,
        playerParam: String,
        latencyMs: Int,
        sampleFormat: String,
        sharingMode: Int,
        mixerMode: Int,
        mixerParam: String,
        channelMode: Int,
        sampleRateHint: Int,
        framesPerBurstHint: Int,
        serverCertPath: String,
        clientCertPath: String,
        clientKeyPath: String,
        clientKeyPassword: String,
        listener: Any?,
    ): Long

    @JvmStatic
    private external fun nativeStopClient(handle: Long)

    @JvmStatic
    private external fun nativeSetChannelMode(handle: Long, mode: Int)

    @JvmStatic
    private external fun nativeSetOutputLatencyHint(handle: Long, latencyMs: Int)

    @JvmStatic
    private external fun nativeSetClientState(handle: Long, stateJson: String): Boolean

    @JvmStatic
    private external fun nativeSetPcmTapListener(handle: Long, listener: Any?)
}
