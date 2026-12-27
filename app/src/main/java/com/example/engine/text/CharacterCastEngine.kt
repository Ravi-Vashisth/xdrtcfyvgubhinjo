package com.example.engine.text

import com.example.engine.audio.KokoroVoiceCatalog
import com.example.engine.speech.DialogueVerbsBook
import java.util.Locale

enum class CastRole(val label: String) {
  NARRATOR("Narrator"),
  FEMALE_LEAD("Female Lead"),
  MALE_LEAD("Male Lead"),
  SUPPORTING_FEMALE("Supporting Female"),
  SUPPORTING_MALE("Supporting Male"),
}

data class CastVoicePreset(
  val key: String,
  private val fallbackV019Key: String = key,
) {
  val label: String
    get() =
      KokoroVoiceCatalog.voiceByKey(key, KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT)?.shortLabel
        ?: key

  fun speakerIdFor(numSpeakers: Int): Int {
    val maxIdx = (numSpeakers - 1).coerceAtLeast(0)
    val meta =
      KokoroVoiceCatalog.voiceByKey(key, numSpeakers)
        ?: KokoroVoiceCatalog.voiceByKey(fallbackV019Key, numSpeakers)
        ?: KokoroVoiceCatalog.voiceByKey(key, KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT)
    return (meta?.speakerId ?: 0).coerceIn(0, maxIdx)
  }
}

data class CastVoiceConfig(
  val narratorSid: Int? = null,
  val femaleLeadSid: Int? = null,
  val maleLeadSid: Int? = null,
  val supportingFemaleSid: Int? = null,
  val supportingMaleSid: Int? = null,
  val characterVoices: Map<String, Int> = emptyMap(),
) {
  fun overrideForRole(role: CastRole): Int? =
    when (role) {
      CastRole.NARRATOR -> narratorSid
      CastRole.FEMALE_LEAD -> femaleLeadSid
      CastRole.MALE_LEAD -> maleLeadSid
      CastRole.SUPPORTING_FEMALE -> supportingFemaleSid
      CastRole.SUPPORTING_MALE -> supportingMaleSid
    }

  fun withRoleSid(role: CastRole, sid: Int?): CastVoiceConfig =
    when (role) {
      CastRole.NARRATOR -> copy(narratorSid = sid)
      CastRole.FEMALE_LEAD -> copy(femaleLeadSid = sid)
      CastRole.MALE_LEAD -> copy(maleLeadSid = sid)
      CastRole.SUPPORTING_FEMALE -> copy(supportingFemaleSid = sid)
      CastRole.SUPPORTING_MALE -> copy(supportingMaleSid = sid)
    }

  fun hasSameRoleSlotsAs(other: CastVoiceConfig): Boolean =
    narratorSid == other.narratorSid &&
      femaleLeadSid == other.femaleLeadSid &&
      maleLeadSid == other.maleLeadSid &&
      supportingFemaleSid == other.supportingFemaleSid &&
      supportingMaleSid == other.supportingMaleSid

  fun toStorageString(): String? {
    val hasRoleSlots =
      narratorSid != null ||
        femaleLeadSid != null ||
        maleLeadSid != null ||
        supportingFemaleSid != null ||
        supportingMaleSid != null
    val cleanChars = characterVoices.entries.filter { it.key.isNotBlank() && it.value >= 0 }
    if (!hasRoleSlots && cleanChars.isEmpty()) {
      return null
    }
    val rolesCsv =
      if (hasRoleSlots) {
        listOf(narratorSid, femaleLeadSid, maleLeadSid, supportingFemaleSid, supportingMaleSid)
          .joinToString(",") { it?.toString().orEmpty() }
      } else {
        ""
      }
    if (cleanChars.isEmpty()) {
      return rolesCsv
    }
    val charsEncoded =
      cleanChars.joinToString(";") { (name, sid) ->
        "${encodeCharKey(name.lowercase(Locale.US))}=$sid"
      }
    return "$rolesCsv$CHARS_DELIMITER$charsEncoded"
  }

  companion object {
    private const val CHARS_DELIMITER = "|chars:"

    private fun encodeCharKey(raw: String): String =
      buildString(raw.length) {
        for (ch in raw) {
          when (ch) {
            '%' -> append("%25")
            '|' -> append("%7C")
            ';' -> append("%3B")
            '=' -> append("%3D")
            else -> append(ch)
          }
        }
      }

    private fun decodeCharKey(encoded: String): String =
      encoded
        .replace("%3D", "=")
        .replace("%3B", ";")
        .replace("%7C", "|")
        .replace("%25", "%")

    fun fromStorageString(raw: String?): CastVoiceConfig {
      if (raw.isNullOrBlank()) return CastVoiceConfig()
      val splitParts = raw.split(CHARS_DELIMITER, limit = 2)
      val rolesPart = splitParts[0]
      val charsPart = splitParts.getOrNull(1)

      val parts = rolesPart.split(",")
      fun parse(idx: Int): Int? = parts.getOrNull(idx)?.trim()?.takeIf { it.isNotEmpty() }?.toIntOrNull()

      val charMap = LinkedHashMap<String, Int>()
      if (!charsPart.isNullOrBlank()) {
        for (entry in charsPart.split(";")) {
          val eqIdx = entry.indexOf('=')
          if (eqIdx <= 0 || eqIdx == entry.lastIndex) continue
          val key = decodeCharKey(entry.substring(0, eqIdx)).trim().lowercase(Locale.US)
          val sid = entry.substring(eqIdx + 1).trim().toIntOrNull()
          if (key.isNotEmpty() && sid != null && sid >= 0) {
            charMap[key] = sid
          }
        }
      }

      return CastVoiceConfig(
        narratorSid = parse(0),
        femaleLeadSid = parse(1),
        maleLeadSid = parse(2),
        supportingFemaleSid = parse(3),
        supportingMaleSid = parse(4),
        characterVoices = charMap,
      )
    }
  }
}

