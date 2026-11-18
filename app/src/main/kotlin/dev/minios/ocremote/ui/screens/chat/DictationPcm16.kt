package dev.minios.ocremote.ui.screens.chat

/** Explicit little-endian signed PCM16 without a WAV/header wrapper. */
internal fun dictationPcm16Bytes(samples: ShortArray, count: Int): ByteArray {
    val bytes = ByteArray(count * 2)
    for (index in 0 until count) {
        bytes[index * 2] = samples[index].toByte()
        bytes[index * 2 + 1] = (samples[index].toInt() shr 8).toByte()
    }
    return bytes
}
