package tech.capullo.lib_snapcast_android

/**
 * Native log verbosity levels matching AixLog severities.
 */
enum class LogLevel(val nativeValue: Int) {
    TRACE(0),
    DEBUG(1),
    INFO(2),
    NOTICE(3),
    WARNING(4),
    ERROR(5),
    FATAL(6),
    OFF(7),
}

/**
 * Runtime stereo/channel routing mode supported by OboePlayer.
 */
enum class ChannelMode(val nativeValue: Int) {
    STEREO(0),
    LEFT(1),
    RIGHT(2);

    companion object {
        fun fromNative(value: Int): ChannelMode = when (value) {
            1 -> LEFT
            2 -> RIGHT
            else -> STEREO
        }
    }
}

/**
 * Audio device sharing mode (used by OboePlayer).
 */
enum class SharingMode(val nativeValue: Int) {
    UNSPECIFIED(0),
    SHARED(1),
    EXCLUSIVE(2),
}

/**
 * Client audio mixer mode.
 */
enum class MixerMode(val nativeValue: Int) {
    SOFTWARE(0),
    HARDWARE(1),
    NONE(2),
}

/**
 * Lifecycle states emitted by [SnapcastClient].
 */
enum class ClientState(val nativeValue: Int) {
    DISCONNECTED(0),
    CONNECTING(1),
    CONNECTED(2),
    PLAYING(3),
    ERROR(4);

    companion object {
        fun fromNative(value: Int): ClientState = when (value) {
            1 -> CONNECTING
            2 -> CONNECTED
            3 -> PLAYING
            4 -> ERROR
            else -> DISCONNECTED
        }
    }
}

/**
 * 1 Hz synchronization telemetry snapshot read wait-free from the audio playback stream.
 */
data class SyncStats(
    val chunkAgeUs: Long,
    val miniMedianUs: Long,
    val shortMedianUs: Long,
    val medianUs: Long,
    val timeDiffUs: Long,
    val dacLatencyUs: Long,
    val bufferSize: Int,
    val frameDelta: Int,
    val hardSync: Boolean,
) {
    val chunkAgeMs: Double get() = chunkAgeUs / 1000.0
    val miniMedianMs: Double get() = miniMedianUs / 1000.0
    val shortMedianMs: Double get() = shortMedianUs / 1000.0
    val medianMs: Double get() = medianUs / 1000.0
    val timeDiffMs: Double get() = timeDiffUs / 1000.0
    val dacLatencyMs: Double get() = dacLatencyUs / 1000.0
}

/**
 * In-process JSON-RPC stream control callback (replaces external `snapcontrol` scripts).
 *
 * [onStart] is always dispatched asynchronously on the server's Boost.Asio executor, so calling
 * [SnapcastServer.sendControlMessage] inside [onStart] (for example to emit `Plugin.Stream.Ready`)
 * is safe and non-deadlocking.
 */
interface StreamControlCallback {
    /** Called once the stream has started on the server. */
    fun onStart(streamId: String)

    /** Called when Snapserver sends a JSON-RPC request (e.g., `Plugin.Stream.Player.GetProperties`). */
    fun onCommand(streamId: String, jsonRequest: String)
}

/**
 * Configuration for an in-process zero-copy PCM stream fed via [SnapcastServer.writePcm].
 */
data class JniPcmStreamConfig(
    val name: String,
    val codec: String = "",
    val sampleFormat: String = "",
    val chunkMs: Int = 0,
    val ringBufferMs: Int = 1000,
    val idleThresholdMs: Int = 100,
    val controlCallback: StreamControlCallback? = null,
) {
    init {
        require(name.isNotBlank()) { "JNI stream name must not be blank" }
        require(chunkMs >= 0) { "chunkMs must be >= 0 (0 = server default)" }
        require(ringBufferMs >= 0) { "ringBufferMs must be >= 0" }
        require(idleThresholdMs >= 0) { "idleThresholdMs must be >= 0" }
    }
}

/**
 * TLS certificate configuration for Snapserver HTTPS/WSS.
 */
data class ServerSslConfig(
    val certificatePath: String = "",
    val certificateKeyPath: String = "",
    val keyPassword: String = "",
) {
    val isConfigured: Boolean
        get() = certificatePath.isNotBlank() && certificateKeyPath.isNotBlank()
}

/**
 * Configuration for an in-process [SnapcastServer].
 */