enum class CastGenderHint {
  NEUTRAL,
  FEMALE,
  MALE,
}

data class CastSegment(
  val text: String,
  val speakerId: Int,
  val isDialogue: Boolean,
  val transitionPauseMs: Long = 0L,
  val characterName: String? = null,
  val genderHint: CastGenderHint = CastGenderHint.NEUTRAL,
)

/**
 * Pure-Kotlin dialogue and character cast router for Full Cast (multi-voice) narration.
 *
 * Splits mixed narrative + quoted lines into ordered [CastSegment]s, tracks recurring characters
 * per book in a lightweight map so voices stay consistent across chapters, alternates cleanly on
 * untagged consecutive dialogue, and clamps every speaker ID dynamically to `numSpeakers()`.
 */
class CharacterCastEngine {

  private enum class GenderHint {
    FEMALE,
    MALE,
    UNKNOWN,
  }

  private val characterVoiceMap = LinkedHashMap<String, Int>()
  private val activeDialoguePair = ArrayDeque<Int>(2)
  private var lastDialogueSid: Int? = null
  private var alternateToggle: Boolean = false
  private var femalePoolCursor: Int = 0
  private var malePoolCursor: Int = 0
  @Volatile private var dialogueVerbsBook: DialogueVerbsBook? = null

  fun installDialogueVerbsBook(book: DialogueVerbsBook?) {
    dialogueVerbsBook = book
  }

  fun reset() {
    characterVoiceMap.clear()
    activeDialoguePair.clear()
    lastDialogueSid = null
    alternateToggle = false
    femalePoolCursor = 0
    malePoolCursor = 0
  }

  fun assignedCharacterCount(): Int = characterVoiceMap.size

  fun exportCharacterVoices(): Map<String, Int> = LinkedHashMap(characterVoiceMap)

  fun restoreCharacterVoices(saved: Map<String, Int>) {
    characterVoiceMap.clear()
    for ((rawName, sid) in saved) {
      val key = rawName.trim().lowercase(Locale.US)
      if (key.isNotEmpty() && sid >= 0) {
        characterVoiceMap[key] = sid
      }
    }
  }

