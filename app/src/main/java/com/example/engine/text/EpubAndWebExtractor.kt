package com.example.engine.text

import com.example.SessionTraceLogger
import java.io.ByteArrayOutputStream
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

  const val MAX_UNCOMPRESSED_EPUB_BYTES = 100L * 1024L * 1024L
  const val MAX_EXTRACTED_TEXT_CHARS = 15_000_000
  private const val IO_BUFFER_BYTES = 8192
  private const val DEFAULT_BASE_URL = "https://localhost/"
  private const val NOISE_SELECTOR = "script, style, noscript, nav, header, footer, aside, form"
  private const val BLOCK_SELECTOR = "h1, h2, h3, h4, h5, h6, p, li, blockquote"
  private val EXPLICIT_SCHEME_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:""")
  private val MARKDOWN_HEADING_START_REGEX = Regex("""^\s{0,3}#{1,6}\s+\S""")
  private val GENERIC_TITLE_REGEX =
    Regex("""(?i)^(?:untitled|document|index|page\s*\d*|ch(?:apter)?\s*\d*|sec(?:tion)?\s*\d*|.*\.(?:x?html?|xml))$""")
  private const val MIN_WEB_ARTICLE_CHARS = 200
  private const val PAYWALL_CHECK_MAX_CHARS = 600
  private const val PAYWALL_OR_JS_STUB_ERROR =
    "This page looks like a paywall or JavaScript-only site. Try pasting the text instead."
  private val PAYWALL_OR_JS_STUB_REGEX =
    Regex("""(?i)(?:subscribe to continue|sign in to read|enable javascript|access denied|just a moment|please enable js|javascript is required)""")

  fun hasExplicitScheme(rawUrl: String): Boolean =
    EXPLICIT_SCHEME_REGEX.containsMatchIn(rawUrl.trim())

  fun normalizeWebArticleUrl(rawUrl: String): String {
    val trimmed = rawUrl.trim()
    return when {
      trimmed.isEmpty() -> ""
      trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
      hasExplicitScheme(trimmed) -> trimmed
      else -> "https://$trimmed"
    }
  }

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

    if (bodyText.isBlank() ||
      (articleTitle.isNotEmpty() && bodyText.equals(articleTitle, ignoreCase = true))
    ) {
      return ""
    }

    val isStub =
      bodyText.length < MIN_WEB_ARTICLE_CHARS ||
        (bodyText.length < PAYWALL_CHECK_MAX_CHARS &&
          (PAYWALL_OR_JS_STUB_REGEX.containsMatchIn(bodyText) ||
            PAYWALL_OR_JS_STUB_REGEX.containsMatchIn(articleTitle)))
    if (isStub) {
      throw IllegalStateException(PAYWALL_OR_JS_STUB_ERROR)
    }

    return if (articleTitle.isNotEmpty() && !bodyText.startsWith("# $articleTitle") && !bodyText.startsWith(articleTitle)) {
      "# $articleTitle\n\n$bodyText"
    } else {
      bodyText
    }
  }

  fun parseEpub(
    epubInputStream: InputStream,
    maxUncompressedBytes: Long = MAX_UNCOMPRESSED_EPUB_BYTES,
    maxExtractedChars: Int = MAX_EXTRACTED_TEXT_CHARS,
  ): List<String> {
    val tempFile = File.createTempFile("folio_epub_", ".epub")
    try {
      epubInputStream.use { input ->
        FileOutputStream(tempFile).use { output ->
          input.copyTo(output, bufferSize = IO_BUFFER_BYTES)
        }
      }
      return parseEpub(
        epubFile = tempFile,
        maxUncompressedBytes = maxUncompressedBytes,
        maxExtractedChars = maxExtractedChars,
      )
    } finally {
      runCatching { tempFile.delete() }
    }
  }

  fun parseEpub(
    epubFile: File,
    maxUncompressedBytes: Long = MAX_UNCOMPRESSED_EPUB_BYTES,
    maxExtractedChars: Int = MAX_EXTRACTED_TEXT_CHARS,
  ): List<String> {
    if (!epubFile.isFile || !epubFile.canRead()) return emptyList()

    var bytesReadSoFar = 0L
    var extractedCharsSoFar = 0

    ZipFile(epubFile).use { zip ->
      val opfPath = resolveOpfPath(zip, maxUncompressedBytes) { used -> bytesReadSoFar += used }
      val spineInfo =
        if (opfPath != null) {
          resolveSpineAndToc(zip, opfPath, maxUncompressedBytes - bytesReadSoFar) { used ->
            bytesReadSoFar += used
          }
        } else {
          SpineAndToc(
            chapterPaths = fallbackHtmlEntryPaths(zip),
            titleByPath = emptyMap(),
            fragmentTitlesByPath = emptyMap(),
          )
        }

      val chapters = ArrayList<String>(spineInfo.chapterPaths.size)
      for (entryPath in spineInfo.chapterPaths) {
        val entry = findZipEntry(zip, entryPath) ?: continue
        val remainingBytes = maxUncompressedBytes - bytesReadSoFar
        if (remainingBytes <= 0L) {
          throw IllegalStateException("This EPUB exceeds the 100 MB uncompressed safety limit.")
        }
        val chapterBytes =
          zip.getInputStream(entry).use { chapterStream ->
            readStreamBounded(
              stream = chapterStream,
              maxBytes = remainingBytes,
              limitMessage = "This EPUB exceeds the 100 MB uncompressed safety limit.",
            )
          }
        bytesReadSoFar += chapterBytes.size
        val doc = Jsoup.parse(decodeTextBytes(chapterBytes), "")
        val fragmentTitles = lookupFragmentTitles(spineInfo.fragmentTitlesByPath, entryPath)
        if (fragmentTitles.isNotEmpty()) {
          injectFragmentTocHeadings(doc, fragmentTitles)
        }
        val tocTitle = lookupTocTitle(spineInfo.titleByPath, entryPath)
        val rawTitle = doc.title().trim().takeIf { isMeaningfulFallbackTitle(it) }
        val fallbackTitle = tocTitle ?: rawTitle
        val rawChapterText = extractReadableBlocks(doc)
        val chapterText = ensureChapterHeading(rawChapterText, fallbackTitle)
        if (chapterText.isNotBlank()) {
          extractedCharsSoFar += chapterText.length
          if (extractedCharsSoFar > maxExtractedChars) {
            throw IllegalStateException("This EPUB exceeds the 15 MB text limit.")
          }
          chapters.add(chapterText)
        }
      }
      SessionTraceLogger.importEvent(
        "epub_parsed",
        "chapters" to chapters.size,
        "chars" to extractedCharsSoFar,
        "uncompressedBytes" to bytesReadSoFar,
      )
      return chapters
    }
  }

  private data class SpineAndToc(
    val chapterPaths: List<String>,
    val titleByPath: Map<String, String>,
    val fragmentTitlesByPath: Map<String, List<Pair<String, String>>>,
  )

  private fun lookupTocTitle(titleByPath: Map<String, String>, entryPath: String): String? {
    if (titleByPath.isEmpty()) return null
    titleByPath[entryPath]?.let { return it }
    val decoded = runCatching { URLDecoder.decode(entryPath, Charsets.UTF_8.name()) }.getOrNull()
    return decoded?.let { titleByPath[it] }
  }

  private fun lookupFragmentTitles(
    fragmentTitlesByPath: Map<String, List<Pair<String, String>>>,
    entryPath: String,
  ): List<Pair<String, String>> {
    if (fragmentTitlesByPath.isEmpty()) return emptyList()
    fragmentTitlesByPath[entryPath]?.let { return it }
    val decoded = runCatching { URLDecoder.decode(entryPath, Charsets.UTF_8.name()) }.getOrNull()
    return decoded?.let { fragmentTitlesByPath[it] }.orEmpty()
  }

  private fun isMeaningfulFallbackTitle(title: String): Boolean {
    val cleaned = title.trim()
    if (cleaned.length < 2 || cleaned.length > 120) return false
    return !GENERIC_TITLE_REGEX.matches(cleaned)
  }

  internal fun ensureChapterHeading(chapterText: String, fallbackTitle: String?): String {
    if (chapterText.isBlank()) return ""
    val cleanTitle = fallbackTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return chapterText
    if (MARKDOWN_HEADING_START_REGEX.containsMatchIn(chapterText)) return chapterText
    val newlineIdx = chapterText.indexOf('\n')
    val firstLine = (if (newlineIdx >= 0) chapterText.substring(0, newlineIdx) else chapterText).trim()
    return if (firstLine.equals(cleanTitle, ignoreCase = true)) {
      val rest = if (newlineIdx >= 0) chapterText.substring(newlineIdx) else ""
      "# $cleanTitle$rest"
    } else {
      "# $cleanTitle\n\n$chapterText"
    }
  }

  private fun readStreamBounded(
    stream: InputStream,
    maxBytes: Long,
    limitMessage: String,
  ): ByteArray {
    if (maxBytes <= 0L) throw IllegalStateException(limitMessage)
    val buffer = ByteArray(IO_BUFFER_BYTES)
    val out = ByteArrayOutputStream()
    var total = 0L
    while (true) {
      val read = stream.read(buffer)
      if (read <= 0) break
      total += read
      if (total > maxBytes) {
        throw IllegalStateException(limitMessage)
      }
      out.write(buffer, 0, read)
    }
    return out.toByteArray()
  }

  private fun resolveOpfPath(
    zip: ZipFile,
    maxBytes: Long,
    onBytesRead: (Long) -> Unit,
  ): String? {
    val containerEntry = zip.getEntry("META-INF/container.xml") ?: return null
    val containerBytes =
      zip.getInputStream(containerEntry).use { stream ->
        readStreamBounded(
          stream = stream,
          maxBytes = maxBytes,
          limitMessage = "This EPUB exceeds the 100 MB uncompressed safety limit.",
        )
      }
    onBytesRead(containerBytes.size.toLong())
    val doc = Jsoup.parse(String(containerBytes, Charsets.UTF_8), "", Parser.xmlParser())
    return doc.selectFirst("rootfile[full-path]")?.attr("full-path")?.trim()?.takeIf { it.isNotEmpty() }
  }

  private fun resolveSpineAndToc(
    zip: ZipFile,
    opfPath: String,
    maxBytes: Long,
    onBytesRead: (Long) -> Unit,
  ): SpineAndToc {
    val opfEntry = findZipEntry(zip, opfPath)
      ?: return SpineAndToc(
        chapterPaths = fallbackHtmlEntryPaths(zip),
        titleByPath = emptyMap(),
        fragmentTitlesByPath = emptyMap(),
      )
    val opfBaseDir = opfPath.substringBeforeLast('/', missingDelimiterValue = "")

    var remaining = maxBytes
    val opfBytes =
      zip.getInputStream(opfEntry).use { stream ->
        readStreamBounded(
          stream = stream,
          maxBytes = remaining,
          limitMessage = "This EPUB exceeds the 100 MB uncompressed safety limit.",
        )
      }
    remaining -= opfBytes.size
    onBytesRead(opfBytes.size.toLong())
    val doc = Jsoup.parse(String(opfBytes, Charsets.UTF_8), "", Parser.xmlParser())

    val manifestHrefById = HashMap<String, String>()
    var navPath: String? = null
    var ncxPath: String? = null
    val spineTocId = doc.selectFirst("spine")?.attr("toc")?.trim().orEmpty()

    for (item in doc.select("manifest > item")) {
      val id = item.attr("id").trim()
      val href = item.attr("href").trim()
      val mediaType = item.attr("media-type").trim()
      val properties = item.attr("properties").trim()
      if (href.isEmpty()) continue
      val resolved = resolveRelativePath(opfBaseDir, href)
      if (navPath == null && properties.split(Regex("""\s+""")).any { it.equals("nav", ignoreCase = true) }) {
        navPath = resolved
      }
      if (ncxPath == null && (
          mediaType.equals("application/x-dtbncx+xml", ignoreCase = true) ||
            href.endsWith(".ncx", ignoreCase = true) ||
            (spineTocId.isNotEmpty() && id == spineTocId)
          )
      ) {
        ncxPath = resolved
      }
      if (id.isNotEmpty() && isHtmlMediaType(mediaType, href)) {
        manifestHrefById[id] = resolved
      }
    }

    val titleByPath = LinkedHashMap<String, String>()
    val fragmentTitlesByPath = LinkedHashMap<String, MutableList<Pair<String, String>>>()
    if (navPath != null && remaining > 0L) {
      val consumed = parseNavXhtmlTitles(zip, navPath, remaining, titleByPath, fragmentTitlesByPath)
      remaining -= consumed
      onBytesRead(consumed)
    }
    if (ncxPath != null && remaining > 0L) {
      val consumed = parseNcxTitles(zip, ncxPath, remaining, titleByPath, fragmentTitlesByPath)
      remaining -= consumed
      onBytesRead(consumed)
    }

    val spinePaths = mutableListOf<String>()
    for (itemRef in doc.select("spine > itemref")) {
      val idRef = itemRef.attr("idref").trim()
      val resolved = manifestHrefById[idRef]
      if (resolved != null) {
        spinePaths.add(resolved)
      }
    }

    return SpineAndToc(
      chapterPaths = spinePaths.ifEmpty { fallbackHtmlEntryPaths(zip) },
      titleByPath = titleByPath,
      fragmentTitlesByPath = fragmentTitlesByPath,
    )
  }

  private fun recordTocTitle(
    baseDir: String,
    rawHref: String,
    label: String,
    titleByPath: MutableMap<String, String>,
    fragmentTitlesByPath: MutableMap<String, MutableList<Pair<String, String>>>,
  ) {
    val resolved = resolveRelativePathWithFragment(baseDir, rawHref)
    if (resolved.entryPath.isEmpty()) return
    titleByPath.putIfAbsent(resolved.entryPath, label)
    val decodedPath =
      runCatching { URLDecoder.decode(resolved.entryPath, Charsets.UTF_8.name()) }.getOrNull()
    if (!decodedPath.isNullOrEmpty()) {
      titleByPath.putIfAbsent(decodedPath, label)
    }
    val frag = resolved.fragment ?: return
    val list = fragmentTitlesByPath.getOrPut(resolved.entryPath) { mutableListOf() }
    if (list.none { it.first == frag }) {
      list.add(frag to label)
    }
    if (!decodedPath.isNullOrEmpty() && decodedPath != resolved.entryPath) {
      val decodedList = fragmentTitlesByPath.getOrPut(decodedPath) { mutableListOf() }
      if (decodedList.none { it.first == frag }) {
        decodedList.add(frag to label)
      }
    }
  }

  private fun parseNavXhtmlTitles(
    zip: ZipFile,
    navPath: String,
    maxBytes: Long,
    outTitles: MutableMap<String, String>,
    outFragments: MutableMap<String, MutableList<Pair<String, String>>>,
  ): Long {
    val entry = findZipEntry(zip, navPath) ?: return 0L
    val navBytes =
      zip.getInputStream(entry).use { stream ->
        readStreamBounded(
          stream = stream,
          maxBytes = maxBytes,
          limitMessage = "This EPUB exceeds the 100 MB uncompressed safety limit.",
        )
      }
    val navBaseDir = navPath.substringBeforeLast('/', missingDelimiterValue = "")
    val navDoc = Jsoup.parse(String(navBytes, Charsets.UTF_8), "")
    val tocNav =
      navDoc.selectFirst("nav[epub\\:type~=\\btoc\\b]")
        ?: navDoc.select("nav").firstOrNull { it.attr("epub:type").contains("toc", ignoreCase = true) }
        ?: navDoc.selectFirst("nav")
    if (tocNav != null) {
      for (link in tocNav.select("a[href]")) {
        val label = link.text().trim()
        val href = link.attr("href").trim()
        if (label.isEmpty() || href.isEmpty()) continue
        recordTocTitle(navBaseDir, href, label, outTitles, outFragments)
      }
    }
    return navBytes.size.toLong()
  }

  private fun parseNcxTitles(
    zip: ZipFile,
    ncxPath: String,
    maxBytes: Long,
    outTitles: MutableMap<String, String>,
    outFragments: MutableMap<String, MutableList<Pair<String, String>>>,
  ): Long {
    val entry = findZipEntry(zip, ncxPath) ?: return 0L
    val ncxBytes =
      zip.getInputStream(entry).use { stream ->
        readStreamBounded(
          stream = stream,
          maxBytes = maxBytes,
          limitMessage = "This EPUB exceeds the 100 MB uncompressed safety limit.",
        )
      }
    val ncxBaseDir = ncxPath.substringBeforeLast('/', missingDelimiterValue = "")
    val ncxDoc = Jsoup.parse(String(ncxBytes, Charsets.UTF_8), "", Parser.xmlParser())
    for (navPoint in ncxDoc.select("navPoint")) {
      val label = navPoint.selectFirst("> navLabel > text")?.text()?.trim()
        ?: navPoint.selectFirst("navLabel > text")?.text()?.trim()
        ?: continue
      val src = navPoint.selectFirst("> content[src]")?.attr("src")?.trim()
        ?: navPoint.selectFirst("content[src]")?.attr("src")?.trim()
        ?: continue
      if (label.isEmpty() || src.isEmpty()) continue
      recordTocTitle(ncxBaseDir, src, label, outTitles, outFragments)
    }
    return ncxBytes.size.toLong()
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

  internal data class ResolvedEpubHref(
    val entryPath: String,
    val fragment: String?,
  ) {
    val fullHref: String get() = if (fragment != null) "$entryPath#$fragment" else entryPath
  }

  internal fun resolveRelativePathWithFragment(baseDir: String, href: String): ResolvedEpubHref {
    val raw = href.trim()
    val rawFragment =
      raw.substringAfter('#', missingDelimiterValue = "")
        .substringBefore('?')
        .trim()
        .takeIf { it.isNotEmpty() }
        ?.let { frag -> runCatching { URLDecoder.decode(frag, Charsets.UTF_8.name()) }.getOrDefault(frag) }
    return ResolvedEpubHref(
      entryPath = resolveRelativePath(baseDir, raw),
      fragment = rawFragment,
    )
  }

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

  private fun injectFragmentTocHeadings(
    doc: Document,
    fragmentTitles: List<Pair<String, String>>,
  ) {
    if (fragmentTitles.isEmpty()) return
    val body = doc.body()
    val headingSelectors = "h1, h2, h3, h4, h5, h6"
    for ((fragmentId, tocTitle) in fragmentTitles) {
      val cleanTitle = tocTitle.trim()
      if (cleanTitle.isEmpty()) continue
      val target =
        doc.getElementById(fragmentId)
          ?: body.getElementsByAttributeValue("name", fragmentId).firstOrNull()
          ?: continue
      val isHeadingTag = target.tagName().startsWith("h") && target.tagName().length == 2
      if (isHeadingTag) {
        if (target.text().isBlank()) {
          target.text(cleanTitle)
        }
        continue
      }
      val existingHeading = target.selectFirst(headingSelectors)
      if (existingHeading != null && existingHeading.text().trim().equals(cleanTitle, ignoreCase = true)) {
        continue
      }
      // If target is already at the very start of the body and has no block before it, ensure heading is injected once.
      val headingEl = Element("h2").text(cleanTitle)
      val anchorBlock =
        if (target.tagName() in setOf("a", "span", "em", "strong")) {
          target.closest(BLOCK_SELECTOR) ?: target
        } else {
          target
        }
      if (anchorBlock.tagName() in setOf("div", "section", "article", "body")) {
        anchorBlock.prependChild(headingEl)
      } else {
        anchorBlock.before(headingEl)
      }
    }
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

  /**
   * Decodes raw text/HTML bytes with BOM awareness so Hindi `.txt` and EPUB chapter files saved as
   * UTF-8 with BOM, UTF-16 LE, or UTF-16 BE never turn into replacement characters or gibberish.
   */
  fun detectTextEncoding(bytes: ByteArray): String =
    when {
      bytes.size >= 3 &&
        (bytes[0].toInt() and 0xFF) == 0xEF &&
        (bytes[1].toInt() and 0xFF) == 0xBB &&
        (bytes[2].toInt() and 0xFF) == 0xBF -> "UTF-8-BOM"
      bytes.size >= 2 &&
        (bytes[0].toInt() and 0xFF) == 0xFF &&
        (bytes[1].toInt() and 0xFF) == 0xFE -> "UTF-16LE"
      bytes.size >= 2 &&
        (bytes[0].toInt() and 0xFF) == 0xFE &&
        (bytes[1].toInt() and 0xFF) == 0xFF -> "UTF-16BE"
      else -> "UTF-8"
    }

  fun decodeTextBytes(bytes: ByteArray): String {
    if (bytes.isEmpty()) return ""
    return when {
      bytes.size >= 3 &&
        (bytes[0].toInt() and 0xFF) == 0xEF &&
        (bytes[1].toInt() and 0xFF) == 0xBB &&
        (bytes[2].toInt() and 0xFF) == 0xBF ->
        String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
      bytes.size >= 2 &&
        (bytes[0].toInt() and 0xFF) == 0xFF &&
        (bytes[1].toInt() and 0xFF) == 0xFE ->
        String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
      bytes.size >= 2 &&
        (bytes[0].toInt() and 0xFF) == 0xFE &&
        (bytes[1].toInt() and 0xFF) == 0xFF ->
        String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
      else -> String(bytes, Charsets.UTF_8)
    }
  }
}
