# Codebase Map: Folio Voice (Offline AI Audio Reader)

### App Core & Lifecycle
- `app/src/main/java/com/example/MainActivity.kt`: Single-activity Compose host managing edge-to-edge insets, deep-link intent ingestion (PDF/Web), and screen navigation.
  Key: `MainActivity`, `IncomingSource`, `AppScreen`, `FolioVoiceApp`
- `app/src/main/java/com/example/ReaderApplication.kt`: Application entry point initializing lazy singletons (Room DB, VoicePackManager, Billing/Integrity) safely off the main thread.
  Key: `ReaderApplication` (`database`, `billingManager`, `voicePackManager`)

### Data Layer
- `app/src/main/java/com/example/data/AppDatabase.kt`: Room database definition, schema entities, type converters, and DAOs for documents, audio bookmarks, and pronunciation rules.
  Key: `AppDatabase`, `DocumentEntity`, `AudioBookmarkEntity`, `PronunciationRuleEntity`, `DocumentDao`, `AudioBookmarkDao`, `PronunciationRuleDao`
- `app/src/main/java/com/example/data/LibraryRepository.kt`: Single repository abstraction exposing reactive flows and suspend operations over Room DAOs.
  Key: `LibraryRepository` (`allDocuments`, `allPronunciationRules`, `observeBookmarks`, `upsertDocument`, `updateProgress`)
- `app/src/main/java/com/example/data/ModelDownloadWorker.kt`: WorkManager CoroutineWorker downloading the Kokoro-82M release zip (`appengine.zip`, 32 KB streaming, redirect handling, Zip-Slip flattening, `model.int8.onnx` normalization, atomic swap to `filesDir/kokoro/`) plus SHA-256-verified modular voice packs into `filesDir/voices/`.
  Key: `ModelDownloadWorker`, `KOKORO_PACK_URL`, `isKokoroInstalled()`, `enqueueKokoroDownload()`, `extractKokoroZipFlattened()`, `atomicReplaceDir()`
- `app/src/main/java/com/example/data/VoicePackManager.kt`: Shared single-tap Kokoro-82M manager exposing `StateFlow<VoicePackState>`, activation notice state, disk validation (`model.onnx`, `voices.bin`, `tokens.txt`, optional `lexicon-us-en.txt`/`lexicon.txt`), and `TtsEngineConfig` resolution.
  Key: `VoicePackManager`, `VoicePackState` (`NotInstalled`, `Downloading`, `Extracting`, `Ready`, `Error`), `startDownload()`, `cancelDownload()`, `buildKokoroConfig()`

### Audio & Engine Layer
- `app/src/main/java/com/example/engine/audio/AudioDspProcessor.kt`: Allocation-efficient, in-place 16-bit PCM digital signal processing for boundary crossfading, loudness normalization, and WAV encoding.
  Key: `AudioDspProcessor` (`applyBoundaryFade()`, `normalizeLoudness()`, `wrapPcmInWavHeader()`, `generateSynthesizedToneWav()`)
- `app/src/main/java/com/example/engine/audio/AudioSynthesisQueue.kt`: Producer-consumer rolling TTS buffer pre-synthesizing up to 3 chunks ahead into cache, evicting played chunks, and supporting click-free hot-swap via `invalidateAheadFromNext()`.
  Key: `AudioSynthesisQueue`, `QueueState` (`Buffering`, `Ready`, `Error`), `playSentence()`, `invalidateAheadFromNext()`
- `app/src/main/java/com/example/engine/audio/PlaybackForegroundService.kt`: AndroidX Media3 MediaSessionService managing ExoPlayer lifecycle, lockscreen media notifications, and sleep timer with 12s fade-out.
  Key: `PlaybackForegroundService`, `SleepCompletionEvent`, `LocalBinder`, `startSleepTimer()`, `cancelSleepTimer()`
- `app/src/main/java/com/example/engine/audio/SherpaTtsWrapper.kt`: Thread-safe JNI wrapper around sherpa-onnx v2.0+ OfflineTts enforcing single-model RAM budget and deterministic C++ pointer cleanup.
  Key: `SherpaTtsWrapper`, `TtsModelType`, `TtsEngineConfig`, `initialize()`, `synthesize()`, `release()`
- `app/src/main/java/com/example/engine/audio/TtsEngineManager.kt`: Automatic dual-engine TTS coordinator observing `VoicePackManager.state`, starting with Android native `TextToSpeech` fallback, initializing Kokoro-82M (`numThreads = 3`, `provider = "cpu"`) immediately upon `Ready`, and hot-swapping queued sentences seamlessly.
  Key: `TtsEngineManager`, `ActiveTtsEngine` (`SYSTEM_TTS`, `LOADING_KOKORO`, `KOKORO_AI`), `close()`
- `app/src/main/java/com/example/engine/audio/VoiceEngineRouter.kt`: Intelligent audio router delegating synthesis to initialized sherpa-onnx ONNX models or falling back to Android system TextToSpeech with 5ms boundary fades.
  Key: `VoiceEngineRouter`, `synthesizeChunk()`, `generateFallbackSentenceWav()`, `close()`

### Text & Document Extraction Layer
- `app/src/main/java/com/example/engine/text/EpubAndWebExtractor.kt`: Clean prose extractor for web articles via Readability4J/Jsoup and EPUB archives via streaming ZipFile chapter parsing.
  Key: `EpubAndWebExtractor` (`parseWebUrl()`, `parseEpub()`)
