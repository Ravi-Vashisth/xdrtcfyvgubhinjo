package com.example.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R

private data class LicenseAttributionItem(
  val title: String,
  val licenseBadge: String,
  val notice: String,
)

private val RUNTIME_LICENSES =
  listOf(
    LicenseAttributionItem(
      title = "ONNX Runtime Android",
      licenseBadge = "MIT",
      notice = "onnxruntime-android 1.32.0. MIT License.",
    ),
    LicenseAttributionItem(
      title = "PDFBox-Android",
      licenseBadge = "Apache-2.0",
      notice = "PDFBox-Android 2.0.27.0. Apache License 2.0. (MuPDF/PyMuPDF are NOT used.)",
    ),
    LicenseAttributionItem(
      title = "AndroidX Media3 & Jetpack",
      licenseBadge = "Apache-2.0",
      notice = "ExoPlayer, MediaSessionService, Room, WorkManager, Compose, CameraX, and DataStore. Apache License 2.0.",
    ),
    LicenseAttributionItem(
      title = "jsoup",
      licenseBadge = "MIT",
      notice = "HTML parsing library. MIT License.",
    ),
    LicenseAttributionItem(
      title = "Readability4J",
      licenseBadge = "Apache-2.0",
      notice = "Web article extraction library. Apache License 2.0.",
    ),
    LicenseAttributionItem(
      title = "RevenueCat Purchases Android SDK",
      licenseBadge = "MIT",
      notice = "In-app purchase entitlement management. MIT License.",
    ),
    LicenseAttributionItem(
      title = "AndroidX Core KTX",
      licenseBadge = "Apache-2.0",
      notice = "androidx.core:core-ktx 1.18.0. Apache License 2.0.",
    ),
    LicenseAttributionItem(
      title = "Kotlinx Coroutines",
      licenseBadge = "Apache-2.0",
      notice = "kotlinx-coroutines-core & kotlinx-coroutines-android 1.10.2. Apache License 2.0.",
    ),
    LicenseAttributionItem(
      title = "Google ML Kit Text Recognition",
      licenseBadge = "Google Terms",
      notice = "Bundled offline OCR governed by Google APIs Terms of Service.",
    ),
    LicenseAttributionItem(
      title = "Google Play In-App Review SDK",
      licenseBadge = "Google Terms",
      notice = "com.google.android.play:review-ktx 2.0.2 governed by Google Play Core / Google APIs Terms of Service.",
    ),
  )

private val DATASET_LICENSES =
  listOf(
    LicenseAttributionItem(
      title = "Kokoro-82M",
      licenseBadge = "Apache-2.0",
      notice = "Offline neural TTS model weights and token configuration. Apache License 2.0.",
    ),
    LicenseAttributionItem(
      title = "hexgrad/misaki",
      licenseBadge = "Apache-2.0",
      notice = "Copyright hexgrad. us_gold, us_silver, gb_gold, and gb_silver adapted to Standard IPA (NFC). misaki/espeak.py is NOT used.",
    ),
    LicenseAttributionItem(
      title = "CMU Pronouncing Dictionary (CMUdict)",
      licenseBadge = "BSD-style",
      notice =
        "Copyright (C) 1993-2015 Carnegie Mellon University. All rights reserved. " +
          "Redistribution and use in source and binary forms, with or without modification, " +
          "are permitted provided that the copyright notice, conditions, and disclaimer are retained. " +
          "ARPAbet entries converted to Standard IPA (NFC) for gap-fill only. " +
          "Provided \"as is\" without warranty; Carnegie Mellon University is not liable for any damages.",
    ),
    LicenseAttributionItem(
      title = "Open English WordNet 2026+ & Princeton WordNet",
      licenseBadge = "CC-BY-4.0",
      notice =
        "Credits both the Open English WordNet team (en-word.net) and Princeton WordNet (wordnet.princeton.edu). " +
          "Modified: extracted single-word proper-noun shield list.",
    ),
    LicenseAttributionItem(
      title = "GeoNames",
      licenseBadge = "CC-BY-4.0",
      notice =
        "Contains information from GeoNames (geonames.org), cities15000.zip, licensed under CC-BY-4.0. " +
          "Modified: extracted city name allow-list only. Provided \"as is\".",
    ),
    LicenseAttributionItem(
      title = "SymSpell Frequency Dictionary",
      licenseBadge = "MIT / CC-BY-3.0",
      notice =
        "Algorithm by Wolf Garbe (MIT License). Frequency data derived from Google Books Ngram (CC-BY-3.0) " +
          "intersected with SCOWL (Spell Checker Oriented Word Lists, Copyright 2000-2011 Kevin Atkinson, permissive license). " +
          "Filtered and gzipped for offline OCR repair.",
    ),
    LicenseAttributionItem(
      title = "Folio Books Asset Pack",
      licenseBadge = "Folio-FirstParty",
      notice =
        "First-party Folio Voice rule books and curated tables (prosody_styles.json, " +
          "heteronyms_en.json, abbrev_en.json, abbrev_hi.json, acronyms_caps.json, ocr_confusables.json, " +
          "dialogue_verbs.json, names_global_in.tsv, hinglish_core.tsv). Zero Samanantar, zero Dakshina.",
    ),
  )

