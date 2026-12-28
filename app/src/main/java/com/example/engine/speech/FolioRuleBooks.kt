package com.example.engine.speech

import com.example.engine.speech.contract.IpaLookupLayer
import com.example.engine.speech.contract.IpaOverrideResolver
import com.example.engine.speech.contract.IpaSpan
import com.example.engine.speech.contract.MoodHint
import java.text.Normalizer
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Entry from `names_global_in.tsv`. */
data class NameBookEntry(
  val word: String,
  val accent: String,
  val standardIpa: String,
  val category: String,
  val source: String,
)

/** Parsed `names_global_in.tsv` lookup table (Standard IPA, NFC). */
class NamesBook(val entries: Map<String, NameBookEntry>) {
  val size: Int get() = entries.size

  fun lookup(word: String): NameBookEntry? =
    entries[word.trim().lowercase(Locale.ROOT)]

  fun lookupIpa(word: String): String? = lookup(word)?.standardIpa

  companion object {
    val EMPTY = NamesBook(emptyMap())

    fun parseTsv(tsv: String): NamesBook {
      if (tsv.isBlank()) return EMPTY
      val map = LinkedHashMap<String, NameBookEntry>(128)
      tsv.lineSequence().forEachIndexed { idx, raw ->
        val line = raw.trim()
        if (line.isEmpty() || (idx == 0 && line.startsWith("word\t"))) return@forEachIndexed
        val parts = line.split('\t')
        if (parts.size < 3) return@forEachIndexed
        val word = parts[0].trim().lowercase(Locale.ROOT)
        val accent = parts[1].trim()
        val ipa = Normalizer.normalize(parts[2].trim(), Normalizer.Form.NFC)
        val category = parts.getOrNull(3)?.trim().orEmpty()
        val source = parts.getOrNull(4)?.trim().orEmpty()
        if (word.isNotEmpty() && ipa.isNotEmpty()) {
          map[word] = NameBookEntry(word, accent, ipa, category, source)
        }
      }
      return NamesBook(map)
    }
  }
}

data class HeteronymRule(
  val prevWords: Set<String>,
  val nextWords: Set<String>,
  val posHint: String?,
  val caseSensitive: Boolean,
  val ipa: String,
  val example: String?,
)

data class HeteronymEntry(
  val word: String,
  val defaultIpa: String,
  val rules: List<HeteronymRule>,
)

/** Context-disambiguated English heteronyms book (`heteronyms_en.json`). */
class HeteronymBook(val entries: Map<String, HeteronymEntry>) {
  val size: Int get() = entries.size

  fun resolve(
    rawToken: String,
    prevWord: String?,
    nextWord: String?,
    posHint: String? = null,
  ): String? {
    val lower = rawToken.lowercase(Locale.ROOT)
    val entry = entries[lower] ?: return null
    val prevLower = prevWord?.lowercase(Locale.ROOT)
    val nextLower = nextWord?.lowercase(Locale.ROOT)
    for (rule in entry.rules) {
      if (rule.caseSensitive) {
        val isCapitalized = rawToken.firstOrNull()?.isUpperCase() == true
        if (!isCapitalized) continue
      }
      if (rule.posHint != null && (posHint == null || !rule.posHint.equals(posHint, ignoreCase = true))) {
        continue
      }
      val hasPrev = rule.prevWords.isNotEmpty()
      val hasNext = rule.nextWords.isNotEmpty()
      val prevOk = !hasPrev || (prevLower != null && prevLower in rule.prevWords)
      val nextOk = !hasNext || (nextLower != null && nextLower in rule.nextWords)
      if (rule.caseSensitive && !hasPrev && !hasNext) {
        return rule.ipa
      }
      if (prevOk && nextOk && (hasPrev || hasNext || rule.posHint != null)) {
        return rule.ipa
      }
    }
    return entry.defaultIpa
  }

  /** Finds context-matched heteronym spans in [text]. */
  fun findSpans(text: String): List<IpaSpan> {
    if (entries.isEmpty() || text.isEmpty()) return emptyList()
    val matches = wordRegex.findAll(text).toList()
    if (matches.isEmpty()) return emptyList()
    val spans = ArrayList<IpaSpan>()
    for ((idx, m) in matches.withIndex()) {
      val token = m.value
      val lower = token.lowercase(Locale.ROOT)
      if (lower !in entries) continue
      val prev = if (idx > 0) matches[idx - 1].value else null
      val next = if (idx + 1 < matches.size) matches[idx + 1].value else null
      val ipa = resolve(token, prev, next) ?: continue
      spans.add(IpaSpan(m.range.first, m.range.last + 1, ipa))
    }
    return spans
  }

