package com.example.engine.audio

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.audiofx.Equalizer
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.example.ui.theme.AmbienceMode
import com.example.ui.theme.VoiceEqPreset
import kotlin.math.sqrt
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.ui.PlayerNotificationManager
import com.example.MainActivity
import com.example.R
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class SleepCompletionEvent(
  val eventId: Long,
  val preFadeSentenceIndex: Int,
  val wakeSentenceIndex: Int = (preFadeSentenceIndex - 3).coerceAtLeast(0),
  val wakePositionMs: Long = 0L,
  val rewindSeconds: Int = 60,
  val rewindSentences: Int = 3,
)

@UnstableApi
class PlaybackForegroundService : MediaSessionService() {

  inner class LocalBinder : Binder() {
    val service: PlaybackForegroundService
      get() = this@PlaybackForegroundService
  }

  private val localBinder = LocalBinder()
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  private var exoPlayer: ExoPlayer? = null
  private var mediaSession: MediaSession? = null
  private var notificationManager: PlayerNotificationManager? = null
  private var sleepTimerJob: Job? = null
  private var isForegroundActive = false
  private var activeSentenceIndex: Int = 0
  private var activeDocumentId: Long = NO_DOCUMENT_ID
  private val activeSessionId = AtomicLong(0L)
  private var nextSleepEventId: Long = 1L
  private var onSkipNextSentence: (() -> Unit)? = null
  private var onSkipPreviousSentence: (() -> Unit)? = null
  private var wakeTargetResolver: ((preFadeSentenceIndex: Int, currentPositionMs: Long) -> Pair<Int, Long>)? = null

  private var voiceEqPreset: VoiceEqPreset = VoiceEqPreset.NATURAL
  private var equalizer: Equalizer? = null
  private var equalizerSessionId: Int = C.AUDIO_SESSION_ID_UNSET

  private val ambienceEngine = FocusAmbienceEngine()

  private var sensorManager: SensorManager? = null
  private var accelerometer: Sensor? = null
  private var isShakeRegistered = false
  private var shakeToExtendEnabled = false
  private var lastShakeEventMs = 0L
  private var sleepEndTimeMs = 0L

  private val _sleepTimerRemainingMs = MutableStateFlow<Long?>(null)
  val sleepTimerRemainingMs: StateFlow<Long?> = _sleepTimerRemainingMs.asStateFlow()

  private val _sleepTimerEndOfChapter = MutableStateFlow(false)
  val sleepTimerEndOfChapter: StateFlow<Boolean> = _sleepTimerEndOfChapter.asStateFlow()

  private val _sleepCompletionEvent = MutableStateFlow<SleepCompletionEvent?>(null)
  val sleepCompletionEvent: StateFlow<SleepCompletionEvent?> = _sleepCompletionEvent.asStateFlow()

  private val _sleepExtendedEvent = MutableStateFlow<Long?>(null)
  val sleepExtendedEvent: StateFlow<Long?> = _sleepExtendedEvent.asStateFlow()

  private val _playbackSpeed = MutableStateFlow(1.0f)
  val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()

  private val shakeListener =
    object : SensorEventListener {
      override fun onSensorChanged(event: SensorEvent) {
        if (!shakeToExtendEnabled || _sleepTimerEndOfChapter.value) {
          unregisterShakeListener()
          return
        }
        val remaining = _sleepTimerRemainingMs.value ?: 0L
        if (remaining !in 1L..SHAKE_ACTIVE_WINDOW_MS) {
          unregisterShakeListener()
          return
        }
        val x = event.values.getOrElse(0) { 0f }
        val y = event.values.getOrElse(1) { 0f }
        val z = event.values.getOrElse(2) { 0f }
        val gForce = sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH
        val now = System.currentTimeMillis()
        if (gForce >= SHAKE_THRESHOLD_G && (now - lastShakeEventMs) >= SHAKE_DEBOUNCE_MS) {
          lastShakeEventMs = now
          extendSleepTimerByShake()
        }
      }

      override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

  private val servicePlayerListener =
    object : Player.Listener {
      override fun onAudioSessionIdChanged(audioSessionId: Int) {
        attachEqualizer(audioSessionId)
      }

