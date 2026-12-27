package com.example.engine.speech

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.engine.speech.contract.MoodHint
import com.example.engine.speech.contract.VoiceBlendComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class ProsodyStyleConfig(
  val styleName: String,
  val label: String,
  val relativeRate: Float,
  val commaMs: Long,
  val clauseDashMs: Long,
  val dialogueTagMs: Long,
  val sentenceMs: Long,
  val ellipsisMs: Long,
  val paragraphMs: Long,
  val headingMs: Long,
  val sceneBreakMs: Long,
)

data class ProsodyBook(
  val schemaVersion: Int,
  val packId: String,
  val optimalMinTokens: Int,
  val optimalMaxTokens: Int,
  val avoidOrphanTrailingWords: Boolean,
  val moodPauseOffsetMs: Map<MoodHint, Long>,
  val styles: Map<String, ProsodyStyleConfig>,
) {
  fun styleFor(styleName: String): ProsodyStyleConfig =
    styles[styleName.uppercase()] ?: styles["NARRATOR"] ?: DEFAULT.styles.getValue("NARRATOR")

  fun moodOffsetMs(mood: MoodHint): Long = moodPauseOffsetMs[mood] ?: 0L

  companion object {
    val DEFAULT: ProsodyBook =
      ProsodyBook(
        schemaVersion = 1,
        packId = "folio-core-en-hi",
        optimalMinTokens = 100,
        optimalMaxTokens = 200,
        avoidOrphanTrailingWords = true,
        moodPauseOffsetMs =
          mapOf(
            MoodHint.NEUTRAL to 0L,
            MoodHint.CALM to 40L,
            MoodHint.WARM to 15L,
            MoodHint.SERIOUS to 25L,
            MoodHint.TENSE to -20L,
            MoodHint.URGENT to -35L,
            MoodHint.GENTLE to 50L,
          ),
        styles =
          mapOf(
            "AUTO" to
              ProsodyStyleConfig("AUTO", "Auto", 1.00f, 160L, 240L, 130L, 350L, 520L, 600L, 740L, 1020L),
            "NARRATOR" to
              ProsodyStyleConfig("NARRATOR", "Narrator", 1.00f, 160L, 240L, 130L, 350L, 520L, 600L, 740L, 1020L),
            "STORYTELLER" to
              ProsodyStyleConfig("STORYTELLER", "Storyteller", 0.96f, 175L, 260L, 120L, 380L, 570L, 660L, 820L, 1120L),
            "REPORTER" to
              ProsodyStyleConfig("REPORTER", "Reporter", 1.05f, 140L, 220L, 110L, 320L, 480L, 550L, 650L, 900L),
            "STUDY_TUTOR" to
              ProsodyStyleConfig("STUDY_TUTOR", "Study Tutor", 0.93f, 180L, 270L, 150L, 400L, 560L, 680L, 800L, 1080L),
            "BEDTIME_CALM" to
              ProsodyStyleConfig("BEDTIME_CALM", "Bedtime Calm", 0.90f, 190L, 280L, 160L, 420L, 600L, 700L, 850L, 1200L),
          ),
      )
  }
}

data class CuratedVoiceEntry(
  val key: String,
  val name: String,
  val accent: String,
  val gender: String,
  val language: String,
  val isBeta: Boolean = false,
  val isDefault: Boolean = false,
  val subtitle: String? = null,
)

data class SignatureBlendEntry(
  val key: String,
  val name: String,
  val language: String,
  val gender: String,
  val isBeta: Boolean,
  val subtitle: String?,
  val components: List<VoiceBlendComponent>,
)

data class CuratedVoiceCatalogBook(
  val schemaVersion: Int,
  val packId: String,
  val defaultVoiceKey: String,
  val featuredEnglish: List<CuratedVoiceEntry>,
  val secondaryEnglish: List<CuratedVoiceEntry>,
  val hindiVoices: List<CuratedVoiceEntry>,
  val signatureBlends: List<SignatureBlendEntry>,
  val hiddenVoiceKeys: Set<String>,
  val hiddenLanguagePrefixes: List<String>,
  val legacyFallbacks: Map<String, String>,
) {
  val allVisibleSingleKeys: Set<String>
    get() =
      buildSet {
        featuredEnglish.forEach { add(it.key) }
        secondaryEnglish.forEach { add(it.key) }
        hindiVoices.forEach { add(it.key) }
      }
}

