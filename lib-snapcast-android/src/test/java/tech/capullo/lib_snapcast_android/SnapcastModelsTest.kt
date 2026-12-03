package tech.capullo.lib_snapcast_android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapcastModelsTest {

    @Test
    fun channelModeRoundTripsNativeValues() {
        assertEquals(ChannelMode.STEREO, ChannelMode.fromNative(ChannelMode.STEREO.nativeValue))
        assertEquals(ChannelMode.LEFT, ChannelMode.fromNative(ChannelMode.LEFT.nativeValue))
        assertEquals(ChannelMode.RIGHT, ChannelMode.fromNative(ChannelMode.RIGHT.nativeValue))
        assertEquals(ChannelMode.STEREO, ChannelMode.fromNative(99))
        assertEquals(ChannelMode.STEREO, ChannelMode.fromNative(-1))
    }

    @Test
    fun clientStateRoundTripsNativeValues() {
        for (state in ClientState.entries) {
            assertEquals(state, ClientState.fromNative(state.nativeValue))
        }
        assertEquals(ClientState.DISCONNECTED, ClientState.fromNative(-1))
        assertEquals(ClientState.DISCONNECTED, ClientState.fromNative(42))
    }

    @Test
    fun syncStatsComputesMillisecondHelpers() {
        val stats = SyncStats(
            chunkAgeUs = 1250L,
            miniMedianUs = -500L,
            shortMedianUs = 250L,
            medianUs = -100L,
            timeDiffUs = 4500L,
            dacLatencyUs = 32000L,
            bufferSize = 500,
            frameDelta = -2,
            hardSync = false,
        )
        assertEquals(1.25, stats.chunkAgeMs, 1e-6)
        assertEquals(-0.5, stats.miniMedianMs, 1e-6)
        assertEquals(0.25, stats.shortMedianMs, 1e-6)
        assertEquals(-0.1, stats.medianMs, 1e-6)
        assertEquals(4.5, stats.timeDiffMs, 1e-6)
        assertEquals(32.0, stats.dacLatencyMs, 1e-6)
        assertFalse(stats.hardSync)
    }

    @Test
    fun serverConfigAcceptsJniStreamWithoutUriSources() {
        val config = ServerConfig(
            httpEnabled = false,
            codec = "pcm",
            jniStreams = listOf(JniPcmStreamConfig(name = "in-app")),
        )
        assertEquals(1, config.jniStreams.size)
        assertTrue(config.sourceUris.isEmpty())
    }

    @Test(expected = IllegalArgumentException::class)
    fun serverConfigRejectsEmptySourcesAndStreams() {
        ServerConfig(sourceUris = emptyList(), jniStreams = emptyList())
    }

    @Test(expected = IllegalArgumentException::class)
    fun serverConfigRejectsDuplicateJniStreamNames() {
        ServerConfig(
            jniStreams = listOf(
                JniPcmStreamConfig(name = "dup"),
                JniPcmStreamConfig(name = "dup"),
            ),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun serverConfigRejectsHttpsWithoutCertificates() {
        ServerConfig(
            httpsEnabled = true,
            jniStreams = listOf(JniPcmStreamConfig(name = "s1")),
        )
    }

    @Test
    fun serverConfigAcceptsHttpsWithCertificates() {
        val config = ServerConfig(
            httpsEnabled = true,
            ssl = ServerSslConfig(
                certificatePath = "/tmp/cert.pem",
                certificateKeyPath = "/tmp/key.pem",
            ),
            jniStreams = listOf(JniPcmStreamConfig(name = "s1")),
        )
        assertTrue(config.ssl.isConfigured)
    }

    @Test(expected = IllegalArgumentException::class)
    fun serverConfigRejectsInvalidPort() {
        ServerConfig(
            streamPort = 70000,
            jniStreams = listOf(JniPcmStreamConfig(name = "s1")),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun serverConfigRejectsSmallChunkMs() {
        ServerConfig(
            chunkMs = 5,
            jniStreams = listOf(JniPcmStreamConfig(name = "s1")),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun serverConfigRejectsSmallBufferMs() {
        ServerConfig(
            bufferMs = 10,
            jniStreams = listOf(JniPcmStreamConfig(name = "s1")),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun serverConfigRejectsOutOfRangeVolume() {
        ServerConfig(
            initialVolume = 101,
            jniStreams = listOf(JniPcmStreamConfig(name = "s1")),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun jniStreamConfigRejectsBlankName() {
        JniPcmStreamConfig(name = "   ")
    }

    @Test
    fun clientConfigAcceptsSupportedSchemesAndIpv6() {
        val tcp = ClientConfig(uri = "tcp://127.0.0.1:1704", hostId = "c1")
        val ipv6 = ClientConfig(uri = "tcp://[::1]:1704", hostId = "c2")
        val ws = ClientConfig(uri = "ws://127.0.0.1:1780")
        val wss = ClientConfig(
            uri = "wss://snap.example.com:1788",
            ssl = ClientSslConfig(serverCertificatePath = "default"),
        )
        assertEquals("tcp://127.0.0.1:1704", tcp.uri)
        assertEquals("tcp://[::1]:1704", ipv6.uri)
        assertEquals("ws://127.0.0.1:1780", ws.uri)
        assertEquals("default", wss.ssl.serverCertificatePath)
    }

    @Test(expected = IllegalArgumentException::class)
    fun clientConfigRejectsUnsupportedScheme() {
        ClientConfig(uri = "http://127.0.0.1:1780")
    }

    @Test(expected = IllegalArgumentException::class)
    fun clientConfigRejectsBlankUri() {
        ClientConfig(uri = "")
    }

    @Test(expected = IllegalArgumentException::class)
    fun clientConfigRejectsNonPositiveInstance() {
        ClientConfig(uri = "tcp://127.0.0.1:1704", instance = 0)
    }
}
