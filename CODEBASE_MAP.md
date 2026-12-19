# Codebase Map: Folio Voice (Offline AI Audio Reader)

### App Core & Lifecycle
- `app/src/main/java/com/example/MainActivity.kt`: Single-activity Compose host managing edge-to-edge insets, cold-launch DataStore preference loading without overwriting saved theme, deep-link intent ingestion (PDF/Web), and screen navigation.
  Key: `MainActivity`, `IncomingSource`, `AppScreen`, `FolioVoiceAppShell`
- `app/src/main/java/com/example/ReaderApplication.kt`: Application entry point initializing lazy singletons (Room DB, ReaderPreferences, VoicePackManager, Billing/Integrity) safely off the main thread.
  Key: `ReaderApplication` (`database`, `readerPreferences`, `billingManager`, `voicePackManager`)

### Data Layer
- `app/src/main/java/com/example/data/AppDatabase.kt`: Room database definition (v3 with `MIGRATION_1_2` and `MIGRATION_2_3`), schema entities (including per-book `readingStyle`, `speakerId`, `playbackSpeed`), type converters, and DAOs for documents, audio bookmarks, and pronunciation rules.
  Key: `AppDatabase`, `DocumentEntity`, `AudioBookmarkEntity`, `PronunciationRuleEntity`, `DocumentDao` (`updateVoicePreferences`), `AudioBookmarkDao`, `PronunciationRuleDao`
- `app/src/main/java/com/example/data/LibraryRepository.kt`: Single repository abstraction exposing reactive flows and suspend operations over Room DAOs including per-book voice preference updates.
  Key: `LibraryRepository` (`allDocuments`, `allPronunciationRules`, `observeBookmarks`, `upsertDocument`, `updateProgress`, `updateVoicePreferences`)
- `app/src/main/java/com/example/data/ReaderPreferences.kt`: Single top-level `preferencesDataStore(name = "reader_prefs")` wrapper persisting `selected_theme`, `font_scale`, `line_spacing`, `simple_large_mode`, and `default_reading_style`.
  Key: `readerPrefsDataStore`, `ReaderPrefs`, `ReaderPreferences`
- `app/src/main/java/com/example/data/ModelDownloadWorker.kt`: WorkManager CoroutineWorker downloading the Kokoro-82M release zip (`appengine.zip`, 32 KB streaming, redirect handling, Zip-Slip flattening, `model.int8.onnx` normalization, atomic swap to `filesDir/kokoro/`) plus SHA-256-verified modular voice packs into `filesDir/voices/`.
  Key: `ModelDownloadWorker`, `KOKORO_PACK_URL`, `isKokoroInstalled()`, `enqueueKokoroDownload()`, `extractKokoroZipFlattened()`, `atomicReplaceDir()`
- `app/src/main/java/com/example/data/VoicePackManager.kt`: Shared single-tap Kokoro-82M manager exposing `StateFlow<VoicePackState>`, activation notice state, `StatFs` 220 MB free-space gate before downloads, disk validation (`model.onnx`, `voices.bin`, `tokens.txt`, optional `lexicon-us-en.txt`/`lexicon.txt`), and dynamic CPU-capped `TtsEngineConfig` resolution.
  Key: `VoicePackManager`, `VoicePackState` (`NotInstalled`, `Downloading`, `Extracting`, `Ready`, `Error`), `startDownload()`, `cancelDownload()`, `buildKokoroConfig()`, `optimalKokoroThreads()`

### Audio & Engine Layer
- `app/src/main/java/com/example/engine/audio/AudioDspProcessor.kt`: Allocation-efficient, in-place 16-bit PCM digital signal processing for boundary crossfading, loudness normalization, and WAV encoding.
  Key: `AudioDspProcessor` (`applyBoundaryFade()`, `normalizeLoudness()`, `wrapPcmInWavHeader()`, `generateSynthesizedToneWav()`)
- `app/src/main/java/com/example/engine/audio/AudioSynthesisQueue.kt`: Producer-consumer rolling TTS buffer pre-synthesizing up to 3 chunks ahead into cache, evicting played chunks, and supporting click-free hot-swap via `invalidateAheadFromNext()`.
  Key: `AudioSynthesisQueue`, `QueueState` (`Buffering`, `Ready`, `Error`), `playSentence()`, `invalidateAheadFromNext()`
