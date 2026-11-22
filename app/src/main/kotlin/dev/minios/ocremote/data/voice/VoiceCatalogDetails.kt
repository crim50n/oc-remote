package dev.minios.ocremote.data.voice

/** Official additional GPT-Live voice metadata; legacy voices are deliberately not inferred.
 * https://developers.openai.com/api/docs/guides/live-conversations#voice-options
 * Samples: https://openai.com/index/introducing-gpt-live-1-in-the-api/#new-voice-options
 */
internal enum class VoiceLanguage { ENGLISH, PORTUGUESE, GERMAN, FRENCH, HINDI, JAPANESE, KOREAN }
internal enum class VoiceRegion { AUSTRALIAN, BRITISH, IRISH, NORTH_AMERICAN, BRAZILIAN, FILIPINO, SOUTHERN_US }
internal enum class VoicePresentation { FEMININE, MASCULINE }
internal enum class VoiceOrigin { NATURAL, GENERATED }
internal enum class VoiceStyle { WARM_CONVERSATIONAL, CLEAR_DIRECT, EXPRESSIVE_BRIGHT }

internal data class VoiceMetadata(
    val language: VoiceLanguage, val region: VoiceRegion?,
    val presentation: VoicePresentation, val origin: VoiceOrigin,
    val style: VoiceStyle? = null,
)

internal object VoiceCatalogDetails {
    val metadata: Map<String, VoiceMetadata> = mapOf(
        "quartz" to VoiceMetadata(VoiceLanguage.ENGLISH, VoiceRegion.AUSTRALIAN, VoicePresentation.FEMININE, VoiceOrigin.GENERATED),
        "ripple" to VoiceMetadata(VoiceLanguage.ENGLISH, VoiceRegion.AUSTRALIAN, VoicePresentation.MASCULINE, VoiceOrigin.NATURAL, VoiceStyle.WARM_CONVERSATIONAL),
        "vesper" to VoiceMetadata(VoiceLanguage.ENGLISH, VoiceRegion.BRITISH, VoicePresentation.MASCULINE, VoiceOrigin.NATURAL, VoiceStyle.CLEAR_DIRECT),
        "willow" to VoiceMetadata(VoiceLanguage.ENGLISH, VoiceRegion.IRISH, VoicePresentation.FEMININE, VoiceOrigin.NATURAL, VoiceStyle.EXPRESSIVE_BRIGHT),
        "stone" to VoiceMetadata(VoiceLanguage.ENGLISH, VoiceRegion.IRISH, VoicePresentation.MASCULINE, VoiceOrigin.NATURAL),
        "gleam" to VoiceMetadata(VoiceLanguage.ENGLISH, VoiceRegion.NORTH_AMERICAN, VoicePresentation.FEMININE, VoiceOrigin.NATURAL, VoiceStyle.WARM_CONVERSATIONAL),
        "meridian" to VoiceMetadata(VoiceLanguage.ENGLISH, VoiceRegion.NORTH_AMERICAN, VoicePresentation.MASCULINE, VoiceOrigin.NATURAL),
        "bossa" to VoiceMetadata(VoiceLanguage.PORTUGUESE, VoiceRegion.BRAZILIAN, VoicePresentation.FEMININE, VoiceOrigin.NATURAL),
        "tempo" to VoiceMetadata(VoiceLanguage.PORTUGUESE, VoiceRegion.BRAZILIAN, VoicePresentation.MASCULINE, VoiceOrigin.NATURAL),
        "beacon" to VoiceMetadata(VoiceLanguage.ENGLISH, VoiceRegion.FILIPINO, VoicePresentation.MASCULINE, VoiceOrigin.GENERATED),
        "delta" to VoiceMetadata(VoiceLanguage.ENGLISH, VoiceRegion.SOUTHERN_US, VoicePresentation.FEMININE, VoiceOrigin.GENERATED),
        "cinder" to VoiceMetadata(VoiceLanguage.ENGLISH, VoiceRegion.SOUTHERN_US, VoicePresentation.MASCULINE, VoiceOrigin.GENERATED),
        "nuri" to VoiceMetadata(VoiceLanguage.GERMAN, null, VoicePresentation.FEMININE, VoiceOrigin.NATURAL),
        "juni" to VoiceMetadata(VoiceLanguage.GERMAN, null, VoicePresentation.FEMININE, VoiceOrigin.NATURAL),
        "flitz" to VoiceMetadata(VoiceLanguage.GERMAN, null, VoicePresentation.MASCULINE, VoiceOrigin.NATURAL),
        "brise" to VoiceMetadata(VoiceLanguage.FRENCH, null, VoicePresentation.FEMININE, VoiceOrigin.NATURAL),
        "sillage" to VoiceMetadata(VoiceLanguage.FRENCH, null, VoicePresentation.MASCULINE, VoiceOrigin.NATURAL),
        "nira" to VoiceMetadata(VoiceLanguage.HINDI, null, VoicePresentation.FEMININE, VoiceOrigin.NATURAL),
        "harema" to VoiceMetadata(VoiceLanguage.JAPANESE, null, VoicePresentation.FEMININE, VoiceOrigin.NATURAL),
        "shida" to VoiceMetadata(VoiceLanguage.JAPANESE, null, VoicePresentation.MASCULINE, VoiceOrigin.NATURAL),
        "noeul" to VoiceMetadata(VoiceLanguage.KOREAN, null, VoicePresentation.FEMININE, VoiceOrigin.NATURAL),
    )