      override fun onIsPlayingChanged(isPlaying: Boolean) {
        ambienceEngine.setSpeechActive(isPlaying)
      }
    }

  override fun onCreate() {
    super.onCreate()

    val speechAttributes =
      AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
        .build()

    val player =
      ExoPlayer.Builder(this)
        .setAudioAttributes(speechAttributes, /* handleAudioFocus= */ true)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_LOCAL)
        .build()

    player.playbackParameters = PlaybackParameters(1.0f, 1.0f)
    player.repeatMode = Player.REPEAT_MODE_OFF
    player.pauseAtEndOfMediaItems = false
    player.addListener(servicePlayerListener)
    exoPlayer = player
    attachEqualizer(player.audioSessionId)

    val sessionIntent =
      PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    val sessionPlayer =
      object : ForwardingPlayer(player) {
        override fun getAvailableCommands(): Player.Commands =
          super.getAvailableCommands()
            .buildUpon()
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()

        override fun isCommandAvailable(command: Int): Boolean =
          when (command) {
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> true
            else -> super.isCommandAvailable(command)
          }

        override fun seekToNext() {
          onSkipNextSentence?.invoke() ?: super.seekToNext()
        }

        override fun seekToNextMediaItem() {
          onSkipNextSentence?.invoke() ?: super.seekToNextMediaItem()
        }

        override fun seekToPrevious() {
          onSkipPreviousSentence?.invoke() ?: super.seekToPrevious()
        }

        override fun seekToPreviousMediaItem() {
          onSkipPreviousSentence?.invoke() ?: super.seekToPreviousMediaItem()
        }

        override fun setMediaItems(
          mediaItems: MutableList<MediaItem>,
          startIndex: Int,
          startPositionMs: Long,
        ) {
          val filtered = filterItemsForActiveSession(mediaItems)
          if (filtered.isEmpty()) {
            super.stop()
            super.clearMediaItems()
            return
          }
          val safeIndex = startIndex.coerceIn(0, filtered.lastIndex)
          super.setMediaItems(filtered, safeIndex, startPositionMs)
        }

        override fun setMediaItems(mediaItems: MutableList<MediaItem>, resetPosition: Boolean) {
          val filtered = filterItemsForActiveSession(mediaItems)
          if (filtered.isEmpty()) {
            super.stop()
            super.clearMediaItems()
            return
          }
          super.setMediaItems(filtered, resetPosition)
        }

        override fun addMediaItem(mediaItem: MediaItem) {
          if (matchesActiveSession(mediaItem)) {
            super.addMediaItem(mediaItem)
          }
        }

        override fun addMediaItems(mediaItems: MutableList<MediaItem>) {
          val filtered = filterItemsForActiveSession(mediaItems)
          if (filtered.isNotEmpty()) {
            super.addMediaItems(filtered)
          }
        }

        override fun play() {
          val current = currentMediaItem
          if (current != null && !matchesActiveSession(current)) {
            super.stop()
            super.clearMediaItems()
            return
          }
          super.play()
        }
      }

    val sessionCallback =
      object : MediaSession.Callback {
        override fun onConnect(
          session: MediaSession,
          controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
          val sessionCommands =
            MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
              .buildUpon()
              .add(SessionCommand(CMD_RESET_SESSION, Bundle.EMPTY))
              .build()
          return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
            .setAvailableSessionCommands(sessionCommands)
            .build()
        }

        override fun onCustomCommand(
          session: MediaSession,
          controller: MediaSession.ControllerInfo,
          customCommand: SessionCommand,
          args: Bundle,
        ): ListenableFuture<SessionResult> {
          if (customCommand.customAction == CMD_RESET_SESSION) {
            val requestedSessionId = args.getLong(EXTRA_SESSION_ID, -1L)
            val nextSession =
              if (requestedSessionId >= 0L) requestedSessionId else activeSessionId.incrementAndGet()
            stopAndClearSession(nextSession)
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
          }
          return super.onCustomCommand(session, controller, customCommand, args)
        }

        override fun onAddMediaItems(
          mediaSession: MediaSession,
          controller: MediaSession.ControllerInfo,
          mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> {
          val filtered = filterItemsForActiveSession(mediaItems)
          return Futures.immediateFuture(filtered)
        }
      }

