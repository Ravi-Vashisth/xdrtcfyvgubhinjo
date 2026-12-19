package com.example.engine.text

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.zip.ZipFile
import net.dankito.readability4j.Readability4J
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

/**
 * Extracts clean readable prose from Web HTML (via Readability4J + Jsoup) and EPUB archives
 * (via streaming scratch file + ZipFile sequential chapter parsing).
 */
object EpubAndWebExtractor {

  private const val IO_BUFFER_BYTES = 8192
  private const val DEFAULT_BASE_URL = "https://localhost/"
  private const val NOISE_SELECTOR = "script, style, noscript, nav, header, footer, aside, form"
  private const val BLOCK_SELECTOR = "h1, h2, h3, h4, h5, h6, p, li, blockquote"
  private val EXPLICIT_SCHEME_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:""")

  fun hasExplicitScheme(rawUrl: String): Boolean =
    EXPLICIT_SCHEME_REGEX.containsMatchIn(rawUrl.trim())

  /**
   * Validates that [rawUrl] uses http/https and resolves only to public unicast IP addresses.
   * Rejects loopback, private RFC1918, link-local, CGNAT, multicast, reserved, and IPv6 ULA targets.
   */
  fun validatePublicWebUrl(rawUrl: String): URL {
    val trimmed = rawUrl.trim()
    val uri = runCatching { URI(trimmed) }.getOrNull()
      ?: throw IllegalArgumentException("Invalid web link URL")
    val scheme = uri.scheme?.lowercase(Locale.US)
    if (scheme != "http" && scheme != "https") {
      throw IllegalArgumentException("Only http and https web links are supported")
    }
    val rawHost = uri.host?.trim()?.takeIf { it.isNotEmpty() }
      ?: throw IllegalArgumentException("Web link is missing a valid host")
    val host = rawHost.removePrefix("[").removeSuffix("]")
    if (isBlockedHostLiteral(host)) {
      throw IllegalArgumentException("Local and private network links are not allowed")
    }
    val addresses =
      runCatching { InetAddress.getAllByName(host) }
        .getOrElse { throw IllegalArgumentException("Unable to resolve host: $host", it) }
    if (addresses.isEmpty() || addresses.any { isBlockedIpAddress(it) }) {
      throw IllegalArgumentException("Local and private network links are not allowed")
    }
    return uri.toURL()
  }

  internal fun isBlockedHostLiteral(host: String): Boolean {
    val normalized = host.trim().removePrefix("[").removeSuffix("]").trimEnd('.').lowercase(Locale.US)
    if (normalized.isEmpty()) return true
    return normalized == "localhost" ||
      normalized.endsWith(".localhost") ||
      normalized.endsWith(".local") ||
      normalized == "localhost.localdomain" ||
      normalized == "ip6-localhost" ||
      normalized == "ip6-loopback"
  }

  internal fun isBlockedIpAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress ||
      address.isLoopbackAddress ||
      address.isLinkLocalAddress ||
      address.isSiteLocalAddress ||
      address.isMulticastAddress
    ) {
      return true
    }
    return when (address) {
      is Inet4Address -> isBlockedIpv4Bytes(address.address)
      is Inet6Address -> {
        val bytes = address.address
        // IPv6 Unique Local Address (fc00::/7)
        if ((bytes[0].toInt() and 0xFE) == 0xFC) return true
        // IPv4-mapped IPv6 address (::ffff:a.b.c.d)
        val isIpv4Mapped =
          bytes.size == 16 &&
            (0..9).all { bytes[it].toInt() == 0 } &&
            (bytes[10].toInt() and 0xFF) == 0xFF &&
            (bytes[11].toInt() and 0xFF) == 0xFF
        if (isIpv4Mapped) {
          isBlockedIpv4Bytes(bytes.copyOfRange(12, 16))
        } else {
          false
        }
      }
      else -> false
    }
  }

  private fun isBlockedIpv4Bytes(bytes: ByteArray): Boolean {
    if (bytes.size != 4) return true
    val b0 = bytes[0].toInt() and 0xFF
    val b1 = bytes[1].toInt() and 0xFF
    return when {
      b0 == 0 -> true // 0.0.0.0/8 "this network"
      b0 == 10 -> true // 10.0.0.0/8 private
      b0 == 100 && (b1 in 64..127) -> true // 100.64.0.0/10 carrier-grade NAT
      b0 == 127 -> true // 127.0.0.0/8 loopback
      b0 == 169 && b1 == 254 -> true // 169.254.0.0/16 link-local / cloud metadata
      b0 == 172 && (b1 in 16..31) -> true // 172.16.0.0/12 private
      b0 == 192 && b1 == 168 -> true // 192.168.0.0/16 private
      b0 >= 224 -> true // 224.0.0.0/4 multicast & 240.0.0.0/4 reserved
      else -> false
    }
  }

  fun parseWebUrl(
    html: String,
    baseUrl: String = DEFAULT_BASE_URL,
  ): String {
    if (html.isBlank()) return ""

    val article = Readability4J(baseUrl, html).parse()
    val articleTitle = article.title?.trim().orEmpty()
    val contentHtml = article.content

    val bodyText =
      if (!contentHtml.isNullOrBlank()) {
        extractReadableBlocks(Jsoup.parse(contentHtml))
      } else {
        val fallbackDoc = Jsoup.parse(html)
        extractReadableBlocks(fallbackDoc)
      }.ifBlank {
        article.textContent?.trim().orEmpty()
      }

    if (bodyText.isBlank()) return articleTitle

    return if (articleTitle.isNotEmpty() && !bodyText.startsWith("# $articleTitle") && !bodyText.startsWith(articleTitle)) {
      "# $articleTitle\n\n$bodyText"
    } else {
      bodyText
    }
  }

  fun parseEpub(epubInputStream: InputStream): List<String> {
    val tempFile = File.createTempFile("folio_epub_", ".epub")
    try {
      epubInputStream.use { input ->
        FileOutputStream(tempFile).use { output ->
          input.copyTo(output, bufferSize = IO_BUFFER_BYTES)
        }
      }
      return parseEpub(tempFile)
    } finally {
      runCatching { tempFile.delete() }
    }
  }

  fun parseEpub(epubFile: File): List<String> {
    if (!epubFile.isFile || !epubFile.canRead()) return emptyList()

    ZipFile(epubFile).use { zip ->
      val opfPath = resolveOpfPath(zip)
      val chapterPaths =
        if (opfPath != null) {
          resolveSpineChapterPaths(zip, opfPath)
        } else {
          fallbackHtmlEntryPaths(zip)
        }

      val chapters = ArrayList<String>(chapterPaths.size)
      for (entryPath in chapterPaths) {
        val entry = findZipEntry(zip, entryPath) ?: continue
        val chapterText =
          zip.getInputStream(entry).use { chapterStream ->
            val doc = Jsoup.parse(chapterStream, Charsets.UTF_8.name(), "")
            extractReadableBlocks(doc)
          }
        if (chapterText.isNotBlank()) {
          chapters.add(chapterText)
        }
      }
      return chapters
    }
  }

  private fun resolveOpfPath(zip: ZipFile): String? {
    val containerEntry = zip.getEntry("META-INF/container.xml") ?: return null
    return zip.getInputStream(containerEntry).use { stream ->
      val doc = Jsoup.parse(stream, Charsets.UTF_8.name(), "", Parser.xmlParser())
      doc.selectFirst("rootfile[full-path]")?.attr("full-path")?.trim()?.takeIf { it.isNotEmpty() }
    }
  }

  private fun resolveSpineChapterPaths(zip: ZipFile, opfPath: String): List<String> {
    val opfEntry = findZipEntry(zip, opfPath) ?: return fallbackHtmlEntryPaths(zip)
    val opfBaseDir = opfPath.substringBeforeLast('/', missingDelimiterValue = "")

    return zip.getInputStream(opfEntry).use { stream ->
      val doc = Jsoup.parse(stream, Charsets.UTF_8.name(), "", Parser.xmlParser())

      val manifestHrefById = HashMap<String, String>()
      for (item in doc.select("manifest > item")) {
        val id = item.attr("id").trim()
        val href = item.attr("href").trim()
        val mediaType = item.attr("media-type").trim()
        if (id.isNotEmpty() && href.isNotEmpty() && isHtmlMediaType(mediaType, href)) {
          manifestHrefById[id] = resolveRelativePath(opfBaseDir, href)
        }
      }

      val spinePaths = mutableListOf<String>()
      for (itemRef in doc.select("spine > itemref")) {
        val idRef = itemRef.attr("idref").trim()
        val resolved = manifestHrefById[idRef]
        if (resolved != null) {
          spinePaths.add(resolved)
        }
      }

      spinePaths.ifEmpty { fallbackHtmlEntryPaths(zip) }
    }
  }

  private fun fallbackHtmlEntryPaths(zip: ZipFile): List<String> {
    val entries = mutableListOf<String>()
    val enumEntries = zip.entries()
    while (enumEntries.hasMoreElements()) {
      val entry = enumEntries.nextElement()
      if (!entry.isDirectory && isHtmlPath(entry.name)) {
        entries.add(entry.name)
      }
    }
    entries.sort()
    return entries
  }

  private fun findZipEntry(zip: ZipFile, path: String) =
    zip.getEntry(path)
      ?: runCatching { URLDecoder.decode(path, Charsets.UTF_8.name()) }
        .getOrNull()
        ?.let { decoded -> zip.getEntry(decoded) }

  internal fun resolveRelativePath(baseDir: String, href: String): String {
    val cleanHref = href.substringBefore('#').substringBefore('?').trim()
    if (cleanHref.isEmpty()) return ""
    val combined =
      when {
        cleanHref.startsWith("/") -> cleanHref.trimStart('/')
        baseDir.isEmpty() -> cleanHref
        else -> "${baseDir.trim('/')}/$cleanHref"
      }
    val segments = ArrayDeque<String>()
    for (part in combined.split('/')) {
      when {
        part.isEmpty() || part == "." -> continue
        part == ".." -> if (segments.isNotEmpty()) segments.removeLast()
        else -> segments.addLast(part)
      }
    }
    return segments.joinToString("/")
  }

  private fun isHtmlMediaType(mediaType: String, href: String): Boolean {
    return mediaType.contains("xhtml", ignoreCase = true) ||
      mediaType.contains("html", ignoreCase = true) ||
      (mediaType.isEmpty() && isHtmlPath(href))
  }

  private fun isHtmlPath(path: String): Boolean {
    val lower = path.lowercase()
    return lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")
  }

  private fun extractReadableBlocks(doc: Document): String {
    doc.select(NOISE_SELECTOR).remove()

    val root: Element = doc.body()
    val blocks = root.select(BLOCK_SELECTOR)
    if (blocks.isEmpty()) {
      return root.text().trim()
    }

    val parts = ArrayList<String>(blocks.size)
    for (element in blocks) {
      // Skip outer containers that wrap nested block elements we also iterate over
      if (element.tagName() == "li" && element.selectFirst("p") != null) continue
      val text = element.text().trim()
      if (text.isEmpty()) continue

      if (element.tagName().startsWith("h") && element.tagName().length == 2) {
        parts.add("# $text")
      } else {
        parts.add(text)
      }
    }

    return parts.joinToString("\n\n").trim()
  }
}