- `app/src/main/java/com/example/engine/audio/PlaybackForegroundService.kt`: AndroidX Media3 MediaSessionService managing ExoPlayer lifecycle (`0.75x–2.0x` pitch-corrected speed, audio focus, becoming-noisy auto-pause), `ForwardingPlayer` lock-screen/Bluetooth Next & Previous sentence stepping, OEM-safe foreground promotion, and sleep timer with 12s fade-out.
  Key: `PlaybackForegroundService`, `SleepCompletionEvent`, `LocalBinder`, `setSentenceNavigationCallbacks()`, `startSleepTimer()`, `cancelSleepTimer()`
- `app/src/main/java/com/example/engine/audio/SherpaTtsWrapper.kt`: Thread-safe JNI wrapper around sherpa-onnx v2.0+ OfflineTts enforcing single-model RAM budget, 1.0x Kokoro synthesis stability, speaker clamping to `numSpeakers()`, NaN/empty sample guards, and deterministic C++ pointer cleanup.
  Key: `SherpaTtsWrapper`, `TtsModelType`, `TtsEngineConfig`, `initialize()`, `synthesize()`, `release()`
- `app/src/main/java/com/example/engine/audio/TtsEngineManager.kt`: Automatic dual-engine TTS coordinator observing `VoicePackManager.state`, starting with Android native `TextToSpeech` fallback, initializing Kokoro-82M (dynamically capped via `optimalKokoroThreads()`, `provider = "cpu"`), and dynamically applying `ReadingStyle` speaker IDs and silence pause cadences.
  Key: `TtsEngineManager`, `ActiveTtsEngine`, `configureStyleAndVoice()`, `close()`
- `app/src/main/java/com/example/engine/audio/VoiceEngineRouter.kt`: Intelligent audio router delegating synthesis to sherpa-onnx or Android system TTS at 1.0x speech rate with punctuation guarding for short snippets, style-aware pause padding, and 5ms boundary fades.
  Key: `VoiceEngineRouter`, `synthesizeChunk()`, `generateFallbackSentenceWav()`, `close()`

### Text & Document Extraction Layer
- `app/src/main/java/com/example/engine/text/EpubAndWebExtractor.kt`: Clean prose extractor for web articles via Readability4J/Jsoup and EPUB archives via streaming ZipFile chapter parsing.
  Key: `EpubAndWebExtractor` (`parseWebUrl()`, `parseEpub()`)
- `app/src/main/java/com/example/engine/text/LanguageAndProsodyRouter.kt`: Splits normalized document prose into <160 char TTS speech chunks with abbreviation protection, silent scene-break handling, role tagging, structural metadata (`isParagraphEnd`, `isHeading`, `isSceneOrChapterBreak`), and script detection.
  Key: `LanguageAndProsodyRouter`, `SpeechChunk`, `VoiceRole`, `ScriptType`, `route()`, `detectScript()`
- `app/src/main/java/com/example/engine/text/OcrPageExtractor.kt`: On-device ML Kit OCR extractor converting bitmap images of printed book pages into ordered text blocks supporting Latin and Devanagari.
  Key: `OcrPageExtractor` (`extractTextFromBitmap()`, `close()`)
- `app/src/main/java/com/example/engine/text/PdfCleanExtractor.kt`: Temp-file-only (`MemoryUsageSetting.setupTempFileOnly()`), coordinate-aware sequential PDF extractor using PdfBox-Android with header/footer cropping, 2-column detection, de-hyphenation, soft-newline unwrapping, page number/ToC stripping, and silent scene-break markers.
  Key: `PdfCleanExtractor`, `ExtractedPdfPage`, `init()`, `extractPages()`
- `app/src/main/java/com/example/engine/text/ReadingStyle.kt`: Document-aware Reading Style enum (`AUTO`, `STORYTELLER`, `NARRATOR`, `REPORTER`, `STUDY_TUTOR`, `BEDTIME_CALM`), 0ms opening-text heuristic detector, Kokoro v1.0/v0.19 speaker mapping, and style-aware silence pause resolver.
  Key: `ReadingStyle`, `KokoroVoiceOption`, `ReadingStyleEngine` (`detectReadingStyle()`, `resolveSpeakerId()`, `resolvePostPauseMs()`)