  companion object {
    val EMPTY = HeteronymBook(emptyMap())
    private val wordRegex = Regex("""[A-Za-z][A-Za-z'’]*""")

    fun parseJson(rawJson: String): HeteronymBook {
      if (rawJson.isBlank()) return EMPTY
      return runCatching {
        val root = JSONObject(rawJson)
        val arr = root.optJSONArray("entries") ?: return EMPTY
        val map = LinkedHashMap<String, HeteronymEntry>(arr.length())
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          val word = obj.optString("word").trim().lowercase(Locale.ROOT)
          val defaultIpa = Normalizer.normalize(obj.optString("defaultIpa").trim(), Normalizer.Form.NFC)
          if (word.isEmpty() || defaultIpa.isEmpty()) continue
          val rulesArr = obj.optJSONArray("rules")
          val rules = ArrayList<HeteronymRule>(rulesArr?.length() ?: 0)
          if (rulesArr != null) {
            for (j in 0 until rulesArr.length()) {
              val r = rulesArr.optJSONObject(j) ?: continue
              val ipa = Normalizer.normalize(r.optString("ipa").trim(), Normalizer.Form.NFC)
              if (ipa.isEmpty()) continue
              rules.add(
                HeteronymRule(
                  prevWords = jsonStringSet(r.optJSONArray("prevWords")),
                  nextWords = jsonStringSet(r.optJSONArray("nextWords")),
                  posHint = r.optString("posHint").takeIf { it.isNotBlank() },
                  caseSensitive = r.optBoolean("caseSensitive", false),
                  ipa = ipa,
                  example = r.optString("example").takeIf { it.isNotBlank() },
                ),
              )
            }
          }
          map[word] = HeteronymEntry(word, defaultIpa, rules)
        }
        HeteronymBook(map)
      }.getOrDefault(EMPTY)
    }
  }
}

/** Parsed abbreviation expansion table (`abbrev_en.json` or `abbrev_hi.json`). */
class AbbrevBook(val expansions: Map<String, String>) {
  val size: Int get() = expansions.size

  fun expand(abbrev: String): String? =
    expansions[abbrev.trim()] ?: expansions[abbrev.trim().lowercase(Locale.ROOT)]

  companion object {
    val EMPTY = AbbrevBook(emptyMap())

    fun parseJson(rawJson: String): AbbrevBook {
      if (rawJson.isBlank()) return EMPTY
      return runCatching {
        val root = JSONObject(rawJson)
        val arr = root.optJSONArray("entries") ?: return EMPTY
        val map = LinkedHashMap<String, String>(arr.length() * 2)
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          val abbr = obj.optString("abbr").trim()
          val exp = obj.optString("expansion").trim()
          if (abbr.isNotEmpty() && exp.isNotEmpty()) {
            map[abbr] = exp
            map.putIfAbsent(abbr.lowercase(Locale.ROOT), exp)
          }
        }
        AbbrevBook(map)
      }.getOrDefault(EMPTY)
    }
  }
}

