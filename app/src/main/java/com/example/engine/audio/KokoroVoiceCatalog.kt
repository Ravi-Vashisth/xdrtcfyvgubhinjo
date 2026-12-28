package com.example.engine.audio

import java.util.Locale

enum class KokoroVoiceGroup(val label: String, val badge: String? = null) {
  US_FEMALE("US Female"),
  US_MALE("US Male"),
  UK_FEMALE("UK Female"),
  UK_MALE("UK Male"),
  HINDI("Hindi", badge = "Beta quality"),
  OTHER("Other Languages"),
}

enum class CuratedVoiceSection(val label: String, val badge: String? = null) {
  FEATURED("Featured"),
  MORE_ENGLISH("More English"),
  BLENDS("Signature Blends"),
  HINDI("Hindi", badge = "Beta quality"),
}

data class KokoroVoiceMeta(
  val speakerId: Int,
  val key: String,
  val name: String,
  val accent: String,
  val gender: String,
  val group: KokoroVoiceGroup,
  val isBeta: Boolean = false,
  val subtitle: String? = null,
) {
  val shortLabel: String get() = "$name ($accent ${if (gender.startsWith("F")) "F" else "M"})"
}

/**
 * Metadata catalog for Kokoro-82M `voices.bin` speaker tables:
 * - v1.0 multilingual (`0..52`, 53 voices)
 * - v0.19 English (`0..10`, 11 voices)
 */
object KokoroVoiceCatalog {