    val session =
      MediaSession.Builder(this, sessionPlayer)
        .setSessionActivity(sessionIntent)
        .setCallback(sessionCallback)
        .build()
    mediaSession = session

    val manager =
      PlayerNotificationManager.Builder(this, NOTIFICATION_ID, NOTIFICATION_CHANNEL_ID)
        .setChannelNameResourceId(R.string.playback_notification_channel_name)
        .setChannelDescriptionResourceId(R.string.playback_notification_channel_description)
        .setChannelImportance(NotificationManager.IMPORTANCE_LOW)
        .setSmallIconResourceId(R.drawable.ic_notification_audio)
        .setMediaDescriptionAdapter(
          object : PlayerNotificationManager.MediaDescriptionAdapter {
            override fun getCurrentContentTitle(player: Player): CharSequence =
              player.mediaMetadata.title ?: getString(R.string.app_name)

            override fun createCurrentContentIntent(player: Player): PendingIntent = sessionIntent

            override fun getCurrentContentText(player: Player): CharSequence =
              player.mediaMetadata.artist ?: getString(R.string.reader_ready_title)

            override fun getCurrentLargeIcon(
              player: Player,
              callback: PlayerNotificationManager.BitmapCallback,
            ): Bitmap? = null
          },
        )
        .setNotificationListener(
          object : PlayerNotificationManager.NotificationListener {
            override fun onNotificationPosted(
              notificationId: Int,
              notification: Notification,
              ongoing: Boolean,
            ) {
              if (ongoing || !isForegroundActive) {
                promoteToForeground(notificationId, notification)
              } else {
                ServiceCompat.stopForeground(
                  this@PlaybackForegroundService,
                  ServiceCompat.STOP_FOREGROUND_DETACH,
                )
                isForegroundActive = false
              }
            }

            override fun onNotificationCancelled(notificationId: Int, dismissedByUser: Boolean) {
              stopForegroundAndSelf()
            }
          },
        )
        .build()

    manager.setMediaSessionToken(session.platformToken)
    manager.setUsePlayPauseActions(true)
    manager.setUseNextAction(true)
    manager.setUsePreviousAction(true)
    manager.setUseNextActionInCompactView(true)
    manager.setUsePreviousActionInCompactView(true)
    manager.setUseFastForwardAction(false)
    manager.setUseRewindAction(false)
    manager.setPlayer(sessionPlayer)
    notificationManager = manager
  }

  override fun onBind(intent: Intent?): IBinder? {
    return if (intent?.action == ACTION_LOCAL_BIND) {
      localBinder
    } else {
      super.onBind(intent)
    }
  }

  override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
    mediaSession

  /**
   * Suppressed so [PlayerNotificationManager] remains the single notification authority
   * without duplicating Media3's default session notification.
   */
  override fun onUpdateNotification(
    session: MediaSession,
    startInForegroundRequired: Boolean,
  ) = Unit

  override fun onTaskRemoved(rootIntent: Intent?) {
    val player = exoPlayer
    if (player == null || !player.playWhenReady || player.playbackState == Player.STATE_ENDED) {
      stopForegroundAndSelf()
    }
  }

  fun getPlayer(): ExoPlayer? = exoPlayer

  fun setPlaybackSpeed(speed: Float) {
    setPlaybackParameters(speed = speed, pitch = exoPlayer?.playbackParameters?.pitch ?: 1.0f)
  }

  fun setPlaybackParameters(speed: Float, pitch: Float = 1.0f) {
    val clampedSpeed = speed.coerceIn(MIN_SPEED, MAX_SPEED)
    val clampedPitch = pitch.coerceIn(MIN_PITCH, MAX_PITCH)
    _playbackSpeed.value = clampedSpeed
    exoPlayer?.playbackParameters = PlaybackParameters(clampedSpeed, clampedPitch)
  }

  fun setActiveSessionId(sessionId: Long) {
    activeSessionId.set(sessionId)
  }

  fun shouldAcceptSession(sessionId: Long): Boolean = sessionId == activeSessionId.get()

  private fun matchesActiveSession(item: MediaItem): Boolean {
    val expected = activeSessionId.get()
    val fromId = AudioSynthesisQueue.parseSessionId(item.mediaId)
    val fromExtras = item.mediaMetadata.extras?.getLong(KEY_SESSION_ID, -1L)?.takeIf { it >= 0L }
    val itemSession = fromId ?: fromExtras ?: return false
    return itemSession == expected
  }