  fun splitAndAssign(
    chunk: SpeechChunk,
    precedingText: String? = null,
    followingText: String? = null,
    numSpeakers: Int,
    castConfig: CastVoiceConfig = CastVoiceConfig(),
    manualNarratorSid: Int? = null,
  ): List<CastSegment> {
    val safeNumSpeakers = numSpeakers.coerceAtLeast(1)
    val isDevanagari = chunk.script == ScriptType.DEVANAGARI
    val narratorSid =
      clampSpeakerId(
        castConfig.narratorSid ?: manualNarratorSid ?: defaultSidForRole(CastRole.NARRATOR, safeNumSpeakers, isDevanagari),
        safeNumSpeakers,
      )

    val text = chunk.text.trim()
    if (text.isEmpty()) return emptyList()

    // 1. Check if this chunk itself mixes quoted dialogue and narrative text (e.g., `"Hi," she said.`)
    val quoteMatches = mixedQuoteRegex.findAll(text).toList()
    if (quoteMatches.isNotEmpty()) {
      val segments = mutableListOf<CastSegment>()
      var cursor = 0
      var prevIsDialogue: Boolean? = null
      var prevSid = -1

      for ((qIdx, match) in quoteMatches.withIndex()) {
        if (match.range.first > cursor) {
          val beforeText = text.substring(cursor, match.range.first).trim()
          if (beforeText.isNotEmpty()) {
            val pause = if (prevIsDialogue == true) TRANSITION_PAUSE_MS else 0L
            segments.add(
              CastSegment(
                text = beforeText,
                speakerId = narratorSid,
                isDialogue = false,
                transitionPauseMs = pause,
              ),
            )
            prevIsDialogue = false
            prevSid = narratorSid
          }
        }

        val quoteToken = match.value
        val innerQuote = quoteToken.substring(1, quoteToken.length - 1).trim()
        if (innerQuote.isNotEmpty()) {
          val leftCtx =
            text.substring(maxOf(0, match.range.first - CONTEXT_WINDOW), match.range.first)
              .ifBlank { precedingText.orEmpty() }
          val rightEnd =
            quoteMatches.getOrNull(qIdx + 1)?.range?.first ?: text.length
          val rightCtx =
            text.substring(match.range.last + 1, minOf(rightEnd, match.range.last + 1 + CONTEXT_WINDOW))
              .ifBlank { followingText.orEmpty() }
          val resolved =
            resolveDialogueSpeaker(
              leftContext = leftCtx,
              rightContext = rightCtx,
              numSpeakers = safeNumSpeakers,
              isDevanagari = isDevanagari,
              castConfig = castConfig,
              narratorSid = narratorSid,
            )
          val pause =
            if (prevIsDialogue != null && (prevIsDialogue == false || prevSid != resolved.speakerId)) {
              TRANSITION_PAUSE_MS
            } else {
              0L
            }
          segments.add(
            CastSegment(
              text = innerQuote,
              speakerId = resolved.speakerId,
              isDialogue = true,
              transitionPauseMs = pause,
              characterName = resolved.characterName,
              genderHint = resolved.genderHint,
            ),
          )
          prevIsDialogue = true
          prevSid = resolved.speakerId
        }

        cursor = match.range.last + 1
      }

      if (cursor < text.length) {
        val tail = text.substring(cursor).trim()
        if (tail.isNotEmpty()) {
          val pause = if (prevIsDialogue == true) TRANSITION_PAUSE_MS else 0L
          segments.add(
            CastSegment(
              text = tail,
              speakerId = narratorSid,
              isDialogue = false,
              transitionPauseMs = pause,
            ),
          )
        }
      }

      return if (segments.isEmpty()) {
        listOf(CastSegment(text = text, speakerId = narratorSid, isDialogue = false))
      } else {
        segments
      }
    }

    // 2. Pure dialogue chunk pre-split by LanguageAndProsodyRouter
    if (chunk.voiceRole == VoiceRole.DIALOGUE) {
      val resolved =
        resolveDialogueSpeaker(
          leftContext = precedingText.orEmpty(),
          rightContext = followingText.orEmpty(),
          numSpeakers = safeNumSpeakers,
          isDevanagari = isDevanagari,
          castConfig = castConfig,
          narratorSid = narratorSid,
        )
      return listOf(
        CastSegment(
          text = text,
          speakerId = resolved.speakerId,
          isDialogue = true,
          transitionPauseMs = 0L,
          characterName = resolved.characterName,
          genderHint = resolved.genderHint,
        ),
      )
    }

    // 3. Pure narration or heading chunk
    return listOf(
      CastSegment(
        text = text,
        speakerId = narratorSid,
        isDialogue = false,
        transitionPauseMs = 0L,
      ),
    )
  }

