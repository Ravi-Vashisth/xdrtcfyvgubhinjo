package com.example.ui.stats

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.EmojiEvents
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.DocumentSummary
import com.example.data.ReaderPreferences
import com.example.data.ReaderPrefs
import com.example.ui.library.LibraryViewModel
import com.example.ui.theme.FolioVoiceTheme
import com.example.ui.theme.LocalAppTheme
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Immutable
data class DailyListeningBar(
  val date: LocalDate,
  val weekdayLabel: String,
  val seconds: Int,
  val isToday: Boolean,
)

@Immutable
data class MostListenedBook(
  val document: DocumentSummary,
  val progressFraction: Float,
  val estimatedListenedMinutes: Int,
)

@Immutable
data class ReadingStatsSummary(
  val todaySeconds: Int,
  val todayMinutes: Int,
  val dailyGoalMinutes: Int,
  val goalProgressFraction: Float,
  val goalPercent: Int,
  val isGoalReached: Boolean,
  val currentStreakDays: Int,
  val bestStreakDays: Int,
  val last7Days: List<DailyListeningBar>,
  val weeklyTotalSeconds: Int,
  val totalListeningSeconds: Long,
  val completedBooksCount: Int,
  val wordsHeard: Long,
  val averageSpeed: Float,
  val mostListenedBooks: List<MostListenedBook>,
)

object ReadingStatsCalculator {
  private const val COMPLETED_THRESHOLD_FRACTION = 0.95f
  private val whitespaceRegex = Regex("\\s+")

  fun buildSummary(
    prefs: ReaderPrefs,
    documents: List<DocumentSummary>,
    today: LocalDate = LocalDate.now(),
  ): ReadingStatsSummary {
    val todayEpoch = today.toEpochDay()
    val todayKey = ReaderPreferences.formatDateKey(today)
    val historySecondsToday = prefs.dailyListeningHistory[todayKey] ?: 0
    val (resolvedTodaySec, _) = ReaderPreferences.resolveTodayStreak(prefs, todayEpochDay = todayEpoch)
    val todaySeconds = maxOf(historySecondsToday, resolvedTodaySec)
    val todayMinutes = todaySeconds / 60

    val goalMinutes = prefs.dailyGoalMinutes.coerceIn(15, 60)
    val goalFraction = ReaderPreferences.computeGoalProgressFraction(todaySeconds, goalMinutes)
    val goalPercent =
      if (goalMinutes > 0 && todaySeconds > 0) {
        ((todaySeconds.toFloat() / (goalMinutes * 60f)) * 100f).roundToInt().coerceAtLeast(1)
      } else {
        0
      }

    val streaks =
      ReaderPreferences.calculateStreaks(
        history = prefs.dailyListeningHistory,
        today = today,
        storedStreakDays = prefs.streakDays,
        storedLastActiveEpochDay = prefs.lastActiveEpochDay,
        storedBestStreakDays = prefs.bestStreakDays,
      )

    val last7Days =
      (6 downTo 0).map { daysAgo ->
        val date = today.minusDays(daysAgo.toLong())
        val key = ReaderPreferences.formatDateKey(date)
        val rawSec = prefs.dailyListeningHistory[key] ?: 0
        val seconds = if (daysAgo == 0) maxOf(rawSec, todaySeconds) else rawSec
        DailyListeningBar(
          date = date,
          weekdayLabel = shortWeekdayLetter(date.dayOfWeek),
          seconds = seconds.coerceAtLeast(0),
          isToday = daysAgo == 0,
        )
      }
    val weeklyTotalSeconds = last7Days.sumOf { it.seconds }

    val totalListeningSeconds = maxOf(prefs.totalListeningSeconds, todaySeconds.toLong())
    val completedBooksCount =
      documents.count { doc -> computeBookProgress(doc) >= COMPLETED_THRESHOLD_FRACTION }

    val wordsHeard =
      when {
        prefs.totalWordsHeard > 0L -> prefs.totalWordsHeard
        totalListeningSeconds > 0L ->
          (totalListeningSeconds.toFloat() * ReaderPreferences.WORDS_PER_SECOND_AT_1X).roundToLong()
        else -> 0L
      }

    val averageSpeed =
      when {
        prefs.speedWeightedSeconds > 0f && prefs.totalListeningSeconds > 0L ->
          (prefs.speedWeightedSeconds / prefs.totalListeningSeconds.toFloat()).coerceIn(0.65f, 2.2f)
        documents.isNotEmpty() ->
          documents.map { it.playbackSpeed.toDouble() }.average().toFloat().coerceIn(0.65f, 2.2f)
        else -> 1.0f
      }

    val mostListened =
      documents
        .asSequence()
        .filter { it.lastReadIndex > 0 && it.totalSentences > 0 }
        .map { doc ->
          val progress = computeBookProgress(doc)
          val totalMin = estimateDocumentMinutes(doc)
          val listenedMin = (totalMin * progress).roundToInt().coerceAtLeast(1)
          MostListenedBook(
            document = doc,
            progressFraction = progress,
            estimatedListenedMinutes = listenedMin,
          )
        }
        .sortedWith(
          compareByDescending<MostListenedBook> { it.estimatedListenedMinutes }
            .thenByDescending { it.progressFraction }
            .thenByDescending { it.document.lastReadTimestamp },
        )
        .take(3)
        .toList()

    return ReadingStatsSummary(
      todaySeconds = todaySeconds,
      todayMinutes = todayMinutes,
      dailyGoalMinutes = goalMinutes,
      goalProgressFraction = goalFraction,
      goalPercent = goalPercent,
      isGoalReached = todaySeconds >= goalMinutes * 60,
      currentStreakDays = streaks.currentStreak,
      bestStreakDays = streaks.bestStreak,
      last7Days = last7Days,
      weeklyTotalSeconds = weeklyTotalSeconds,
      totalListeningSeconds = totalListeningSeconds,
      completedBooksCount = completedBooksCount,
      wordsHeard = wordsHeard,
      averageSpeed = averageSpeed,
      mostListenedBooks = mostListened,
    )
  }