- `app/src/main/java/com/example/engine/text/SpokenTextNormalizer.kt`: Pure-Kotlin normalizer using Android's `android.icu.text.MessageFormat` spellout rules to de-hyphenate, unwrap soft newlines, strip clutter/ToC dot-leaders, normalize em-dashes/ellipses, and expand Indian shorthand (`Cr`/`L`/`₹50K`), Roman numeral chapters, decades, times, numbers, currencies, percentages, dates, and abbreviations.
  Key: `SpokenTextNormalizer` (`SCENE_BREAK_MARKER`, `normalize()`)

### Security & Billing Layer
- `app/src/main/java/com/example/security/IntegrityAndBillingManager.kt`: Manages Play Integrity verification, offline grace tokens in EncryptedSharedPreferences, and RevenueCat subscription entitlements.
  Key: `IntegrityAndBillingManager`, `IntegrityStatus`, `EntitlementUiState`, `purchasePackage()`, `restorePurchases()`

### UI Layer
- `app/src/main/java/com/example/ui/common/BouncyClickable.kt`: Material 3 Expressive (M3X) spring-physics scale animation and haptic feedback click modifier.
  Key: `Modifier.bouncyClickable()`
- `app/src/main/java/com/example/ui/library/LibraryScreen.kt`: Main library view featuring Bookshelf mode with 3D spine creases, classic list mode, filter chips, reading streaks, and hero resume card.
  Key: `LibraryScreen`, `LibraryTopAppBar`, `BookshelfGrid`, `BookshelfBookCell`, `HeroResumeListeningCard`
- `app/src/main/java/com/example/ui/library/LibraryViewModel.kt`: State holder for library documents, simple mode toggle, file/web/camera imports, and mini-player tracking.
  Key: `LibraryViewModel`, `LibraryUiState`, `importPdfUri()`, `importEpubUri()`, `importWebArticle()`, `deleteDocument()`
- `app/src/main/java/com/example/ui/ocr/CameraScanScreen.kt`: CameraX viewfinder interface with guide overlay for snapping document pages and passing them to ML Kit OCR extraction.
  Key: `CameraScanScreen`, `CameraPreviewView`, `DocumentCropGuideOverlay`
- `app/src/main/java/com/example/ui/reader/ReaderPlayerScreen.kt`: ADHD focus reading sanctuary featuring Studio AI Voice banner, active sentence spotlight with 5s manual-scroll auto-scroll pause and floating "Return to audio" pill, floating pill player bar, and DataStore-backed Aa appearance sheet with 1-tap Reading Style & Voice selector.
  Key: `ReaderPlayerScreen`, `ReaderPlayerContent`, `AudioWaveIndicator`, `AppearanceBottomSheet`, `SpeedPickerBottomSheet`, `SleepTimerBottomSheet`, `BottomPlayerBar`, `SentenceRow`
- `app/src/main/java/com/example/ui/reader/ReaderPlayerViewModel.kt`: Media controller bridge powered by `TtsEngineManager`, syncing active playback progress and per-book voice preferences (`readingStyle`, `speakerId`, `playbackSpeed`) to Room, handling lock-screen/Bluetooth sentence stepping, and driving sleep timer fades.
  Key: `ReaderPlayerViewModel`, `ReaderUiState`, `onReadingStyleSelected()`, `onSpeakerOverrideSelected()`, `onStepSentence()`, `onPlayPauseClicked()`, `onSentenceClicked()`, `onSpeedChange()`, `onSetSleepTimer()`
- `app/src/main/java/com/example/ui/settings/SettingsPaywallScreen.kt`: Settings screen displaying Studio AI Voice download banner, DataStore-backed theme selector, default reading style selector, Simple Large Mode switch, Pro subscription tiers, Play Integrity status, and custom pronunciation dictionary management.
  Key: `SettingsPaywallScreen`, `PronunciationDictionaryEditor`, `PronunciationRuleRow`
- `app/src/main/java/com/example/ui/voices/VoicePackBanner.kt`: Reusable Material 3 one-tap download banner transitioning smoothly between Download & Activate, linear progress + Cancel, Extracting, Error + Retry, and brief "Studio AI Voice Active" confirmation.
  Key: `StudioVoiceDownloadBanner`
- `app/src/main/java/com/example/ui/voices/VoicePackScreen.kt`: Offline voice catalog interface featuring the Studio AI Voice download banner, Kokoro/Kitten voice packs wired to `VoicePackManager`, progress indicators, storage metrics, and deletion controls.
  Key: `VoicePackScreen`, `VoicePackCard`