data class ServerConfig(
    val dataDir: String = "",
    val tcpStreamEnabled: Boolean = true,
    val streamPort: Int = 1704,
    val streamBindAddresses: List<String> = listOf("::"),
    val tcpControlEnabled: Boolean = true,
    val controlPort: Int = 1705,
    val controlBindAddresses: List<String> = listOf("::"),
    val httpEnabled: Boolean = true,
    val httpPort: Int = 1780,
    val httpBindAddresses: List<String> = listOf("::"),
    val httpDocRoot: String = "",
    val httpHost: String = "",
    val httpUrlPrefix: String = "",
    val httpsEnabled: Boolean = false,
    val httpsPort: Int = 1788,
    val httpsBindAddresses: List<String> = listOf("::"),
    val ssl: ServerSslConfig = ServerSslConfig(),
    val codec: String = "flac",
    val sampleFormat: String = "48000:16:2",
    val chunkMs: Int = 20,
    val bufferMs: Int = 1000,
    val sendToMuted: Boolean = false,
    val initialVolume: Int = 100,
    val threads: Int = 0,
    val clearMutedOnStart: Boolean = false,
    val sourceUris: List<String> = emptyList(),
    val jniStreams: List<JniPcmStreamConfig> = emptyList(),
) {
    init {
        if (tcpStreamEnabled) {
            require(streamPort in 1..65535) { "streamPort must be in 1..65535" }
            require(streamBindAddresses.isNotEmpty()) { "streamBindAddresses must not be empty" }
        }
        if (tcpControlEnabled) {
            require(controlPort in 1..65535) { "controlPort must be in 1..65535" }
            require(controlBindAddresses.isNotEmpty()) { "controlBindAddresses must not be empty" }
        }
        if (httpEnabled) {
            require(httpPort in 1..65535) { "httpPort must be in 1..65535" }
            require(httpBindAddresses.isNotEmpty()) { "httpBindAddresses must not be empty" }
        }
        if (httpsEnabled) {
            require(httpsPort in 1..65535) { "httpsPort must be in 1..65535" }
            require(httpsBindAddresses.isNotEmpty()) { "httpsBindAddresses must not be empty" }
            require(ssl.isConfigured) { "httpsEnabled requires both certificatePath and certificateKeyPath" }
        }
        require(codec.isNotBlank()) { "codec must not be blank" }
        require(sampleFormat.isNotBlank()) { "sampleFormat must not be blank" }
        require(chunkMs >= 10) { "chunkMs must be >= 10" }
        require(bufferMs >= 20) { "bufferMs must be >= 20" }
        require(initialVolume in 0..100) { "initialVolume must be in 0..100" }
        require(threads >= 0) { "threads must be >= 0" }
        require(sourceUris.isNotEmpty() || jniStreams.isNotEmpty()) {
            "At least one source URI or JNI PCM stream must be configured"
        }
        val names = jniStreams.map { it.name }
        require(names.size == names.toSet().size) { "Duplicate JNI stream names: $names" }
    }
}

/**
 * TLS options for `wss://` client connections.
 */
data class ClientSslConfig(
    /** Empty disables server verification; `"default"` uses system CA certs; otherwise path to a PEM CA bundle. */
    val serverCertificatePath: String = "",
    val clientCertificatePath: String = "",
    val clientCertificateKeyPath: String = "",
    val keyPassword: String = "",
)

/**
 * Configuration for an in-process [SnapcastClient].
 */
data class ClientConfig(
    /** Server URI such as `tcp://192.168.1.10:1704`, `tcp://[::1]:1704`, `ws://host:1780`, or `wss://host:1788`. */
    val uri: String,
    val hostId: String = "",
    val instance: Int = 1,
    /** Audio backend name (`oboe`, `opensl`, `file`, etc.). Empty uses the platform default. */
    val playerName: String = "",
    /** Optional backend-specific parameter (e.g. `filename=/path/to/out.pcm` for `file`). */
    val playerParameter: String = "",
    val latencyMs: Int = 0,
    /** Optional target resample format `<rate>:<bits>:<channels>`, e.g. `48000:16:*`. */
    val sampleFormat: String = "",
    val sharingMode: SharingMode = SharingMode.SHARED,
    val mixerMode: MixerMode = MixerMode.SOFTWARE,
    val mixerParameter: String = "",
    val channelMode: ChannelMode = ChannelMode.STEREO,
    /** Optional Android AudioManager output sample rate hint for Oboe. */
    val sampleRateHint: Int = 0,
    /** Optional Android AudioManager frames-per-buffer hint for Oboe. */
    val framesPerBurstHint: Int = 0,
    val ssl: ClientSslConfig = ClientSslConfig(),
) {
    init {
        require(uri.isNotBlank()) { "Client URI must not be blank" }
        val schemeEnd = uri.indexOf("://")
        if (schemeEnd >= 0) {
            val scheme = uri.substring(0, schemeEnd).lowercase()
            require(scheme in SUPPORTED_SCHEMES) {
                "Unsupported URI scheme '$scheme'; expected one of $SUPPORTED_SCHEMES"
            }
        }
        require(instance >= 1) { "instance must be >= 1" }
        require(sampleRateHint >= 0) { "sampleRateHint must be >= 0" }
        require(framesPerBurstHint >= 0) { "framesPerBurstHint must be >= 0" }
    }

    companion object {
        private val SUPPORTED_SCHEMES = setOf("tcp", "ws", "wss")
    }
}

/**
 * Listener for [SnapcastClient] lifecycle state changes and 1 Hz synchronization stats.
 */
interface SnapcastClientListener {
    fun onStateChanged(state: ClientState, message: String) {}
    fun onSyncStats(stats: SyncStats) {}
    /** Invoked once the initial bidirectional quick time sync round with the server completes. */
    fun onTimeSynced(diffToServerMs: Double) {}
}

/**
 * Callback receiving pre-volume, time-synchronized PCM tapped wait-free from [SnapcastClient]'s
 * playback stream on a non-real-time worker thread (for example, room-mic calibration reference).
 */
fun interface SnapcastPcmTapListener {
    fun onPcm(pcm: ByteArray, length: Int, sampleRate: Int, bits: Int, channels: Int)
}