  fun computeBookProgress(doc: DocumentSummary): Float =
    if (doc.totalSentences > 0) {
      (doc.lastReadIndex.toFloat() / doc.totalSentences.toFloat()).coerceIn(0f, 1f)
    } else {
      0f
    }

  fun estimateTotalMinutes(doc: DocumentSummary, baseWpm: Float = 150f): Int {
    val words =
      when {
        doc.wordCount > 0 -> doc.wordCount
        doc.sourceUri.startsWith("sample://") ->
          LibraryViewModel.sampleProseFor(doc.sourceUri)
            .trim()
            .split(whitespaceRegex)
            .count { it.isNotBlank() }
        else -> doc.totalSentences.coerceAtLeast(1) * 18
      }
    val safeSpeed =
      doc.playbackSpeed.coerceIn(
        com.example.engine.audio.PlaybackForegroundService.MIN_SPEED,
        com.example.engine.audio.PlaybackForegroundService.MAX_SPEED,
      )
    return (words / (baseWpm * safeSpeed)).roundToInt().coerceAtLeast(1)
  }

  fun estimateRemainingMinutes(doc: DocumentSummary, baseWpm: Float = 150f): Int {
    val total = estimateTotalMinutes(doc, baseWpm)
    val remainingFraction = (1f - computeBookProgress(doc)).coerceIn(0.05f, 1f)
    return (total * remainingFraction).roundToInt().coerceAtLeast(1)
  }

  private fun estimateDocumentMinutes(doc: DocumentSummary): Int = estimateTotalMinutes(doc)

  fun shortWeekdayLetter(day: DayOfWeek): String =
    when (day) {
      DayOfWeek.MONDAY -> "M"
      DayOfWeek.TUESDAY -> "T"
      DayOfWeek.WEDNESDAY -> "W"
      DayOfWeek.THURSDAY -> "T"
      DayOfWeek.FRIDAY -> "F"
      DayOfWeek.SATURDAY -> "S"
      DayOfWeek.SUNDAY -> "S"
    }

  fun formatTotalDuration(totalSeconds: Long): String {
    val safeSeconds = totalSeconds.coerceAtLeast(0L)
    if (safeSeconds in 1L..59L) return "<1m"
    val totalMinutes = safeSeconds / 60L
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return if (hours > 0L) "${hours}h ${minutes}m" else "${minutes}m"
  }

  fun formatWordsCount(words: Long): String {
    val safe = words.coerceAtLeast(0L)
    return when {
      safe < 1_000L -> safe.toString()
      safe < 1_000_000L ->
        String.format(Locale.ROOT, "%.1fk", safe / 1_000.0).replace(".0k", "k")
      else ->
        String.format(Locale.ROOT, "%.1fM", safe / 1_000_000.0).replace(".0M", "M")
    }
  }

