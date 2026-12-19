package tech.capullo.snapcastandroidexample

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tech.capullo.lib_snapcast_android.ChannelMode
import tech.capullo.lib_snapcast_android.ClientConfig
import tech.capullo.lib_snapcast_android.ClientSslConfig
import tech.capullo.lib_snapcast_android.ClientState
import tech.capullo.lib_snapcast_android.JniPcmStreamConfig
import tech.capullo.lib_snapcast_android.LogLevel
import tech.capullo.lib_snapcast_android.ServerConfig
import tech.capullo.lib_snapcast_android.ServerSslConfig
import tech.capullo.lib_snapcast_android.SnapcastAndroid
import tech.capullo.lib_snapcast_android.SnapcastClient
import tech.capullo.lib_snapcast_android.SnapcastClientListener
import tech.capullo.lib_snapcast_android.SnapcastNative
import tech.capullo.lib_snapcast_android.SnapcastServer
import tech.capullo.lib_snapcast_android.StreamControlCallback
import tech.capullo.lib_snapcast_android.SyncStats
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class SnapcastSmokeTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val activeClients = CopyOnWriteArrayList<SnapcastClient>()
    private val activeServers = CopyOnWriteArrayList<SnapcastServer>()

    @After
    fun tearDown() {
        activeClients.forEach { runCatching { it.stop() } }
        activeClients.clear()
        activeServers.forEach { runCatching { it.stop() } }
        activeServers.clear()
    }

    @Test
    fun nativeJniLibraryLoadsAndReportsCapabilities() {
        SnapcastNative.configureLogging(LogLevel.INFO, "SnapcastSmoke")
        val version = SnapcastNative.version()
        assertTrue("Unexpected version: '$version'", version.isNotBlank())

        val players = SnapcastNative.supportedPlayers()
        assertTrue("Expected oboe player in $players", players.contains("oboe"))
        assertTrue("Expected opensl player in $players", players.contains("opensl"))
        assertTrue("Expected file player in $players", players.contains("file"))

        val codecs = SnapcastNative.supportedCodecs()
        assertTrue("Expected pcm decoder in $codecs", codecs.contains("pcm"))
        assertTrue("Expected flac decoder in $codecs", codecs.contains("flac"))
        assertTrue("Expected opus decoder in $codecs", codecs.contains("opus"))
        assertTrue("Expected ogg decoder in $codecs", codecs.contains("ogg"))

        // Android vorbis-1.3.7.aar ships decoder only (no libvorbisenc), so server codecs omit ogg.
        val serverCodecs = SnapcastNative.supportedServerCodecs()
        assertTrue("Expected pcm encoder in $serverCodecs", serverCodecs.contains("pcm"))
        assertTrue("Expected flac encoder in $serverCodecs", serverCodecs.contains("flac"))
        assertTrue("Expected opus encoder in $serverCodecs", serverCodecs.contains("opus"))
        assertFalse("Unexpected ogg encoder on Android in $serverCodecs", serverCodecs.contains("ogg"))
        assertTrue("Expected SSL support in native library", SnapcastNative.hasSsl())
    }

    @Test
    fun inProcessIpv4PcmDirectBufferAndStreamControlRoundTrip() {
        val bindAddress = "127.0.0.1"
        val (streamPort, controlPort) = findFreePorts(bindAddress, 2)
        val hostId = "smoke-ipv4-${UUID.randomUUID().toString().take(8)}"
        val dataDir = File(context.cacheDir, "snapserver-$hostId").apply {
            deleteRecursively()
            mkdirs()
        }
        val pcmOutputFile = File(dataDir, "decoded.pcm")

        val serverRef = AtomicReference<SnapcastServer?>()
        val getPropsReceived = CountDownLatch(1)
        val playingLatch = CountDownLatch(1)
        val statsLatch = CountDownLatch(1)
        val stopFeeding = AtomicBoolean(false)
        var feederThread: Thread? = null

        val controlCallback = object : StreamControlCallback {
            override fun onStart(streamId: String) {
                // Must be safe to call sendControlMessage() directly inside onStart without deadlock.
                val sent = serverRef.get()?.sendControlMessage(
                    streamId,
                    """{"jsonrpc":"2.0","method":"Plugin.Stream.Ready"}""",
                ) ?: false
                assertTrue("sendControlMessage inside onStart failed", sent)
            }

            override fun onCommand(streamId: String, jsonRequest: String) {
                val req = JSONObject(jsonRequest)
                if (req.optString("method") == "Plugin.Stream.Player.GetProperties") {
                    val id = req.getInt("id")
                    val reply = """{"jsonrpc":"2.0","id":$id,"result":{"canControl":true,"canPlay":true,"canPause":true,"playbackStatus":"playing","metadata":{"title":"Smoke Track"}}}"""
                    serverRef.get()?.sendControlMessage(streamId, reply)
                    getPropsReceived.countDown()
                }
            }
        }

        try {
            val server = SnapcastServer(
                ServerConfig(
                    dataDir = dataDir.absolutePath,
                    streamPort = streamPort,
                    streamBindAddresses = listOf(bindAddress),
                    controlPort = controlPort,
                    controlBindAddresses = listOf(bindAddress),
                    httpEnabled = false,
                    codec = "pcm",
                    bufferMs = 200,
                    jniStreams = listOf(
                        JniPcmStreamConfig(
                            name = "InProcessStream",
                            codec = "pcm",
                            sampleFormat = "48000:16:2",
                            controlCallback = controlCallback,
                        ),
                    ),
                ),
            ).also {
                serverRef.set(it)
                activeServers.add(it)
            }
            server.start()

            assertTrue(
                "Timed out waiting for Plugin.Stream.Player.GetProperties command",
                getPropsReceived.await(10, TimeUnit.SECONDS),
            )

            val client = SnapcastClient(
                config = ClientConfig(
                    uri = "tcp://$bindAddress:$streamPort",
                    hostId = hostId,
                    playerName = "file",
                    playerParameter = "filename=${pcmOutputFile.absolutePath}",
                ),
                listener = object : SnapcastClientListener {
                    override fun onStateChanged(state: ClientState, message: String) {
                        if (state == ClientState.PLAYING) playingLatch.countDown()
                    }

                    override fun onSyncStats(stats: SyncStats) {
                        statsLatch.countDown()
                    }
                },
            ).also { activeClients.add(it) }
            client.start()

            assertTrue("Client did not enter PLAYING state", playingLatch.await(10, TimeUnit.SECONDS))
            assertTrue(
                "Client ($hostId) not visible as connected in Server.GetStatus",
                waitUntilClientConnected(bindAddress, controlPort, hostId),
            )

            feederThread = startDirectBufferFeeder(server, "InProcessStream", stopFeeding)

            assertTrue(
                "Client did not decode non-zero PCM audio",
                waitUntilNonZeroPcmDecoded(pcmOutputFile),
            )
            assertTrue("Did not receive 1 Hz SyncStats callback", statsLatch.await(5, TimeUnit.SECONDS))

            val status = queryServerStatus(bindAddress, controlPort)
            val streams = status.getJSONObject("result").getJSONObject("server").getJSONArray("streams")
            assertEquals("Smoke Track", streams.getJSONObject(0).getJSONObject("properties").getJSONObject("metadata").getString("title"))
        } finally {
            stopFeeding.set(true)
            feederThread?.join(2000)
            dataDir.deleteRecursively()
        }
    }

    @Test
    fun inProcessIpv6FlacHandshakeAndDecoding() {
        val bindAddress = "::1"
        val (streamPort, controlPort) = findFreePorts(bindAddress, 2)
        val hostId = "smoke-ipv6-${UUID.randomUUID().toString().take(8)}"
        val dataDir = File(context.cacheDir, "snapserver-$hostId").apply {
            deleteRecursively()
            mkdirs()
        }
        val pcmOutputFile = File(dataDir, "decoded.pcm")
        val stopFeeding = AtomicBoolean(false)
        var feederThread: Thread? = null

        try {
            val server = SnapcastServer(
                ServerConfig(
                    dataDir = dataDir.absolutePath,
                    streamPort = streamPort,
                    streamBindAddresses = listOf(bindAddress),
                    controlPort = controlPort,
                    controlBindAddresses = listOf(bindAddress),
                    httpEnabled = false,
                    codec = "flac",
                    bufferMs = 200,
                    jniStreams = listOf(JniPcmStreamConfig(name = "FlacStream")),
                ),
            ).also { activeServers.add(it) }
            server.start()

            val client = SnapcastClient(
                ClientConfig(
                    uri = "tcp://[::1]:$streamPort",
                    hostId = hostId,
                    playerName = "file",
                    playerParameter = "filename=${pcmOutputFile.absolutePath}",
                ),
            ).also { activeClients.add(it) }
            client.start()

            assertTrue(
                "IPv6 client ($hostId) did not connect",
                waitUntilClientConnected(bindAddress, controlPort, hostId),
            )

            feederThread = startDirectBufferFeeder(server, "FlacStream", stopFeeding)
            assertTrue(
                "IPv6 FLAC client did not decode non-zero PCM audio",
                waitUntilNonZeroPcmDecoded(pcmOutputFile),
            )
        } finally {
            stopFeeding.set(true)
            feederThread?.join(2000)
            dataDir.deleteRecursively()
        }
    }

    @Test
    fun inProcessWebSocketAndOpusStreaming() {
        val bindAddress = "127.0.0.1"
        val (httpPort, controlPort) = findFreePorts(bindAddress, 2)
        val hostId = "smoke-ws-${UUID.randomUUID().toString().take(8)}"
        val dataDir = File(context.cacheDir, "snapserver-$hostId").apply {
            deleteRecursively()
            mkdirs()
        }
        val pcmOutputFile = File(dataDir, "decoded.pcm")
        val stopFeeding = AtomicBoolean(false)
        var feederThread: Thread? = null

        try {
            val server = SnapcastServer(
                ServerConfig(
                    dataDir = dataDir.absolutePath,
                    tcpStreamEnabled = false,
                    controlPort = controlPort,
                    controlBindAddresses = listOf(bindAddress),
                    httpEnabled = true,
                    httpPort = httpPort,
                    httpBindAddresses = listOf(bindAddress),
                    codec = "opus",
                    bufferMs = 200,
                    jniStreams = listOf(JniPcmStreamConfig(name = "OpusWsStream")),
                ),
            ).also { activeServers.add(it) }
            server.start()

            val client = SnapcastClient(
                ClientConfig(
                    uri = "ws://$bindAddress:$httpPort",
                    hostId = hostId,
                    playerName = "file",
                    playerParameter = "filename=${pcmOutputFile.absolutePath}",
                ),
            ).also { activeClients.add(it) }
            client.start()

            assertTrue(
                "WebSocket client ($hostId) did not connect",
                waitUntilClientConnected(bindAddress, controlPort, hostId),
            )

            feederThread = startDirectBufferFeeder(server, "OpusWsStream", stopFeeding)
            assertTrue(
                "WebSocket Opus client did not decode non-zero PCM audio",
                waitUntilNonZeroPcmDecoded(pcmOutputFile),
            )
        } finally {
            stopFeeding.set(true)
            feederThread?.join(2000)
            dataDir.deleteRecursively()
        }
    }

    @Test
    fun inProcessWssTlsHandshakeVerificationAndStreaming() {
        assertTrue("Expected SSL support for wss:// test", SnapcastNative.hasSsl())

        val bindAddress = "127.0.0.1"
        val (httpsPort, controlPort) = findFreePorts(bindAddress, 2)
        val hostId = "smoke-wss-${UUID.randomUUID().toString().take(8)}"
        val dataDir = File(context.cacheDir, "snapserver-$hostId").apply {
            deleteRecursively()
            mkdirs()
        }
        val pcmOutputFile = File(dataDir, "decoded.pcm")
        val playingLatch = CountDownLatch(1)
        val stopFeeding = AtomicBoolean(false)
        var feederThread: Thread? = null

        try {
            val serverPem = TestCertGenerator.writeSelfSignedPem(
                dir = dataDir,
                prefix = "server",
                commonName = "localhost",
            )

            val server = SnapcastServer(
                ServerConfig(
                    dataDir = dataDir.absolutePath,
                    tcpStreamEnabled = false,
                    controlPort = controlPort,
                    controlBindAddresses = listOf(bindAddress),
                    httpEnabled = false,
                    httpsEnabled = true,
                    httpsPort = httpsPort,
                    httpsBindAddresses = listOf(bindAddress),
                    ssl = ServerSslConfig(
                        certificatePath = serverPem.certFile.absolutePath,
                        certificateKeyPath = serverPem.keyFile.absolutePath,
                    ),
                    codec = "flac",
                    bufferMs = 200,
                    jniStreams = listOf(JniPcmStreamConfig(name = "WssFlacStream")),
                ),
            ).also { activeServers.add(it) }
            server.start()

            val client = SnapcastClient(
                config = ClientConfig(
                    uri = "wss://$bindAddress:$httpsPort",
                    hostId = hostId,
                    playerName = "file",
                    playerParameter = "filename=${pcmOutputFile.absolutePath}",
                    ssl = ClientSslConfig(
                        serverCertificatePath = serverPem.certFile.absolutePath,
                    ),
                ),
                listener = object : SnapcastClientListener {
                    override fun onStateChanged(state: ClientState, message: String) {
                        if (state == ClientState.PLAYING) playingLatch.countDown()
                    }
                },
            ).also { activeClients.add(it) }
            client.start()

            assertTrue("WSS client did not enter PLAYING state", playingLatch.await(10, TimeUnit.SECONDS))
            assertTrue(
                "WSS client ($hostId) did not connect",
                waitUntilClientConnected(bindAddress, controlPort, hostId),
            )

            feederThread = startDirectBufferFeeder(server, "WssFlacStream", stopFeeding)
            assertTrue(
                "WSS FLAC client did not decode non-zero PCM audio",
                waitUntilNonZeroPcmDecoded(pcmOutputFile),
            )
        } finally {
            stopFeeding.set(true)
            feederThread?.join(2000)
            dataDir.deleteRecursively()
        }
    }

    @Test
    fun inProcessWssRejectsUntrustedServerCertificate() {
        assertTrue("Expected SSL support for wss:// negative test", SnapcastNative.hasSsl())

        val bindAddress = "127.0.0.1"
        val (httpsPort, controlPort) = findFreePorts(bindAddress, 2)
        val hostId = "smoke-wss-badcert-${UUID.randomUUID().toString().take(8)}"
        val dataDir = File(context.cacheDir, "snapserver-$hostId").apply {
            deleteRecursively()
            mkdirs()
        }
        val pcmOutputFile = File(dataDir, "decoded.pcm")
        val errorLatch = CountDownLatch(1)
        val lastError = AtomicReference("")
        val reachedPlaying = AtomicBoolean(false)

        try {
            val serverPem = TestCertGenerator.writeSelfSignedPem(
                dir = dataDir,
                prefix = "server",
                commonName = "localhost",
            )
            val untrustedCaPem = TestCertGenerator.writeSelfSignedPem(
                dir = dataDir,
                prefix = "other-ca",
                commonName = "untrusted.local",
            )

            val server = SnapcastServer(
                ServerConfig(
                    dataDir = dataDir.absolutePath,
                    tcpStreamEnabled = false,
                    controlPort = controlPort,
                    controlBindAddresses = listOf(bindAddress),
                    httpEnabled = false,
                    httpsEnabled = true,
                    httpsPort = httpsPort,
                    httpsBindAddresses = listOf(bindAddress),
                    ssl = ServerSslConfig(
                        certificatePath = serverPem.certFile.absolutePath,
                        certificateKeyPath = serverPem.keyFile.absolutePath,
                    ),
                    codec = "pcm",
                    bufferMs = 200,
                    jniStreams = listOf(JniPcmStreamConfig(name = "WssRejectStream")),
                ),
            ).also { activeServers.add(it) }
            server.start()

            val client = SnapcastClient(
                config = ClientConfig(
                    uri = "wss://$bindAddress:$httpsPort",
                    hostId = hostId,
                    playerName = "file",
                    playerParameter = "filename=${pcmOutputFile.absolutePath}",
                    ssl = ClientSslConfig(
                        serverCertificatePath = untrustedCaPem.certFile.absolutePath,
                    ),
                ),
                listener = object : SnapcastClientListener {
                    override fun onStateChanged(state: ClientState, message: String) {
                        if (state == ClientState.PLAYING) reachedPlaying.set(true)
                        if ((state == ClientState.DISCONNECTED || state == ClientState.ERROR) &&
                            message.isNotBlank()
                        ) {
                            lastError.set(message)
                            errorLatch.countDown()
                        }
                    }
                },
            ).also { activeClients.add(it) }
            client.start()

            assertTrue(
                "Expected TLS verification error callback when server cert is untrusted",
                errorLatch.await(10, TimeUnit.SECONDS),
            )
            assertFalse("Client unexpectedly reached PLAYING with untrusted certificate", reachedPlaying.get())
            val msgLower = lastError.get().lowercase()
            assertTrue(
                "Expected certificate/SSL verification error, got '${lastError.get()}'",
                msgLower.contains("cert") || msgLower.contains("ssl") || msgLower.contains("verify"),
            )
        } finally {
            dataDir.deleteRecursively()
        }
    }

    @Test
    fun oboePlayerStartsAndSwitchesChannelModeLive() {
        val bindAddress = "127.0.0.1"
        val (streamPort, controlPort) = findFreePorts(bindAddress, 2)
        val hostId = "smoke-oboe-${UUID.randomUUID().toString().take(8)}"
        val dataDir = File(context.cacheDir, "snapserver-$hostId").apply {
            deleteRecursively()
            mkdirs()
        }
        val playingLatch = CountDownLatch(1)

        try {
            val server = SnapcastServer(
                ServerConfig(
                    dataDir = dataDir.absolutePath,
                    streamPort = streamPort,
                    streamBindAddresses = listOf(bindAddress),
                    controlPort = controlPort,
                    controlBindAddresses = listOf(bindAddress),
                    httpEnabled = false,
                    codec = "pcm",
                    bufferMs = 200,
                    jniStreams = listOf(JniPcmStreamConfig(name = "OboeStream")),
                ),
            ).also { activeServers.add(it) }
            server.start()

            val clientConfig = SnapcastAndroid.createClientConfig(
                context = context,
                uri = "tcp://$bindAddress:$streamPort",
                hostId = hostId,
                channelMode = ChannelMode.STEREO,
            ).copy(playerName = "oboe")

            val client = SnapcastClient(
                config = clientConfig,
                listener = object : SnapcastClientListener {
                    override fun onStateChanged(state: ClientState, message: String) {
                        if (state == ClientState.PLAYING) playingLatch.countDown()
                    }
                },
            ).also { activeClients.add(it) }
            client.start()

            assertTrue("Oboe client did not reach PLAYING", playingLatch.await(10, TimeUnit.SECONDS))
            assertTrue(waitUntilClientConnected(bindAddress, controlPort, hostId))

            client.setChannelMode(ChannelMode.LEFT)
            client.setChannelMode(ChannelMode.RIGHT)
            client.setChannelMode(ChannelMode.STEREO)
            assertNotNull(client.state)
        } finally {
            dataDir.deleteRecursively()
        }
    }

    @Test
    fun clientStateReachesServerStatusAndServerSetsChannel() {
        val bindAddress = "127.0.0.1"
        val (streamPort, controlPort) = findFreePorts(bindAddress, 2)
        val hostId = "smoke-state-${UUID.randomUUID().toString().take(8)}"
        val dataDir = File(context.cacheDir, "snapserver-$hostId").apply {
            deleteRecursively()
            mkdirs()
        }
        val playingLatch = CountDownLatch(1)

        try {
            val server = SnapcastServer(
                ServerConfig(
                    dataDir = dataDir.absolutePath,
                    streamPort = streamPort,
                    streamBindAddresses = listOf(bindAddress),
                    controlPort = controlPort,
                    controlBindAddresses = listOf(bindAddress),
                    httpEnabled = false,
                    codec = "pcm",
                    bufferMs = 200,
                    jniStreams = listOf(JniPcmStreamConfig(name = "StateStream")),
                ),
            ).also { activeServers.add(it) }
            server.start()

            val clientConfig = SnapcastAndroid.createClientConfig(
                context = context,
                uri = "tcp://$bindAddress:$streamPort",
                hostId = hostId,
                channelMode = ChannelMode.STEREO,
            ).copy(playerName = "oboe")

            val client = SnapcastClient(
                config = clientConfig,
                listener = object : SnapcastClientListener {
                    override fun onStateChanged(state: ClientState, message: String) {
                        if (state == ClientState.PLAYING) playingLatch.countDown()
                    }
                },
            ).also { activeClients.add(it) }

            // Set before the start: kept, and sent once the server has answered the Hello.
            client.setClientState("""{"outputVolume":0,"output":{"type":"speaker"}}""")
            client.start()

            assertTrue("Client did not reach PLAYING", playingLatch.await(10, TimeUnit.SECONDS))
            assertTrue(
                "The state set before start() is not in Server.GetStatus",
                waitUntilClient(bindAddress, controlPort, hostId) {
                    it.optJSONObject("state")?.optInt("outputVolume", -1) == 0
                },
            )

            client.setClientState("""{"outputVolume":40,"output":{"type":"bluetooth","name":"Speaker"}}""")
            assertTrue(
                "The state set while connected is not in Server.GetStatus",
                waitUntilClient(bindAddress, controlPort, hostId) {
                    val state = it.optJSONObject("state")
                    state != null && state.optInt("outputVolume", -1) == 40 && state.optJSONObject("output")?.optString("name") == "Speaker"
                },
            )

            // Not a JSON object: dropped, and the last state stays.
            client.setClientState("[1]")
            Thread.sleep(500)
            val afterBad = findClient(queryServerStatus(bindAddress, controlPort), hostId)
            assertNotNull(afterBad)
            assertEquals(40, afterBad!!.getJSONObject("state").getInt("outputVolume"))
            // A report sets no volume: the server's default stands.
            assertEquals(100, afterBad.getJSONObject("config").getJSONObject("volume").getInt("percent"))
            assertFalse(afterBad.getJSONObject("config").has("channel"))

            val reply = controlRequest(
                bindAddress,
                controlPort,
                """{"id":7,"jsonrpc":"2.0","method":"Client.SetChannel","params":{"id":"$hostId","channel":"right"}}""",
            )
            assertEquals("right", reply.getJSONObject("result").getString("channel"))
            assertTrue(
                "The channel a controller set is not in Server.GetStatus",
                waitUntilClient(bindAddress, controlPort, hostId) {
                    it.getJSONObject("config").optString("channel") == "right" && it.optBoolean("connected")
                },
            )
            assertTrue("Client stopped after the server set its channel", client.isRunning)
        } finally {
            dataDir.deleteRecursively()
        }
    }

    @Test
    fun inProcessClientPcmTapReceivesDecodedAudioAndDisarmsCleanly() {
        val bindAddress = "127.0.0.1"
        val (streamPort, controlPort) = findFreePorts(bindAddress, 2)
        val hostId = "smoke-pcmtap-${UUID.randomUUID().toString().take(8)}"
        val dataDir = File(context.cacheDir, "snapserver-$hostId").apply {
            deleteRecursively()
            mkdirs()
        }
        val pcmOutputFile = File(dataDir, "decoded.pcm")
        val playingLatch = CountDownLatch(1)
        val timeSyncedLatch = CountDownLatch(1)
        val nonZeroTapLatch = CountDownLatch(1)
        val observedFormat = AtomicReference<Triple<Int, Int, Int>?>(null)
        val tappedBytesAfterDisarm = java.util.concurrent.atomic.AtomicInteger(0)
        val disarmed = AtomicBoolean(false)
        val stopFeeding = AtomicBoolean(false)
        var feederThread: Thread? = null

        try {
            val server = SnapcastServer(
                ServerConfig(
                    dataDir = dataDir.absolutePath,
                    streamPort = streamPort,
                    streamBindAddresses = listOf(bindAddress),
                    controlPort = controlPort,
                    controlBindAddresses = listOf(bindAddress),
                    httpEnabled = false,
                    codec = "pcm",
                    bufferMs = 200,
                    jniStreams = listOf(
                        JniPcmStreamConfig(
                            name = "TapStream",
                            codec = "pcm",
                            sampleFormat = "48000:16:2",
                            idleThresholdMs = 2000,
                        ),
                    ),
                ),
            ).also { activeServers.add(it) }
            server.start()

            val client = SnapcastClient(
                config = ClientConfig(
                    uri = "tcp://$bindAddress:$streamPort",
                    hostId = hostId,
                    playerName = "file",
                    playerParameter = "filename=${pcmOutputFile.absolutePath}",
                    sampleFormat = "48000:16:2",
                ),
                listener = object : SnapcastClientListener {
                    override fun onStateChanged(state: ClientState, message: String) {
                        if (state == ClientState.PLAYING) playingLatch.countDown()
                    }

                    override fun onTimeSynced(diffToServerMs: Double) {
                        timeSyncedLatch.countDown()
                    }
                },
            ).also { activeClients.add(it) }
            client.start()

            assertTrue("Client did not reach PLAYING", playingLatch.await(10, TimeUnit.SECONDS))
            assertTrue("Client did not complete initial time sync", timeSyncedLatch.await(10, TimeUnit.SECONDS))
            feederThread = startDirectBufferFeeder(server, "TapStream", stopFeeding)

            // Arm the PCM tap dynamically while already playing (zero restart).
            client.setPcmTapListener { pcm, length, sampleRate, bits, channels ->
                if (disarmed.get()) {
                    tappedBytesAfterDisarm.addAndGet(length)
                    return@setPcmTapListener
                }
                observedFormat.compareAndSet(null, Triple(sampleRate, bits, channels))
                for (i in 0 until length) {
                    if (pcm[i].toInt() != 0) {
                        nonZeroTapLatch.countDown()
                        break
                    }
                }
            }

            assertTrue(
                "PCM tap did not receive non-zero decoded audio",
                nonZeroTapLatch.await(10, TimeUnit.SECONDS),
            )
            assertEquals(Triple(48000, 16, 2), observedFormat.get())

            // Disarm and confirm callbacks stop cleanly.
            client.setPcmTapListener(null)
            Thread.sleep(150)
            disarmed.set(true)
            tappedBytesAfterDisarm.set(0)
            Thread.sleep(300)
            assertEquals(0, tappedBytesAfterDisarm.get())
        } finally {
            stopFeeding.set(true)
            feederThread?.join(2000)
            dataDir.deleteRecursively()
        }
    }

    private fun startDirectBufferFeeder(
        server: SnapcastServer,
        streamName: String,
        stopFlag: AtomicBoolean,
    ): Thread {
        val sampleRate = 48000
        val framesPerChunk = 960 // 20ms at 48kHz
        val directBuf = ByteBuffer.allocateDirect(framesPerChunk * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until framesPerChunk) {
            val sample = (sin(2.0 * PI * 440.0 * i / sampleRate) * 16000.0).toInt().toShort()
            directBuf.putShort(sample)
            directBuf.putShort(sample)
        }
        directBuf.flip()

        return Thread {
            while (!stopFlag.get() && server.isRunning) {
                server.writePcm(streamName, directBuf, 0, directBuf.limit())
                try {
                    Thread.sleep(15)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun waitUntilNonZeroPcmDecoded(pcmOutputFile: File): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            if (pcmOutputFile.exists() && pcmOutputFile.length() > 0 && hasNonZeroBytes(pcmOutputFile)) {
                return true
            }
            Thread.sleep(100)
        }
        return false
    }

    private fun hasNonZeroBytes(file: File): Boolean {
        val buf = ByteArray(8192)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) return false
                for (i in 0 until read) {
                    if (buf[i].toInt() != 0) return true
                }
            }
        }
    }

    private fun waitUntilClientConnected(
        bindAddress: String,
        controlPort: Int,
        hostId: String,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            try {
                val status = queryServerStatus(bindAddress, controlPort)
                val groups = status.optJSONObject("result")
                    ?.optJSONObject("server")
                    ?.optJSONArray("groups")
                if (groups != null) {
                    for (i in 0 until groups.length()) {
                        val clients = groups.getJSONObject(i).optJSONArray("clients") ?: continue
                        for (j in 0 until clients.length()) {
                            val client = clients.getJSONObject(j)
                            if (client.optString("id") == hostId && client.optBoolean("connected")) {
                                return true
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Retry until ready
            }
            Thread.sleep(150)
        }
        return false
    }

    private fun queryServerStatus(bindAddress: String, controlPort: Int): JSONObject =
        controlRequest(bindAddress, controlPort, """{"id":1,"jsonrpc":"2.0","method":"Server.GetStatus"}""")

    /** Sends one JSON-RPC request on a new control connection and returns its response. */
    private fun controlRequest(bindAddress: String, controlPort: Int, request: String): JSONObject {
        Socket().use { socket ->
            socket.soTimeout = 2000
            socket.connect(InetSocketAddress(InetAddress.getByName(bindAddress), controlPort), 2000)
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream()))
            val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
            writer.write(request)
            writer.newLine()
            writer.flush()
            // A notification to every controller can come before the response: skip those.
            while (true) {
                val line = reader.readLine() ?: throw IllegalStateException("Empty JSON-RPC response")
                val json = JSONObject(line)
                if (json.has("id")) return json
            }
        }
    }

    private fun findClient(status: JSONObject, hostId: String): JSONObject? {
        val groups = status.optJSONObject("result")?.optJSONObject("server")?.optJSONArray("groups") ?: return null
        for (i in 0 until groups.length()) {
            val clients = groups.getJSONObject(i).optJSONArray("clients") ?: continue
            for (j in 0 until clients.length()) {
                val client = clients.getJSONObject(j)
                if (client.optString("id") == hostId) return client
            }
        }
        return null
    }

    private fun waitUntilClient(
        bindAddress: String,
        controlPort: Int,
        hostId: String,
        condition: (JSONObject) -> Boolean,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            try {
                val client = findClient(queryServerStatus(bindAddress, controlPort), hostId)
                if (client != null && condition(client)) return true
            } catch (_: Exception) {
                // Retry until ready
            }
            Thread.sleep(150)
        }
        return false
    }

    private fun findFreePorts(bindAddress: String, count: Int): List<Int> {
        val address = InetAddress.getByName(bindAddress)
        val sockets = ArrayList<ServerSocket>(count)
        try {
            repeat(count) { sockets.add(ServerSocket(0, 1, address)) }
            return sockets.map { it.localPort }
        } finally {
            sockets.forEach { it.close() }
        }
    }
}