  private fun filterItemsForActiveSession(items: List<MediaItem>): MutableList<MediaItem> =
    items.filter(::matchesActiveSession).toMutableList()

  /**
   * Immediately stops active playback and clears queued media items while advancing the service's
   * active [sessionId] so any late callbacks from the previous book/seek are ignored.
   */
  fun stopAndClearSession(newSessionId: Long) {
    activeSessionId.set(newSessionId)
    exoPlayer?.stop()
    exoPlayer?.clearMediaItems()
  }

  fun updateActiveSentenceIndex(
    index: Int,
    sessionId: Long? = null,
    documentId: Long? = null,
  ) {
    if (sessionId != null && sessionId != activeSessionId.get()) return
    activeSentenceIndex = index.coerceAtLeast(0)
    if (documentId != null) {
      activeDocumentId = documentId
    }
  }

  fun setSentenceNavigationCallbacks(
    onNext: (() -> Unit)?,
    onPrevious: (() -> Unit)?,
  ) {
    onSkipNextSentence = onNext
    onSkipPreviousSentence = onPrevious
  }

  fun setWakeTargetResolver(
    resolver: ((preFadeSentenceIndex: Int, currentPositionMs: Long) -> Pair<Int, Long>)?,
  ) {
    wakeTargetResolver = resolver
  }

  fun clearSleepCompletionEvent() {
    _sleepCompletionEvent.value = null
  }

  fun clearSleepExtendedEvent() {
    _sleepExtendedEvent.value = null
  }

  fun setVoiceEqPreset(preset: VoiceEqPreset) {
    voiceEqPreset = preset
    if (preset == VoiceEqPreset.NATURAL) {
      releaseEqualizer()
    } else {
      attachEqualizer(exoPlayer?.audioSessionId ?: C.AUDIO_SESSION_ID_UNSET)
    }
  }

  fun setAmbience(mode: AmbienceMode, volume: Float) {
    ambienceEngine.configure(mode, volume)
    ambienceEngine.setSpeechActive(exoPlayer?.isPlaying == true)
  }

  fun setShakeToExtendSleepEnabled(enabled: Boolean) {
    shakeToExtendEnabled = enabled
    syncShakeListenerState()
  }

  private fun extendSleepTimerByShake() {
    if (sleepEndTimeMs <= 0L) return
    sleepEndTimeMs += SHAKE_EXTEND_MS
    val updatedRemaining = (sleepEndTimeMs - System.currentTimeMillis()).coerceAtLeast(0L)
    _sleepTimerRemainingMs.value = updatedRemaining
    _sleepExtendedEvent.value = System.currentTimeMillis()
    syncShakeListenerState()
  }

  private fun attachEqualizer(audioSessionId: Int) {
    if (voiceEqPreset == VoiceEqPreset.NATURAL) {
      releaseEqualizer()
      return
    }
    if (audioSessionId == C.AUDIO_SESSION_ID_UNSET || audioSessionId == 0) return
    if (audioSessionId == equalizerSessionId && equalizer != null) {
      applyEqualizerPreset()
      return
    }
    releaseEqualizer()
    try {
      equalizer = Equalizer(0, audioSessionId)
      equalizerSessionId = audioSessionId
      applyEqualizerPreset()
    } catch (_: Throwable) {
      // Unsupported device/OEM or Robolectric stub: ignore silently.
      equalizer = null
      equalizerSessionId = C.AUDIO_SESSION_ID_UNSET
    }
  }

  private fun applyEqualizerPreset() {
    if (voiceEqPreset == VoiceEqPreset.NATURAL) {
      releaseEqualizer()
      return
    }
    val eq = equalizer ?: return
    try {
      val range = eq.bandLevelRange
      if (range == null || range.size < 2) return
      val minMb = range[0]
      val maxMb = range[1]
      val bands = eq.numberOfBands.toInt()
      for (bandIdx in 0 until bands) {
        val band = bandIdx.toShort()
        val centerFreqHz = eq.getCenterFreq(band) / 1000 // milliHz -> Hz
        val target = voiceEqPreset.targetBandLevelMb(centerFreqHz, minMb, maxMb)
        eq.setBandLevel(band, target)
      }
      eq.enabled = true
    } catch (_: Throwable) {
      // Guard against OEM audiofx IllegalStateException/RuntimeException.
    }
  }