  fun formatSpeed(speed: Float): String =
    String.format(Locale.ROOT, "%.1fx", speed.coerceIn(0.65f, 2.2f))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReadingStatsScreen(
  persistedPrefs: ReaderPrefs,
  documents: List<DocumentSummary>,
  onUpdateDailyGoalMinutes: (Int) -> Unit,
  onOpenDocument: (DocumentSummary) -> Unit,
  onNavigateBack: () -> Unit,
  modifier: Modifier = Modifier,
) {
  BackHandler(onBack = onNavigateBack)

  val themeState = LocalAppTheme.current
  val summary =
    remember(persistedPrefs, documents) {
      ReadingStatsCalculator.buildSummary(prefs = persistedPrefs, documents = documents)
    }

  FolioVoiceTheme(
    dynamicColor = false,
    highContrast = themeState.isSimpleMode,
    themeState = themeState,
  ) {
    val isSimpleMode = themeState.isSimpleMode
    Scaffold(
      modifier = modifier.fillMaxSize(),
      containerColor = MaterialTheme.colorScheme.background,
      contentWindowInsets = WindowInsets.safeDrawing,
      topBar = {
        TopAppBar(
          title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
              Text(
                text = stringResource(R.string.reading_stats_title),
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Bold,
                style =
                  if (isSimpleMode) MaterialTheme.typography.headlineSmall
                  else MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                modifier = Modifier.testTag("stats_privacy_pill"),
              ) {
                Text(
                  text = stringResource(R.string.reading_stats_privacy_pill),
                  style = MaterialTheme.typography.labelSmall,
                  fontWeight = FontWeight.Medium,
                  color = MaterialTheme.colorScheme.onPrimaryContainer,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                  modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
              }
            }
          },
          navigationIcon = {
            IconButton(
              onClick = onNavigateBack,
              modifier = Modifier.testTag("stats_back_button"),
            ) {
              Icon(
                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                contentDescription = stringResource(R.string.cd_back_to_library),
              )
            }
          },
          colors =
            TopAppBarDefaults.topAppBarColors(
              containerColor = MaterialTheme.colorScheme.background,
            ),
        )
      },
    ) { innerPadding ->
      Box(
        modifier = Modifier.fillMaxSize().padding(innerPadding),
        contentAlignment = Alignment.TopCenter,
      ) {
        LazyColumn(
          modifier = Modifier.widthIn(max = 720.dp).fillMaxSize().testTag("reading_stats_list"),
          contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
          verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
          item(key = "hero_goal") {
            HeroGoalAndStreakCard(
              summary = summary,
              isSimpleMode = isSimpleMode,
              onSelectGoalMinutes = onUpdateDailyGoalMinutes,
            )
          }

          item(key = "weekly_chart") {
            WeeklyBarChartCard(
              last7Days = summary.last7Days,
              weeklyTotalSeconds = summary.weeklyTotalSeconds,
              isSimpleMode = isSimpleMode,
            )
          }

          item(key = "stat_tiles") {
            StatsGridTiles(
              summary = summary,
              isSimpleMode = isSimpleMode,
            )
          }

          item(key = "most_listened_header") {
            Text(
              text = stringResource(R.string.stats_most_listened_title),
              fontFamily = FontFamily.Serif,
              fontWeight = FontWeight.Bold,
              style =
                if (isSimpleMode) MaterialTheme.typography.titleLarge
                else MaterialTheme.typography.titleMedium,
              modifier = Modifier.testTag("stats_most_listened"),
            )
          }

          if (summary.mostListenedBooks.isEmpty()) {
            item(key = "most_listened_empty") {
              MostListenedEmptyCard(isSimpleMode = isSimpleMode)
            }
          } else {
            items(
              items = summary.mostListenedBooks,
              key = { "most_${it.document.id}" },
            ) { item ->
              MostListenedBookCard(
                item = item,
                isSimpleMode = isSimpleMode,
                onClick = { onOpenDocument(item.document) },
              )
            }
          }

          item(key = "bottom_spacer") {
            Spacer(modifier = Modifier.height(16.dp))
          }
        }
      }
    }
  }
}