data class FolioBookFileMeta(
  val name: String,
  val bytes: Long,
  val sha256: String,
  val licenseIds: List<String>,
  val entries: Int = 0,
)

data class FolioBooksManifest(
  val schemaVersion: Int,
  val packId: String,
  val packVersion: String,
  val minAppVersionCode: Int,
  val phonemeAlphabet: String,
  val files: List<FolioBookFileMeta>,
)

/**
 * Lazy, single-load asset loader for `app/src/main/assets/folio_books/v1/` using Android SDK
 * `org.json` on [Dispatchers.IO] with safe Kotlin defaults if any file is missing or malformed.
 */
object FolioBooksLoader {
  const val BASE_ASSET_PATH = "folio_books/v1"
  const val MANIFEST_ASSET = "$BASE_ASSET_PATH/manifest.json"
  const val PROSODY_ASSET = "$BASE_ASSET_PATH/prosody_styles.json"
  const val VOICE_CATALOG_ASSET = "$BASE_ASSET_PATH/voice_catalog.json"
  const val LEXICON_CORE_ASSET = "$BASE_ASSET_PATH/lexicon_en_core.fdict"
  const val LEXICON_GB_DELTA_ASSET = "$BASE_ASSET_PATH/lexicon_en_gb_delta.fdict"
  const val NAMES_ASSET = "$BASE_ASSET_PATH/names_global_in.tsv"
  const val HETERONYMS_ASSET = "$BASE_ASSET_PATH/heteronyms_en.json"
  const val ABBREV_EN_ASSET = "$BASE_ASSET_PATH/abbrev_en.json"
  const val ABBREV_HI_ASSET = "$BASE_ASSET_PATH/abbrev_hi.json"
  const val ACRONYMS_ASSET = "$BASE_ASSET_PATH/acronyms_caps.json"
  const val OCR_CONFUSABLES_ASSET = "$BASE_ASSET_PATH/ocr_confusables.json"
  const val HINGLISH_CORE_ASSET = "$BASE_ASSET_PATH/hinglish_core.tsv"
  const val DIALOGUE_VERBS_ASSET = "$BASE_ASSET_PATH/dialogue_verbs.json"
  const val PROPER_NOUN_SHIELD_ASSET = "$BASE_ASSET_PATH/proper_noun_shield_en.txt.gz"
  const val OCR_FREQ_ASSET = "$BASE_ASSET_PATH/ocr_freq_en.txt.gz"

  private const val TAG = "FolioBooksLoader"

  @Volatile private var cachedProsodyBook: ProsodyBook? = null
  @Volatile private var cachedVoiceCatalog: CuratedVoiceCatalogBook? = null
  @Volatile private var cachedManifest: FolioBooksManifest? = null
  @Volatile private var cachedSpeechBooks: LoadedSpeechBooks? = null
  @Volatile var lastSpeechBooksLoadMs: Long = -1L
    private set
  private val speechBooksMutex = Mutex()

  /** Returns the already-cached [LoadedSpeechBooks] without doing any I/O (safe on any thread). */
  fun getCachedSpeechBooks(): LoadedSpeechBooks? = cachedSpeechBooks

