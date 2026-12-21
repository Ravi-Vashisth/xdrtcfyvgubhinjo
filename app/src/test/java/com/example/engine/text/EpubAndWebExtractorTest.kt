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
}