  private data class ResolvedDialogue(
    val speakerId: Int,
    val characterName: String?,
    val genderHint: CastGenderHint,
  )

  private fun resolveDialogueSpeaker(
    leftContext: String,
    rightContext: String,
    numSpeakers: Int,
    isDevanagari: Boolean,
    castConfig: CastVoiceConfig,
    narratorSid: Int,
  ): ResolvedDialogue {
    val femalePool = buildPool(GenderHint.FEMALE, numSpeakers, isDevanagari, castConfig)
    val malePool = buildPool(GenderHint.MALE, numSpeakers, isDevanagari, castConfig)

    // 1. Check explicit character name + speech verb attribution in right context, then left context.
    val attributed =
      extractAttributedSpeaker(rightContext) ?: extractAttributedSpeaker(leftContext)
    if (attributed != null) {
      val (rawName, gender) = attributed
      val key = rawName.lowercase(Locale.US)
      val existing = characterVoiceMap[key]
      if (existing != null) {
        val clamped = clampSpeakerId(existing, numSpeakers)
        recordActiveSpeaker(clamped)
        val hint =
          when {
            gender == GenderHint.FEMALE -> CastGenderHint.FEMALE
            gender == GenderHint.MALE -> CastGenderHint.MALE
            clamped in femalePool -> CastGenderHint.FEMALE
            clamped in malePool -> CastGenderHint.MALE
            else -> CastGenderHint.NEUTRAL
          }
        return ResolvedDialogue(clamped, rawName, hint)
      }
      val resolvedGender: GenderHint
      val chosen =
        when (gender) {
          GenderHint.FEMALE -> {
            resolvedGender = GenderHint.FEMALE
            pickFromPool(femalePool, isFemale = true)
          }
          GenderHint.MALE -> {
            resolvedGender = GenderHint.MALE
            pickFromPool(malePool, isFemale = false)
          }
          GenderHint.UNKNOWN -> {
            // Fall back to surrounding pronoun hint before defaulting to alternating male/female lead.
            when (inferGenderFromPronouns("$leftContext $rightContext")) {
              GenderHint.FEMALE -> {
                resolvedGender = GenderHint.FEMALE
                pickFromPool(femalePool, isFemale = true)
              }
              GenderHint.MALE -> {
                resolvedGender = GenderHint.MALE
                pickFromPool(malePool, isFemale = false)
              }
              GenderHint.UNKNOWN -> {
                if (characterVoiceMap.size % 2 == 0) {
                  resolvedGender = GenderHint.FEMALE
                  pickFromPool(femalePool, isFemale = true)
                } else {
                  resolvedGender = GenderHint.MALE
                  pickFromPool(malePool, isFemale = false)
                }
              }
            }
          }
        }
      val safeSid = clampSpeakerId(chosen, numSpeakers)
      characterVoiceMap[key] = safeSid
      recordActiveSpeaker(safeSid)
      val hint = if (resolvedGender == GenderHint.FEMALE) CastGenderHint.FEMALE else CastGenderHint.MALE
      return ResolvedDialogue(safeSid, rawName, hint)
    }

    // 2. Check pronoun attribution (e.g., `she whispered`, `he replied`)
    val pronounGender = inferGenderFromPronouns("$rightContext $leftContext")
    if (pronounGender == GenderHint.FEMALE) {
      val sid = clampSpeakerId(femalePool.firstOrNull() ?: narratorSid, numSpeakers)
      recordActiveSpeaker(sid)
      return ResolvedDialogue(sid, null, CastGenderHint.FEMALE)
    }
    if (pronounGender == GenderHint.MALE) {
      val sid = clampSpeakerId(malePool.firstOrNull() ?: narratorSid, numSpeakers)
      recordActiveSpeaker(sid)
      return ResolvedDialogue(sid, null, CastGenderHint.MALE)
    }

    // 3. No tag: alternate cleanly between the last two active character voices.
    if (activeDialoguePair.size >= 2) {
      val first = activeDialoguePair.elementAt(0)
      val second = activeDialoguePair.elementAt(1)
      // second is the most recent speaker, so switch to first on the very next untagged line.
      val chosen = if (alternateToggle) second else first
      val chosenHint = if (alternateToggle) CastGenderHint.MALE else CastGenderHint.FEMALE
      alternateToggle = !alternateToggle
      lastDialogueSid = chosen
      val clamped = clampSpeakerId(chosen, numSpeakers)
      val finalHint =
        when {
          clamped in femalePool && clamped !in malePool -> CastGenderHint.FEMALE
          clamped in malePool && clamped !in femalePool -> CastGenderHint.MALE
          else -> chosenHint
        }
      return ResolvedDialogue(clamped, null, finalHint)
    }
    if (activeDialoguePair.size == 1) {
      val only = activeDialoguePair.first()
      val onlyWasFemale = only in femalePool
      // Introduce the opposite lead so back-and-forth untagged dialogue still contrasts cleanly.
      val counterpart =
        if (onlyWasFemale) malePool.firstOrNull() ?: only
        else femalePool.firstOrNull() ?: only
      val safeCounterpart = clampSpeakerId(counterpart, numSpeakers)
      recordActiveSpeaker(safeCounterpart)
      val hint = if (onlyWasFemale) CastGenderHint.MALE else CastGenderHint.FEMALE
      return ResolvedDialogue(safeCounterpart, null, hint)
    }

    // 4. First untagged line in the book: start with Female Lead so it contrasts with Narrator.
    val initial = clampSpeakerId(femalePool.firstOrNull() ?: narratorSid, numSpeakers)
    recordActiveSpeaker(initial)
    return ResolvedDialogue(initial, null, CastGenderHint.FEMALE)
  }