  private fun releaseEqualizer() {
    runCatching { equalizer?.enabled = false }
    runCatching { equalizer?.release() }
    equalizer = null
    equalizerSessionId = C.AUDIO_SESSION_ID_UNSET
  }

  private fun syncShakeListenerState() {
    val remaining = _sleepTimerRemainingMs.value ?: 0L
    val shouldListen =
      shakeToExtendEnabled &&
        !_sleepTimerEndOfChapter.value &&
        remaining in 1L..SHAKE_ACTIVE_WINDOW_MS
    if (shouldListen && !isShakeRegistered) {
      registerShakeListener()
    } else if (!shouldListen && isShakeRegistered) {
      unregisterShakeListener()
    }
  }

  private fun registerShakeListener() {
    if (isShakeRegistered) return
    try {
      val mgr =
        sensorManager ?: (getSystemService(Context.SENSOR_SERVICE) as? SensorManager).also {
          sensorManager = it
        } ?: return
      val accel =
        accelerometer ?: mgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER).also {
          accelerometer = it
        } ?: return
      isShakeRegistered = mgr.registerListener(shakeListener, accel, SensorManager.SENSOR_DELAY_UI)
    } catch (_: Throwable) {
      isShakeRegistered = false
    }
  }

  private fun unregisterShakeListener() {
    if (!isShakeRegistered) return
    runCatching { sensorManager?.unregisterListener(shakeListener) }
    isShakeRegistered = false
  }

  fun startSleepTimer(durationMinutes: Int) {
    val durationMs = durationMinutes.coerceAtLeast(1) * 60_000L
    startSleepTimerMs(durationMs)
  }

  fun startEndOfChapterTimer() {
    sleepTimerJob?.cancel()
    sleepTimerJob = null
    sleepEndTimeMs = 0L
    _sleepTimerRemainingMs.value = null
    _sleepTimerEndOfChapter.value = true
    unregisterShakeListener()
    exoPlayer?.volume = 1.0f
  }

  fun triggerEndOfChapterFade(sessionId: Long? = null) {
    if (sessionId != null && sessionId != activeSessionId.get()) return
    if (!_sleepTimerEndOfChapter.value) return
    if (sleepTimerJob?.isActive == true) return
    unregisterShakeListener()
    sleepTimerJob =
      serviceScope.launch {
        executeSleepFadeAndStop()
      }
  }

  fun startSleepTimerMs(durationMs: Long) {
    sleepTimerJob?.cancel()
    _sleepTimerEndOfChapter.value = false
    exoPlayer?.volume = 1.0f

    if (durationMs <= 0L) {
      sleepEndTimeMs = 0L
      _sleepTimerRemainingMs.value = null
      unregisterShakeListener()
      return
    }

    sleepEndTimeMs = System.currentTimeMillis() + durationMs
    sleepTimerJob =
      serviceScope.launch {
        while (isActive) {
          val remaining = (sleepEndTimeMs - System.currentTimeMillis()).coerceAtLeast(0L)
          _sleepTimerRemainingMs.value = remaining
          syncShakeListenerState()
          if (remaining == 0L) break
          delay(minOf(TIMER_TICK_MS, remaining))
        }

        unregisterShakeListener()
        if (isActive) {
          executeSleepFadeAndStop()
        }
      }
  }

  fun cancelSleepTimer() {
    sleepTimerJob?.cancel()
    sleepTimerJob = null
    sleepEndTimeMs = 0L
    _sleepTimerRemainingMs.value = null
    _sleepTimerEndOfChapter.value = false
    unregisterShakeListener()
    exoPlayer?.volume = 1.0f
    ambienceEngine.setFadeMultiplier(1.0f)
  }

  fun getSavedWakePosition(documentId: Long? = null): Pair<Int, Long>? =
    getSavedWakePosition(this, documentId)

  fun clearSavedWakePosition() {
    clearSavedWakePosition(this)
  }

