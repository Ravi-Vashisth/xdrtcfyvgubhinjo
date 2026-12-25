package com.example.ui.reader

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.FileProvider
import com.example.R
import com.example.ui.theme.AppThemeMode
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object QuoteCardSharer {

  internal const val QUOTE_CARD_FILENAME = "folio_quote_card.png"
  private const val CARD_WIDTH_PX = 960
  private const val MAX_QUOTE_CHARS = 280

  internal fun formatQuoteForTextShare(bookTitle: String, quoteText: String): String {
    val safeTitle = bookTitle.trim().ifEmpty { "Folio Voice" }
    val safeQuote = quoteText.trim()
    return "\"$safeQuote\"\n\n— $safeTitle\nListened offline on Folio Voice"
  }

  internal fun truncateQuoteForCard(quoteText: String): String {
    val cleaned = quoteText.trim().replace(Regex("""\s+"""), " ")
    if (cleaned.length <= MAX_QUOTE_CHARS) return cleaned
    val cut = cleaned.lastIndexOf(' ', MAX_QUOTE_CHARS - 1).takeIf { it >= MAX_QUOTE_CHARS / 2 }
      ?: (MAX_QUOTE_CHARS - 1)
    return cleaned.substring(0, cut).trimEnd() + "…"
  }

  internal fun renderQuoteCardBitmap(
    bookTitle: String,
    quoteText: String,
    themeMode: AppThemeMode,
    footerText: String = "Listened offline on Folio Voice",
  ): Bitmap {
    val bgColor = themeMode.backgroundColor.toArgb()
    val surfaceColor = themeMode.surfaceColor.toArgb()
    val textColor = themeMode.textColor.toArgb()
    val accentColor = themeMode.accentColor.toArgb()

    val outerPad = 56f
    val innerPad = 56f
    val contentWidth = (CARD_WIDTH_PX - 2f * (outerPad + innerPad)).toInt().coerceAtLeast(240)

    val safeTitle = bookTitle.trim().ifEmpty { "Folio Voice" }
    val safeQuote = truncateQuoteForCard(quoteText)

    val titlePaint =
      TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentColor
        textSize = 32f
        typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
      }
    val titleLayout =
      StaticLayout.Builder.obtain(safeTitle, 0, safeTitle.length, titlePaint, contentWidth)
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setMaxLines(2)
        .setEllipsize(TextUtils.TruncateAt.END)
        .setLineSpacing(0f, 1.15f)
        .build()

    val quotePaint =
      TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        textSize = 42f
        typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
      }
    val quoteLayout =
      StaticLayout.Builder.obtain(safeQuote, 0, safeQuote.length, quotePaint, contentWidth)
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setLineSpacing(0f, 1.32f)
        .build()

    val footerPaint =
      TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = withAlpha(textColor, 165)
        textSize = 26f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      }

    val quoteMarkHeight = 52f
    val headerGap = 24f
    val bodyTopGap = 28f
    val footerTopGap = 44f
    val footerHeight = 40f

    val cardInnerHeight =
      innerPad +
        quoteMarkHeight +
        titleLayout.height +
        headerGap +
        quoteLayout.height +
        bodyTopGap +
        footerTopGap +
        footerHeight +
        innerPad
    val totalHeight = (cardInnerHeight + 2f * outerPad).toInt().coerceIn(540, 1080)

    val bitmap = Bitmap.createBitmap(CARD_WIDTH_PX, totalHeight, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(bgColor)

    val cardRect = RectF(outerPad, outerPad, CARD_WIDTH_PX - outerPad, totalHeight - outerPad)
    val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = surfaceColor }
    canvas.drawRoundRect(cardRect, 36f, 36f, cardPaint)

    val borderPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = withAlpha(accentColor, 85)
        style = Paint.Style.STROKE
        strokeWidth = 3f
      }
    canvas.drawRoundRect(cardRect, 36f, 36f, borderPaint)

    val contentLeft = outerPad + innerPad
    var y = outerPad + innerPad

    val quoteMarkPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = withAlpha(accentColor, 180)
        textSize = 64f
        typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
      }
    canvas.drawText("“", contentLeft, y + 46f, quoteMarkPaint)
    y += quoteMarkHeight

    canvas.save()
    canvas.translate(contentLeft, y)
    titleLayout.draw(canvas)
    canvas.restore()
    y += titleLayout.height + headerGap

    val accentBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = withAlpha(accentColor, 140) }
    canvas.drawRoundRect(RectF(contentLeft, y, contentLeft + 6f, y + quoteLayout.height), 3f, 3f, accentBarPaint)

    canvas.save()
    canvas.translate(contentLeft + 22f, y)
    val indentedQuoteLayout =
      StaticLayout.Builder.obtain(
        safeQuote,
        0,
        safeQuote.length,
        quotePaint,
        (contentWidth - 22).coerceAtLeast(180),
      )
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setLineSpacing(0f, 1.32f)
        .build()
    indentedQuoteLayout.draw(canvas)
    canvas.restore()

    val dividerY = totalHeight - outerPad - innerPad - footerHeight - 16f
    val dividerPaint =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = withAlpha(textColor, 40)
        strokeWidth = 2f
      }
    canvas.drawLine(contentLeft, dividerY, CARD_WIDTH_PX - outerPad - innerPad, dividerY, dividerPaint)

    val dotY = dividerY + 34f
    val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentColor }
    canvas.drawCircle(contentLeft + 6f, dotY - 8f, 6f, dotPaint)
    canvas.drawText(footerText, contentLeft + 22f, dotY, footerPaint)

    return bitmap
  }

  internal fun saveQuoteCardPng(
    context: Context,
    bookTitle: String,
    quoteText: String,
    themeMode: AppThemeMode,
  ): File? {
    val footer = runCatching { context.getString(R.string.quote_card_footer) }
      .getOrDefault("Listened offline on Folio Voice")
    val bitmap = renderQuoteCardBitmap(bookTitle, quoteText, themeMode, footer)
    val outFile = File(context.cacheDir, QUOTE_CARD_FILENAME)
    return try {
      FileOutputStream(outFile).use { stream ->
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) return null
      }
      outFile.takeIf { it.isFile && it.length() > 0L }
    } catch (_: Throwable) {
      null
    } finally {
      bitmap.recycle()
    }
  }

  internal fun resolveFileProviderAuthority(context: Context): String? =
    runCatching {
      val pm = context.packageManager
      val info =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
          pm.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_PROVIDERS.toLong()),
          )
        } else {
          @Suppress("DEPRECATION")
          pm.getPackageInfo(context.packageName, PackageManager.GET_PROVIDERS)
        }
      info.providers
        ?.firstOrNull { it.name == FileProvider::class.java.name }
        ?.authority
        ?.takeIf { it.isNotBlank() }
    }.getOrNull()

  internal fun buildShareIntent(
    context: Context,
    bookTitle: String,
    quoteText: String,
    themeMode: AppThemeMode,
  ): Intent {
    val safeTitle = bookTitle.trim().ifEmpty { "Folio Voice" }
    val formattedText = formatQuoteForTextShare(safeTitle, quoteText)
    val cardFile = saveQuoteCardPng(context, safeTitle, quoteText, themeMode)
    val authority = resolveFileProviderAuthority(context)
    val contentUri =
      if (cardFile != null && authority != null) {
        runCatching { FileProvider.getUriForFile(context, authority, cardFile) }.getOrNull()
      } else {
        null
      }

    return if (contentUri != null) {
      Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        putExtra(Intent.EXTRA_STREAM, contentUri)
        putExtra(Intent.EXTRA_SUBJECT, safeTitle)
        putExtra(Intent.EXTRA_TEXT, formattedText)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      }
    } else {
      cardFile?.delete()
      Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, safeTitle)
        putExtra(Intent.EXTRA_TEXT, formattedText)
      }
    }
  }

  suspend fun shareQuote(
    context: Context,
    bookTitle: String,
    quoteText: String,
    themeMode: AppThemeMode,
  ) {
    if (quoteText.isBlank()) return
    val sendIntent =
      withContext(Dispatchers.IO) {
        buildShareIntent(context, bookTitle, quoteText, themeMode)
      }
    val title = runCatching { context.getString(R.string.share_quote) }.getOrDefault("Share quote")
    val chooser =
      Intent.createChooser(sendIntent, title).apply {
        if (context !is Activity) {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      }
    withContext(Dispatchers.Main) {
      runCatching { context.startActivity(chooser) }
    }
  }

  fun sharePlainTextQuote(
    context: Context,
    bookTitle: String,
    quoteText: String,
  ) {
    if (quoteText.isBlank()) return
    val safeTitle = bookTitle.trim().ifEmpty { "Folio Voice" }
    val sendIntent =
      Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, safeTitle)
        putExtra(Intent.EXTRA_TEXT, formatQuoteForTextShare(safeTitle, quoteText))
      }
    val title = runCatching { context.getString(R.string.share_quote) }.getOrDefault("Share quote")
    val chooser =
      Intent.createChooser(sendIntent, title).apply {
        if (context !is Activity) {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
      }
    runCatching { context.startActivity(chooser) }
  }

  private fun withAlpha(argb: Int, alpha: Int): Int =
    (argb and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)
}
