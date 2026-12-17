package dev.minios.ocremote.data.push

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import javax.crypto.AEADBadTagException
import javax.crypto.spec.SecretKeySpec

class PushCryptoTest {
    @Test
    fun decryptsReferenceNodeVectorAndRejectsTamperAndWrongRef() {
        // Android 0.9.3 AppIconBadgeTests; Node's prime256v1, private scalars 1 and 2, nonce 00..0b.
        val ref = "12345678-1234-1234-1234-123456789abc"
        val peer = "BHzyexiNA09+ilI4AwS1GsPAiWnid/IbNaYLSPxHZpl4B3dVENuO0EApPZrGn3Qw27p9reY86YIpngS3nSJ4c9E="
        val box = "AAECAwQFBgcICQoLC4dJyQruN1/zqsh/R/xDql8IOBGM6LrqRHv2TWWhg6SckoCRnM4Via3Ut8PuKBcnmgv5Cdv/" +
            "yeOoUC/38P5ewf6O/jRfz49VMw8i4VvesvFmd8H8cN/N/YKJw2fd/yHT3bVOTwVKrJEpuEP3ljI3"
        val curve = AlgorithmParameters.getInstance("EC").run {
            init(ECGenParameterSpec("secp256r1"))
            getParameterSpec(ECParameterSpec::class.java)
        }
        val privateKey = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(BigInteger.ONE, curve))
        val shared = PushCrypto.agree(PushCrypto.encodeBase64(privateKey.encoded), peer, ref)
        val result = PushCrypto.open(requireNotNull(PushEnvelope.parse(envelope(ref, box))), shared)
        assertEquals(
            Json.parseToJsonElement(
                """{"title":"Ready ✓","body":"A private result.","sessionID":"ses_interop","status":"succeeded"}""",
            ),
            result,
        )
        val otherRef = "12345678-1234-1234-1234-123456789abd"
        assertThrows(AEADBadTagException::class.java) {
            PushCrypto.open(requireNotNull(PushEnvelope.parse(envelope(otherRef, box))), shared)
        }
        val tampered = PushCrypto.decodeBase64(box).apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        assertThrows(AEADBadTagException::class.java) {
            PushCrypto.open(requireNotNull(PushEnvelope.parse(envelope(ref, PushCrypto.encodeBase64(tampered)))), shared)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PushCrypto.agree(PushCrypto.encodeBase64(privateKey.encoded),
                PushCrypto.encodeBase64(byteArrayOf(4) + ByteArray(64)), ref)
        }
    }

    @Test
    fun rejectsNonCanonicalEnvelopeAndBoundsBox() {
        val ref = "a2345678-1234-1234-1234-123456789abc"
        val box = PushCrypto.encodeBase64(ByteArray(29))
        assertNull(PushEnvelope.parse(emptyMap()))
        assertNull(PushEnvelope.parse(envelope(ref.uppercase(), box)))
        assertNull(PushEnvelope.parse(envelope(ref, box, JsonPrimitive("2"))))
        assertNull(PushEnvelope.parse(envelope(ref, PushCrypto.encodeBase64(ByteArray(28)))))
        assertNull(PushEnvelope.parse(envelope(ref, PushCrypto.encodeBase64(ByteArray(2701)))))
        assertThrows(IllegalArgumentException::class.java) { PushEnvelope.parse(envelope(ref, box.trimEnd('='))) }
    }

    @Test
    fun wrappedStoreEncryptsAndAuthenticatesWithFreshNonces() {
        val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        val plain = "private device key and callback".toByteArray()
        val first = PushStoreCipher.seal(key, plain)
        val second = PushStoreCipher.seal(key, plain)
        assertFalse(first.contentEquals(second))
        assertFalse(first.toString(Charsets.ISO_8859_1).contains(String(plain)))
        assertArrayEquals(plain, PushStoreCipher.open(key, first))
        first[first.lastIndex] = (first.last().toInt() xor 1).toByte()
        assertThrows(AEADBadTagException::class.java) { PushStoreCipher.open(key, first) }
    }

    @Test
    fun relayAndCallbackAreCredentialFreeSameOriginAndCanonicalRoute() {
        val relay = requireNotNull(pushRelayOrigin("https://relay.example:444"))
        for (invalid in listOf(
            "http://relay.example", "https://@relay.example", "https://user:pw@relay.example",
            "https://relay.example/extra", "https://relay.example/?a=b", "https://relay.example/#",
        )) assertNull(invalid, pushRelayOrigin(invalid))
        assertEquals(true, isPushCallback("https://RELAY.example:444/v2/notify/ABC_123-x", relay))
        for (invalid in listOf(
            "https://relay.example/v2/notify/abc", "https://other.example:444/v2/notify/abc",
            "https://relay.example:444/v1/notify/abc", "https://relay.example:444/v2/notify/%61bc",
            "https://relay.example:444/v2/notify/abc/extra", "https://relay.example:444/v2/notify/abc?secret",
            "https://relay.example:444/v2/notify/abc#", "https://@relay.example:444/v2/notify/abc",
            "https://relay.example:444/v2/notify/abc=",
        )) assertFalse(invalid, isPushCallback(invalid, relay))
    }
}

internal fun envelope(ref: String, box: String, version: JsonPrimitive = JsonPrimitive(2)): Map<String, String> =
    mapOf("opencode" to """{"v":$version,"ref":"$ref","box":"$box"}""")