  private fun recordActiveSpeaker(sid: Int) {
    if (activeDialoguePair.lastOrNull() == sid) {
      lastDialogueSid = sid
      return
    }
    activeDialoguePair.remove(sid)
    if (activeDialoguePair.size >= 2) {
      activeDialoguePair.removeFirst()
    }
    activeDialoguePair.addLast(sid)
    lastDialogueSid = sid
    alternateToggle = false
  }

  private fun buildPool(
    gender: GenderHint,
    numSpeakers: Int,
    isDevanagari: Boolean,
    castConfig: CastVoiceConfig,
  ): List<Int> {
    if (isDevanagari && numSpeakers >= 35) {
      return if (gender == GenderHint.FEMALE) {
        listOfNotNull(castConfig.femaleLeadSid, 31, 32, castConfig.supportingFemaleSid) // hf_alpha, hf_beta
          .map { clampSpeakerId(it, numSpeakers) }
          .distinct()
      } else {
        listOfNotNull(castConfig.maleLeadSid, 33, 34, castConfig.supportingMaleSid) // hm_omega, hm_psi
          .map { clampSpeakerId(it, numSpeakers) }
          .distinct()
      }
    }

    val isV1 = numSpeakers >= 50
    val defaults =
      if (gender == GenderHint.FEMALE) {
        if (isV1) listOf(3, 2, 21, 9, 1) else listOf(0, 1, 7, 3) // af_heart, af_bella, bf_emma, af_sarah, af_aoede
      } else {
        if (isV1) listOf(16, 14, 18, 26, 25) else listOf(6, 9) // am_michael, am_fenrir, am_puck, bm_george, bm_fable
      }

    val leadOverride = if (gender == GenderHint.FEMALE) castConfig.femaleLeadSid else castConfig.maleLeadSid
    val supportOverride =
      if (gender == GenderHint.FEMALE) castConfig.supportingFemaleSid else castConfig.supportingMaleSid

    return (listOfNotNull(leadOverride, supportOverride) + defaults)
      .map { clampSpeakerId(it, numSpeakers) }
      .distinct()
  }

