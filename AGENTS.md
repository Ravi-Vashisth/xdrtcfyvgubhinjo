# AGENTS.md - Repository Guidelines for AI Engineers

## MANDATORY CODEBASE ROUTING RULES (EVERY TURN)
On EVERY future turn, the AI agent MUST strictly adhere to the following workflow:
1. **Read `CODEBASE_MAP.md` First:**
   - Always call `view_file` on `/CODEBASE_MAP.md` at the start of a turn instead of listing directories or executing broad repository searches (`grep` / `find`).
2. **Open Only Identified Target Files:**
   - Open and read only the specific source or resource files identified from `CODEBASE_MAP.md` that are relevant to the requested task before editing.
3. **Keep `CODEBASE_MAP.md` Updated:**
   - At the end of any turn where main source files, responsibilities, or public symbols were added, removed, or modified, the AI MUST update `CODEBASE_MAP.md` to reflect the changes.

---

## Core Engineering Principles ("Ponytail" Mode)
- **Minimum Necessary Code:** The best code is the code never written. Solve problems with the minimum necessary code without sacrificing security, resource cleanup, or error handling.
- **Decision Ladder:**
  1. *YAGNI:* Omit speculative abstractions, unused interfaces, unnecessary DTOs, factories, and generic wrappers.
  2. *Codebase Reuse:* Reuse existing state holders, models, and extensions.
  3. *Standard Library First:* Prefer Kotlin stdlib and Android SDK built-ins over 3rd-party dependencies.
  4. *Native Platform Feature First:* Use native Android APIs (ExoPlayer/Media3, CameraX, PdfRenderer, MediaSessionService) directly.
  5. *Already Installed Dependency:* Use already declared libraries (PdfBox-Android, ML Kit, onnxruntime-android, Room). Never add a library for a simple job.
  6. *Minimal Complete Implementation:* Write clear, idiomatic, single-responsibility code. Never write "TODO" or placeholder code.
- **Mandatory Turn Summary:** Always conclude every response with 1–2 bullet points stating:
  - What was intentionally omitted/simplified (YAGNI).
  - Any hardware/thermal/memory boundaries the caller must know.

---

## Technical & Legal Constraints
- **Platform:** Android 9.0+ (`minSdk = 28`, `compileSdk = 36.1`, `targetSdk = 36`). Pure Kotlin + Jetpack Compose (Material Design 3 / M3X). Edge-to-edge UI.
- **License Safety:** ZERO GPL/AGPL code. Only Apache-2.0, MIT, and Google Play compliant libraries.
  - ONNX Runtime Android (`onnxruntime-android:1.32.0`, MIT License, zero GPL dependencies).
  - PdfBox-Android 2.0.27.0 (Apache-2.0). MuPDF/PyMuPDF strictly prohibited.
  - No CC-BY-NC weights (Meta MMS is forbidden). Kokoro-82M int8 only (KittenTTS not shipped).
  - Unused `play:integrity` dependency and `google-services` plugin removed.
- **TTS Normalization:** Pure-Kotlin G2P drops raw digits/symbols. Text MUST be preprocessed using `SpokenTextNormalizer` before feeding synthesis.
- **Hardware & Memory Budget:** Target 2GB–4GB RAM budget phones through flagships. Max 1 ONNX model in RAM at any time. Clean up native ORT resources explicitly. Keep thermal limits safe (RAM-tiered `intraOpNumThreads = 1..3`).
- **Audio Pipeline:** AndroidX Media3 (ExoPlayer + MediaSessionService) with rolling 3-sentence queue and 5ms PCM boundary fade via `AudioDspProcessor`.
- **State Architecture:** Unidirectional Data Flow (`StateFlow` + `collectAsStateWithLifecycle`).