@Composable
private fun HeroGoalAndStreakCard(
  summary: ReadingStatsSummary,
  isSimpleMode: Boolean,
  onSelectGoalMinutes: (Int) -> Unit,
) {
  val animatedProgress by
    animateFloatAsState(
      targetValue = summary.goalProgressFraction,
      animationSpec = tween(durationMillis = 500),
      label = "daily_goal_ring",
    )
  val borderStroke =
    if (isSimpleMode) {
      BorderStroke(2.dp, MaterialTheme.colorScheme.outline)
    } else {
      BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.28f))
    }

  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    border = borderStroke,
    shape = RoundedCornerShape(22.dp),
    modifier = Modifier.fillMaxWidth().testTag("stats_hero_card"),
  ) {
    Column(
      modifier = Modifier.padding(18.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(
          modifier = Modifier.weight(1f),
          verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
          Text(
            text = stringResource(R.string.stats_today_goal_title),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Text(
            text =
              stringResource(
                R.string.stats_today_goal_progress,
                summary.todayMinutes,
                summary.dailyGoalMinutes,
              ),
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.Bold,
            style =
              (if (isSimpleMode) MaterialTheme.typography.headlineMedium
              else MaterialTheme.typography.headlineSmall)
                .copy(fontFeatureSettings = "tnum"),
            modifier = Modifier.testTag("stats_today_goal_text"),
          )
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            if (summary.isGoalReached) {
              Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
              )
            }
            Text(
              text =
                if (summary.isGoalReached) {
                  stringResource(R.string.stats_goal_reached)
                } else {
                  stringResource(R.string.stats_goal_percent, summary.goalPercent)
                },
              style = MaterialTheme.typography.bodySmall,
              fontWeight = if (summary.isGoalReached) FontWeight.SemiBold else FontWeight.Normal,
              color =
                if (summary.isGoalReached) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }

        val ringSize = if (isSimpleMode) 88.dp else 76.dp
        val primaryColor = MaterialTheme.colorScheme.primary
        val trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
        Box(
          modifier = Modifier.size(ringSize),
          contentAlignment = Alignment.Center,
        ) {
          Canvas(modifier = Modifier.fillMaxSize()) {
            val strokePx = (if (isSimpleMode) 9.dp else 7.dp).toPx()
            val inset = strokePx / 2f
            val arcSize = Size(size.width - strokePx, size.height - strokePx)
            drawArc(
              color = trackColor,
              startAngle = -90f,
              sweepAngle = 360f,
              useCenter = false,
              topLeft = Offset(inset, inset),
              size = arcSize,
              style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            if (animatedProgress > 0f) {
              drawArc(
                color = primaryColor,
                startAngle = -90f,
                sweepAngle = 360f * animatedProgress,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
              )
            }
          }
          Text(
            text = "${summary.goalPercent.coerceAtMost(999)}%",
            style =
              MaterialTheme.typography.titleSmall.copy(
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
              ),
            color = MaterialTheme.colorScheme.primary,
          )
        }
      }

      LazyRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().testTag("stats_goal_chips_row"),
      ) {
        items(ReaderPreferences.ALLOWED_DAILY_GOALS, key = { it }) { goalMins ->
          FilterChip(
            selected = summary.dailyGoalMinutes == goalMins,
            onClick = { onSelectGoalMinutes(goalMins) },
            label = {
              Text(
                text = stringResource(R.string.stats_goal_chip_min, goalMins),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
              )
            },
            modifier = Modifier.heightIn(min = 48.dp).testTag("goal_chip_$goalMins"),
          )
        }
      }

      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        StreakBadgeTile(
          icon = Icons.Rounded.LocalFireDepartment,
          label = stringResource(R.string.stats_current_streak_label),
          value =
            pluralStringResource(
              R.plurals.stats_streak_days,
              summary.currentStreakDays,
              summary.currentStreakDays,
            ),
          highlight = summary.currentStreakDays > 0,
          modifier = Modifier.weight(1f).testTag("stats_current_streak_tile"),
        )
        StreakBadgeTile(
          icon = Icons.Rounded.EmojiEvents,
          label = stringResource(R.string.stats_best_streak_label),
          value =
            pluralStringResource(
              R.plurals.stats_streak_days,
              summary.bestStreakDays,
              summary.bestStreakDays,
            ),
          highlight = false,
          modifier = Modifier.weight(1f).testTag("stats_best_streak_tile"),
        )
      }
    }
  }
}

