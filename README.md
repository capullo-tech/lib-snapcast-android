# lib-snapcast-android

In-process Android & JVM library wrapping [Snapcast](https://github.com/badaix/snapcast) (`snapserver` + `snapclient`) into a single 16 KB page-aligned native library (`libsnapcast_jni.so`) with a Kotlin API.

## Highlights

- **Single in-process library (`libsnapcast_jni.so`)**: No `ProcessBuilder`, no subprocess executables, no `useLegacyPackaging = true` required, and full Android 15+ 16 KB ELF page alignment.
- **Zero-copy PCM streaming (`JniPcmStream`)**: Feed PCM frames directly from a `ByteBuffer.allocateDirect(...)` into Snapserver's encoder without FIFOs or pipes.
- **In-process JSON-RPC stream control (`JniStreamControl`)**: Handle `Plugin.Stream.*` requests/notifications via `StreamControlCallback` without spawning external control scripts.
- **Transport & codec support**: `tcp://`, `ws://`, and `wss://` (OpenSSL), plus PCM, FLAC, Opus, and Ogg/Vorbis decoding.
- **Live channel routing, PCM tapping & telemetry**: Switch Oboe stereo/left/right channels at runtime via `SnapcastClient.setChannelMode()`, tap pre-volume decoded PCM wait-free via `SnapcastClient.setPcmTapListener()`, and observe lock-free 1 Hz `SyncStats` plus bidirectional `onTimeSynced()` completion. On Android 8.0 and below (Oboe on OpenSL ES, no presentation timestamp) pass the route's output latency with `SnapcastClient.setOutputLatencyHint()`, or the client assumes a fixed 50 ms.
- **Client state and server-set channel**: `SnapcastClient.setClientState()` reports a JSON object about the device (its output volume, its route) that the server shows per client in `Server.GetStatus` and announces with `Client.OnStateChanged`. A controller sets a client's channel with the JSON-RPC request `Client.SetChannel` (`stereo`, `left`, `right`, or empty for none); the client applies it by itself.

## Installation

### Option 1: GitHub Packages

Add the repository to your project's `settings.gradle.kts` or root `build.gradle.kts`:

```kotlin
repositories {
    maven {
        url = uri("https://maven.pkg.github.com/capullo-tech/lib-snapcast-android")
        credentials {
            username = project.findProperty("gpr.user") as String? ?: System.getenv("GITHUB_USERNAME")
            password = project.findProperty("gpr.key") as String? ?: System.getenv("GITHUB_TOKEN")
        }
    }
}
```

Add the dependency:

```kotlin
dependencies {
    implementation("tech.capullo:lib-snapcast-android:0.36.0")
}
```

### Option 2: JitPack

```kotlin
repositories {
    maven { url = uri("https://jitpack.io") }
}

dependencies {
    implementation("com.github.capullo-tech:lib-snapcast-android:v0.36.0")
}
```

## Usage

### Running Snapclient

```kotlin
import tech.capullo.lib_snapcast_android.*

SnapcastNative.configureLogging(LogLevel.INFO, "Snapcast")

val clientConfig = SnapcastAndroid.createClientConfig(
    context = applicationContext,
    uri = "tcp://192.168.1.10:1704", // or "ws://host:1780", "wss://host:1788"
    channelMode = ChannelMode.STEREO,
)

val client = SnapcastClient(
    config = clientConfig,
    listener = object : SnapcastClientListener {
        override fun onStateChanged(state: ClientState, message: String) {
            // DISCONNECTED, CONNECTING, CONNECTED, PLAYING, ERROR
        }

        override fun onSyncStats(stats: SyncStats) {
            // 1 Hz lock-free sync metrics: stats.medianMs, stats.timeDiffMs, stats.dacLatencyMs
        }

        override fun onTimeSynced(diffToServerMs: Double) {
            // Initial quick time-sync round completed (bidirectional link proven)
        }
    },
)

client.start() // Non-blocking

// Switch output routing live without restarting playback:
client.setChannelMode(ChannelMode.LEFT)

// Report what this device is doing; the server shows it per client in Server.GetStatus.
// Kept across start() and sent again after every reconnect:
client.setClientState("""{"outputVolume":0,"output":{"type":"speaker"}}""")

// Optional: tap pre-volume decoded PCM wait-free (e.g. for room-mic calibration):
client.setPcmTapListener { pcm, length, sampleRate, bits, channels ->
    // Consumed on a non-real-time worker thread; pass null to disarm.
}

// Clean shutdown:
client.stop()
```

### Running Snapserver with DirectByteBuffer PCM & Stream Control

```kotlin
import java.nio.ByteBuffer
import tech.capullo.lib_snapcast_android.*

lateinit var server: SnapcastServer

val controlCallback = object : StreamControlCallback {
    override fun onStart(streamId: String) {
        // Safe to call sendControlMessage() directly inside onStart:
        server.sendControlMessage(
            streamId,
            """{"jsonrpc":"2.0","method":"Plugin.Stream.Ready"}""",
        )
    }

    override fun onCommand(streamId: String, jsonRequest: String) {
        // Respond to Plugin.Stream.Player.GetProperties / Control / SetProperty
    }
}

val serverConfig = SnapcastAndroid.createServerConfig(
    context = applicationContext,
    codec = "flac",
    jniStreams = listOf(
        JniPcmStreamConfig(
            name = "AppAudio",
            sampleFormat = "48000:16:2",
            idleThresholdMs = 10_000,
            controlCallback = controlCallback,
        ),
    ),
)

server = SnapcastServer(serverConfig)
server.start()

// Feed PCM audio zero-copy from a DirectByteBuffer:
val pcmBuffer = ByteBuffer.allocateDirect(3840) // 20ms @ 48kHz 16-bit stereo
// ... fill pcmBuffer ...
server.writePcm("AppAudio", pcmBuffer, offset = 0, length = 3840)

// Clean shutdown:
server.stop()
```

## Building

Clone with submodules:

```shell
git clone --recurse-submodules https://github.com/capullo-tech/lib-snapcast-android.git
```

Build the Android release AAR and unit tests:

```shell
./gradlew :lib-snapcast-android:assembleRelease :lib-snapcast-android:testReleaseUnitTest
```

### Native Prefab Dependencies

The prebuilt Android Prefab native dependencies (`openssl`, `boost`, `flac`, `ogg`, `vorbis`, `opus`, `soxr`, `oboe`) are built reproducibly in [`capullo-tech/snapcast-deps`](https://github.com/capullo-tech/snapcast-deps) and downloaded automatically (with SHA-256 verification and caching under `~/.gradle/caches/snapcast-deps/`) on the first Gradle build.

To build offline or against locally built Prefab AARs, pass:

```shell
./gradlew :lib-snapcast-android:assembleRelease -PsnapcastDepsDir=/path/to/aars
```

### Optional Gradle Properties

You can customize ABIs and optional codecs/TLS at build time:

```shell
./gradlew :lib-snapcast-android:assembleRelease \
  -PabiFilters=arm64-v8a \
  -PbuildWithFlac=true \
  -PbuildWithVorbis=true \
  -PbuildWithOpus=true \
  -PbuildWithSsl=true
```

> **Note on Ogg/Vorbis on Android:** `vorbis-1.3.7.aar` ships `libvorbis` (decoder) without `libvorbisenc` (encoder), so on Android the client supports Ogg/Vorbis decoding while the in-process server supports PCM, FLAC, and Opus encoding.

## Acknowledgements

- [Snapcast](https://github.com/badaix/snapcast)
- [Snapdroid](https://github.com/badaix/snapdroid)
