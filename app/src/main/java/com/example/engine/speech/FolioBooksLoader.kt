package com.example.engine.speech

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.engine.speech.contract.MoodHint
import java.io.FileNotFoundException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
        }.mapCatching { parseProsodyBookJson(it) }
          .onFailure { t ->
            if (BuildConfig.DEBUG) Log.w(TAG, "Failed to load $PROSODY_ASSET; using defaults: ${t::class.simpleName}")
          }
          .getOrDefault(ProsodyBook.DEFAULT)
          .also { cachedProsodyBook = it }
    }
  }

  suspend fun loadManifest(context: Context): FolioBooksManifest? {
    cachedManifest?.let { return it }
    return withContext(Dispatchers.IO) {
      cachedManifest
        ?: runCatching {
          context.assets.open(MANIFEST_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.mapCatching { parseManifestJson(it) }
          .onFailure { t ->
            if (BuildConfig.DEBUG) Log.w(TAG, "Failed to load $MANIFEST_ASSET: ${t::class.simpleName}")
          }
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
        val core = openFdictOrNull(appCtx, LEXICON_CORE_ASSET)
        val gbDelta = openFdictOrNull(appCtx, LEXICON_GB_DELTA_ASSET)
        val layered = LayeredEnglishLexicon(core, gbDelta)

        val names = parseAssetOrDefault(appCtx, NAMES_ASSET, NamesBook.EMPTY, NamesBook::parseTsv)
        val heteronyms = parseAssetOrDefault(appCtx, HETERONYMS_ASSET, HeteronymBook.EMPTY, HeteronymBook::parseJson)
        val abbrevEn = parseAssetOrDefault(appCtx, ABBREV_EN_ASSET, AbbrevBook.EMPTY, AbbrevBook::parseJson)
        val abbrevHi = parseAssetOrDefault(appCtx, ABBREV_HI_ASSET, AbbrevBook.EMPTY, AbbrevBook::parseJson)
        val acronyms = parseAssetOrDefault(appCtx, ACRONYMS_ASSET, AcronymsBook.EMPTY, AcronymsBook::parseJson)
        val confusables =
          parseAssetOrDefault(appCtx, OCR_CONFUSABLES_ASSET, OcrConfusablesBook.EMPTY, OcrConfusablesBook::parseJson)
        val hinglish =
          parseAssetOrDefault(appCtx, HINGLISH_CORE_ASSET, HinglishCoreBook.EMPTY, HinglishCoreBook::parseTsv)
        val dialogueVerbs =
          parseAssetOrDefault(appCtx, DIALOGUE_VERBS_ASSET, DialogueVerbsBook.EMPTY, DialogueVerbsBook::parseJson)
        val shield =
          runCatching {
            openPackagedOrPlainAsset(appCtx, PROPER_NOUN_SHIELD_ASSET).use(PackedWordSet::fromAutoWords)
          }
            .onFailure { t ->
              if (BuildConfig.DEBUG) Log.w(TAG, "Failed to load $PROPER_NOUN_SHIELD_ASSET: ${t::class.simpleName}")
            }
            .getOrDefault(PackedWordSet.EMPTY)
        val freq =
          runCatching {
            openPackagedOrPlainAsset(appCtx, OCR_FREQ_ASSET).use(PackedWordSet::fromAutoFreqTable)
          }
            .onFailure { t ->
              if (BuildConfig.DEBUG) Log.w(TAG, "Failed to load $OCR_FREQ_ASSET: ${t::class.simpleName}")
            }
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

  private fun openFdictOrNull(context: Context, assetPath: String): FdictReader? =
    runCatching { FdictReader.openAssetBlocking(context, assetPath) }
      .onFailure { t ->
        if (BuildConfig.DEBUG) Log.w(TAG, "Failed to open $assetPath: ${t::class.simpleName}")
      }
      .getOrNull()

  private inline fun <T> parseAssetOrDefault(
    context: Context,
    assetPath: String,
    fallback: T,
    parser: (String) -> T,
  ): T {
    val raw = readAssetTextOrNull(context, assetPath) ?: return fallback
    return runCatching { parser(raw) }
      .onFailure { t ->
        if (BuildConfig.DEBUG) Log.w(TAG, "Failed to parse $assetPath: ${t::class.simpleName}")
      }
      .getOrDefault(fallback)
  }

  internal fun openPackagedOrPlainAsset(context: Context, gzAssetPath: String): InputStream =
    try {
      context.assets.open(gzAssetPath)
    } catch (e: FileNotFoundException) {
      val strippedPath = gzAssetPath.removeSuffix(".gz")
      if (strippedPath != gzAssetPath) {
        context.assets.open(strippedPath)
      } else {
        throw e
      }
    }

  private fun readAssetTextOrNull(context: Context, assetPath: String): String? =
    runCatching {
      context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }.onFailure { t ->
      if (BuildConfig.DEBUG) Log.w(TAG, "Failed to read $assetPath: ${t::class.simpleName}")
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
}