/** Parsed 3-bucket acronyms & ALL-CAPS policy (`acronyms_caps.json`). */
class AcronymsBook(
  val speakAsWord: Map<String, String>,
  val spellLetters: Set<String>,
  val ambiguousAlwaysInMixedCase: Set<String>,
  val ambiguousAfterCommaOrColon: Set<String>,
  val neverSpellAllCapsHeadings: Boolean = true,
) {
  enum class AcronymKind { SPEAK_AS_WORD, SPELL_LETTERS, AMBIGUOUS, NONE }

  fun classify(
    token: String,
    isAllCapsHeading: Boolean = false,
    precededByCommaOrColon: Boolean = false,
  ): AcronymKind {
    if (token.isEmpty()) return AcronymKind.NONE
    val base = pluralPossessiveRegex.matchEntire(token)?.groupValues?.get(1) ?: token
    if (base.length < 2 || !base.all { it.isUpperCase() }) return AcronymKind.NONE
    if (isAllCapsHeading && neverSpellAllCapsHeadings) return AcronymKind.NONE
    if (base in speakAsWord) return AcronymKind.SPEAK_AS_WORD
    if (base in ambiguousAlwaysInMixedCase) return AcronymKind.SPELL_LETTERS
    if (base in ambiguousAfterCommaOrColon) {
      return if (precededByCommaOrColon) AcronymKind.SPELL_LETTERS else AcronymKind.AMBIGUOUS
    }
    if (base in spellLetters) return AcronymKind.SPELL_LETTERS
    return AcronymKind.NONE
  }

  fun wordIpa(token: String): String? = speakAsWord[token.uppercase(Locale.ROOT)]

  companion object {
    val EMPTY = AcronymsBook(emptyMap(), emptySet(), emptySet(), emptySet())
    private val pluralPossessiveRegex = Regex("""^([A-Z]{2,6})('s|’s|s)$""")

    fun parseJson(rawJson: String): AcronymsBook {
      if (rawJson.isBlank()) return EMPTY
      return runCatching {
        val root = JSONObject(rawJson)
        val speakMap = LinkedHashMap<String, String>()
        root.optJSONObject("speakAsWord")?.let { obj ->
          val keys = obj.keys()
          while (keys.hasNext()) {
            val rawKey = keys.next()
            val k = rawKey.trim().uppercase(Locale.ROOT)
            val v = Normalizer.normalize(obj.optString(rawKey).trim(), Normalizer.Form.NFC)
            if (k.isNotEmpty() && v.isNotEmpty()) speakMap[k] = v
          }
        }
        val ambObj = root.optJSONObject("ambiguousCaps")
        AcronymsBook(
          speakAsWord = speakMap,
          spellLetters = jsonStringSetUpper(root.optJSONArray("spellLetters")),
          ambiguousAlwaysInMixedCase = jsonStringSetUpper(ambObj?.optJSONArray("alwaysInMixedCase")),
          ambiguousAfterCommaOrColon = jsonStringSetUpper(ambObj?.optJSONArray("afterCommaOrColon")),
          neverSpellAllCapsHeadings = root.optBoolean("neverSpellAllCapsHeadings", true),
        )
      }.getOrDefault(EMPTY)
    }
  }
}

data class OcrConfusableRule(
  val id: String,
  val trigger: String,
  val regex: Regex,
  val replacement: String,
)

/** Parsed context-safe OCR ligature & confusable rules (`ocr_confusables.json`). */
class OcrConfusablesBook(
  val ligatures: Map<String, String>,
  val regexRules: List<OcrConfusableRule>,
) {
  companion object {
    val EMPTY = OcrConfusablesBook(emptyMap(), emptyList())

    fun parseJson(rawJson: String): OcrConfusablesBook {
      if (rawJson.isBlank()) return EMPTY
      return runCatching {
        val root = JSONObject(rawJson)
        val ligMap = LinkedHashMap<String, String>()
        root.optJSONObject("ligatures")?.let { obj ->
          val keys = obj.keys()
          while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k)
            if (k.isNotEmpty()) ligMap[k] = v
          }
        }
        val rules = ArrayList<OcrConfusableRule>()
        root.optJSONArray("regexRules")?.let { arr ->
          for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val pat = o.optString("pattern")
            if (pat.isEmpty()) continue
            val compiled = runCatching { Regex(pat) }.getOrNull() ?: continue
            rules.add(
              OcrConfusableRule(
                id = o.optString("id"),
                trigger = o.optString("trigger"),
                regex = compiled,
                replacement = o.optString("replacement"),
              ),
            )
          }
        }
        OcrConfusablesBook(ligMap, rules)
      }.getOrDefault(EMPTY)
    }
  }
}

data class HinglishEntry(
  val word: String,
  val devanagari: String,
  val collisionSensitive: Boolean,
)

/**
 * First-party everyday Hinglish Roman→Devanagari lexicon (`hinglish_core.tsv`).
 * Collision-sensitive tokens (`in`, `to`, `he`, `me`, `man`, etc.) only convert when neighboring
 * words or Devanagari script strongly indicate Hinglish context.
 */
class HinglishCoreBook(val entries: Map<String, HinglishEntry>) {
  val size: Int get() = entries.size

  fun lookup(word: String): HinglishEntry? =
    entries[word.trim().lowercase(Locale.ROOT)]

  /**
   * Returns Devanagari for [token] only when safe in context:
   * - Unambiguous Roman-Hindi words (`namaste`, `dhanyavaad`, `kya`, `nahi`) convert directly.
   * - Collision-sensitive words (`in`, `to`, `he`, `me`, `man`) convert ONLY when
   *   [hasHinglishContext] is true (e.g. neighboring unambiguous Hindi word or Devanagari chars).
   */
  fun transliterateIfSafe(token: String, hasHinglishContext: Boolean): String? {
    val entry = lookup(token) ?: return null
    if (entry.collisionSensitive && !hasHinglishContext) return null
    return entry.devanagari
  }