  private fun pickFromPool(pool: List<Int>, isFemale: Boolean): Int {
    if (pool.isEmpty()) return 0
    val idx = if (isFemale) femalePoolCursor++ else malePoolCursor++
    return pool[idx % pool.size]
  }

  private fun extractAttributedSpeaker(context: String): Pair<String, GenderHint>? {
    if (context.isBlank()) return null

    val nameBeforeMatch = nameBeforeVerbRegex.find(context)
    if (nameBeforeMatch != null) {
      val name = nameBeforeMatch.groupValues[1].trim()
      if (isLikelyCharacterName(name)) {
        return name to inferGenderFromName(name)
      }
    }

    val verbBeforeMatch = verbBeforeNameRegex.find(context)
    if (verbBeforeMatch != null) {
      val name = verbBeforeMatch.groupValues[1].trim()
      if (isLikelyCharacterName(name)) {
        return name to inferGenderFromName(name)
      }
    }

    val hindiMatch = hindiNameBeforeVerbRegex.find(context)
    if (hindiMatch != null) {
      val name = hindiMatch.groupValues[1].trim()
      val verb = hindiMatch.groupValues[2].trim()
      if (isLikelyCharacterName(name)) {
        val nameGender = inferGenderFromHindiName(name)
        val verbGender = inferGenderFromHindiVerb(verb)
        return name to (if (nameGender != GenderHint.UNKNOWN) nameGender else verbGender)
      }
    }

    val book = dialogueVerbsBook
    if (book != null && book.size > 0) {
      book.findEnglishAttribution(context)?.let { (name, entry) ->
        if (isLikelyCharacterName(name)) {
          val g = inferGenderFromName(name)
          val hint =
            if (g != GenderHint.UNKNOWN) g
            else when (entry.genderHint) {
              "F" -> GenderHint.FEMALE
              "M" -> GenderHint.MALE
              else -> GenderHint.UNKNOWN
            }
          return name to hint
        }
      }
      book.findHindiAttribution(context)?.let { (name, entry) ->
        if (isLikelyCharacterName(name)) {
          val nameGender = inferGenderFromHindiName(name)
          val verbGender =
            when (entry.genderHint) {
              "F" -> GenderHint.FEMALE
              "M" -> GenderHint.MALE
              else -> GenderHint.UNKNOWN
            }
          return name to (if (nameGender != GenderHint.UNKNOWN) nameGender else verbGender)
        }
      }
    }

    return null
  }

  private fun isLikelyCharacterName(token: String): Boolean {
    if (token.length < 2) return false
    return token.lowercase(Locale.US) !in NON_NAME_WORDS
  }

  private fun inferGenderFromPronouns(context: String): GenderHint {
    if (context.isBlank()) return GenderHint.UNKNOWN
    val hasFemale = femalePronounRegex.containsMatchIn(context)
    val hasMale = malePronounRegex.containsMatchIn(context)
    return when {
      hasFemale && !hasMale -> GenderHint.FEMALE
      hasMale && !hasFemale -> GenderHint.MALE
      else -> GenderHint.UNKNOWN
    }
  }

  private fun inferGenderFromName(name: String): GenderHint {
    val clean = name.lowercase(Locale.US).trimEnd('.')
    return when {
      clean in FEMALE_TITLES || clean in COMMON_FEMALE_NAMES -> GenderHint.FEMALE
      clean in MALE_TITLES || clean in COMMON_MALE_NAMES -> GenderHint.MALE
      clean.endsWith("a") && clean.length >= 4 && clean !in MALE_A_EXCEPTIONS -> GenderHint.FEMALE
      else -> GenderHint.UNKNOWN
    }
  }

  private fun inferGenderFromHindiName(name: String): GenderHint =
    when (name) {
      in HINDI_FEMALE_NAMES -> GenderHint.FEMALE
      in HINDI_MALE_NAMES -> GenderHint.MALE
      else -> GenderHint.UNKNOWN
    }

