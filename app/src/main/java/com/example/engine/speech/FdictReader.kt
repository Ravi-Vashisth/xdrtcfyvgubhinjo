package com.example.engine.speech

import android.content.Context
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.text.Normalizer
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Single lookup result returned by [FdictReader]. */
data class FdictEntry(
  val standardIpa: String,
  val posFlag: Int,
)

/**
 * Thread-safe, low-allocation binary reader for `FDICT v1` pronunciation dictionaries.
 *
 * Binary layout (little-endian):
 * - Header (24 bytes): magic `"FDCT"` (4B), version `1` (u16), flags (u16), entryCount (u32),
 *   indexOffset (u32), dataOffset (u32), reserved (u32).
 * - Index table: `entryCount` × `u32` absolute byte offsets sorted by unsigned UTF-8 key order.
 * - Entry: `keyLen(u8) | utf8Key | posFlag(u8) | ipaLen(u8) | utf8StandardIpa`.
 *
 * Uses `FileChannel.map(READ_ONLY)` when opened from an uncompressed APK asset or disk file for
 * near-zero Java heap usage, with a clean `ByteArray` fallback for unit tests / compressed streams.
 */
class FdictReader private constructor(
  private val buffer: ByteBuffer,
  val entryCount: Int,
  private val indexOffset: Int,
  private val dataOffset: Int,
  private val closer: Closeable? = null,
) : Closeable {

  /**
   * Performs an O(log n) binary search using unsigned UTF-8 bytewise comparison
   * matching Python's `bytes` sort order identically.
   */
  fun lookup(rawWord: String): FdictEntry? {
    if (entryCount <= 0 || rawWord.isEmpty()) return null
    val normalized =
      Normalizer.normalize(rawWord.trim().lowercase(Locale.ROOT), Normalizer.Form.NFC)
    if (normalized.isEmpty()) return null
    val targetBytes = normalized.toByteArray(Charsets.UTF_8)
    val dup = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)

    var lo = 0
    var hi = entryCount - 1
    while (lo <= hi) {
      val mid = (lo + hi) ushr 1
      val entryOff = dup.getInt(indexOffset + (mid shl 2)).toLong() and 0xFFFFFFFFL
      if (entryOff < dataOffset.toLong() || entryOff + 3L > dup.capacity().toLong()) {
        return null
      }
      val off = entryOff.toInt()
      val keyLen = dup.get(off).toInt() and 0xFF
      val keyStart = off + 1
      if (keyStart + keyLen + 2 > dup.capacity()) return null

      val cmp = compareUnsignedUtf8(dup, keyStart, keyLen, targetBytes)
      when {
        cmp == 0 -> {
          val posFlag = dup.get(keyStart + keyLen).toInt() and 0xFF
          val ipaLen = dup.get(keyStart + keyLen + 1).toInt() and 0xFF
          val ipaStart = keyStart + keyLen + 2
          if (ipaStart + ipaLen > dup.capacity()) return null
          val ipaBytes = ByteArray(ipaLen)
          dup.position(ipaStart)
          dup.get(ipaBytes, 0, ipaLen)
          return FdictEntry(
            standardIpa = String(ipaBytes, Charsets.UTF_8),
            posFlag = posFlag,
          )
        }
        cmp < 0 -> lo = mid + 1
        else -> hi = mid - 1
      }
    }
    return null
  }

  fun lookupIpa(rawWord: String): String? = lookup(rawWord)?.standardIpa

  fun contains(rawWord: String): Boolean = lookup(rawWord) != null

  override fun close() {
    runCatching { closer?.close() }
  }

  companion object {
    const val HEADER_SIZE = 24
    const val EXPECTED_VERSION = 1
    private val MAGIC = byteArrayOf('F'.code.toByte(), 'D'.code.toByte(), 'C'.code.toByte(), 'T'.code.toByte())

    /**
     * Opens an `FDICT v1` asset on [Dispatchers.IO]. Prefers zero-copy `AssetFileDescriptor.openFd()`
     * memory mapping when `noCompress += "fdict"` is active, falling back safely to byte reading
     * (e.g. inside Robolectric unit tests). Returns `null` if missing or corrupt.
     */
    suspend fun openAsset(context: Context, assetPath: String): FdictReader? =
      withContext(Dispatchers.IO) {
        openAssetBlocking(context, assetPath)
      }

    internal fun openAssetBlocking(context: Context, assetPath: String): FdictReader? {
      runCatching {
        context.assets.openFd(assetPath).use { afd ->
          val channel = afd.createInputStream().channel
          val mapped = channel.map(FileChannel.MapMode.READ_ONLY, afd.startOffset, afd.declaredLength)
          val reader = fromBuffer(mapped, closer = channel)
          if (reader != null) return reader
          runCatching { channel.close() }
        }
      }
      return runCatching {
        context.assets.open(assetPath).use { stream ->
          fromBytes(stream.readBytes())
        }
      }.getOrNull()
    }

    /** Opens an `FDICT v1` file directly from disk via read-only mmap. */
    fun openFile(file: File): FdictReader? {
      if (!file.isFile || !file.canRead()) return null
      return runCatching {
        val raf = RandomAccessFile(file, "r")
        val channel = raf.channel
        val mapped = channel.map(FileChannel.MapMode.READ_ONLY, 0L, channel.size())
        val closer = Closeable {
          runCatching { channel.close() }
          runCatching { raf.close() }
        }
        fromBuffer(mapped, closer) ?: run {
          closer.close()
          null
        }
      }.getOrNull()
    }

    /** Parses an `FDICT v1` header directly over an existing [ByteArray] (zero copy). */
    fun fromBytes(bytes: ByteArray): FdictReader? = fromBuffer(ByteBuffer.wrap(bytes))

    /** Validates the 24-byte `FDICT v1` header and bounds-checks index/data regions. */
    fun fromBuffer(rawBuffer: ByteBuffer, closer: Closeable? = null): FdictReader? {
      val capacity = rawBuffer.capacity()
      if (capacity < HEADER_SIZE) return null
      val buf = rawBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
      for (i in 0 until 4) {
        if (buf.get(i) != MAGIC[i]) return null
      }
      val version = buf.getShort(4).toInt() and 0xFFFF
      if (version != EXPECTED_VERSION) return null
      val entryCountLong = buf.getInt(8).toLong() and 0xFFFFFFFFL
      val indexOffsetLong = buf.getInt(12).toLong() and 0xFFFFFFFFL
      val dataOffsetLong = buf.getInt(16).toLong() and 0xFFFFFFFFL

      if (entryCountLong < 0L || entryCountLong > Int.MAX_VALUE.toLong()) return null
      if (indexOffsetLong < HEADER_SIZE.toLong() || dataOffsetLong < indexOffsetLong) return null
      val indexEndLong = indexOffsetLong + entryCountLong * 4L
      if (indexEndLong > dataOffsetLong || dataOffsetLong > capacity.toLong()) return null

      return FdictReader(
        buffer = buf,
        entryCount = entryCountLong.toInt(),
        indexOffset = indexOffsetLong.toInt(),
        dataOffset = dataOffsetLong.toInt(),
        closer = closer,
      )
    }

    /** Unsigned bytewise lexicographical compare matching Python `bytes` sorting 100%. */
    internal fun compareUnsignedUtf8(
      buf: ByteBuffer,
      entryKeyStart: Int,
      entryKeyLen: Int,
      target: ByteArray,
    ): Int {
      val minLen = minOf(entryKeyLen, target.size)
      for (i in 0 until minLen) {
        val a = buf.get(entryKeyStart + i).toInt() and 0xFF
        val b = target[i].toInt() and 0xFF
        if (a != b) return a - b
      }
      return entryKeyLen - target.size
    }
  }
}

/**
 * Accent-layered English `.fdict` lookup:
 * - `en-GB` checks `lexicon_en_gb_delta.fdict` first, then falls back to `lexicon_en_core.fdict`.
 * - `en-US` (and all other English tags) checks `lexicon_en_core.fdict`.
 */
class LayeredEnglishLexicon(
  val core: FdictReader?,
  val gbDelta: FdictReader?,
) : Closeable {

  fun lookup(word: String, language: String = "en-US"): FdictEntry? {
    val isGb = language.startsWith("en-GB", ignoreCase = true) ||
      language.equals("en_GB", ignoreCase = true)
    if (isGb) {
      gbDelta?.lookup(word)?.let { return it }
    }
    return core?.lookup(word)
  }

  fun lookupIpa(word: String, language: String = "en-US"): String? =
    lookup(word, language)?.standardIpa

  fun isKnownWord(word: String): Boolean =
    core?.contains(word) == true || gbDelta?.contains(word) == true

  override fun close() {
    runCatching { gbDelta?.close() }
    runCatching { core?.close() }
  }
}
