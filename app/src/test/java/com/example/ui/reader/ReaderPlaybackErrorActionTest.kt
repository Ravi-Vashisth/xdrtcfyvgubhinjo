package com.example.ui.reader

import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderPlaybackErrorActionTest {

  @Test
  fun `decidePlaybackErrorAction retries once then skips and stops cleanly at end`() {
    // First failure retries failing chunk once
    assertEquals(
      PlaybackErrorAction.RETRY_CURRENT,
      ReaderPlayerViewModel.decidePlaybackErrorAction(
        failedIndex = 2,
        totalSentences = 5,
        alreadyRetriedIndex = null,
      ),
    )

    // Failure on a different index also gets its own single retry
    assertEquals(
      PlaybackErrorAction.RETRY_CURRENT,
      ReaderPlayerViewModel.decidePlaybackErrorAction(
        failedIndex = 3,
        totalSentences = 5,
        alreadyRetriedIndex = 2,
      ),
    )

    // Second failure on the same non-final index skips to the next sentence
    assertEquals(
      PlaybackErrorAction.SKIP_TO_NEXT,
      ReaderPlayerViewModel.decidePlaybackErrorAction(
        failedIndex = 2,
        totalSentences = 5,
        alreadyRetriedIndex = 2,
      ),
    )

    // Second failure on the final sentence stops cleanly without looping
    assertEquals(
      PlaybackErrorAction.STOP_WITH_ERROR,
      ReaderPlayerViewModel.decidePlaybackErrorAction(
        failedIndex = 4,
        totalSentences = 5,
        alreadyRetriedIndex = 4,
      ),
    )

    // Empty sentence list always stops with error
    assertEquals(
      PlaybackErrorAction.STOP_WITH_ERROR,
      ReaderPlayerViewModel.decidePlaybackErrorAction(
        failedIndex = 0,
        totalSentences = 0,
        alreadyRetriedIndex = null,
      ),
    )
  }
}