  /** Detects whether a token sequence carries strong Hinglish context (Devanagari or >=2 unambiguous tokens). */
  fun hasStrongHinglishContext(text: String): Boolean {
    if (text.any { it in '\u0900'..'\u097F' }) return true
    var unambiguous = 0
    for (m in wordRegex.findAll(text)) {
      val entry = entries[m.value.lowercase(Locale.ROOT)]
      if (entry != null && !entry.collisionSensitive) {
        unambiguous++
        if (unambiguous >= 2) return true
      }
    }
    return false
  }

  companion object {
    val EMPTY = HinglishCoreBook(emptyMap())
    private val wordRegex = Regex("""[A-Za-z]+""")

    fun parseTsv(tsv: String): HinglishCoreBook {
      if (tsv.isBlank()) return EMPTY
      val map = LinkedHashMap<String, HinglishEntry>(512)
      tsv.lineSequence().forEachIndexed { idx, raw ->
        val line = raw.trim()
        if (line.isEmpty() || (idx == 0 && line.startsWith("word\t"))) return@forEachIndexed
        val parts = line.split('\t')
        if (parts.size < 3) return@forEachIndexed
        val w = parts[0].trim().lowercase(Locale.ROOT)
        val deva = Normalizer.normalize(parts[1].trim(), Normalizer.Form.NFC)
        val collision = parts[2].trim().equals("true", ignoreCase = true)
        if (w.isNotEmpty() && deva.isNotEmpty()) {
          map.putIfAbsent(w, HinglishEntry(w, deva, collision))
        }
      }
      return HinglishCoreBook(map)
    }
  }
}

/** Entry from `dialogue_verbs.json`. */
data class DialogueVerbEntry(
  val verb: String,
  val lang: String,
  val genderHint: String?,
  val moodHint: MoodHint,
)

/** Curated EN + HI dialogue attribution verbs with gender and mood hints (`dialogue_verbs.json`). */
class DialogueVerbsBook(val entries: Map<String, DialogueVerbEntry>) {
  val size: Int get() = entries.size

  private val multiWordHindiVerbs: List<DialogueVerbEntry> =
    entries.values
      .filter { it.lang == "hi" && ' ' in it.verb }
      .sortedByDescending { it.verb.length }

  private val multiWordHindiMatchers: List<Pair<DialogueVerbEntry, Regex>> =
    multiWordHindiVerbs.map { mw ->
      mw to Regex("""([\u0900-\u0963\u0966-\u097F]{2,20})\s+(?:ने\s+)?${Regex.escape(mw.verb)}""")
    }

  private val enVerbs: Set<String> =
    entries.values.filter { it.lang == "en" }.mapTo(HashSet()) { it.verb }

  private val hiVerbs: Set<String> =
    entries.values.filter { it.lang == "hi" }.mapTo(HashSet()) { it.verb }

  fun lookup(verb: String): DialogueVerbEntry? =
    entries[verb.trim().lowercase(Locale.ROOT)]

  fun genderHintFor(verb: String): String? = lookup(verb)?.genderHint

  fun containsEnglishVerb(verb: String): Boolean = verb.lowercase(Locale.ROOT) in enVerbs

  fun containsHindiVerb(verb: String): Boolean = verb.trim() in hiVerbs

  /**
   * Detects the dominant dialogue attribution [MoodHint] in [text] (outside quotes preferred,
   * falling back safely to scanning attribution phrases without mutating [text]).
   */
  fun detectMoodHint(text: String): MoodHint {
    if (entries.isEmpty() || text.isBlank()) return MoodHint.NEUTRAL
    val outsideQuotes = stripQuotedSpans(text).ifBlank { text }
    for (mw in multiWordHindiVerbs) {
      if (mw.verb in outsideQuotes) return mw.moodHint
    }
    var bestNonNeutral: MoodHint? = null
    for (m in tokenRegex.findAll(outsideQuotes)) {
      val entry = entries[m.value.lowercase(Locale.ROOT)] ?: continue
      if (entry.moodHint != MoodHint.NEUTRAL) {
        bestNonNeutral = entry.moodHint
        break
      }
    }
    return bestNonNeutral ?: MoodHint.NEUTRAL
  }

