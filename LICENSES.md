# Folio Voice — Third-Party Licenses & Dataset Attributions

> **Strict Commercial-Safe Audit:** Zero GPL, zero LGPL, zero AGPL, zero CC-BY-NC, zero CC-BY-SA, zero Samanantar, zero Dakshina.

## Core Runtime & Document Libraries
- **ONNX Runtime Android** (`onnxruntime-android:1.32.0`) — MIT License.
- **PdfBox-Android** (`2.0.27.0`) — Apache-2.0 License. (MuPDF/PyMuPDF are NOT used.)
- **AndroidX Media3 (ExoPlayer / MediaSessionService), Room, WorkManager, Compose, CameraX, Core KTX (`1.18.0`), DataStore** — Apache-2.0 License.
- **Kotlinx Coroutines** (`1.10.2`) — Apache-2.0 License.
- **Google ML Kit Text Recognition** — Google APIs Terms of Service.
- **Google Play In-App Review SDK** (`play-review-ktx:2.0.2`) — Google Play Core / Google APIs Terms of Service.
- **RevenueCat Purchases Android SDK** (`11.2.1`) — MIT License.
- **Jsoup / Readability4J** — MIT / Apache-2.0 License.

## First-Party Folio Books Assets (`app/src/main/assets/folio_books/v1/`)
- `prosody_styles.json`, `heteronyms_en.json`, `abbrev_en.json`, `abbrev_hi.json`, `acronyms_caps.json`, `ocr_confusables.json`, `dialogue_verbs.json` — First-party Folio Voice authored rules (`Folio-FirstParty`, Apache-2.0 compatible).
- `names_global_in.tsv`, `hinglish_core.tsv` — First-party hand-curated everyday vocabulary (`Folio-FirstParty`). Zero Samanantar, zero Dakshina, zero scraped datasets.

---

# Folio Voice — Phase 2A Dataset Provenance & Attributions

> **Strict Commercial-Safe Audit:** Zero GPL, zero LGPL, zero AGPL, zero CC-BY-NC, zero CC-BY-SA, zero Samanantar, zero Dakshina.

| Dataset | Pinned Version / Commit | Upstream URL | License | Modified? | Used In |
| :--- | :--- | :--- | :--- | :---: | :--- |
| **hexgrad/misaki** (us_gold, us_silver, gb_gold, gb_silver) | fba1236595f2d2bf21d414ba6e57d25256afada3 | https://github.com/hexgrad/misaki | Apache-2.0 | Yes (converted to Standard IPA NFC, packed to .fdict) | lexicon_en_core.fdict, lexicon_en_gb_delta.fdict, misaki_heteronyms_report.json |
| **CMU Pronouncing Dictionary (CMUdict)** | 74790861f652b15e4ac49015a90074ad62a27690 | https://github.com/cmusphinx/cmudict | BSD-style (Copyright (C) 1993-2015 Carnegie Mellon University) | Yes (ARPAbet -> Standard IPA NFC, gap-fill only) | lexicon_en_core.fdict |
| **Open English WordNet 2026+** (derived from Princeton WordNet) | 2026+ (2026-12-11, SHA-256 28c4e69e6efa1754a4cf38e48520548cdd70a67371dbe82d83f9df0a9b5feae5) | https://github.com/globalwordnet/english-wordnet | CC-BY-4.0 | Yes (extracted single-word proper-noun list) | proper_noun_shield_en.txt.gz |
| **GeoNames (cities15000.zip)** | Direct dump (cities > 15,000 pop.) | https://www.geonames.org/ | CC-BY-4.0 | Yes (extracted city name allow-list) | proper_noun_shield_en.txt.gz |
| **SymSpell Frequency Dictionary** (frequency_dictionary_en_82_765.txt) | master (Google Books Ngram + SCOWL intersection) | https://github.com/wolfgarbe/SymSpell | MIT (code); Google Books Ngram (CC-BY-3.0) + SCOWL (permissive) | Yes (filtered & gzipped) | ocr_freq_en.txt.gz |

## Required In-App Attribution Notices

* **Misaki (Apache-2.0):** Copyright hexgrad. us_gold.json, us_silver.json, gb_gold.json, gb_silver.json adapted to Standard IPA (NFC). (misaki/espeak.py is NOT used.)
* **Open English WordNet 2026+ (CC-BY-4.0):** Credits both the **Open English WordNet team** (https://en-word.net/) and **Princeton WordNet** (https://wordnet.princeton.edu/). Modified: extracted proper-noun shield list.
* **GeoNames (CC-BY-4.0):** Contains information from **GeoNames** (https://www.geonames.org/), licensed under CC-BY-4.0. Modified: extracted city names only. Provided "as is".
* **SymSpell / Frequency Dictionary:** Algorithm by Wolf Garbe (MIT License). Frequency data derived from **Google Books Ngram** (CC-BY-3.0) intersected with **SCOWL** (Spell Checker Oriented Word Lists, Copyright 2000-2011 Kevin Atkinson, permissive license).

## CMUdict Upstream License Text
```text
Copyright (C) 1993-2015 Carnegie Mellon University. All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions
are met:

1. Redistributions of source code must retain the above copyright
   notice, this list of conditions and the following disclaimer.
   The contents of this file are deemed to be source code.

2. Redistributions in binary form must reproduce the above copyright
   notice, this list of conditions and the following disclaimer in
   the documentation and/or other materials provided with the
   distribution.

This work was supported in part by funding from the Defense Advanced
Research Projects Agency, the Office of Naval Research and the National
Science Foundation of the United States of America, and by member
companies of the Carnegie Mellon Sphinx Speech Consortium. We acknowledge
the contributions of many volunteers to the expansion and improvement of
this dictionary.

THIS SOFTWARE IS PROVIDED BY CARNEGIE MELLON UNIVERSITY ``AS IS'' AND
ANY EXPRESSED OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO,
THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR
PURPOSE ARE DISCLAIMED.  IN NO EVENT SHALL CARNEGIE MELLON UNIVERSITY
NOR ITS EMPLOYEES BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```