  private fun inferGenderFromHindiVerb(verb: String): GenderHint =
    when (verb) {
      in HINDI_FEMALE_VERBS -> GenderHint.FEMALE
      in HINDI_MALE_VERBS -> GenderHint.MALE
      else -> GenderHint.UNKNOWN
    }

  companion object {
    const val TRANSITION_PAUSE_MS = 120L
    private const val CONTEXT_WINDOW = 80

    private val mixedQuoteRegex =
      Regex(
        """(?:^|(?<=[\s(\[—–:,;]))(?:"[^"\n]{1,}[^\s"\n]"|\u201C[^\u201D\n]{1,}[^\s\u201D\n]\u201D|\u2018(?:[^\u2019\n]|(?<=[A-Za-z])\u2019(?=[A-Za-z])){1,}[^\s\u2019\n]\u2019)(?=$|[\s.,;:!?)\]—–])""",
      )

    private const val SPEECH_VERBS =
      "said|asked|whispered|replied|shouted|muttered|murmured|answered|called|cried|yelled|laughed|sighed|added|continued|exclaimed|snapped|warned|pleaded|groaned|nodded|smiled|grinned|frowned|mumbled|chuckled|gasped|roared|breathed|insisted|countered|shrugged|stared"

    private val nameBeforeVerbRegex =
      Regex("""\b([A-Z][a-z]{1,20})\s+(?:$SPEECH_VERBS)\b""")
    private val verbBeforeNameRegex =
      Regex("""\b(?:$SPEECH_VERBS)\s+([A-Z][a-z]{1,20})\b""")

    private const val HINDI_SPEECH_VERBS =
      "ने\\s+कहा|ने\\s+पूछा|ने\\s+जवाब\\s+दिया|बोला|बोली|कहा|पूछा|चिल्लाया|चिल्लाई|फुसफुसाया|फुसफुसाई|मुस्कुराया|मुस्कुराई|हँसा|हँसी"

    private val hindiNameBeforeVerbRegex =
      Regex("""([\u0900-\u097F]{2,20})\s+($HINDI_SPEECH_VERBS)""")

    private val HINDI_FEMALE_VERBS = setOf("बोली", "चिल्लाई", "फुसफुसाई", "मुस्कुराई", "हँसी")
    private val HINDI_MALE_VERBS = setOf("बोला", "चिल्लाया", "फुसफुसाया", "मुस्कुराया", "हँसा")

    private val HINDI_FEMALE_NAMES =
      setOf("सीता", "राधा", "प्रिया", "मीरा", "अंजलि", "नेहा", "पूजा", "सीमा", "गीता", "माँ", "बहन", "दीदी", "रानी", "श्रीमती")
    private val HINDI_MALE_NAMES =
      setOf("राम", "मोहन", "राहुल", "रोहन", "विक्रम", "अर्जुन", "रोहित", "अमित", "राजा", "पिता", "भाई", "चाचा", "श्री", "पं")

    private val femalePronounRegex = Regex("""(?i)\b(she|her|hers|herself)\b""")
    private val malePronounRegex = Regex("""(?i)\b(he|him|his|himself)\b""")

    private val NON_NAME_WORDS =
      setOf("he", "she", "they", "it", "we", "you", "there", "then", "and", "but", "who", "what", "the", "chapter", "voice")

    private val FEMALE_TITLES = setOf("mrs", "ms", "miss", "lady", "queen", "princess", "aunt", "sister", "mother", "mom")
    private val MALE_TITLES = setOf("mr", "sir", "lord", "king", "prince", "uncle", "brother", "father", "dad")
    private val MALE_A_EXCEPTIONS = setOf("joshua", "luca", "noah", "ezra", "raja", "krishna", "shiva", "aditya", "arjun")

    private val COMMON_FEMALE_NAMES =
      setOf(
        "alice", "anna", "aria", "bella", "claire", "clara", "diana", "elena", "elizabeth",
        "emma", "eva", "grace", "hannah", "isabella", "jane", "julia", "kate", "lily",
        "lucy", "maria", "mary", "maya", "meera", "mia", "nina", "olivia", "priya",
        "rachel", "ria", "rosa", "rose", "ruth", "sarah", "sita", "sofia", "sophia", "zoe",
      )

    private val COMMON_MALE_NAMES =
      setOf(
        "adam", "alex", "andrew", "arthur", "ben", "charles", "daniel", "david", "edward",
        "eric", "george", "harry", "henry", "jack", "james", "john", "joseph", "leo",
        "liam", "luke", "mark", "michael", "noah", "oliver", "paul", "peter", "rahul",
        "rohan", "robert", "ryan", "sam", "samuel", "simon", "thomas", "tom", "vikram", "william",
      )

    val CAST_VOICE_PRESETS: List<CastVoicePreset> =
      listOf(
        CastVoicePreset("af_heart"),
        CastVoicePreset("af_bella"),
        CastVoicePreset("bf_emma"),
        CastVoicePreset("af_sarah"),
        CastVoicePreset("af_aoede", fallbackV019Key = "af_bella"),
        CastVoicePreset("am_michael"),
        CastVoicePreset("am_fenrir", fallbackV019Key = "am_michael"),
        CastVoicePreset("am_puck", fallbackV019Key = "am_michael"),
        CastVoicePreset("bm_george"),
        CastVoicePreset("bm_fable", fallbackV019Key = "bm_george"),
      )

    fun isFullCastSuggested(readingStyle: ReadingStyle): Boolean =
      readingStyle == ReadingStyle.STORYTELLER

    fun clampSpeakerId(speakerId: Int, numSpeakers: Int): Int {
      val maxIdx = (numSpeakers - 1).coerceAtLeast(0)
      return speakerId.coerceIn(0, maxIdx)
    }

    fun defaultSidForRole(
      role: CastRole,
      numSpeakers: Int,
      isDevanagari: Boolean = false,
    ): Int {
      val safeCount = numSpeakers.coerceAtLeast(1)
      if (isDevanagari && safeCount >= 35) {
        return when (role) {
          CastRole.NARRATOR -> clampSpeakerId(31, safeCount) // hf_alpha
          CastRole.FEMALE_LEAD -> clampSpeakerId(31, safeCount) // hf_alpha
          CastRole.MALE_LEAD -> clampSpeakerId(33, safeCount) // hm_omega
          CastRole.SUPPORTING_FEMALE -> clampSpeakerId(32, safeCount) // hf_beta
          CastRole.SUPPORTING_MALE -> clampSpeakerId(34, safeCount) // hm_psi
        }
      }
      val isV1 = safeCount >= 50
      val raw =
        when (role) {
          CastRole.NARRATOR -> if (isV1) 21 else 7 // bf_emma
          CastRole.FEMALE_LEAD -> if (isV1) 3 else 0 // af_heart
          CastRole.MALE_LEAD -> if (isV1) 16 else 6 // am_michael
          CastRole.SUPPORTING_FEMALE -> if (isV1) 2 else 1 // af_bella
          CastRole.SUPPORTING_MALE -> if (isV1) 26 else 9 // bm_george
        }
      return clampSpeakerId(raw, safeCount)
    }

    fun effectiveSidForRole(
      role: CastRole,
      castConfig: CastVoiceConfig,
      numSpeakers: Int,
      manualNarratorSid: Int? = null,
    ): Int {
      val override =
        castConfig.overrideForRole(role)
          ?: if (role == CastRole.NARRATOR) manualNarratorSid else null
      return clampSpeakerId(
        override ?: defaultSidForRole(role, numSpeakers),
        numSpeakers,
      )
    }

    fun labelForSpeakerId(speakerId: Int, numSpeakers: Int): String {
      val safeCount = numSpeakers.takeIf { it > 0 } ?: KokoroVoiceCatalog.DEFAULT_SPEAKER_COUNT
      val clamped = clampSpeakerId(speakerId, safeCount)
      return KokoroVoiceCatalog.displayLabelFor(clamped, safeCount)
    }
  }
}