@Composable
private fun StreakBadgeTile(
  icon: ImageVector,
  label: String,
  value: String,
  highlight: Boolean,
  modifier: Modifier = Modifier,
) {
  Surface(
    shape = RoundedCornerShape(14.dp),
    color = MaterialTheme.colorScheme.surfaceContainer,
    modifier = modifier,
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint =
          if (highlight) MaterialTheme.colorScheme.primary
          else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(22.dp),
      )
      Column {
        Text(
          text = value,
          style =
            MaterialTheme.typography.titleSmall.copy(
              fontWeight = FontWeight.Bold,
              fontFeatureSettings = "tnum",
            ),
        )
        Text(
          text = label,
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}

@Composable
private fun WeeklyBarChartCard(
  last7Days: List<DailyListeningBar>,
  weeklyTotalSeconds: Int,
  isSimpleMode: Boolean,
) {
  val hasData = weeklyTotalSeconds > 0
  val maxSeconds = remember(last7Days) { (last7Days.maxOfOrNull { it.seconds } ?: 0).coerceAtLeast(1) }
  val primaryColor = MaterialTheme.colorScheme.primary
  val pastBarColor = MaterialTheme.colorScheme.primary.copy(alpha = if (isSimpleMode) 0.78f else 0.56f)
  val emptyStubColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
  val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)

  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    border =
      if (isSimpleMode) BorderStroke(2.dp, MaterialTheme.colorScheme.outline)
      else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
    shape = RoundedCornerShape(20.dp),
    modifier = Modifier.fillMaxWidth().testTag("stats_weekly_chart_card"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Text(
          text = stringResource(R.string.stats_last_7_days_title),
          fontFamily = FontFamily.Serif,
          fontWeight = FontWeight.Bold,
          style =
            if (isSimpleMode) MaterialTheme.typography.titleLarge
            else MaterialTheme.typography.titleMedium,
        )
        Surface(
          shape = RoundedCornerShape(999.dp),
          color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
        ) {
          Text(
            text =
              stringResource(
                R.string.stats_week_total_label,
                ReadingStatsCalculator.formatTotalDuration(weeklyTotalSeconds.toLong()),
              ),
            style =
              MaterialTheme.typography.labelMedium.copy(
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
              ),
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
          )
        }
      }

      Box(
        modifier = Modifier.fillMaxWidth().height(148.dp),
        contentAlignment = Alignment.Center,
      ) {
        Canvas(
          modifier = Modifier.fillMaxSize().testTag("stats_weekly_chart_canvas"),
        ) {
          val count = last7Days.size.coerceAtLeast(1)
          val topPaddingPx = 8.dp.toPx()
          val bottomPaddingPx = 4.dp.toPx()
          val usableHeight = (size.height - topPaddingPx - bottomPaddingPx).coerceAtLeast(1f)
          val baselineY = size.height - bottomPaddingPx
          val midY = topPaddingPx + usableHeight * 0.5f

          // Subtle mid-level guide line and bottom baseline
          drawLine(
            color = gridColor.copy(alpha = 0.35f),
            start = Offset(0f, midY),
            end = Offset(size.width, midY),
            strokeWidth = 1.dp.toPx(),
          )
          drawLine(
            color = gridColor,
            start = Offset(0f, baselineY),
            end = Offset(size.width, baselineY),
            strokeWidth = 1.dp.toPx(),
          )

          val slotWidth = size.width / count.toFloat()
          val barWidth = (slotWidth * 0.46f).coerceIn(14.dp.toPx(), 32.dp.toPx())
          val cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
          val minNonZeroPx = 6.dp.toPx()
          val emptyTickPx = 4.dp.toPx()

          last7Days.forEachIndexed { idx, day ->
            val left = idx * slotWidth + (slotWidth - barWidth) / 2f
            val barHeight =
              when {
                !hasData -> emptyTickPx
                day.seconds <= 0 -> emptyTickPx
                else ->
                  ((day.seconds.toFloat() / maxSeconds.toFloat()) * usableHeight)
                    .coerceAtLeast(minNonZeroPx)
              }
            val color =
              when {
                !hasData || day.seconds <= 0 -> emptyStubColor
                day.isToday -> primaryColor
                else -> pastBarColor
              }
            drawRoundRect(
              color = color,
              topLeft = Offset(left, baselineY - barHeight),
              size = Size(barWidth, barHeight),
              cornerRadius = cornerRadius,
            )
          }
        }

        if (!hasData) {
          Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
          ) {
            Text(
              text = stringResource(R.string.stats_chart_empty),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              textAlign = TextAlign.Center,
              modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp).testTag("stats_chart_empty_message"),
            )
          }
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
      ) {
        last7Days.forEach { day ->
          Column(
            modifier = Modifier.weight(1f),
            horizontalAlignment = Alignment.CenterHorizontally,
          ) {
            Text(
              text = day.weekdayLabel,
              style =
                MaterialTheme.typography.labelMedium.copy(
                  fontWeight = if (day.isToday) FontWeight.Bold else FontWeight.Medium,
                ),
              color =
                if (day.isToday) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (hasData && day.seconds >= 60) {
              Text(
                text = "${day.seconds / 60}m",
                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                color =
                  if (day.isToday) MaterialTheme.colorScheme.primary
                  else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                maxLines = 1,
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun StatsGridTiles(
  summary: ReadingStatsSummary,
  isSimpleMode: Boolean,
) {
  Column(
    modifier = Modifier.fillMaxWidth().testTag("stats_grid_tiles"),
    verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      StatMetricTile(
        icon = Icons.Rounded.Schedule,
        label = stringResource(R.string.stats_tile_total_time),
        value = ReadingStatsCalculator.formatTotalDuration(summary.totalListeningSeconds),
        isSimpleMode = isSimpleMode,
        modifier = Modifier.weight(1f).testTag("stat_tile_total_time"),
      )
      StatMetricTile(
        icon = Icons.Rounded.AutoStories,
        label = stringResource(R.string.stats_tile_books_finished),
        value = summary.completedBooksCount.toString(),
        isSimpleMode = isSimpleMode,
        modifier = Modifier.weight(1f).testTag("stat_tile_books_finished"),
      )
    }
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      StatMetricTile(
        icon = Icons.Rounded.GraphicEq,
        label = stringResource(R.string.stats_tile_words_heard),
        value = ReadingStatsCalculator.formatWordsCount(summary.wordsHeard),
        isSimpleMode = isSimpleMode,
        modifier = Modifier.weight(1f).testTag("stat_tile_words_heard"),
      )
      StatMetricTile(
        icon = Icons.Rounded.Speed,
        label = stringResource(R.string.stats_tile_avg_speed),
        value = ReadingStatsCalculator.formatSpeed(summary.averageSpeed),
        isSimpleMode = isSimpleMode,
        modifier = Modifier.weight(1f).testTag("stat_tile_avg_speed"),
      )
    }
  }
}

@Composable
private fun StatMetricTile(
  icon: ImageVector,
  label: String,
  value: String,
  isSimpleMode: Boolean,
  modifier: Modifier = Modifier,
) {
  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    border =
      if (isSimpleMode) BorderStroke(2.dp, MaterialTheme.colorScheme.outline)
      else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    shape = RoundedCornerShape(18.dp),
    modifier = modifier,
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Icon(
        imageVector = icon,
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
        modifier = Modifier.size(if (isSimpleMode) 26.dp else 22.dp),
      )
      Text(
        text = value,
        fontFamily = FontFamily.Serif,
        fontWeight = FontWeight.Bold,
        style =
          (if (isSimpleMode) MaterialTheme.typography.headlineMedium
          else MaterialTheme.typography.headlineSmall)
            .copy(fontFeatureSettings = "tnum"),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Text(
        text = label,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun MostListenedEmptyCard(isSimpleMode: Boolean) {
  Card(
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    border =
      if (isSimpleMode) BorderStroke(2.dp, MaterialTheme.colorScheme.outline)
      else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    shape = RoundedCornerShape(18.dp),
    modifier = Modifier.fillMaxWidth().testTag("stats_most_listened_empty"),
  ) {
    Text(
      text = stringResource(R.string.stats_most_listened_empty),
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.padding(16.dp),
    )
  }
}

@Composable
private fun MostListenedBookCard(
  item: MostListenedBook,
  isSimpleMode: Boolean,
  onClick: () -> Unit,
) {
  val doc = item.document
  val progressPercent = (item.progressFraction * 100f).roundToInt().coerceIn(0, 100)
  Card(
    onClick = onClick,
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    border =
      if (isSimpleMode) BorderStroke(2.dp, MaterialTheme.colorScheme.outline)
      else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    shape = RoundedCornerShape(18.dp),
    modifier = Modifier.fillMaxWidth().testTag("stats_most_listened_${doc.id}"),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            text = doc.title,
            fontFamily = FontFamily.Serif,
            fontWeight = FontWeight.SemiBold,
            style =
              if (isSimpleMode) MaterialTheme.typography.titleLarge
              else MaterialTheme.typography.titleMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = "${doc.fileType.name} • ${stringResource(R.string.progress_percent_label, progressPercent)} • ~${item.estimatedListenedMinutes}m",
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        Icon(
          imageVector = Icons.Rounded.PlayArrow,
          contentDescription = stringResource(R.string.cd_play_document, doc.title),
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(24.dp),
        )
      }
      LinearProgressIndicator(
        progress = { item.progressFraction },
        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(999.dp)),
      )
    }
  }
}