- `app/src/main/java/com/example/engine/text/LanguageAndProsodyRouter.kt`: Splits normalized document prose into <160 char TTS speech chunks with role tagging (Heading/Dialogue/Narration) and script detection.
  Key: `LanguageAndProsodyRouter`, `SpeechChunk`, `VoiceRole`, `ScriptType`, `route()`, `detectScript()`
- `app/src/main/java/com/example/engine/text/OcrPageExtractor.kt`: On-device ML Kit OCR extractor converting bitmap images of printed book pages into ordered text blocks supporting Latin and Devanagari.
  Key: `OcrPageExtractor` (`extractTextFromBitmap()`, `close()`)
- `app/src/main/java/com/example/engine/text/PdfCleanExtractor.kt`: Memory-bounded, coordinate-aware PDF extractor using PdfBox-Android with running header/footer cropping and 2-column layout detection.
  Key: `PdfCleanExtractor`, `ExtractedPdfPage`, `init()`, `extractPages()`, `extractFullDocumentCleanText()`
- `app/src/main/java/com/example/engine/text/SpokenTextNormalizer.kt`: Pure-Kotlin normalizer using Android's `android.icu.text.MessageFormat` spellout rules (ICU RuleBasedNumberFormat backend) to expand numbers, ordinals, decimals, dates, currencies (`₹`, `$`, `€`, `£`), percentages, abbreviations, and tables while stripping citations and URLs.
  Key: `SpokenTextNormalizer` (`normalize()`)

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
- `app/src/main/java/com/example/ui/reader/ReaderPlayerScreen.kt`: ADHD focus reading sanctuary featuring one-tap Studio AI Voice download banner, live TTS engine subtitle badge, active sentence spotlight, floating pill playback controls, wavy sound indicator, and Aa appearance sheet.
  Key: `ReaderPlayerScreen`, `ReaderPlayerContent`, `AudioWaveIndicator`, `ReadingAppearanceSheet`, `SleepTimerSheet`, `BottomPlayerBar`, `SentenceRow`
- `app/src/main/java/com/example/ui/reader/ReaderPlayerViewModel.kt`: Media controller bridge powered by `TtsEngineManager`, syncing active playback progress to Room, surfacing `activeEngine`, driving sleep timer fades, and managing TTS queue seek commands.
  Key: `ReaderPlayerViewModel`, `ReaderUiState`, `voicePackManager`, `onPlayPauseClicked()`, `onSentenceClicked()`, `onSpeedChange()`, `onSetSleepTimer()`
- `app/src/main/java/com/example/ui/settings/SettingsPaywallScreen.kt`: Settings screen displaying Studio AI Voice download banner, theme selector, Pro subscription tiers, Play Integrity status, and custom pronunciation dictionary management.
  Key: `SettingsPaywallScreen`, `PronunciationDictionaryEditor`, `PronunciationRuleRow`
- `app/src/main/java/com/example/ui/voices/VoicePackBanner.kt`: Reusable Material 3 one-tap download banner transitioning smoothly between Download & Activate, linear progress + Cancel, Extracting, Error + Retry, and brief "Studio AI Voice Active" confirmation.
  Key: `StudioVoiceDownloadBanner`
- `app/src/main/java/com/example/ui/voices/VoicePackScreen.kt`: Offline voice catalog interface featuring the Studio AI Voice download banner, Kokoro/Kitten voice packs wired to `VoicePackManager`, progress indicators, storage metrics, and deletion controls.
  Key: `VoicePackScreen`, `VoicePackCard`
- `app/src/main/java/com/example/ui/theme/ReaderTheme.kt`: Global app theme provider with 4 color modes (Obsidian, Parchment, Slate, Paper White) and CompositionLocal theme state.
  Key: `ReaderTheme`, `AppThemeMode`, `ThemeState`, `LocalAppTheme`, `LocalThemeState`
- `app/src/main/java/com/example/ui/theme/Color.kt`: Color definitions for Material 3 light/dark color schemes and app palettes.
  Key: `DarkColorScheme`, `LightColorScheme`, palette tokens
- `app/src/main/java/com/example/ui/theme/Type.kt`: Material 3 typography definitions utilizing system serif and sans-serif type scales.
  Key: `Typography`

### Key Resources & Configuration
- `app/src/main/AndroidManifest.xml`: Manifest declaring edge-to-edge MainActivity, foreground audio (`mediaPlayback`) and WorkManager (`dataSync`) service types, Camera/Internet/Notification permissions, and file/intent filters.
  Key: Permissions (`INTERNET`, `CAMERA`, `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `FOREGROUND_SERVICE_DATA_SYNC`), Services (`PlaybackForegroundService`, `SystemForegroundService`)
- `app/src/main/res/values/strings.xml`: Centralized user-facing strings, accessibility content descriptions, and open-source license notices.
  Key: `app_name` ("Folio Voice"), UI labels, dialog strings, license disclosures
- `app/build.gradle.kts`: Module build configuration specifying dependencies (Media3, Room, PdfBox-Android, ML Kit, sherpa-onnx, Compose) and build features.
  Key: `applicationId` ("com.aistudio.folioreader.vxznkm"), `minSdk 26`, `targetSdk 35`
- `app/proguard-rules.pro`: R8 keep rules preserving JNI bindings for sherpa-onnx native code, PdfBox-Android, and Room reflection.
  Key: `-keep class com.k2fsa.sherpa.onnx.**`, `-keep class com.tom_roush.pdfbox.**`, `-keep class androidx.room.**`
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