  /**
   * Returns a matching attribution verb and entry from [context] for EN (`Name verb` / `verb Name`)
   * or HI (`नाम क्रिया`) patterns, preferring multi-word Hindi verbs first.
   */
  fun findHindiAttribution(context: String): Pair<String, DialogueVerbEntry>? {
    if (entries.isEmpty() || context.isBlank()) return null
    for ((mw, regex) in multiWordHindiMatchers) {
      val match = regex.find(context)
      if (match != null) {
        return match.groupValues[1].trim() to mw
      }
    }
    for (m in hiNameVerbRegex.findAll(context)) {
      val name = m.groupValues[1].trim()
      val verb = m.groupValues[2].trim()
      val entry = entries[verb]
      if (entry != null && entry.lang == "hi") {
        return name to entry
      }
    }
    return null
  }

  fun findEnglishAttribution(context: String): Pair<String, DialogueVerbEntry>? {
    if (entries.isEmpty() || context.isBlank()) return null
    for (m in enPairRegex.findAll(context)) {
      val first = m.groupValues[1]
      val second = m.groupValues[2]
      val secondEntry = entries[second.lowercase(Locale.ROOT)]
      if (secondEntry != null && secondEntry.lang == "en" && first.firstOrNull()?.isUpperCase() == true) {
        return first to secondEntry
      }
      val firstEntry = entries[first.lowercase(Locale.ROOT)]
      if (firstEntry != null && firstEntry.lang == "en" && second.firstOrNull()?.isUpperCase() == true) {
        return second to firstEntry
      }
    }
    return null
  }

  private fun stripQuotedSpans(text: String): String =
    quotedSpanRegex.replace(text, " ")

  companion object {
    val EMPTY = DialogueVerbsBook(emptyMap())
    private val quotedSpanRegex =
      Regex(""""[^"\n]{1,}"|\u201C[^\u201D\n]{1,}\u201D""")
    private val tokenRegex = Regex("""[\p{L}\p{M}]+""")
    private val enPairRegex = Regex("""\b([A-Za-z][A-Za-z]{1,20})\s+([A-Za-z][A-Za-z]{1,20})\b""")
    private val hiNameVerbRegex = Regex("""([\u0900-\u0963\u0966-\u097F]{2,20})\s+([\u0900-\u0963\u0966-\u097F]{2,20})""")

    fun parseJson(rawJson: String): DialogueVerbsBook {
      if (rawJson.isBlank()) return EMPTY
      return runCatching {
        val root = JSONObject(rawJson)
        val arr = root.optJSONArray("entries") ?: return EMPTY
        val map = LinkedHashMap<String, DialogueVerbEntry>(arr.length())
        for (i in 0 until arr.length()) {
          val obj = arr.optJSONObject(i) ?: continue
          val verb = Normalizer.normalize(obj.optString("verb").trim(), Normalizer.Form.NFC).lowercase(Locale.ROOT)
          val lang = obj.optString("lang").trim().lowercase(Locale.ROOT).ifEmpty { "en" }
          if (verb.isEmpty()) continue
          val rawGender = if (obj.isNull("genderHint")) "" else obj.optString("genderHint").trim().uppercase(Locale.ROOT)
          val gender = rawGender.takeIf { it == "F" || it == "M" }
          val moodName = obj.optString("moodHint").trim().uppercase(Locale.ROOT)
          val mood = MoodHint.entries.firstOrNull { it.name == moodName } ?: MoodHint.NEUTRAL
          map[verb] = DialogueVerbEntry(verb = verb, lang = lang, genderHint = gender, moodHint = mood)
        }
        DialogueVerbsBook(map)
      }.getOrDefault(EMPTY)
    }
  }
}

/**
 * Container holding all lazily loaded Phase 2B offline speech books + builders for the
 * `IpaOverrideResolver` priority chain:
 * `User Custom Rules` > `Active Domain Pack` > `Heteronyms (context)` > `Names Book` > `Core .fdict (GB delta if en-GB)` > `OOV G2P`.
 */
