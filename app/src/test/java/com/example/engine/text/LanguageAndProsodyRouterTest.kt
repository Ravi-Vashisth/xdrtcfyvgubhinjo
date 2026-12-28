package com.example.engine.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanguageAndProsodyRouterTest {

  @Test
  fun `enforces 160 char upper bound by splitting long sentences at clauses and spaces`() {
    val longSentence =
      "When running neural text to speech models on mobile hardware with limited memory, " +
        "careful sentence segmentation ensures rapid first-audio playback, prevents thermal throttling, " +
        "and maintains natural rhythmic phrasing throughout the entire chapter."

    val chunks = LanguageAndProsodyRouter.route(longSentence)
    assertTrue("Expected multiple chunks", chunks.size >= 2)
    chunks.forEach { chunk ->
      assertTrue(
        "Chunk exceeded 160 chars (${chunk.text.length}): ${chunk.text}",
        chunk.text.length <= LanguageAndProsodyRouter.MAX_CHUNK_CHARS,
      )
    }
  }

  @Test
  fun `tags markdown and uppercase headings with expected prosody`() {
    val input =
      """
      # Chapter One
      
      EXECUTIVE SUMMARY
      
      Normal prose begins here.
      """.trimIndent()

    val chunks = LanguageAndProsodyRouter.route(input)
    assertEquals(3, chunks.size)

    assertEquals("Chapter One", chunks[0].text)
    assertEquals(VoiceRole.HEADING, chunks[0].voiceRole)
    assertEquals(700L, chunks[0].prePauseMs)
    assertEquals(0.93f, chunks[0].speedFactor, 0.001f)

    assertEquals("EXECUTIVE SUMMARY", chunks[1].text)
    assertEquals(VoiceRole.HEADING, chunks[1].voiceRole)
    assertEquals(700L, chunks[1].prePauseMs)
    assertEquals(0.93f, chunks[1].speedFactor, 0.001f)

    assertEquals(VoiceRole.NARRATION, chunks[2].voiceRole)
  }

  @Test
  fun `tags dialogue quotes and parenthetical speed factor while preserving book punctuation`() {
    val input =
      "She paused (considering the risk) and said, \"We leave at dawn.\""

    val chunks = LanguageAndProsodyRouter.route(input)
    val paren = chunks.first { it.text.contains("considering the risk") }
    assertEquals("(considering the risk)", paren.text)
    assertEquals(1.05f, paren.speedFactor, 0.001f)
    assertEquals(VoiceRole.NARRATION, paren.voiceRole)

    val dialogue = chunks.first { it.text.contains("We leave at dawn.") }
    assertEquals("\"We leave at dawn.\"", dialogue.text)
    assertEquals(VoiceRole.DIALOGUE, dialogue.voiceRole)

    val multiSentenceQuote =
      LanguageAndProsodyRouter.route("\"Wait here. Do not move!\" he called.")
    assertEquals(3, multiSentenceQuote.size)
    assertEquals("\"Wait here.", multiSentenceQuote[0].text)
    assertEquals(VoiceRole.DIALOGUE, multiSentenceQuote[0].voiceRole)
    assertEquals("Do not move!\"", multiSentenceQuote[1].text)
    assertEquals(VoiceRole.DIALOGUE, multiSentenceQuote[1].voiceRole)
    assertEquals("he called.", multiSentenceQuote[2].text)
    assertEquals(VoiceRole.NARRATION, multiSentenceQuote[2].voiceRole)
  }

  @Test
  fun `guards unclosed quotes protects initials numbered lists Hindi abbreviations and ellipses`() {
    val unclosed = LanguageAndProsodyRouter.route("He said \"hello there. She answered, \"hi!\"")
    assertEquals(
      "Unclosed quote must not swallow narration: $unclosed",
      VoiceRole.NARRATION,
      unclosed.first().voiceRole,
    )
    assertTrue(unclosed.any { it.voiceRole == VoiceRole.DIALOGUE && it.text == "\"hi!\"" })

    val initials = LanguageAndProsodyRouter.route("J. K. Rowling wrote fantasy novels.")
    assertEquals(1, initials.size)
    assertEquals("J. K. Rowling wrote fantasy novels.", initials[0].text)

    val numbered = LanguageAndProsodyRouter.route("1. First item arrives on time.")
    assertEquals(1, numbered.size)
    assertEquals("1. First item arrives on time.", numbered[0].text)

    val hindiAbbrev = LanguageAndProsodyRouter.route("श्री. शर्मा जी आए।")
    assertEquals(1, hindiAbbrev.size)
    assertEquals("श्री. शर्मा जी आए।", hindiAbbrev[0].text)
    assertEquals(ScriptType.DEVANAGARI, hindiAbbrev[0].script)

    val midEllipsis = LanguageAndProsodyRouter.route("Wait... he paused briefly.")
    assertEquals(1, midEllipsis.size)

    val endEllipsis = LanguageAndProsodyRouter.route("Wait... She opened the door.")
    assertEquals(2, endEllipsis.size)
    assertEquals("Wait...", endEllipsis[0].text)
    assertEquals("She opened the door.", endEllipsis[1].text)

    val legalAndRefAbbrevs =
      LanguageAndProsodyRouter.route(
        "Read Sec. 42, Art. 14, Fig. 3, Vol. 2, No. 5, Ch. 7, Para. 4, Cl. 2, and A vs. B carefully.",
      )
    assertEquals(
      "Legal/reference abbreviations must not trigger false sentence splits: $legalAndRefAbbrevs",
      1,
      legalAndRefAbbrevs.size,
    )
  }

  @Test
  fun `buildReaderParagraphs groups sentences cleanly and maps sentence indices to paragraph blocks`() {
    val routed =
      LanguageAndProsodyRouter.route(
        """
        # Chapter 1

        First sentence. Second sentence.

        She paused (thinking) and said, "Hello!"

        ${SpokenTextNormalizer.SCENE_BREAK_MARKER}

        After the break.
        """.trimIndent(),
      )

    val layout = com.example.ui.reader.buildReaderParagraphs(routed)
    assertEquals(4, layout.paragraphs.size)
    assertTrue(layout.paragraphs[0].isHeading)
    assertEquals("Chapter 1", layout.paragraphs[0].fullText)

    assertEquals("First sentence. Second sentence.", layout.paragraphs[1].fullText)
    assertEquals(2, layout.paragraphs[1].spans.size)

    assertEquals(
      "She paused (thinking) and said, \"Hello!\"",
      layout.paragraphs[2].fullText,
    )
    assertTrue(layout.paragraphs[3].hasSceneBreakBefore)
    assertEquals("After the break.", layout.paragraphs[3].fullText)

    // Verify paragraphIndexForSentence matches every span
    for (block in layout.paragraphs) {
      for (span in block.spans) {
        assertEquals(block.paragraphIndex, layout.paragraphIndexForSentence[span.chunkIndex])
        assertEquals(routed[span.chunkIndex].text, block.fullText.substring(span.start, span.end))
      }
    }
  }

  @Test
  fun `detects Latin Devanagari and mixed Hinglish scripts cleanly`() {
    val input =
      """
      नमस्ते दुनिया। यह हिंदी वाक्य है।

      Today we test mixed Hinglish। कल हम office जाएंगे।
      """.trimIndent()

    val chunks = LanguageAndProsodyRouter.route(input)
    assertEquals(ScriptType.DEVANAGARI, chunks[0].script)
    assertEquals(ScriptType.DEVANAGARI, chunks[1].script)
    assertEquals(ScriptType.LATIN, chunks[2].script)
    assertEquals(ScriptType.DEVANAGARI, chunks[3].script)
  }

  @Test
  fun `does not split sentences on arbitrary single newline wraps`() {
    val rawWrapped =
      "यह एक लंबी हिंदी\nपंक्ति है जो बीच में\nटूट गई है। दूसरी पंक्ति यहाँ है।"
    val chunks = LanguageAndProsodyRouter.route(rawWrapped)
    assertEquals("Expected exactly 2 sentences split at Purn Viraam, got: $chunks", 2, chunks.size)
    assertEquals("यह एक लंबी हिंदी पंक्ति है जो बीच में टूट गई है।", chunks[0].text)
    assertEquals("दूसरी पंक्ति यहाँ है।", chunks[1].text)

    val normalized = SpokenTextNormalizer.normalize(rawWrapped)
    val reflowedChunks = LanguageAndProsodyRouter.route(normalized)
    assertEquals(2, reflowedChunks.size)
    assertEquals("यह एक लंबी हिंदी पंक्ति है जो बीच में टूट गई है।", reflowedChunks[0].text)
    assertEquals("दूसरी पंक्ति यहाँ है।", reflowedChunks[1].text)
  }

  @Test
  fun `keeps normal sentences unsplit by default for full-sentence intonation`() {
    val short = "This sentence has exactly eight simple spoken words."
    val shortParts = com.example.engine.audio.AudioSynthesisQueue.splitSentenceIntoSynthesisChunks(short)
    assertEquals(1, shortParts.size)

    val long =
      "When the morning fog lifted across the harbor, the small ferry sounded its brass horn, and passengers stepped onto the wooden dock."
    val longParts = com.example.engine.audio.AudioSynthesisQueue.splitSentenceIntoSynthesisChunks(long)
    assertEquals(listOf(long), longParts)
  }

  @Test
  fun `reading styles apply distinct pitch speed multipliers and pause cadences`() {
    val narration = SpeechChunk("Ordinary line.", 1.0f, 0L, 200L, VoiceRole.NARRATION, ScriptType.LATIN)
    val dialogue = SpeechChunk("\"Hello there.\"", 1.0f, 150L, 280L, VoiceRole.DIALOGUE, ScriptType.LATIN)
    val heading = SpeechChunk("Chapter One", 0.93f, 700L, 450L, VoiceRole.HEADING, ScriptType.LATIN, isHeading = true)

    val (storySpeed, storyPitch) = ReadingStyleEngine.computePlaybackParameters(1.0f, ReadingStyle.STORYTELLER, narration.speedFactor)
    assertEquals(0.96f, storySpeed, 0.001f)
    assertEquals(0.98f, storyPitch, 0.001f)

    val (bedtimeSpeed, bedtimePitch) = ReadingStyleEngine.computePlaybackParameters(1.0f, ReadingStyle.BEDTIME_CALM, narration.speedFactor)
    assertEquals(0.86f, bedtimeSpeed, 0.001f)
    assertEquals(0.96f, bedtimePitch, 0.001f)

    val (reporterHeadingSpeed, reporterPitch) = ReadingStyleEngine.computePlaybackParameters(1.2f, ReadingStyle.REPORTER, heading.speedFactor)
    assertEquals(1.2f * 1.06f * 0.93f, reporterHeadingSpeed, 0.001f)
    assertEquals(1.01f, reporterPitch, 0.001f)

    val (clampedLow, _) = ReadingStyleEngine.computePlaybackParameters(0.5f, ReadingStyle.BEDTIME_CALM, 0.9f)
    assertEquals(0.65f, clampedLow, 0.001f)

    assertEquals(260L, ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.STORYTELLER, narration))
    assertEquals(550L, ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.STORYTELLER, dialogue))
    assertEquals(850L, ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.STORYTELLER, heading))
    assertEquals(480L, ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.STUDY_TUTOR, narration))
    assertEquals(550L, ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.BEDTIME_CALM, narration))
    assertEquals(180L, ReadingStyleEngine.resolvePostPauseMs(ReadingStyle.REPORTER, narration))
  }

  @Test
  fun `kokoro voice catalog maps v1_0 and v0_19 speakers accurately with Hindi beta badge`() {
    val v1 = com.example.engine.audio.KokoroVoiceCatalog.voicesForSpeakerCount(53)
    assertEquals(53, v1.size)
    assertEquals("Heart", com.example.engine.audio.KokoroVoiceCatalog.voiceFor(3, 53)?.name)
    assertEquals("George", com.example.engine.audio.KokoroVoiceCatalog.voiceFor(26, 53)?.name)
    val hindiVoices = v1.filter { it.group == com.example.engine.audio.KokoroVoiceGroup.HINDI }
    assertEquals(4, hindiVoices.size)
    assertTrue(hindiVoices.all { it.isBeta })
    assertEquals("Beta quality", com.example.engine.audio.KokoroVoiceGroup.HINDI.badge)

    val v019 = com.example.engine.audio.KokoroVoiceCatalog.voicesForSpeakerCount(11)
    assertEquals(11, v019.size)
    assertEquals("Emma", com.example.engine.audio.KokoroVoiceCatalog.voiceFor(7, 11)?.name)
    assertEquals("Lewis", com.example.engine.audio.KokoroVoiceCatalog.voiceFor(10, 11)?.name)

    // am_adam must be hidden from selectable grouped lists while legacy IDs map safely to am_michael
    val groupedV1Keys =
      com.example.engine.audio.KokoroVoiceCatalog.groupedVoices(53).flatMap { it.second }.map { it.key }
    val groupedV019Keys =
      com.example.engine.audio.KokoroVoiceCatalog.groupedVoices(11).flatMap { it.second }.map { it.key }
    assertTrue("am_adam must be hidden on v1.0", "am_adam" !in groupedV1Keys)
    assertTrue("am_adam must be hidden on v0.19", "am_adam" !in groupedV019Keys)
    assertEquals(16, com.example.engine.audio.KokoroVoiceCatalog.safeSelectableSpeakerId(11, 53))
    assertEquals(6, com.example.engine.audio.KokoroVoiceCatalog.safeSelectableSpeakerId(5, 11))
  }

  @Test
  fun `SpeechChunkCodec round-trips special characters Devanagari and metadata losslessly`() {
    val chunks =
      listOf(
        SpeechChunk(
          text = "Chapter One\tOverview\nLine two",
          speedFactor = 0.93f,
          prePauseMs = 700L,
          postPauseMs = 450L,
          voiceRole = VoiceRole.HEADING,
          script = ScriptType.LATIN,
          isParagraphEnd = true,
          isHeading = true,
          isSceneOrChapterBreak = true,
        ),
        SpeechChunk(
          text = "“यह ₹500 की किताब है।”",
          speedFactor = 1.0f,
          prePauseMs = 120L,
          postPauseMs = 300L,
          voiceRole = VoiceRole.DIALOGUE,
          script = ScriptType.DEVANAGARI,
          isParagraphEnd = false,
          isHeading = false,
          isSceneOrChapterBreak = false,
        ),
      )

    val encoded = SpeechChunkCodec.encode(chunks)
    val decoded = SpeechChunkCodec.decode(encoded)
    assertEquals(chunks, decoded)
  }

  @Test
  fun `pdf heading detection flags chapter patterns larger fonts and outline titles safely`() {
    assertEquals(
      "# Chapter 1: The Awakening",
      PdfCleanExtractor.formatPdfHeadingLine("Chapter 1: The Awakening", 11f, 11f),
    )
    assertEquals(
      "# अध्याय 1",
      PdfCleanExtractor.formatPdfHeadingLine("अध्याय 1", 11f, 11f),
    )
    assertEquals(
      "# Quiet Foundations",
      PdfCleanExtractor.formatPdfHeadingLine("Quiet Foundations", 14.5f, 11f),
    )
    assertEquals(
      "# Origins",
      PdfCleanExtractor.formatPdfHeadingLine(
        line = "Origins",
        lineFontSizePt = 11f,
        bodyMedianFontSizePt = 11f,
        outlineTitles = setOf(PdfCleanExtractor.normalizeHeadingKey("Origins")),
      ),
    )
    // Ordinary prose, pure numbers, and trailing-period sentences stay unprefixed
    assertEquals("42", PdfCleanExtractor.formatPdfHeadingLine("42", 18f, 11f))
    assertEquals("Page 12 of 90", PdfCleanExtractor.formatPdfHeadingLine("Page 12 of 90", 18f, 11f))
    assertEquals(
      "Part of the problem was timing.",
      PdfCleanExtractor.formatPdfHeadingLine("Part of the problem was timing.", 11f, 11f),
    )

    val routed =
      LanguageAndProsodyRouter.route(
        """
        # अध्याय 1

        पहली कहानी यहाँ से शुरू होती है।

        # Quiet Foundations

        Background details follow here.
        """.trimIndent(),
      )
    assertEquals(VoiceRole.HEADING, routed[0].voiceRole)
    assertEquals("अध्याय 1", routed[0].text)
    assertTrue(routed[0].isSceneOrChapterBreak)
    assertEquals(VoiceRole.HEADING, routed[2].voiceRole)
    assertEquals("Quiet Foundations", routed[2].text)
  }

  @Test
  fun `chapter index derives clean deduplicated entries matches active chapter and finds jump target`() {
    val sentences =
      buildList {
        add(SpeechChunk("Copyright 2026", 0.93f, 0L, 300L, VoiceRole.HEADING, isHeading = true))
        add(SpeechChunk("Copyright 2026", 0.93f, 0L, 300L, VoiceRole.HEADING, isHeading = true))
        repeat(6) { idx ->
          add(SpeechChunk("Front matter line $idx.", 1.0f, 0L, 200L, VoiceRole.NARRATION))
        }
        add(SpeechChunk(SpokenTextNormalizer.SCENE_BREAK_MARKER, 1.0f, 0L, 500L, VoiceRole.HEADING, isHeading = true))
        // Narration sentence ending before *** must not pollute the index
        add(SpeechChunk("She closed the wooden door behind her.", 1.0f, 0L, 1100L, VoiceRole.NARRATION, isSceneOrChapterBreak = true))
        add(
          SpeechChunk(
            text = "# Chapter 1: Into the Valley",
            speedFactor = 0.93f,
            prePauseMs = 700L,
            postPauseMs = 450L,
            voiceRole = VoiceRole.HEADING,
            isHeading = true,
            isSceneOrChapterBreak = true,
          ),
        )
        repeat(10) { idx ->
          add(SpeechChunk("Story sentence $idx.", 1.0f, 0L, 200L, VoiceRole.NARRATION))
        }
        add(
          SpeechChunk(
            text = "Chapter 2: The Ridge",
            speedFactor = 0.93f,
            prePauseMs = 700L,
            postPauseMs = 450L,
            voiceRole = VoiceRole.HEADING,
            isHeading = true,
            isSceneOrChapterBreak = true,
          ),
        )
      }

    val index = com.example.ui.reader.buildChapterIndex(sentences)
    assertEquals(3, index.size)
    assertEquals("Copyright 2026", index[0].title)
    assertEquals(0, index[0].chunkIndex)
    assertEquals("Chapter 1: Into the Valley", index[1].title)
    assertEquals(10, index[1].chunkIndex)
    assertTrue(index[1].isMajorChapter)
    assertEquals("Chapter 2: The Ridge", index[2].title)

    assertEquals(0, com.example.ui.reader.findActiveChapterIndex(index, currentSentenceIndex = 4))
    assertEquals(1, com.example.ui.reader.findActiveChapterIndex(index, currentSentenceIndex = 10))
    assertEquals(1, com.example.ui.reader.findActiveChapterIndex(index, currentSentenceIndex = 18))
    assertEquals(2, com.example.ui.reader.findActiveChapterIndex(index, currentSentenceIndex = 21))

    val jumpTarget = com.example.ui.reader.findFirstMainChapterTarget(index, minChunkIndex = 8)
    assertEquals(10, jumpTarget?.chunkIndex)
    assertEquals("Chapter 1: Into the Valley", jumpTarget?.title)
  }

  @Test
  fun `protected abbreviations keep month country title and Hindi abbreviations unsplit`() {
    assertEquals(1, LanguageAndProsodyRouter.route("Jan. 5 report on u.s. policy arrived.").size)
    assertEquals(1, LanguageAndProsodyRouter.route("Dr. Rao checked पृ.सं. 4 yesterday.").size)
  }
}