- `app/src/main/java/com/example/ui/theme/ReaderTheme.kt`: Global app theme provider with 4 color modes (Obsidian, Parchment, Slate, Paper White) and persistence-backed `ThemeState` (`mode`, `isSimpleMode`, `fontScale`, `lineSpacing`, `defaultReadingStyle`).
  Key: `ReaderTheme`, `FolioVoiceTheme`, `AppThemeMode`, `ThemeState`, `LocalAppTheme`
- `app/src/main/java/com/example/ui/theme/Color.kt`: Color definitions for Material 3 light/dark color schemes and app palettes.
  Key: `DarkColorScheme`, `LightColorScheme`, palette tokens
- `app/src/main/java/com/example/ui/theme/Type.kt`: Material 3 typography definitions utilizing system serif and sans-serif type scales.
  Key: `Typography`

### Key Resources & Configuration
- `app/src/main/AndroidManifest.xml`: Manifest declaring edge-to-edge MainActivity (no orientation/resize locks), foreground audio (`mediaPlayback`) and WorkManager (`dataSync`) service types, Camera/Internet/Notification permissions (zero legacy storage permissions), and file/intent filters.
  Key: Permissions (`INTERNET`, `CAMERA`, `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `FOREGROUND_SERVICE_DATA_SYNC`), Services (`PlaybackForegroundService`, `SystemForegroundService`)
- `app/src/main/res/values/strings.xml`: Centralized user-facing strings, accessibility content descriptions, and open-source license notices.
  Key: `app_name` ("Folio Voice"), UI labels, dialog strings, license disclosures
- `app/build.gradle.kts`: Module build configuration specifying dependencies (Media3, Room, PdfBox-Android, ML Kit, sherpa-onnx, Compose), dual ARM ABIs (`arm64-v8a`, `armeabi-v7a`), and 16 KB page-size JNI packaging (`useLegacyPackaging = false`).
  Key: `applicationId` ("com.aistudio.audioreader.kxzmpq"), `minSdk 28`, `compileSdk 36.1`, `targetSdk 36`
- `app/proguard-rules.pro`: R8 keep rules preserving JNI bindings for sherpa-onnx native code, PdfBox-Android/FontBox, and Room runtime/entities/enums/database implementation.
  Key: `-keep class com.k2fsa.sherpa.onnx.**`, `-keep class com.tom_roush.pdfbox.**`, `-keep class com.tom_roush.fontbox.**`, `-keep class androidx.room.**`, `-keep @androidx.room.Entity class com.example.data.**`
- `metadata.json`: AI Studio platform metadata synchronizing application name and description with Android resources.
  Key: `name` ("Folio Voice"), `majorCapabilities`
- `README.md`: Comprehensive project overview, feature summary, architecture breakdown, and open-source license disclosures for the public GitHub repository.
  Key: Features, Architecture, License disclosures
- `.github/workflows/android_ci.yml`: GitHub Actions CI workflow automating Android app compilation and unit testing on every push and pull request.
  Key: `assembleDebug`, `testDebugUnitTest`

### Appendix: Test Files
- `app/src/test/java/com/example/data/ModelDownloadWorkerTest.kt`: Unit tests verifying URL validation, SHA-256 digest verification, and archive extraction safety.
- `app/src/test/java/com/example/engine/audio/AudioDspProcessorTest.kt`: Unit tests verifying 5ms PCM boundary fade attenuation, RMS loudness normalization, and WAV header encoding.
- `app/src/test/java/com/example/engine/text/EpubAndWebExtractorTest.kt`: Unit tests verifying Readability4J web HTML extraction and EPUB chapter zip streaming.
- `app/src/test/java/com/example/engine/text/LanguageAndProsodyRouterTest.kt`: Unit tests verifying chunk length bounding (<160 chars), voice role classification, and Unicode script detection.
- `app/src/test/java/com/example/engine/text/SpokenTextNormalizerTest.kt`: Unit tests verifying number/currency/date expansion, table replacement, and custom pronunciation dictionary overrides.
- `app/src/test/java/com/example/ExampleRobolectricTest.kt`: Robolectric test validating basic Android context, database instantiation, and activity initialization.
- `app/src/test/java/com/example/ExampleUnitTest.kt`: Basic unit test assertion confirming local JVM test execution.