class LoadedSpeechBooks(
  val lexicon: LayeredEnglishLexicon = LayeredEnglishLexicon(null, null),
  val namesBook: NamesBook = NamesBook.EMPTY,
  val heteronymBook: HeteronymBook = HeteronymBook.EMPTY,
  val abbrevEn: AbbrevBook = AbbrevBook.EMPTY,
  val abbrevHi: AbbrevBook = AbbrevBook.EMPTY,
  val acronyms: AcronymsBook = AcronymsBook.EMPTY,
  val ocrConfusables: OcrConfusablesBook = OcrConfusablesBook.EMPTY,
  val hinglishCore: HinglishCoreBook = HinglishCoreBook.EMPTY,
  val dialogueVerbs: DialogueVerbsBook = DialogueVerbsBook.EMPTY,
  val ocrRepair: OcrLexiconRepair = OcrLexiconRepair(PackedWordSet.EMPTY, PackedWordSet.EMPTY),
) {
  /** Builds the wired pure-Kotlin Standard-IPA priority resolver. */
  fun buildIpaOverrideResolver(
    userCustomLayer: IpaLookupLayer = IpaOverrideResolver.EmptyLayer,
    domainPackLayer: IpaLookupLayer = IpaOverrideResolver.EmptyLayer,
    oovG2pLayer: IpaLookupLayer = IpaOverrideResolver.EmptyLayer,
  ): IpaOverrideResolver {
    val namesAndHeteronymsLayer = IpaLookupLayer { text, language ->
      if (!language.startsWith("en", ignoreCase = true)) return@IpaLookupLayer emptyList()
      val out = ArrayList<IpaSpan>()
      val hetSpans = heteronymBook.findSpans(text)
      val covered = HashSet<Int>(hetSpans.size * 2)
      for (span in hetSpans) {
        out.add(span)
        for (i in span.start until span.end) covered.add(i)
      }
      for (m in WORD_REGEX.findAll(text)) {
        if (m.range.first in covered) continue
        val nameIpa = namesBook.lookupIpa(m.value) ?: continue
        out.add(IpaSpan(m.range.first, m.range.last + 1, nameIpa))
      }
      out
    }

    val coreLexiconLayer = IpaLookupLayer { text, language ->
      if (!language.startsWith("en", ignoreCase = true)) return@IpaLookupLayer emptyList()
      val out = ArrayList<IpaSpan>()
      for (m in WORD_REGEX.findAll(text)) {
        val ipa = lexicon.lookupIpa(m.value, language) ?: continue
        out.add(IpaSpan(m.range.first, m.range.last + 1, ipa))
      }
      out
    }

    return IpaOverrideResolver(
      userCustomLayer = userCustomLayer,
      domainPackLayer = domainPackLayer,
      namesHeteronymsLayer = namesAndHeteronymsLayer,
      coreLexiconLayer = coreLexiconLayer,
      oovG2pLayer = oovG2pLayer,
    )
  }

  val hasAnyLoadedData: Boolean
    get() =
      lexicon.core != null ||
        lexicon.gbDelta != null ||
        namesBook.size > 0 ||
        heteronymBook.size > 0 ||
        abbrevEn.size > 0 ||
        abbrevHi.size > 0 ||
        acronyms.speakAsWord.isNotEmpty() ||
        acronyms.spellLetters.isNotEmpty() ||
        hinglishCore.size > 0 ||
        dialogueVerbs.size > 0 ||
        ocrRepair.estimatedHeapBytes > 0L

  /**
   * Approximate Java heap footprint in bytes across all in-memory rule books & packed OCR tables.
   * (`lexicon_en_core.fdict` and `lexicon_en_gb_delta.fdict` are mmap-backed at ~0 KB Java heap.)
   */
  val estimatedHeapBytes: Long
    get() =
      ocrRepair.estimatedHeapBytes +
        (namesBook.size * 128L) +
        (heteronymBook.size * 512L) +
        ((abbrevEn.size + abbrevHi.size) * 80L) +
        (hinglishCore.size * 96L) +
        (dialogueVerbs.size * 96L) +
        32_768L

  companion object {
    private val WORD_REGEX = Regex("""[\p{L}\p{M}]+""")
  }
}

private fun jsonStringSet(arr: JSONArray?): Set<String> {
  if (arr == null || arr.length() == 0) return emptySet()
  val out = HashSet<String>(arr.length())
  for (i in 0 until arr.length()) {
    val s = arr.optString(i).trim().lowercase(Locale.ROOT)
    if (s.isNotEmpty()) out.add(s)
  }
  return out
}

private fun jsonStringSetUpper(arr: JSONArray?): Set<String> {
  if (arr == null || arr.length() == 0) return emptySet()
  val out = HashSet<String>(arr.length())
  for (i in 0 until arr.length()) {
    val s = arr.optString(i).trim().uppercase(Locale.ROOT)
    if (s.isNotEmpty()) out.add(s)
  }
  return out
}
