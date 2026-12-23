# Folio Voice

**Folio Voice** is a 100% offline, privacy-first AI Audio Reader built for Android in Kotlin and Jetpack Compose. It enables hands-free, high-fidelity narration of PDFs, EPUBs, web articles, and scanned book pages using local ONNX speech engines (Kokoro-82M / KittenTTS) and Android System TTS fallback.

---

## Key Features

- **100% Offline & Privacy-First**: All document processing, text normalization, OCR recognition, and speech synthesis run entirely on-device with zero server tracking or cloud reliance.
- **Advanced Text Normalization**: Preprocesses numbers, decimals, currencies, percentages, dates, and custom pronunciation dictionary rules via Android ICU `MessageFormat` for natural prosody without GPL dependencies.
- **Coordinate-Aware PDF & EPUB Extractor**: Uses PdfBox-Android with running header/footer cropping, 2-column academic layout parsing, and Readability4J HTML clean extraction.
- **ML Kit OCR Support**: On-device optical character recognition supporting Latin and Devanagari scripts for scanning physical book pages.
- **Audio Synthesis Engine**: Multi-backend router supporting ONNX Runtime Android (Kokoro-82M) and Android System TTS with 5ms DSP boundary crossfading (`AudioDspProcessor`) to eliminate audio pops.
- **Material 3 Expressive (M3X) Sanctuary UI**:
  - Floating frosted island controls with spring-scale press physics (`bouncyClickable`).
  - Custom canvas wavy progress scrubber with live audio animation.
  - Active sentence spotlight animation with soft radial ambient aura glow.
  - Moon+ Reader Pro inspired bookshelf view with 3D spine creases, fabric bookmark ribbons, and wooden shelf ledges.
  - Deep reading appearance customization (Obsidian, Parchment, Slate, Paper White palettes, font sizing, and line heights).
- **Sleep Engine & Continuity**: 12-second volume fade-out sleep timer with automatic context rewind, Room persistence, and AndroidX Media3 background media session integration.

---

## Architecture & Tech Stack

- **Language**: 100% Kotlin
- **UI Framework**: Jetpack Compose (Material Design 3 / M3X)
- **Local Persistence**: Room Database (`DocumentEntity`, `AudioBookmarkEntity`, `PronunciationRuleEntity`)
- **Audio Pipeline**: AndroidX Media3 ExoPlayer & MediaSessionService
- **Extraction & OCR**: PdfBox-Android, Readability4J, Jsoup, Google ML Kit Text Recognition
- **Inference**: ONNX Runtime Android (`onnxruntime-android:1.32.0`, MIT License, zero GPL dependencies)

---

## Open-Source Licenses (Zero GPL/AGPL)

- ONNX Runtime — MIT License
- Kokoro-82M — Apache-2.0
- PdfBox-Android 2.0.27.0 — Apache-2.0
- AndroidX Media3, Room, CameraX, WorkManager — Apache-2.0
- Readability4J & Apache Commons Compress — Apache-2.0
- Jsoup — MIT License
- Google ML Kit Text Recognition — Google APIs Terms
