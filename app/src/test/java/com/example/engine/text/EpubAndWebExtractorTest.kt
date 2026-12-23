package com.example.engine.text

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubAndWebExtractorTest {

  @Test
  fun `parseWebUrl strips navigation footer and scripts while preserving article text`() {
    val html =
      """
      <!DOCTYPE html>
      <html>
        <head><title>Offline Audio Readers</title><script>console.log('ad');</script></head>
        <body>
          <header><nav><a href="/">Home</a><a href="/pricing">Pricing</a></nav></header>
          <main>
            <article>
              <h1>Offline Audio Readers</h1>
              <p>On-device neural speech synthesis keeps every document private and responsive even on airplanes.</p>
              <p>Using small quantized models eliminates server latency and recurring cloud bills for everyday reading.</p>
            </article>
          </main>
          <footer>Copyright 2026 Example Nav Footer</footer>
        </body>
      </html>
      """.trimIndent()

    val extracted = EpubAndWebExtractor.parseWebUrl(html)
    assertTrue(extracted, extracted.contains("Offline Audio Readers"))
    assertTrue(extracted, extracted.contains("On-device neural speech synthesis"))
    assertFalse(extracted, extracted.contains("console.log"))
    assertFalse(extracted, extracted.contains("Pricing"))
    assertFalse(extracted, extracted.contains("Copyright 2026 Example Nav Footer"))
  }

  @Test
  fun `parseEpub reads OEBPS chapters in spine order from InputStream`() {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
      // Deliberately write chapter2 before chapter1 to verify spine ordering is respected
      zip.putNextEntry(ZipEntry("OEBPS/Text/chapter2.xhtml"))
      zip.write("<html><body><h2>Chapter Two</h2><p>Second chapter body.</p></body></html>".toByteArray())
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OEBPS/Text/chapter1.xhtml"))
      zip.write("<html><body><h1>Chapter One</h1><p>First chapter body.</p></body></html>".toByteArray())
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("META-INF/container.xml"))
      zip.write(
        """
        <?xml version="1.0"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OEBPS/content.opf"))
      zip.write(
        """
        <?xml version="1.0" encoding="utf-8"?>
        <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
          <manifest>
            <item id="ch2" href="Text/chapter2.xhtml" media-type="application/xhtml+xml"/>
            <item id="ch1" href="Text/chapter1.xhtml" media-type="application/xhtml+xml"/>
          </manifest>
          <spine>
            <itemref idref="ch1"/>
            <itemref idref="ch2"/>
          </spine>
        </package>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()
    }

    val chapters = EpubAndWebExtractor.parseEpub(ByteArrayInputStream(out.toByteArray()))
    assertEquals(2, chapters.size)
    assertTrue(chapters[0], chapters[0].contains("Chapter One"))
    assertTrue(chapters[0], chapters[0].contains("First chapter body."))
    assertTrue(chapters[1], chapters[1].contains("Chapter Two"))
    assertTrue(chapters[1], chapters[1].contains("Second chapter body."))
  }

  @Test
  fun `resolveRelativePath handles parent traversal dot segments root clamping fragments and spaces`() {
    assertEquals(
      "OEBPS/Text/chapter1.xhtml",
      EpubAndWebExtractor.resolveRelativePath("OEBPS/meta", "../Text/chapter1.xhtml"),
    )
    assertEquals(
      "Text/chapter1.xhtml",
      EpubAndWebExtractor.resolveRelativePath("OEBPS/meta", "../../Text/chapter1.xhtml"),
    )
    assertEquals(
      "OEBPS/meta/chapter1.xhtml",
      EpubAndWebExtractor.resolveRelativePath("OEBPS/meta", "./chapter1.xhtml"),
    )
    assertEquals(
      "OPS/chapter1.xhtml",
      EpubAndWebExtractor.resolveRelativePath("OEBPS/meta", "/OPS/chapter1.xhtml"),
    )
    assertEquals(
      "OEBPS/Text/chapter1.xhtml",
      EpubAndWebExtractor.resolveRelativePath("OEBPS/meta", "../Text/chapter1.xhtml#sec-2?lang=en"),
    )
    assertEquals(
      "a.xhtml",
      EpubAndWebExtractor.resolveRelativePath("OEBPS", "../../../a.xhtml"),
    )
    assertEquals(
      "OEBPS/Text/My Chapter 1.xhtml",
      EpubAndWebExtractor.resolveRelativePath("OEBPS/meta", "../Text/My Chapter 1.xhtml"),
    )
  }

  @Test
  fun `parseEpub resolves parent-directory hrefs from nested content opf`() {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
      zip.putNextEntry(ZipEntry("META-INF/container.xml"))
      zip.write(
        """
        <?xml version="1.0"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="OEBPS/meta/content.opf" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OEBPS/meta/content.opf"))
      zip.write(
        """
        <?xml version="1.0" encoding="utf-8"?>
        <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
          <manifest>
            <item id="ch1" href="../Text/chapter1.xhtml#start" media-type="application/xhtml+xml"/>
            <item id="ch2" href="../Text/chapter2.xhtml" media-type="application/xhtml+xml"/>
          </manifest>
          <spine>
            <itemref idref="ch1"/>
            <itemref idref="ch2"/>
          </spine>
        </package>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OEBPS/Text/chapter1.xhtml"))
      zip.write("<html><body><h1>Nested Chapter One</h1><p>Resolved via parent traversal.</p></body></html>".toByteArray())
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OEBPS/Text/chapter2.xhtml"))
      zip.write("<html><body><h2>Nested Chapter Two</h2><p>Second nested body.</p></body></html>".toByteArray())
      zip.closeEntry()
    }

    val chapters = EpubAndWebExtractor.parseEpub(ByteArrayInputStream(out.toByteArray()))
    assertEquals(2, chapters.size)
    assertTrue(chapters[0], chapters[0].contains("Nested Chapter One"))
    assertTrue(chapters[1], chapters[1].contains("Nested Chapter Two"))
  }

  @Test
  fun `validatePublicWebUrl rejects unsafe schemes local hosts and private IPs while allowing public IPs`() {
    assertTrue(EpubAndWebExtractor.hasExplicitScheme("file:///etc/passwd"))
    assertTrue(EpubAndWebExtractor.hasExplicitScheme("javascript:alert(1)"))
    assertTrue(EpubAndWebExtractor.hasExplicitScheme("ftp://example.com/a"))
    assertFalse(EpubAndWebExtractor.hasExplicitScheme("example.com/article"))

    val blockedUrls =
      listOf(
        "file:///etc/passwd",
        "javascript:alert(1)",
        "ftp://example.com/file.txt",
        "http://localhost/admin",
        "https://sub.localhost/info",
        "http://printer.local/status",
        "http://127.0.0.1:8080/health",
        "http://10.0.0.5/internal",
        "http://172.16.0.1/router",
        "http://192.168.1.10/",
        "http://169.254.169.254/latest/meta-data/",
        "http://100.64.0.1/",
        "http://[::1]/",
        "http://[fc00::1]/",
        "http://[::ffff:127.0.0.1]/",
      )
    for (url in blockedUrls) {
      val failed = runCatching { EpubAndWebExtractor.validatePublicWebUrl(url) }.isFailure
      assertTrue("Expected blocked URL: $url", failed)
    }

    assertTrue(EpubAndWebExtractor.isBlockedHostLiteral("LOCALHOST."))
    assertTrue(EpubAndWebExtractor.isBlockedHostLiteral("foo.local"))
    assertFalse(EpubAndWebExtractor.isBlockedHostLiteral("example.com"))

    assertTrue(EpubAndWebExtractor.isBlockedIpAddress(InetAddress.getByName("127.0.0.1")))
    assertTrue(EpubAndWebExtractor.isBlockedIpAddress(InetAddress.getByName("10.1.2.3")))
    assertTrue(EpubAndWebExtractor.isBlockedIpAddress(InetAddress.getByName("100.64.0.1")))
    assertTrue(EpubAndWebExtractor.isBlockedIpAddress(InetAddress.getByName("169.254.169.254")))
    assertTrue(EpubAndWebExtractor.isBlockedIpAddress(InetAddress.getByName("172.16.0.1")))
    assertTrue(EpubAndWebExtractor.isBlockedIpAddress(InetAddress.getByName("192.168.1.10")))
    assertTrue(EpubAndWebExtractor.isBlockedIpAddress(InetAddress.getByName("0.0.0.0")))
    assertTrue(EpubAndWebExtractor.isBlockedIpAddress(InetAddress.getByName("::1")))
    assertTrue(EpubAndWebExtractor.isBlockedIpAddress(InetAddress.getByName("fc00::1")))
    assertFalse(EpubAndWebExtractor.isBlockedIpAddress(InetAddress.getByName("93.184.216.34")))

    val allowed = EpubAndWebExtractor.validatePublicWebUrl("https://93.184.216.34/article")
    assertEquals("https", allowed.protocol)
    assertEquals("93.184.216.34", allowed.host)
  }

  @Test
  fun `parseWebUrl returns empty string for title-only stub HTML`() {
    val stubHtml =
      """
      <!DOCTYPE html>
      <html>
        <head><title>404 Not Found</title></head>
        <body><nav><a href="/">Home</a></nav><script>var x = 1;</script></body>
      </html>
      """.trimIndent()
    assertEquals("", EpubAndWebExtractor.parseWebUrl(stubHtml))
  }

  @Test
  fun `parseEpub rejects archive exceeding uncompressed byte limit`() {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
      zip.putNextEntry(ZipEntry("OEBPS/ch1.xhtml"))
      zip.write(("<html><body><p>" + "A".repeat(4_096) + "</p></body></html>").toByteArray())
      zip.closeEntry()
    }

    val error =
      runCatching {
        EpubAndWebExtractor.parseEpub(
          epubInputStream = ByteArrayInputStream(out.toByteArray()),
          maxUncompressedBytes = 1_024L,
        )
      }.exceptionOrNull()
    assertTrue(error is IllegalStateException)
    assertTrue(error!!.message!!.contains("100 MB uncompressed safety limit"))
  }

  @Test
  fun `parseEpub rejects archive exceeding extracted character limit`() {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
      zip.putNextEntry(ZipEntry("OEBPS/ch1.xhtml"))
      zip.write(("<html><body><p>" + "Word ".repeat(200) + "</p></body></html>").toByteArray())
      zip.closeEntry()
    }

    val error =
      runCatching {
        EpubAndWebExtractor.parseEpub(
          epubInputStream = ByteArrayInputStream(out.toByteArray()),
          maxExtractedChars = 200,
        )
      }.exceptionOrNull()
    assertTrue(error is IllegalStateException)
    assertTrue(error!!.message!!.contains("15 MB text limit"))
  }

  @Test
  fun `parseEpub injects markdown chapter headings from nav xhtml and toc ncx and strips hash before speech`() {
    // EPUB 3 nav.xhtml + title fallback (no <h1> inside chapter bodies)
    val epub3Out = ByteArrayOutputStream()
    ZipOutputStream(epub3Out).use { zip ->
      zip.putNextEntry(ZipEntry("META-INF/container.xml"))
      zip.write(
        """
        <?xml version="1.0"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OEBPS/content.opf"))
      zip.write(
        """
        <?xml version="1.0" encoding="utf-8"?>
        <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
          <manifest>
            <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
            <item id="ch1" href="Text/ch1.xhtml" media-type="application/xhtml+xml"/>
            <item id="ch2" href="Text/ch2.xhtml" media-type="application/xhtml+xml"/>
          </manifest>
          <spine>
            <itemref idref="ch1"/>
            <itemref idref="ch2"/>
          </spine>
        </package>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OEBPS/nav.xhtml"))
      zip.write(
        """
        <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
          <body>
            <nav epub:type="toc">
              <ol>
                <li><a href="Text/ch1.xhtml#start">Chapter 1: Dawn Over the Harbor</a></li>
              </ol>
            </nav>
          </body>
        </html>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OEBPS/Text/ch1.xhtml"))
      zip.write("<html><body><p>Mist rolled quietly over the wooden piers.</p></body></html>".toByteArray())
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OEBPS/Text/ch2.xhtml"))
      zip.write("<html><head><title>Epilogue: Calm Waters</title></head><body><p>The harbor slept beneath the stars.</p></body></html>".toByteArray())
      zip.closeEntry()
    }

    val epub3Chapters = EpubAndWebExtractor.parseEpub(ByteArrayInputStream(epub3Out.toByteArray()))
    assertEquals(2, epub3Chapters.size)
    assertTrue(epub3Chapters[0].startsWith("# Chapter 1: Dawn Over the Harbor\n\n"))
    assertTrue(epub3Chapters[1].startsWith("# Epilogue: Calm Waters\n\n"))

    val routed = LanguageAndProsodyRouter.route(epub3Chapters.joinToString("\n\n"))
    val headings = routed.filter { it.voiceRole == VoiceRole.HEADING }
    assertEquals(2, headings.size)
    assertEquals("Chapter 1: Dawn Over the Harbor", headings[0].text)
    assertFalse(headings[0].text.contains("#"))
    assertTrue(headings[0].isSceneOrChapterBreak)
    assertEquals("Epilogue: Calm Waters", headings[1].text)
    assertTrue(headings[1].isSceneOrChapterBreak)

    // EPUB 2 toc.ncx fallback
    val epub2Out = ByteArrayOutputStream()
    ZipOutputStream(epub2Out).use { zip ->
      zip.putNextEntry(ZipEntry("META-INF/container.xml"))
      zip.write(
        """
        <?xml version="1.0"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="OPS/book.opf" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OPS/book.opf"))
      zip.write(
        """
        <?xml version="1.0" encoding="utf-8"?>
        <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
          <manifest>
            <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
            <item id="p1" href="part1.xhtml" media-type="application/xhtml+xml"/>
          </manifest>
          <spine toc="ncx">
            <itemref idref="p1"/>
          </spine>
        </package>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OPS/toc.ncx"))
      zip.write(
        """
        <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/">
          <navMap>
            <navPoint id="np1" playOrder="1">
              <navLabel><text>Prologue: The First Signal</text></navLabel>
              <content src="part1.xhtml"/>
            </navPoint>
          </navMap>
        </ncx>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OPS/part1.xhtml"))
      zip.write("<html><body><p>A faint bell rang twice in the night.</p></body></html>".toByteArray())
      zip.closeEntry()
    }

    val epub2Chapters = EpubAndWebExtractor.parseEpub(ByteArrayInputStream(epub2Out.toByteArray()))
    assertEquals(1, epub2Chapters.size)
    assertTrue(epub2Chapters[0].startsWith("# Prologue: The First Signal\n\n"))
  }

  @Test
  fun `normalizeWebArticleUrl upgrades http to https and adds https when scheme is omitted`() {
    assertEquals(
      "https://example.com/essay?id=42",
      EpubAndWebExtractor.normalizeWebArticleUrl("http://example.com/essay?id=42"),
    )
    assertEquals(
      "https://Example.com/Essay",
      EpubAndWebExtractor.normalizeWebArticleUrl("  HTTP://Example.com/Essay  "),
    )
    assertEquals(
      "https://example.com/post",
      EpubAndWebExtractor.normalizeWebArticleUrl("example.com/post"),
    )
    assertEquals(
      "https://example.com/secure",
      EpubAndWebExtractor.normalizeWebArticleUrl("https://example.com/secure"),
    )
    assertEquals(
      "ftp://example.com/file",
      EpubAndWebExtractor.normalizeWebArticleUrl("ftp://example.com/file"),
    )
  }

  @Test
  fun `parseWebUrl rejects short and paywall or JS stubs while accepting full articles over 600 chars`() {
    val paywallHtml =
      """
      <!DOCTYPE html>
      <html>
        <head><title>Exclusive Report</title></head>
        <body>
          <article>
            <h1>Exclusive Report</h1>
            <p>This story has a lot of introductory context for visitors browsing online today, including a preview summary that is longer than two hundred characters in total length. Subscribe to continue reading the full investigative analysis and member commentary.</p>
          </article>
        </body>
      </html>
      """.trimIndent()
    val paywallError = runCatching { EpubAndWebExtractor.parseWebUrl(paywallHtml) }.exceptionOrNull()
    assertTrue(paywallError is IllegalStateException)
    assertEquals(
      "This page looks like a paywall or JavaScript-only site. Try pasting the text instead.",
      paywallError?.message,
    )

    val shortHtml =
      """
      <!DOCTYPE html>
      <html>
        <head><title>Notice</title></head>
        <body><article><p>Loading page content.</p></article></body>
      </html>
      """.trimIndent()
    val shortError = runCatching { EpubAndWebExtractor.parseWebUrl(shortHtml) }.exceptionOrNull()
    assertTrue(shortError is IllegalStateException)
    assertEquals(
      "This page looks like a paywall or JavaScript-only site. Try pasting the text instead.",
      shortError?.message,
    )

    val longBody =
      "Offline audio reading lets users listen to long technical essays and books privately without relying on remote cloud synthesis servers or intermittent mobile data connections. ".repeat(
        5,
      )
    val validLongHtml =
      """
      <!DOCTYPE html>
      <html>
        <head><title>Long Technical Essay</title></head>
        <body><article><h1>Long Technical Essay</h1><p>$longBody</p></article></body>
      </html>
      """.trimIndent()
    val extracted = EpubAndWebExtractor.parseWebUrl(validLongHtml)
    assertTrue(extracted.length > 600)
    assertTrue(extracted, extracted.contains("Offline audio reading lets users listen"))
  }

  @Test
  fun `resolveRelativePathWithFragment preserves fragment while blocking Zip-Slip traversal`() {
    val resolved =
      EpubAndWebExtractor.resolveRelativePathWithFragment(
        baseDir = "OEBPS/nav",
        href = "../../../Text/book.xhtml#ch-2?mode=read",
      )
    assertEquals("Text/book.xhtml", resolved.entryPath)
    assertEquals("ch-2", resolved.fragment)
    assertEquals("Text/book.xhtml#ch-2", resolved.fullHref)

    // Existing fragment-stripping contract for ZIP lookups stays unchanged.
    assertEquals(
      "Text/book.xhtml",
      EpubAndWebExtractor.resolveRelativePath("OEBPS/nav", "../../../Text/book.xhtml#ch-2"),
    )
  }

  @Test
  fun `parseEpub preserves all #fragment TOC entries inside single-XHTML multi-chapter EPUBs`() {
    val epubOut = ByteArrayOutputStream()
    ZipOutputStream(epubOut).use { zip ->
      zip.putNextEntry(ZipEntry("META-INF/container.xml"))
      zip.write(
        """
        <?xml version="1.0"?>
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles>
            <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
          </rootfiles>
        </container>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OEBPS/content.opf"))
      zip.write(
        """
        <?xml version="1.0" encoding="utf-8"?>
        <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
          <manifest>
            <item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
            <item id="book" href="Text/book.xhtml" media-type="application/xhtml+xml"/>
          </manifest>
          <spine>
            <itemref idref="book"/>
          </spine>
        </package>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OEBPS/nav.xhtml"))
      zip.write(
        """
        <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
          <body>
            <nav epub:type="toc">
              <ol>
                <li><a href="Text/book.xhtml#ch1">Chapter 1: Dawn</a></li>
                <li><a href="Text/book.xhtml#ch2">Chapter 2: Midday Crossing</a></li>
                <li><a href="Text/book.xhtml#ch3">Chapter 3: Lanterns at Dusk</a></li>
              </ol>
            </nav>
          </body>
        </html>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()

      zip.putNextEntry(ZipEntry("OEBPS/Text/book.xhtml"))
      zip.write(
        """
        <html>
          <body>
            <section id="ch1"><p>Morning mist drifted over the river.</p></section>
            <section id="ch2"><p>Sunlit boats crossed the wide channel.</p></section>
            <section id="ch3"><p>Warm lanterns glowed along the pier.</p></section>
          </body>
        </html>
        """.trimIndent().toByteArray(),
      )
      zip.closeEntry()
    }

    val chapters = EpubAndWebExtractor.parseEpub(ByteArrayInputStream(epubOut.toByteArray()))
    assertEquals(1, chapters.size)
    val text = chapters.single()
    assertTrue(text, text.contains("# Chapter 1: Dawn"))
    assertTrue(text, text.contains("# Chapter 2: Midday Crossing"))
    assertTrue(text, text.contains("# Chapter 3: Lanterns at Dusk"))

    val routed = LanguageAndProsodyRouter.route(text)
    val tocIndex = com.example.ui.reader.buildChapterIndex(routed)
    assertEquals(3, tocIndex.size)
    assertEquals(listOf("Chapter 1: Dawn", "Chapter 2: Midday Crossing", "Chapter 3: Lanterns at Dusk"), tocIndex.map { it.title })
    assertTrue(tocIndex[0].chunkIndex < tocIndex[1].chunkIndex)
    assertTrue(tocIndex[1].chunkIndex < tocIndex[2].chunkIndex)
  }
}
