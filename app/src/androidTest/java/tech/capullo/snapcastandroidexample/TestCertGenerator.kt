package tech.capullo.snapcastandroidexample

import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Generates ephemeral self-signed ECDSA P-256 X.509 v3 PEM certificates + PKCS#8 private keys
 * using only standard JDK / Android API 23+ APIs (no external dependencies, no checked-in keys).
 */
internal object TestCertGenerator {

    data class PemKeyPair(
        val certFile: File,
        val keyFile: File,
    )

    fun writeSelfSignedPem(dir: File, prefix: String, commonName: String): PemKeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val keyPair = kpg.generateKeyPair()

        val sigAlg = derSequence(derOid(1, 2, 840, 10045, 4, 3, 2)) // ecdsa-with-SHA256
        val name = derSequence(
            derSet(
                derSequence(
                    derOid(2, 5, 4, 3), // commonName
                    derUtf8String(commonName),
                ),
            ),
        )

        val nowMs = System.currentTimeMillis()
        val notBefore = Date(nowMs - 24L * 60 * 60 * 1000)
        val notAfter = Date(nowMs + 7L * 24 * 60 * 60 * 1000)
        val validity = derSequence(derUtcTime(notBefore), derUtcTime(notAfter))

        val serial = BigInteger(63, SecureRandom()).abs().add(BigInteger.ONE)

        // BasicConstraints: CA:TRUE (critical) — required by OpenSSL 3.x for self-signed trust anchors
        val basicConstraintsExt = derSequence(
            derOid(2, 5, 29, 19),
            derBoolean(true),
            derOctetString(derSequence(derBoolean(true))),
        )
        // KeyUsage: digitalSignature (bit 0) | keyCertSign (bit 5) (critical)
        // Bit string MSB-first: bit 0 = 0x80, bit 5 = 0x04 -> 0x84 with 2 unused trailing bits
        val keyUsageExt = derSequence(
            derOid(2, 5, 29, 15),
            derBoolean(true),
            derOctetString(derBitString(byteArrayOf(0x84.toByte()), unusedBits = 2)),
        )
        // SubjectAltName: DNS:localhost, IP:127.0.0.1
        val sanExt = derSequence(
            derOid(2, 5, 29, 17),
            derOctetString(
                derSequence(
                    derTag(0x82, "localhost".toByteArray(Charsets.US_ASCII)),
                    derTag(0x87, byteArrayOf(127, 0, 0, 1)),
                ),
            ),
        )
        val extensions = derTag(0xA3, derSequence(basicConstraintsExt, keyUsageExt, sanExt))

        val tbsCert = derSequence(
            derTag(0xA0, derInteger(BigInteger.valueOf(2))), // X.509 v3
            derInteger(serial),
            sigAlg,
            name,
            validity,
            name,
            keyPair.public.encoded,
            extensions,
        )

        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(tbsCert)
        val sigBytes = signer.sign()

        val certDer = derSequence(
            tbsCert,
            sigAlg,
            derBitString(sigBytes, unusedBits = 0),
        )

        val certFile = File(dir, "$prefix-cert.pem")
        val keyFile = File(dir, "$prefix-key.pem")
        certFile.writeText(toPem("CERTIFICATE", certDer))
        keyFile.writeText(toPem("PRIVATE KEY", keyPair.private.encoded))
        return PemKeyPair(certFile = certFile, keyFile = keyFile)
    }

    private fun derTag(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        writeLength(out, content.size)
        out.write(content)
        return out.toByteArray()
    }

    private fun writeLength(out: ByteArrayOutputStream, len: Int) {
        when {
            len < 128 -> out.write(len)
            len < 256 -> {
                out.write(0x81)
                out.write(len)
            }
            len < 65536 -> {
                out.write(0x82)
                out.write(len shr 8)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write(len shr 16)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun derSequence(vararg items: ByteArray): ByteArray = derTag(0x30, concat(*items))
    private fun derSet(vararg items: ByteArray): ByteArray = derTag(0x31, concat(*items))
    private fun derInteger(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())
    private fun derBoolean(value: Boolean): ByteArray = derTag(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))
    private fun derOctetString(bytes: ByteArray): ByteArray = derTag(0x04, bytes)
    private fun derUtf8String(text: String): ByteArray = derTag(0x0C, text.toByteArray(Charsets.UTF_8))

    private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray {
        val content = ByteArray(bytes.size + 1)
        content[0] = unusedBits.toByte()
        System.arraycopy(bytes, 0, content, 1, bytes.size)
        return derTag(0x03, content)
    }

    private fun derUtcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derTag(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }

    private fun derOid(vararg arcs: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(arcs[0] * 40 + arcs[1])
        for (i in 2 until arcs.size) {
            var v = arcs[i]
            val tmp = ByteArray(5)
            var idx = 4
            tmp[idx] = (v and 0x7F).toByte()
            v = v ushr 7
            while (v > 0) {
                idx--
                tmp[idx] = ((v and 0x7F) or 0x80).toByte()
                v = v ushr 7
            }
            out.write(tmp, idx, 5 - idx)
        }
        return derTag(0x06, out.toByteArray())
    }

    private const val BASE64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private fun base64Encode(data: ByteArray): String {
        val sb = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val has1 = i + 1 < data.size
            val has2 = i + 2 < data.size
            val b1 = if (has1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) data[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(BASE64_CHARS[(triple ushr 18) and 0x3F])
            sb.append(BASE64_CHARS[(triple ushr 12) and 0x3F])
            sb.append(if (has1) BASE64_CHARS[(triple ushr 6) and 0x3F] else '=')
            sb.append(if (has2) BASE64_CHARS[triple and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }

    private fun toPem(label: String, der: ByteArray): String {
        val b64 = base64Encode(der)
        val sb = StringBuilder()
        sb.append("-----BEGIN ").append(label).append("-----\n")
        var idx = 0
        while (idx < b64.length) {
            val end = minOf(idx + 64, b64.length)
            sb.append(b64, idx, end).append('\n')
            idx = end
        }
        sb.append("-----END ").append(label).append("-----\n")
        return sb.toString()
    }
}