  private suspend fun executeSleepFadeAndStop() {
    unregisterShakeListener()
    val preFadeSentenceIndex = activeSentenceIndex
    var wakeSentenceIndex = (preFadeSentenceIndex - SLEEP_REWIND_SENTENCES).coerceAtLeast(0)
    var wakeOffsetMs = 0L
    val player = exoPlayer
    if (player != null) {
      val startVolume = player.volume.coerceIn(0f, 1f).let { if (it <= 0.05f) 1.0f else it }
      val stepDelayMs = SLEEP_FADE_DURATION_MS / SLEEP_FADE_STEPS

      for (step in 1..SLEEP_FADE_STEPS) {
        val fraction = 1f - (step.toFloat() / SLEEP_FADE_STEPS)
        player.volume = startVolume * fraction
        ambienceEngine.setFadeMultiplier(fraction)
        delay(stepDelayMs)
      }

      player.volume = 0f
      ambienceEngine.setSpeechActive(false)
      ambienceEngine.setFadeMultiplier(1.0f)
      player.pause()

      val rawPositionMs = player.currentPosition.coerceAtLeast(0L)
      val resolved =
        wakeTargetResolver?.invoke(preFadeSentenceIndex, rawPositionMs)
          ?: estimateFallbackWakeTarget(player, preFadeSentenceIndex, rawPositionMs)
      wakeSentenceIndex = resolved.first.coerceAtLeast(0)
      wakeOffsetMs = resolved.second.coerceAtLeast(0L)

      if (wakeSentenceIndex == preFadeSentenceIndex && player.currentPosition >= SLEEP_REWIND_MS) {
        player.seekTo(wakeOffsetMs)
      }
      saveWakePosition(wakeSentenceIndex, wakeOffsetMs)

      // Restore volume after pausing so the next listening session starts cleanly
      player.volume = 1.0f
    }

    _sleepTimerRemainingMs.value = null
    _sleepTimerEndOfChapter.value = false
    _sleepCompletionEvent.value =
      SleepCompletionEvent(
        eventId = nextSleepEventId++,
        preFadeSentenceIndex = preFadeSentenceIndex,
        wakeSentenceIndex = wakeSentenceIndex,
        wakePositionMs = wakeOffsetMs,
        rewindSeconds = (SLEEP_REWIND_MS / 1000L).toInt(),
        rewindSentences = SLEEP_REWIND_SENTENCES,
      )
    stopForegroundAndSelf()
  }

  private fun estimateFallbackWakeTarget(
    player: ExoPlayer,
    preFadeSentenceIndex: Int,
    rawPositionMs: Long,
  ): Pair<Int, Long> {
    if (rawPositionMs >= SLEEP_REWIND_MS) {
      return preFadeSentenceIndex to (rawPositionMs - SLEEP_REWIND_MS).coerceAtLeast(0L)
    }
    var remainingMs = SLEEP_REWIND_MS - rawPositionMs
    var candidateSentence = preFadeSentenceIndex
    val currentMediaIdx = player.currentMediaItemIndex
    for (itemIdx in (currentMediaIdx - 1) downTo 0) {
      val item = player.getMediaItemAt(itemIdx)
      val parentSentence = AudioSynthesisQueue.parseParentSentenceIndex(item.mediaId) ?: continue
      val duration =
        player.currentTimeline
          .let { timeline ->
            if (itemIdx < timeline.windowCount) {
              timeline.getWindow(itemIdx, androidx.media3.common.Timeline.Window()).durationMs
            } else {
              C.TIME_UNSET
            }
          }
          .takeIf { it != C.TIME_UNSET && it > 0L }
          ?: DEFAULT_ESTIMATED_SENTENCE_MS
      if (remainingMs <= duration) {
        val offsetMs = (duration - remainingMs).coerceAtLeast(0L)
        return parentSentence to if (offsetMs < 2_000L) 0L else offsetMs
      }
      remainingMs -= duration
      candidateSentence = parentSentence
    }
    val remainingSentences = (remainingMs / DEFAULT_ESTIMATED_SENTENCE_MS).toInt().coerceAtLeast(1)
    return (candidateSentence - remainingSentences).coerceAtLeast(0) to 0L
  }