private const val CMUDICT_BSD_FULL =
  "Copyright (C) 1993-2015 Carnegie Mellon University. All rights reserved.\n\n" +
    "Redistribution and use in source and binary forms, with or without modification, are permitted provided that the following conditions are met:\n\n" +
    "1. Redistributions of source code must retain the above copyright notice, this list of conditions and the following disclaimer. The contents of this file are deemed to be source code.\n\n" +
    "2. Redistributions in binary form must reproduce the above copyright notice, this list of conditions and the following disclaimer in the documentation and/or other materials provided with the distribution.\n\n" +
    "This work was supported in part by funding from the Defense Advanced Research Projects Agency, the Office of Naval Research and the National Science Foundation of the United States of America, and by member companies of the Carnegie Mellon Sphinx Speech Consortium. We acknowledge the contributions of many volunteers to the expansion and improvement of this dictionary.\n\n" +
    "THIS SOFTWARE IS PROVIDED BY CARNEGIE MELLON UNIVERSITY ``AS IS'' AND ANY EXPRESSED OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL CARNEGIE MELLON UNIVERSITY NOR ITS EMPLOYEES BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE."

@Composable
internal fun OpenSourceLicensesDialog(
  onDismiss: () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = {
      Text(
        text = stringResource(R.string.about_licenses_title),
        modifier = Modifier.semantics { heading() },
      )
    },
    text = {
      LazyColumn(
        modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        item(key = "intro") {
          Text(
            text = stringResource(R.string.about_licenses_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
          )
          Spacer(modifier = Modifier.height(6.dp))
          Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            shape = MaterialTheme.shapes.small,
          ) {
            Text(
              text = stringResource(R.string.licenses_audit_note),
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.onSecondaryContainer,
              modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            )
          }
        }

        item(key = "header_datasets") {
          HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
          Text(
            text = stringResource(R.string.licenses_section_datasets),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { heading() },
          )
        }

        items(DATASET_LICENSES, key = { "ds_${it.title}" }) { item ->
          LicenseCardRow(item)
        }

        item(key = "cmudict_full") {
          Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            shape = MaterialTheme.shapes.small,
          ) {
            Text(
              text = CMUDICT_BSD_FULL,
              style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(10.dp),
            )
          }
        }

        item(key = "header_runtime") {
          HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
          Text(
            text = stringResource(R.string.licenses_section_runtime),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.semantics { heading() },
          )
        }

        items(RUNTIME_LICENSES, key = { "rt_${it.title}" }) { item ->
          LicenseCardRow(item)
        }
      }
    },
    confirmButton = {
      TextButton(
        onClick = onDismiss,
        modifier = Modifier.heightIn(min = 48.dp).testTag("close_licenses_dialog_button"),
      ) {
        Text(text = stringResource(R.string.dialog_close))
      }
    },
  )
}

@Composable
private fun LicenseCardRow(item: LicenseAttributionItem) {
  Surface(
    color = MaterialTheme.colorScheme.surfaceContainerLow,
    shape = MaterialTheme.shapes.medium,
    modifier = Modifier.fillMaxWidth(),
  ) {
    Column(
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = item.title,
          style = MaterialTheme.typography.bodyMedium,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colorScheme.onSurface,
          modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        Surface(
          color = MaterialTheme.colorScheme.primaryContainer,
          shape = MaterialTheme.shapes.extraSmall,
        ) {
          Text(
            text = item.licenseBadge,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
          )
        }
      }
      Text(
        text = item.notice,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}
