package dev.minios.ocremote.data.push

import dev.minios.ocremote.data.api.V2ResponseLimits
import dev.minios.ocremote.data.api.readV2Response
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val PUSH_CONTEXT = "OpenCode mobile notifications v2"
private const val MAX_BOX_BYTES = 2_700
private const val MAX_BOX_BASE64 = (MAX_BOX_BYTES + 2) / 3 * 4
private const val NONCE_BYTES = 12
private const val TAG_BYTES = 16
private val PUSH_REF = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

internal class PushEnvelope private constructor(val ref: String, val box: ByteArray) {
    companion object {
        fun parse(data: Map<String, String>): PushEnvelope? {
            val text = data["opencode"]?.takeIf { it.length <= 4_096 } ?: return null
            val root = parsePushJson(text) ?: return null
            if (root["v"] != JsonPrimitive(2)) return null
            val ref = root.pushString("ref")?.takeIf(PUSH_REF::matches) ?: return null
            val encodedBox = root.pushString("box")?.takeIf { it.length <= MAX_BOX_BASE64 } ?: return null
            val box = PushCrypto.decodeBase64(encodedBox)
            if (box.size !in (NONCE_BYTES + TAG_BYTES + 1)..MAX_BOX_BYTES) return null
            return PushEnvelope(ref, box)
        }
    }
}

internal fun JsonObject.pushString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun parsePushJson(text: String): JsonObject? = readV2Response(
    Json, text.reader(), "/push-wire",
    V2ResponseLimits(maxNodes = 32_768, maxRetainedChars = 262_144, maxDepth = 32, maxLiteralChars = 4_096,
        rejectDuplicateKeys = true),
) as? JsonObject

internal fun pushUtf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
    .onMalformedInput(CodingErrorAction.REPORT)
    .onUnmappableCharacter(CodingErrorAction.REPORT)
    .decode(ByteBuffer.wrap(bytes))
    .toString()

internal object PushCrypto {
    private val curve = ECGenParameterSpec("secp256r1")
    private val parameters by lazy {
        AlgorithmParameters.getInstance("EC").run {
            init(curve)
            getParameterSpec(ECParameterSpec::class.java)
        }
    }

    class DeviceKeys(val privateKey: String, val publicKey: String)

    fun generate(): DeviceKeys {
        val pair = KeyPairGenerator.getInstance("EC").run {
            initialize(curve)
            generateKeyPair()
        }
        val point = (pair.public as ECPublicKey).w
        val coordinates = byteArrayOf(4) + coordinate(point.affineX) + coordinate(point.affineY)
        return DeviceKeys(encodeBase64(pair.private.encoded), encodeBase64(coordinates))
    }

    fun agree(privateKey: String, peerPublicKey: String, ref: String): String {
        require(peerPublicKey.length == 88 && PUSH_REF.matches(ref))
        val publicBytes = decodeBase64(peerPublicKey)
        require(publicBytes.size == 65 && publicBytes[0] == 4.toByte())
        val x = BigInteger(1, publicBytes.copyOfRange(1, 33))
        val y = BigInteger(1, publicBytes.copyOfRange(33, 65))
        val curve = parameters.curve
        val prime = (curve.field as ECFieldFp).p
        require(x < prime && y < prime &&
            y.pow(2).mod(prime) == (x.pow(3) + curve.a * x + curve.b).mod(prime))
        val factory = KeyFactory.getInstance("EC")
        val peer = factory.generatePublic(ECPublicKeySpec(ECPoint(x, y), parameters))
        val encodedPrivate = decodeBase64(privateKey)
        val secret = try {
            KeyAgreement.getInstance("ECDH").run {
                init(factory.generatePrivate(PKCS8EncodedKeySpec(encodedPrivate)))
                doPhase(peer, true)
                generateSecret()
            }
        } finally {
            encodedPrivate.fill(0)
        }
        try {
            // HKDF-SHA256 with a single expand block (32 output bytes).
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(ref.toByteArray(), "HmacSHA256"))
            val prk = mac.doFinal(secret)
            return try {
                mac.init(SecretKeySpec(prk, "HmacSHA256"))
                mac.update(PUSH_CONTEXT.toByteArray())
                encodeBase64(mac.doFinal(byteArrayOf(1)))
            } finally {
                prk.fill(0)
            }
        } finally {
            secret.fill(0)
        }
    }

    fun open(envelope: PushEnvelope, sharedKey: String): JsonObject? {
        val key = decodeBase64(sharedKey)
        require(key.size == 32)
        val plaintext = try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                val box = envelope.box
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, box, 0, NONCE_BYTES))
                updateAAD("$PUSH_CONTEXT:${envelope.ref}".toByteArray())
                doFinal(box, NONCE_BYTES, box.size - NONCE_BYTES)
            }
        } finally {
            key.fill(0)
        }
        return try {
            parsePushJson(pushUtf8(plaintext))
        } finally {
            plaintext.fill(0)
        }
    }

    fun tokenDigest(token: String): String =
        encodeBase64(MessageDigest.getInstance("SHA-256").digest(token.toByteArray()))

    private fun coordinate(value: BigInteger): ByteArray {
        val bytes = value.toByteArray()
        return if (bytes.size > 32) bytes.copyOfRange(bytes.size - 32, bytes.size)
        else ByteArray(32 - bytes.size) + bytes
    }

    fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun decodeBase64(text: String): ByteArray = Base64.getDecoder().decode(text).also {
        require(encodeBase64(it) == text)
    }
}