  val V1_VOICES: List<KokoroVoiceMeta> =
    listOf(
      // US Female (0..10)
      KokoroVoiceMeta(0, "af_alloy", "Alloy", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(1, "af_aoede", "Aoede", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(2, "af_bella", "Bella", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(3, "af_heart", "Heart", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(4, "af_jessica", "Jessica", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(5, "af_kore", "Kore", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(
        6,
        "af_nicole",
        "Nicole",
        "US",
        "Female",
        KokoroVoiceGroup.US_FEMALE,
        subtitle = "Bedtime / Soft Whisper",
      ),
      KokoroVoiceMeta(7, "af_nova", "Nova", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(8, "af_river", "River", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(9, "af_sarah", "Sarah", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(10, "af_sky", "Sky", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      // US Male (11..19)
      KokoroVoiceMeta(11, "am_adam", "Adam", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(12, "am_echo", "Echo", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(13, "am_eric", "Eric", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(14, "am_fenrir", "Fenrir", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(15, "am_liam", "Liam", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(16, "am_michael", "Michael", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(17, "am_onyx", "Onyx", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(18, "am_puck", "Puck", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(19, "am_santa", "Santa", "US", "Male", KokoroVoiceGroup.US_MALE),
      // UK Female (20..23)
      KokoroVoiceMeta(20, "bf_alice", "Alice", "UK", "Female", KokoroVoiceGroup.UK_FEMALE),
      KokoroVoiceMeta(21, "bf_emma", "Emma", "UK", "Female", KokoroVoiceGroup.UK_FEMALE),
      KokoroVoiceMeta(22, "bf_isabella", "Isabella", "UK", "Female", KokoroVoiceGroup.UK_FEMALE),
      KokoroVoiceMeta(23, "bf_lily", "Lily", "UK", "Female", KokoroVoiceGroup.UK_FEMALE),
      // UK Male (24..27)
      KokoroVoiceMeta(24, "bm_daniel", "Daniel", "UK", "Male", KokoroVoiceGroup.UK_MALE),
      KokoroVoiceMeta(25, "bm_fable", "Fable", "UK", "Male", KokoroVoiceGroup.UK_MALE),
      KokoroVoiceMeta(26, "bm_george", "George", "UK", "Male", KokoroVoiceGroup.UK_MALE),
      KokoroVoiceMeta(27, "bm_lewis", "Lewis", "UK", "Male", KokoroVoiceGroup.UK_MALE),
      // Spanish / French (28..30)
      KokoroVoiceMeta(28, "ef_dora", "Dora", "ES", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(29, "em_alex", "Alex", "ES", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(30, "ff_siwis", "Siwis", "FR", "Female", KokoroVoiceGroup.OTHER),
      // Hindi (31..34)
      KokoroVoiceMeta(31, "hf_alpha", "Alpha (F)", "HI", "Female", KokoroVoiceGroup.HINDI, isBeta = true),
      KokoroVoiceMeta(32, "hf_beta", "Beta (F)", "HI", "Female", KokoroVoiceGroup.HINDI, isBeta = true),
      KokoroVoiceMeta(33, "hm_omega", "Omega (M)", "HI", "Male", KokoroVoiceGroup.HINDI, isBeta = true),
      KokoroVoiceMeta(34, "hm_psi", "Psi (M)", "HI", "Male", KokoroVoiceGroup.HINDI, isBeta = true),
      // Italian / Japanese / Portuguese / Mandarin (35..52)
      KokoroVoiceMeta(35, "if_sara", "Sara", "IT", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(36, "im_nicola", "Nicola", "IT", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(37, "jf_alpha", "Alpha", "JA", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(38, "jf_gongitsune", "Gongitsune", "JA", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(39, "jf_nezumi", "Nezumi", "JA", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(40, "jf_tebukuro", "Tebukuro", "JA", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(41, "jm_kumo", "Kumo", "JA", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(42, "pf_dora", "Dora", "PT", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(43, "pm_alex", "Alex", "PT", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(44, "pm_santa", "Santa", "PT", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(45, "zf_xiaobei", "Xiaobei", "ZH", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(46, "zf_xiaoni", "Xiaoni", "ZH", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(47, "zf_xiaoxiao", "Xiaoxiao", "ZH", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(48, "zf_xiaoyi", "Xiaoyi", "ZH", "Female", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(49, "zm_yunjian", "Yunjian", "ZH", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(50, "zm_yunxi", "Yunxi", "ZH", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(51, "zm_yunxia", "Yunxia", "ZH", "Male", KokoroVoiceGroup.OTHER),
      KokoroVoiceMeta(52, "zm_yunyang", "Yunyang", "ZH", "Male", KokoroVoiceGroup.OTHER),
    )

  val V019_VOICES: List<KokoroVoiceMeta> =
    listOf(
      KokoroVoiceMeta(0, "af_heart", "Heart", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(1, "af_bella", "Bella", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(
        2,
        "af_nicole",
        "Nicole",
        "US",
        "Female",
        KokoroVoiceGroup.US_FEMALE,
        subtitle = "Bedtime / Soft Whisper",
      ),
      KokoroVoiceMeta(3, "af_sarah", "Sarah", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(4, "af_sky", "Sky", "US", "Female", KokoroVoiceGroup.US_FEMALE),
      KokoroVoiceMeta(5, "am_adam", "Adam", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(6, "am_michael", "Michael", "US", "Male", KokoroVoiceGroup.US_MALE),
      KokoroVoiceMeta(7, "bf_emma", "Emma", "UK", "Female", KokoroVoiceGroup.UK_FEMALE),
      KokoroVoiceMeta(8, "bf_isabella", "Isabella", "UK", "Female", KokoroVoiceGroup.UK_FEMALE),
      KokoroVoiceMeta(9, "bm_george", "George", "UK", "Male", KokoroVoiceGroup.UK_MALE),
      KokoroVoiceMeta(10, "bm_lewis", "Lewis", "UK", "Male", KokoroVoiceGroup.UK_MALE),
    )

  const val DEFAULT_SPEAKER_COUNT: Int = 53
  const val DEFAULT_ENGLISH_SPEAKER_ID: Int = 3

  private val V1_BY_KEY: Map<String, KokoroVoiceMeta> by lazy { V1_VOICES.associateBy { it.key } }
  private val V019_BY_KEY: Map<String, KokoroVoiceMeta> by lazy { V019_VOICES.associateBy { it.key } }

  fun voiceByKey(key: String, numSpeakers: Int): KokoroVoiceMeta? =
    if (numSpeakers in 1..V019_VOICES.size) {
      V019_BY_KEY[key]?.takeIf { it.speakerId < numSpeakers }
    } else {
      val limit = if (numSpeakers > 0) numSpeakers else V1_VOICES.size
      V1_BY_KEY[key]?.takeIf { it.speakerId < limit }
    }

  fun voicesForSpeakerCount(numSpeakers: Int): List<KokoroVoiceMeta> {
    if (numSpeakers <= 0) return V1_VOICES
    if (numSpeakers <= V019_VOICES.size) {
      return V019_VOICES.filter { it.speakerId < numSpeakers }
    }
    return V1_VOICES.filter { it.speakerId < numSpeakers }
  }

  /** Featured Top 6 English voices shown first in the picker. */
  val CURATED_FEATURED_KEYS: List<String> =
    listOf("af_heart", "af_bella", "bf_emma", "am_michael", "am_fenrir", "bm_george")

  /** Secondary 6 English voices (including Nicole labeled "Bedtime / Soft Whisper"). */
  val CURATED_SECONDARY_KEYS: List<String> =
    listOf("af_sarah", "af_kore", "af_aoede", "af_nicole", "am_puck", "bm_fable")

  /** Curated Hindi voices (all marked Beta quality). */
  val CURATED_HINDI_KEYS: List<String> =
    listOf("hf_alpha", "hf_beta", "hm_omega", "hm_psi")

  /** Zero-disk-cost weighted style vector blends curated for Folio Voice. */
  val SIGNATURE_BLENDS: List<com.example.engine.speech.contract.VoiceProfile> =
    listOf(
      com.example.engine.speech.contract.VoiceProfile(
        id = "blend_warm_studio",
        displayName = "Warm Studio",
        language = "en-US",
        gender = "Female",
        components =
          listOf(
            com.example.engine.speech.contract.VoiceBlendComponent("af_heart", 0.60f),
            com.example.engine.speech.contract.VoiceBlendComponent("af_bella", 0.40f),
          ),
        subtitle = "Balanced studio warmth",
      ),
      com.example.engine.speech.contract.VoiceProfile(
        id = "blend_classic_doc",
        displayName = "Classic Documentary",
        language = "en-US",
        gender = "Male",
        components =
          listOf(
            com.example.engine.speech.contract.VoiceBlendComponent("am_michael", 0.70f),
            com.example.engine.speech.contract.VoiceBlendComponent("bm_george", 0.30f),
          ),
        subtitle = "Steady US + UK narration",
      ),
      com.example.engine.speech.contract.VoiceProfile(
        id = "blend_calm_study",
        displayName = "Calm Study",
        language = "en-US",
        gender = "Female",
        components =
          listOf(
            com.example.engine.speech.contract.VoiceBlendComponent("af_sarah", 0.65f),
            com.example.engine.speech.contract.VoiceBlendComponent("bf_emma", 0.35f),
          ),
        subtitle = "Clear focus tone",
      ),
      com.example.engine.speech.contract.VoiceProfile(
        id = "blend_evening_fiction",
        displayName = "Evening Fiction",
        language = "en-US",
        gender = "Female",
        components =
          listOf(
            com.example.engine.speech.contract.VoiceBlendComponent("af_bella", 0.55f),
            com.example.engine.speech.contract.VoiceBlendComponent("bf_emma", 0.45f),
          ),
        subtitle = "Soft transatlantic pacing",
      ),
      com.example.engine.speech.contract.VoiceProfile(
        id = "blend_hinglish_smooth",
        displayName = "Hinglish Smooth",
        language = "hi-en",
        gender = "Female",
        components =
          listOf(
            com.example.engine.speech.contract.VoiceBlendComponent("hf_beta", 0.60f),
            com.example.engine.speech.contract.VoiceBlendComponent("af_sarah", 0.40f),
          ),
        isBeta = true,
        subtitle = "Smooth bilingual blend",
      ),
    )

  /**
   * Hidden from UI pickers (D/D-/F+ voices, `am_santa`, `am_adam`, redundant C/C- voices).
   * Preserved intact inside `voices.bin` for hash stability and future V1.1 unlocks.
   */
  val HIDDEN_VOICE_KEYS: Set<String> =
    setOf(
      "af_alloy",
      "af_jessica",
      "af_nova",
      "af_river",
      "af_sky",
      "am_adam",
      "am_echo",
      "am_eric",
      "am_liam",
      "am_onyx",
      "am_santa",
      "bf_alice",
      "bf_isabella",
      "bf_lily",
      "bm_daniel",
      "bm_lewis",
    )

  val V019_FALLBACK_KEYS: Map<String, String> =
    mapOf(
      "af_aoede" to "af_bella",
      "af_kore" to "af_heart",
      "am_fenrir" to "am_michael",
      "am_puck" to "am_michael",
      "bm_fable" to "bm_george",
    )

  fun v019FallbackKeyFor(key: String): String = V019_FALLBACK_KEYS[key] ?: key

  private const val LEGACY_ADAM_FALLBACK_KEY = "am_michael"
  private val LEGACY_FALLBACK_MAP: Map<String, String> =
    mapOf(
      "am_adam" to LEGACY_ADAM_FALLBACK_KEY,
      "am_santa" to LEGACY_ADAM_FALLBACK_KEY,
    )

  fun resolveLegacyVoiceKey(key: String?): String? {
    val normalized = key?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
    return LEGACY_FALLBACK_MAP[normalized] ?: normalized
  }

  /**
   * Returns curated single-voice sections respecting available speaker count in `voices.bin`.
   */
  fun curatedSingleVoices(
    numSpeakers: Int,
    keys: List<String>,
  ): List<KokoroVoiceMeta> =
    keys.mapNotNull { key -> voiceByKey(key, numSpeakers) }

  /**
   * Returns curated Signature Blends whose component voices all exist in the active `voices.bin`.
   */
  fun availableSignatureBlends(numSpeakers: Int): List<com.example.engine.speech.contract.VoiceProfile> =
    SIGNATURE_BLENDS.filter { blend ->
      blend.components.all { comp -> voiceByKey(comp.voiceKey, numSpeakers) != null }
    }

  fun blendByKey(key: String?): com.example.engine.speech.contract.VoiceProfile? =
    if (key.isNullOrBlank()) null else SIGNATURE_BLENDS.firstOrNull { it.id == key }

  /**
   * Resolves a Signature Blend key to `(speakerId, weight)` pairs against [numSpeakers].
   * Returns `null` if [blendKey] is unknown or any component voice is unavailable.
   */
  fun resolveBlendComponents(
    blendKey: String?,
    numSpeakers: Int,
  ): List<Pair<Int, Float>>? {
    val profile = blendByKey(blendKey) ?: return null
    val resolved = ArrayList<Pair<Int, Float>>(profile.components.size)
    for (comp in profile.components) {
      val meta = voiceByKey(comp.voiceKey, numSpeakers) ?: return null
      if (!comp.weight.isFinite() || comp.weight <= 0f) return null
      resolved.add(meta.speakerId to comp.weight)
    }
    return resolved.takeIf { it.size >= 2 }
  }

  /**
   * Resolves the safe fallback primary speaker ID for [blendKey] (or `af_heart` if unknown).
   */
  fun primarySpeakerIdForBlend(blendKey: String?, numSpeakers: Int): Int {
    val firstKey = blendByKey(blendKey)?.components?.firstOrNull()?.voiceKey
    val firstMeta = firstKey?.let { voiceByKey(it, numSpeakers) }
    if (firstMeta != null) return firstMeta.speakerId
    return if (numSpeakers in 1..V019_VOICES.size) 0 else DEFAULT_ENGLISH_SPEAKER_ID
  }

  fun groupedVoices(
    numSpeakers: Int,
    includeOther: Boolean = false,
    includeHidden: Boolean = false,
  ): List<Pair<KokoroVoiceGroup, List<KokoroVoiceMeta>>> {
    val available =
      voicesForSpeakerCount(numSpeakers).let { list ->
        if (includeHidden) list else list.filter { it.key !in HIDDEN_VOICE_KEYS }
      }
    return KokoroVoiceGroup.entries.mapNotNull { group ->
      if (!includeOther && group == KokoroVoiceGroup.OTHER) return@mapNotNull null
      val items = available.filter { it.group == group }
      if (items.isEmpty()) null else group to items
    }
  }

  fun curatedTotalCount(
    numSpeakers: Int,
    includeBlends: Boolean = true,
  ): Int {
    val singles = groupedVoices(numSpeakers).sumOf { it.second.size }
    val blends = if (includeBlends) availableSignatureBlends(numSpeakers).size else 0
    return singles + blends
  }

  fun safeSelectableSpeakerId(speakerId: Int, numSpeakers: Int): Int {
    val voice = voiceFor(speakerId, numSpeakers)
    if (voice != null && voice.key in HIDDEN_VOICE_KEYS) {
      val mappedKey = LEGACY_FALLBACK_MAP[voice.key]
      if (mappedKey != null) {
        val fallback = voiceByKey(mappedKey, numSpeakers)
        if (fallback != null) return fallback.speakerId
      }
      return if (numSpeakers in 1..V019_VOICES.size) 0 else DEFAULT_ENGLISH_SPEAKER_ID
    }
    return if (voice == null || voice.group == KokoroVoiceGroup.OTHER) {
      if (numSpeakers in 1..V019_VOICES.size) 0 else DEFAULT_ENGLISH_SPEAKER_ID
    } else {
      voice.speakerId
    }
  }

  fun safeSelectableVoiceKey(voiceKey: String?, numSpeakers: Int): String {
    val clean = voiceKey?.trim().orEmpty()
    if (clean.isEmpty()) return "af_heart"
    if (blendByKey(clean) != null && availableSignatureBlends(numSpeakers).any { it.id == clean }) {
      return clean
    }
    val mapped = LEGACY_FALLBACK_MAP[clean]
    if (mapped != null && voiceByKey(mapped, numSpeakers) != null) return mapped
    val found = voiceByKey(clean, numSpeakers)
    if (found != null && found.key !in HIDDEN_VOICE_KEYS && found.group != KokoroVoiceGroup.OTHER) {
      return found.key
    }
    return "af_heart"
  }

  fun voiceFor(speakerId: Int, numSpeakers: Int): KokoroVoiceMeta? {
    val safeCount = if (numSpeakers > 0) numSpeakers else V1_VOICES.size
    val clamped = speakerId.coerceIn(0, (safeCount - 1).coerceAtLeast(0))
    return voicesForSpeakerCount(safeCount).firstOrNull { it.speakerId == clamped }
  }

  fun displayLabelFor(speakerId: Int, numSpeakers: Int): String {
    val safeCount = if (numSpeakers > 0) numSpeakers else V1_VOICES.size
    val clamped = speakerId.coerceIn(0, (safeCount - 1).coerceAtLeast(0))
    val meta = voiceFor(clamped, safeCount) ?: return "Voice #$clamped"
    return if (meta.group == KokoroVoiceGroup.HINDI) meta.name else meta.shortLabel
  }
}