  private fun saveWakePosition(mediaIndex: Int, positionMs: Long) {
    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      .edit()
      .putLong(KEY_WAKE_DOCUMENT_ID, activeDocumentId)
      .putInt(KEY_WAKE_MEDIA_INDEX, mediaIndex)
      .putLong(KEY_WAKE_POSITION_MS, positionMs)
      .apply()
  }

  private fun promoteToForeground(notificationId: Int, notification: Notification) {
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        ServiceCompat.startForeground(
          this,
          notificationId,
          notification,
          ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
      } else {
        @Suppress("DEPRECATION")
        startForeground(notificationId, notification)
      }
      isForegroundActive = true
    } catch (_: IllegalStateException) {
      // Covers ForegroundServiceStartNotAllowedException on Android 12+ (API 31+)
      isForegroundActive = false
    } catch (_: SecurityException) {
      // Guards against restrictive OEM ROM foreground service policy exceptions
      isForegroundActive = false
    }
  }

  private fun stopForegroundAndSelf() {
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    isForegroundActive = false
    stopSelf()
  }

  override fun onDestroy() {
    sleepTimerJob?.cancel()
    serviceScope.cancel()
    unregisterShakeListener()
    releaseEqualizer()
    ambienceEngine.release()
    exoPlayer?.removeListener(servicePlayerListener)
    notificationManager?.setPlayer(null)
    notificationManager = null
    mediaSession?.run {
      player.release()
      release()
      mediaSession = null
    }
    exoPlayer = null
    isForegroundActive = false
    super.onDestroy()
  }

  companion object {
    const val ACTION_LOCAL_BIND = "com.example.engine.audio.PlaybackForegroundService.LOCAL_BIND"
    const val CMD_RESET_SESSION = "com.example.engine.audio.CMD_RESET_SESSION"
    const val EXTRA_SESSION_ID = "session_id"
    const val KEY_SESSION_ID = "folio_session_id"
    const val NOTIFICATION_ID = 1001
    const val NOTIFICATION_CHANNEL_ID = "folio_voice_playback"

    const val MIN_SPEED = 0.65f
    const val MAX_SPEED = 2.2f
    private const val MIN_PITCH = 0.8f
    private const val MAX_PITCH = 1.2f
    private const val TIMER_TICK_MS = 1000L
    private const val SLEEP_FADE_DURATION_MS = 12_000L
    private const val SLEEP_FADE_STEPS = 24
    const val SLEEP_REWIND_MS = 60_000L
    private const val SLEEP_REWIND_SENTENCES = 3
    private const val DEFAULT_ESTIMATED_SENTENCE_MS = 4_500L
    const val SHAKE_ACTIVE_WINDOW_MS = 120_000L
    const val SHAKE_EXTEND_MS = 15 * 60_000L
    private const val SHAKE_THRESHOLD_G = 1.45f
    private const val SHAKE_DEBOUNCE_MS = 2_000L

    private const val PREFS_NAME = "folio_playback_prefs"
    private const val KEY_WAKE_DOCUMENT_ID = "wake_document_id"
    private const val KEY_WAKE_MEDIA_INDEX = "wake_media_index"
    private const val KEY_WAKE_POSITION_MS = "wake_position_ms"
    private const val NO_DOCUMENT_ID = -1L

    fun getSavedWakePosition(context: Context, documentId: Long? = null): Pair<Int, Long>? {
      val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      if (!prefs.contains(KEY_WAKE_MEDIA_INDEX)) return null
      val savedDocId = prefs.getLong(KEY_WAKE_DOCUMENT_ID, NO_DOCUMENT_ID)
      if (documentId != null && savedDocId != NO_DOCUMENT_ID && savedDocId != documentId) {
        return null
      }
      val index = prefs.getInt(KEY_WAKE_MEDIA_INDEX, 0).coerceAtLeast(0)
      val posMs = prefs.getLong(KEY_WAKE_POSITION_MS, 0L).coerceAtLeast(0L)
      return index to posMs
    }

    fun clearSavedWakePosition(context: Context) {
      context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .remove(KEY_WAKE_DOCUMENT_ID)
        .remove(KEY_WAKE_MEDIA_INDEX)
        .remove(KEY_WAKE_POSITION_MS)
        .apply()
    }
  }
}
