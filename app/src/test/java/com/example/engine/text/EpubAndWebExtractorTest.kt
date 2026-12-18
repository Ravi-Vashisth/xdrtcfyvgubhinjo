package com.example.engine.text

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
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
}
