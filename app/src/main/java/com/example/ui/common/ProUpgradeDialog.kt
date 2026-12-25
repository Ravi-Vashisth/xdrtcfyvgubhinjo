package com.example.ui.common

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.security.ProFeature

/**
 * Friendly, honest one-tap prompt shown when a Free user taps a Pro-gated control.
 * Never deletes user data and never blocks core offline reading/listening.
 */
@Composable
fun ProUpgradeDialog(
  feature: ProFeature,
  onOpenPaywall: () -> Unit,
  onDismiss: () -> Unit,
  secondaryActionLabel: String? = null,
  onSecondaryAction: (() -> Unit)? = null,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = {
      Text(
        text = stringResource(R.string.pro_upgrade_dialog_title, feature.label),
        style = MaterialTheme.typography.titleLarge,
      )
    },
    text = {
      Text(
        text = feature.benefitSummary,
        style = MaterialTheme.typography.bodyMedium,
      )
    },
    confirmButton = {
      Button(
        onClick = {
          onDismiss()
          onOpenPaywall()
        },
        modifier = Modifier.heightIn(min = 48.dp).testTag("pro_upgrade_confirm_button"),
      ) {
        Text(text = stringResource(R.string.pro_upgrade_dialog_cta))
      }
    },
    dismissButton = {
      if (secondaryActionLabel != null && onSecondaryAction != null) {
        TextButton(
          onClick = {
            onDismiss()
            onSecondaryAction()
          },
          modifier = Modifier.heightIn(min = 48.dp).testTag("pro_upgrade_secondary_button"),
        ) {
          Text(text = secondaryActionLabel)
        }
      } else {
        TextButton(
          onClick = onDismiss,
          modifier = Modifier.heightIn(min = 48.dp).testTag("pro_upgrade_dismiss_button"),
        ) {
          Text(text = stringResource(R.string.pro_upgrade_dialog_dismiss))
        }
      }
    },
  )
}