  suspend fun loadProsodyBook(context: Context): ProsodyBook {
    cachedProsodyBook?.let { return it }
    return withContext(Dispatchers.IO) {
      cachedProsodyBook
        ?: runCatching {
          context.assets.open(PROSODY_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.map { parseProsodyBookJson(it) }
          .getOrDefault(ProsodyBook.DEFAULT)
          .also { cachedProsodyBook = it }
    }
  }

  suspend fun loadVoiceCatalog(context: Context): CuratedVoiceCatalogBook? {
    cachedVoiceCatalog?.let { return it }
    return withContext(Dispatchers.IO) {
      cachedVoiceCatalog
        ?: runCatching {
          context.assets.open(VOICE_CATALOG_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.mapCatching { parseVoiceCatalogJson(it) }
          .getOrNull()
          ?.also { cachedVoiceCatalog = it }
    }
  }

  suspend fun loadManifest(context: Context): FolioBooksManifest? {
    cachedManifest?.let { return it }
    return withContext(Dispatchers.IO) {
      cachedManifest
        ?: runCatching {
          context.assets.open(MANIFEST_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.mapCatching { parseManifestJson(it) }
          .getOrNull()
          ?.also { cachedManifest = it }
    }
  }

  /** Lazily loads all Phase 2B `.fdict` dictionaries (mmap), rule books, and OCR repair tables on [Dispatchers.IO]. */
  suspend fun loadSpeechBooks(context: Context): LoadedSpeechBooks {
    cachedSpeechBooks?.let { return it }
    val appCtx = context.applicationContext ?: context
    return withContext(Dispatchers.IO) {
      speechBooksMutex.withLock {
        cachedSpeechBooks?.let { return@withLock it }
        val startNs = System.nanoTime()
        val core = runCatching { FdictReader.openAssetBlocking(appCtx, LEXICON_CORE_ASSET) }.getOrNull()
        val gbDelta = runCatching { FdictReader.openAssetBlocking(appCtx, LEXICON_GB_DELTA_ASSET) }.getOrNull()
        val layered = LayeredEnglishLexicon(core, gbDelta)

        val names = readAssetTextOrNull(appCtx, NAMES_ASSET)?.let { runCatching { NamesBook.parseTsv(it) }.getOrNull() } ?: NamesBook.EMPTY
        val heteronyms = readAssetTextOrNull(appCtx, HETERONYMS_ASSET)?.let { runCatching { HeteronymBook.parseJson(it) }.getOrNull() } ?: HeteronymBook.EMPTY
        val abbrevEn = readAssetTextOrNull(appCtx, ABBREV_EN_ASSET)?.let { runCatching { AbbrevBook.parseJson(it) }.getOrNull() } ?: AbbrevBook.EMPTY
        val abbrevHi = readAssetTextOrNull(appCtx, ABBREV_HI_ASSET)?.let { runCatching { AbbrevBook.parseJson(it) }.getOrNull() } ?: AbbrevBook.EMPTY
        val acronyms = readAssetTextOrNull(appCtx, ACRONYMS_ASSET)?.let { runCatching { AcronymsBook.parseJson(it) }.getOrNull() } ?: AcronymsBook.EMPTY
        val confusables =
          readAssetTextOrNull(appCtx, OCR_CONFUSABLES_ASSET)?.let { runCatching { OcrConfusablesBook.parseJson(it) }.getOrNull() }
            ?: OcrConfusablesBook.EMPTY
        val hinglish =
          readAssetTextOrNull(appCtx, HINGLISH_CORE_ASSET)?.let { runCatching { HinglishCoreBook.parseTsv(it) }.getOrNull() }
            ?: HinglishCoreBook.EMPTY
        val dialogueVerbs =
          readAssetTextOrNull(appCtx, DIALOGUE_VERBS_ASSET)?.let { runCatching { DialogueVerbsBook.parseJson(it) }.getOrNull() }
            ?: DialogueVerbsBook.EMPTY
        val shield =
          runCatching { appCtx.assets.open(PROPER_NOUN_SHIELD_ASSET).use(PackedWordSet::fromGzipWords) }
            .getOrDefault(PackedWordSet.EMPTY)
        val freq =
          runCatching { appCtx.assets.open(OCR_FREQ_ASSET).use(PackedWordSet::fromGzipFreqTable) }
            .getOrDefault(PackedWordSet.EMPTY)

        val loaded =
          LoadedSpeechBooks(
            lexicon = layered,
            namesBook = names,
            heteronymBook = heteronyms,
            abbrevEn = abbrevEn,
            abbrevHi = abbrevHi,
            acronyms = acronyms,
            ocrConfusables = confusables,
            hinglishCore = hinglish,
            dialogueVerbs = dialogueVerbs,
            ocrRepair = OcrLexiconRepair(freq, shield, confusables, layered, names.entries.keys),
          )
        val loadMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        lastSpeechBooksLoadMs = loadMs
        if (BuildConfig.DEBUG) {
          runCatching {
            Log.d(
              TAG,
              "SpeechBooks loaded in ${loadMs}ms " +
                "(fdictUs=${core?.entryCount ?: 0}, fdictGb=${gbDelta?.entryCount ?: 0}, " +
                "names=${names.size}, het=${heteronyms.size}, " +
                "abbrEn=${abbrevEn.size}, abbrHi=${abbrevHi.size}, " +
                "hinglish=${hinglish.size}, dialogueVerbs=${dialogueVerbs.size}, " +
                "ocrFreq=${freq.size}, shield=${shield.size}, " +
                "heapKB=${loaded.estimatedHeapBytes / 1024L})",
            )
          }
        }
        cachedSpeechBooks = loaded
        loaded
      }
    }
  }

  private fun readAssetTextOrNull(context: Context, assetPath: String): String? =
    runCatching {
      context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.getOrNull()

  /** Parses `prosody_styles.json`, falling back safely to [ProsodyBook.DEFAULT] on any parse error. */
  fun parseProsodyBookJson(rawJson: String): ProsodyBook {
    if (rawJson.isBlank()) return ProsodyBook.DEFAULT
    return runCatching {
      val root = JSONObject(rawJson)
      val schemaVersion = root.optInt("schemaVersion", 1)
      val packId = root.optString("packId", ProsodyBook.DEFAULT.packId)
      val chunking = root.optJSONObject("chunking")
      val optMin = chunking?.optInt("optimalMinTokens", 100)?.coerceIn(1, 400) ?: 100
      val optMax = chunking?.optInt("optimalMaxTokens", 200)?.coerceIn(optMin, 508) ?: 200
      val avoidOrphan = chunking?.optBoolean("avoidOrphanTrailingWords", true) ?: true

      val moodObj = root.optJSONObject("moodPauseOffsetMs")
      val moodMap = LinkedHashMap<MoodHint, Long>(MoodHint.entries.size)
      for (mood in MoodHint.entries) {
        val defaultOffset = ProsodyBook.DEFAULT.moodOffsetMs(mood)
        moodMap[mood] = moodObj?.optLong(mood.name, defaultOffset)?.coerceIn(-120L, 120L) ?: defaultOffset
      }

      val stylesObj = root.optJSONObject("styles") ?: return@runCatching ProsodyBook.DEFAULT
      val parsedStyles = LinkedHashMap<String, ProsodyStyleConfig>()
      for ((styleKey, fallback) in ProsodyBook.DEFAULT.styles) {
        val obj = stylesObj.optJSONObject(styleKey)
        if (obj == null) {
          parsedStyles[styleKey] = fallback
          continue
        }
        parsedStyles[styleKey] =
          ProsodyStyleConfig(
            styleName = styleKey,
            label = obj.optString("label", fallback.label),
            relativeRate = obj.optDouble("relativeRate", fallback.relativeRate.toDouble()).toFloat().coerceIn(0.85f, 1.15f),
            commaMs = obj.optLong("commaMs", fallback.commaMs).coerceIn(80L, 400L),
            clauseDashMs = obj.optLong("clauseDashMs", fallback.clauseDashMs).coerceIn(100L, 500L),
            dialogueTagMs = obj.optLong("dialogueTagMs", fallback.dialogueTagMs).coerceIn(60L, 350L),
            sentenceMs = obj.optLong("sentenceMs", fallback.sentenceMs).coerceIn(150L, 900L),
            ellipsisMs = obj.optLong("ellipsisMs", fallback.ellipsisMs).coerceIn(250L, 1000L),
            paragraphMs = obj.optLong("paragraphMs", fallback.paragraphMs).coerceIn(300L, 1200L),
            headingMs = obj.optLong("headingMs", fallback.headingMs).coerceIn(350L, 1400L),
            sceneBreakMs = obj.optLong("sceneBreakMs", fallback.sceneBreakMs).coerceIn(600L, 1800L),
          )
      }
      ProsodyBook(
        schemaVersion = schemaVersion,
        packId = packId,
        optimalMinTokens = optMin,
        optimalMaxTokens = optMax,
        avoidOrphanTrailingWords = avoidOrphan,
        moodPauseOffsetMs = moodMap,
        styles = parsedStyles,
      )
    }.getOrDefault(ProsodyBook.DEFAULT)
  }

  fun parseVoiceCatalogJson(rawJson: String): CuratedVoiceCatalogBook {
    val root = JSONObject(rawJson)
    val hiddenKeys = HashSet<String>()
    root.optJSONArray("hiddenVoiceKeys")?.let { arr ->
      for (i in 0 until arr.length()) {
        val k = arr.optString(i).trim()
        if (k.isNotEmpty()) hiddenKeys.add(k)
      }
    }
    val hiddenPrefixes = ArrayList<String>()
    root.optJSONArray("hiddenLanguagePrefixes")?.let { arr ->
      for (i in 0 until arr.length()) {
        val p = arr.optString(i).trim()
        if (p.isNotEmpty()) hiddenPrefixes.add(p)
      }
    }
    val legacyFallbacks = LinkedHashMap<String, String>()
    root.optJSONObject("legacyFallbacks")?.let { obj ->
      val keys = obj.keys()
      while (keys.hasNext()) {
        val k = keys.next()
        val target = obj.optString(k).trim()
        if (k.isNotEmpty() && target.isNotEmpty()) legacyFallbacks[k] = target
      }
    }
    return CuratedVoiceCatalogBook(
      schemaVersion = root.optInt("schemaVersion", 1),
      packId = root.optString("packId", "folio-core-en-hi"),
      defaultVoiceKey = root.optString("defaultVoiceKey", "af_heart"),
      featuredEnglish = parseVoiceEntries(root.optJSONArray("featuredEnglish")),
      secondaryEnglish = parseVoiceEntries(root.optJSONArray("secondaryEnglish")),
      hindiVoices = parseVoiceEntries(root.optJSONArray("hindiVoices")),
      signatureBlends = parseBlendEntries(root.optJSONArray("signatureBlends")),
      hiddenVoiceKeys = hiddenKeys,
      hiddenLanguagePrefixes = hiddenPrefixes,
      legacyFallbacks = legacyFallbacks,
    )
  }

  fun parseManifestJson(rawJson: String): FolioBooksManifest {
    val root = JSONObject(rawJson)
    val files = ArrayList<FolioBookFileMeta>()
    root.optJSONArray("files")?.let { arr ->
      for (i in 0 until arr.length()) {
        val obj = arr.optJSONObject(i) ?: continue
        val licenses = ArrayList<String>()
        obj.optJSONArray("licenseIds")?.let { lArr ->
          for (j in 0 until lArr.length()) {
            val l = lArr.optString(j).trim()
            if (l.isNotEmpty()) licenses.add(l)
          }
        }
        files.add(
          FolioBookFileMeta(
            name = obj.optString("name"),
            bytes = obj.optLong("bytes", 0L),
            sha256 = obj.optString("sha256"),
            licenseIds = licenses,
            entries = obj.optInt("entries", 0),
          ),
        )
      }
    }
    return FolioBooksManifest(
      schemaVersion = root.optInt("schemaVersion", 1),
      packId = root.optString("packId"),
      packVersion = root.optString("packVersion"),
      minAppVersionCode = root.optInt("minAppVersionCode", 1),
      phonemeAlphabet = root.optString("phonemeAlphabet"),
      files = files,
    )
  }

  private fun parseVoiceEntries(arr: JSONArray?): List<CuratedVoiceEntry> {
    if (arr == null) return emptyList()
    val out = ArrayList<CuratedVoiceEntry>(arr.length())
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      val key = obj.optString("key").trim()
      if (key.isEmpty()) continue
      out.add(
        CuratedVoiceEntry(
          key = key,
          name = obj.optString("name", key),
          accent = obj.optString("accent", "US"),
          gender = obj.optString("gender", "Female"),
          language = obj.optString("language", "en-US"),
          isBeta = obj.optBoolean("isBeta", false),
          isDefault = obj.optBoolean("isDefault", false),
          subtitle = obj.optString("subtitle").takeIf { it.isNotBlank() },
        ),
      )
    }
    return out
  }

  private fun parseBlendEntries(arr: JSONArray?): List<SignatureBlendEntry> {
    if (arr == null) return emptyList()
    val out = ArrayList<SignatureBlendEntry>(arr.length())
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      val key = obj.optString("key").trim()
      val compArr = obj.optJSONArray("components") ?: continue
      val comps = ArrayList<VoiceBlendComponent>(compArr.length())
      for (j in 0 until compArr.length()) {
        val cObj = compArr.optJSONObject(j) ?: continue
        val vk = cObj.optString("voiceKey").trim()
        val w = cObj.optDouble("weight", 0.0).toFloat()
        if (vk.isNotEmpty() && w.isFinite() && w > 0f) {
          comps.add(VoiceBlendComponent(vk, w))
        }
      }
      if (key.isEmpty() || comps.size < 2) continue
      out.add(
        SignatureBlendEntry(
          key = key,
          name = obj.optString("name", key),
          language = obj.optString("language", "en-US"),
          gender = obj.optString("gender", "Female"),
          isBeta = obj.optBoolean("isBeta", false),
          subtitle = obj.optString("subtitle").takeIf { it.isNotBlank() },
          components = comps,
        ),
      )
    }
    return out
  }
}
