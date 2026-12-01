package tech.capullo.lib_snapcast_android

import android.content.Context
import android.media.AudioManager
import android.os.Build
import java.io.File

/**
 * Android-specific helpers for configuring [SnapcastClient] and [SnapcastServer] using
 * [AudioManager] properties and app storage directories.
 */
object SnapcastAndroid {

    /**
     * Returns the recommended audio player backend for the current Android API level:
     * `"oboe"` on API 26+ and `"opensl"` on API 23-25.
     */
    fun defaultPlayerName(): String =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) "opensl" else "oboe"

    /**
     * Queries the device's optimal output sample rate from [AudioManager], or `0` if unavailable.
     */
    fun outputSampleRate(context: Context): Int {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 0
        return audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 0
    }

    /**
     * Queries the device's optimal output frames-per-buffer from [AudioManager], or `0` if unavailable.
     */
    fun outputFramesPerBuffer(context: Context): Int {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 0
        return audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 0
    }

    /**
     * Returns a recommended `<rate>:16:*` sample format string derived from the device's optimal
     * output sample rate, or an empty string if the rate cannot be queried.
     */
    fun recommendedSampleFormat(context: Context): String {
        val rate = outputSampleRate(context)
        return if (rate > 0) "$rate:16:*" else ""
    }

    /**
     * Returns a writable persistent data directory for Snapserver (`server.json`).
     */
    fun defaultServerDataDir(context: Context): File =
        File(context.filesDir, "snapserver").apply { mkdirs() }

    /**
     * Builds a [ClientConfig] pre-populated with Android audio hints (`oboe`/`opensl`,
     * sample rate, frames-per-buffer, and matching sample format).
     */
    fun createClientConfig(
        context: Context,
        uri: String,
        hostId: String = "",
        channelMode: ChannelMode = ChannelMode.STEREO,
        sharingMode: SharingMode = SharingMode.SHARED,
        latencyMs: Int = 0,
        ssl: ClientSslConfig = ClientSslConfig(),
    ): ClientConfig {
        val rate = outputSampleRate(context)
        val fpb = outputFramesPerBuffer(context)
        return ClientConfig(
            uri = uri,
            hostId = hostId,
            playerName = defaultPlayerName(),
            latencyMs = latencyMs,
            sampleFormat = if (rate > 0) "$rate:16:*" else "",
            sharingMode = sharingMode,
            channelMode = channelMode,
            sampleRateHint = rate,
            framesPerBurstHint = fpb,
            ssl = ssl,
        )
    }

    /**
     * Builds a [ServerConfig] pre-populated with an app-private persistent data directory.
     */
    fun createServerConfig(
        context: Context,
        jniStreams: List<JniPcmStreamConfig> = emptyList(),
        sourceUris: List<String> = emptyList(),
        codec: String = "flac",
        sampleFormat: String = "48000:16:2",
        streamPort: Int = 1704,
        controlPort: Int = 1705,
        httpPort: Int = 1780,
        httpEnabled: Boolean = true,
    ): ServerConfig = ServerConfig(
        dataDir = defaultServerDataDir(context).absolutePath,
        streamPort = streamPort,
        controlPort = controlPort,
        httpEnabled = httpEnabled,
        httpPort = httpPort,
        codec = codec,
        sampleFormat = sampleFormat,
        sourceUris = sourceUris,
        jniStreams = jniStreams,
    )
}