    /** Official public sample URLs; selecting a voice never downloads or generates speech. */
    val sampleUrls: Map<String, String> = mapOf(
        "vesper" to "https://assets.ctfassets.net/kftzwdyauwt9/1NMR9b8Ne4v2Ud81l1odbi/bdd651671ece12ac7ee908f5b9377f5d/02-vesper-en-GB.wav",
        "quartz" to "https://assets.ctfassets.net/kftzwdyauwt9/1PFbTZw8zqwIUUkcRicjRX/4bf434689dd541cc9db0c97fe55b0198/09-quartz-en-AU.wav",
        "delta" to "https://assets.ctfassets.net/kftzwdyauwt9/1xp2o3XyW8DzgoueK7SN3Z/95771e125ac40ee30ea56fd31df6c9d9/12-delta-en-US.wav",
        "tempo" to "https://assets.ctfassets.net/kftzwdyauwt9/2R2C0kUh8R5R76SvvWZd5J/6c50f1bb7f6c9c9cae42f16b2d7de240/08-tempo-pt-BR.wav",
        "gleam" to "https://assets.ctfassets.net/kftzwdyauwt9/4LtEN6YDjAZe1ToQHIzI72/c278fbd258dd560695ee5d77bdf893d8/06-gleam-en-US.wav",
        "beacon" to "https://assets.ctfassets.net/kftzwdyauwt9/503aEoumNzR2tdEmDCO5cs/72697c87ff192da198b580388e93a9eb/11-beacon-en-PH.wav",
        "willow" to "https://assets.ctfassets.net/kftzwdyauwt9/5UkWYwYetfl4KObT2EWa1g/6c6006064c71993fe904dcae405d6242/03-willow-en-IE.wav",
        "meridian" to "https://assets.ctfassets.net/kftzwdyauwt9/5Yez0vxl4ZJwmyCLr7V54u/754bd2814443fc398e5923dc1c95442b/05-meridian-en-US.wav",
        "bossa" to "https://assets.ctfassets.net/kftzwdyauwt9/5s9AVTrpCSFH4Ig44aou94/89217d80051656d6a33576579b3d1e3f/07-bossa-pt-BR.wav",
        "ripple" to "https://assets.ctfassets.net/kftzwdyauwt9/76qMZnK0JWBzeTvQ8K0bIH/b47969e72b1caf496b98f1678a029150/01-ripple-en-AU.wav",
        "stone" to "https://assets.ctfassets.net/kftzwdyauwt9/7ki21O7xR0neO1pVbgqjei/9867fcf088fedb813f248b062ada43fa/04-stone-en-IE.wav",
        "cinder" to "https://assets.ctfassets.net/kftzwdyauwt9/VmkCwriUTcdTqu1s5ndIV/9d80f316e7a88f90f91ed8046cb1860b/13-cinder-en-US.wav",
    )

    fun sampleUrl(id: String): String? = sampleUrls[id]
}
