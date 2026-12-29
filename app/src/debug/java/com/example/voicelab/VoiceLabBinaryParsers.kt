package com.example.voicelab

import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.GZIPInputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure-Kotlin binary and JSON/JSONL inspectors for VoiceLab deep reports.
 * All dumps are 100% untruncated where full contents are requested and wrap every operation
 * in `try/catch(Throwable)` so one corrupt or missing file never aborts the report.
 */
internal object VoiceLabBinaryParsers {

  fun writeThrowable(out: Appendable, label: String, t: Throwable, indent: String = "  ") {
    out.appendLine("${indent}ERROR [$label]: ${t.javaClass.name}: ${t.message}")
    t.stackTrace.take(3).forEach { frame ->
      out.appendLine("${indent}  at $frame")
    }
  }

  /** Streams a text/JSON file verbatim with zero truncation. */
  fun dumpRawFileFull(out: Appendable, file: File, label: String = file.name, indent: String = "  ") {
    if (!file.isFile) {
      out.appendLine("${indent}[FILE] $label: NOT PRESENT")
      return
    }
    out.appendLine("${indent}[FILE] $label (${file.length()} B) — FULL CONTENTS:")
    try {
      BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), 32 * 1024).use { reader ->
        var lineNo = 0
        while (true) {
          val line = reader.readLine() ?: break
          lineNo++
          out.appendLine("${indent}  $line")
        }
        out.appendLine("${indent}  [END $label: $lineNo lines]")
      }
    } catch (t: Throwable) {
      writeThrowable(out, label, t, indent)
    }
  }

  /** Explicit extra presence check for indic_tiny_hi (`config.json` & `onnx_infer.py`). */
  fun dumpIndicExtraChecks(out: Appendable, dir: File) {
    out.appendLine("  [INDIC_CHECK]")
    val cfg = File(dir, "config.json")
    val py = File(dir, "onnx_infer.py")
    out.appendLine("    config.json present: ${if (cfg.isFile) "YES (${cfg.length()} B)" else "NO"}")
    out.appendLine("    onnx_infer.py present: ${if (py.isFile) "YES (${py.length()} B)" else "NO"}")
    if (cfg.isFile) {
      dumpRawFileFull(out, cfg, "config.json", indent = "    ")
    }
  }

  /** Summarizes Phonon `tokenizer.json`: model.type, counts, normalizer/pre/post, added_tokens, samples. */
  fun dumpPhononTokenizerJson(out: Appendable, file: File) {
    if (!file.isFile) {
      out.appendLine("  [TOKENIZER] tokenizer.json: NOT PRESENT")
      return
    }
    out.appendLine("  [TOKENIZER] tokenizer.json (${file.length()} B):")
    try {
      val root = JSONObject(file.readText(Charsets.UTF_8))
      val topKeys = root.keys().asSequence().toList().sorted()
      out.appendLine("    topLevelKeys: $topKeys")

      val model = root.optJSONObject("model")
      if (model == null) {
        out.appendLine("    model: MISSING")
      } else {
        val modelType = model.optString("type", "(none)")
        val modelKeys = model.keys().asSequence().toList().sorted()
        out.appendLine("    model.type: $modelType")
        out.appendLine("    model.keys: $modelKeys")
        out.appendLine("    model.unk_id: ${model.opt("unk_id")}")
        out.appendLine("    model.unk_token: ${model.opt("unk_token")}")

        val vocabObj = model.optJSONObject("vocab")
        val vocabArr = model.optJSONArray("vocab")
        when {
          vocabObj != null -> {
            val entries = vocabObj.keys().asSequence().toList()
            out.appendLine("    vocabCount (object): ${entries.size}")
            val sortedById = entries
              .mapNotNull { k -> vocabObj.optInt(k, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }?.let { it to k } }
              .sortedBy { it.first }
            val first20 = sortedById.take(20).joinToString(", ") { "${it.first}:${quoteTok(it.second)}" }
            out.appendLine("    sampleFirst20Tokens: [$first20]")
            val asciiSamples = sortedById
              .filter { (_, tok) -> tok.length == 1 && tok[0].code in 32..126 }
              .take(20)
              .joinToString(", ") { "${it.first}:${quoteTok(it.second)}" }
            out.appendLine("    sampleAsciiTokens: [$asciiSamples]")
            val specialSamples = sortedById
              .filter { (_, tok) -> tok.startsWith("<") && tok.endsWith(">") || tok.contains("[") && tok.contains("]") }
              .take(25)
              .joinToString(", ") { "${it.first}:${quoteTok(it.second)}" }
            out.appendLine("    sampleSpecialLikeTokens: [$specialSamples]")
          }
          vocabArr != null -> {
            out.appendLine("    vocabCount (array): ${vocabArr.length()}")
            val first20 = (0 until minOf(20, vocabArr.length())).joinToString(", ") { i ->
              val item = vocabArr.opt(i)
              if (item is JSONArray && item.length() >= 2) {
                "$i:${quoteTok(item.optString(0))}(${item.opt(1)})"
              } else {
                "$i:$item"
              }
            }
            out.appendLine("    sampleFirst20Tokens: [$first20]")
            val asciiSamples = mutableListOf<String>()
            val specialSamples = mutableListOf<String>()
            for (i in 0 until vocabArr.length()) {
              val item = vocabArr.opt(i)
              val tok = if (item is JSONArray) item.optString(0) else item?.toString().orEmpty()
              if (asciiSamples.size < 20 && tok.length == 1 && tok[0].code in 32..126) {
                asciiSamples += "$i:${quoteTok(tok)}"
              }
              if (specialSamples.size < 25 && ((tok.startsWith("<") && tok.endsWith(">")) || (tok.startsWith("[") && tok.endsWith("]")))) {
                specialSamples += "$i:${quoteTok(tok)}"
              }
            }
            out.appendLine("    sampleAsciiTokens: [${asciiSamples.joinToString(", ")}]")
            out.appendLine("    sampleSpecialLikeTokens: [${specialSamples.joinToString(", ")}]")
          }
          else -> out.appendLine("    vocabCount: 0 (no vocab field)")
        }

        val merges = model.optJSONArray("merges")
        if (merges != null) {
          out.appendLine("    mergesCount: ${merges.length()}")
          val first10 = (0 until minOf(10, merges.length())).joinToString(", ") { merges.opt(it).toString() }
          out.appendLine("    sampleMergesFirst10: [$first10]")
        } else {
          out.appendLine("    mergesCount: 0 (none)")
        }
      }

      out.appendLine("    normalizer: ${root.opt("normalizer") ?: "null"}")
      out.appendLine("    pre_tokenizer: ${root.opt("pre_tokenizer") ?: "null"}")
      out.appendLine("    post_processor: ${root.opt("post_processor") ?: "null"}")
      out.appendLine("    decoder: ${root.opt("decoder") ?: "null"}")

      val added = root.optJSONArray("added_tokens")
      if (added == null) {
        out.appendLine("    added_tokens: none")
      } else {
        out.appendLine("    added_tokens (${added.length()}):")
        for (i in 0 until added.length()) {
          out.appendLine("      - ${added.opt(i)}")
        }
      }
    } catch (t: Throwable) {
      writeThrowable(out, "tokenizer.json", t, "    ")
    }
  }

  /** Parses Phonon `voices.jsonl` and verifies EVERY installed `.bin` file with min/max/mean stats. */
  fun dumpPhononVoicesJsonlAndBins(out: Appendable, dir: File, jsonlFile: File) {
    val metaByKey = LinkedHashMap<String, JSONObject>()
    val rawLines = mutableListOf<JSONObject>()

    if (!jsonlFile.isFile) {
      out.appendLine("  [VOICES_JSONL] voices.jsonl: NOT PRESENT")
    } else {
      out.appendLine("  [VOICES_JSONL] voices.jsonl (${jsonlFile.length()} B):")
      try {
        var totalLines = 0
        var parseErrors = 0
        val langCounts = LinkedHashMap<String, Int>()
        val accentCounts = LinkedHashMap<String, Int>()
        val genderCounts = LinkedHashMap<String, Int>()

        BufferedReader(InputStreamReader(FileInputStream(jsonlFile), Charsets.UTF_8), 32 * 1024).use { reader ->
          while (true) {
            val raw = reader.readLine() ?: break
            val line = raw.trim()
            if (line.isEmpty()) continue
            totalLines++
            try {
              val obj = JSONObject(line)
              rawLines += obj
              val lang = obj.optString("language").ifBlank { obj.optString("lang").ifBlank { "(unknown)" } }
              val accent = obj.optString("accent").ifBlank { obj.optString("locale").ifBlank { "(unknown)" } }
              val gender = obj.optString("gender").ifBlank { obj.optString("sex").ifBlank { "(unknown)" } }
              langCounts[lang] = (langCounts[lang] ?: 0) + 1
              accentCounts[accent] = (accentCounts[accent] ?: 0) + 1
              genderCounts[gender] = (genderCounts[gender] ?: 0) + 1

              for (keyField in listOf("id", "voice_id", "file", "filename", "path", "name")) {
                val v = obj.optString(keyField).trim()
                if (v.isNotEmpty()) {
                  val stem = File(v).name.removeSuffix(".bin")
                  metaByKey.putIfAbsent(v, obj)
                  metaByKey.putIfAbsent(stem, obj)
                }
              }
            } catch (_: Throwable) {
              parseErrors++
            }
          }
        }

        out.appendLine("    totalLines: $totalLines (parseErrors=$parseErrors)")
        out.appendLine("    byLanguage: ${formatCountMap(langCounts)}")
        out.appendLine("    byAccent: ${formatCountMap(accentCounts)}")
        out.appendLine("    byGender: ${formatCountMap(genderCounts)}")
        if (rawLines.isNotEmpty()) {
          out.appendLine("    sampleEntryKeys: ${rawLines.first().keys().asSequence().toList().sorted()}")
          out.appendLine("    first3Entries:")
          rawLines.take(3).forEach { out.appendLine("      - $it") }
        }
      } catch (t: Throwable) {
        writeThrowable(out, "voices.jsonl", t, "    ")
      }
    }

    val binFiles = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".bin", ignoreCase = true) }
      ?.sortedBy { it.name }.orEmpty()
    out.appendLine("  [PHONON_BINS] installed .bin files (${binFiles.size}):")
    for (bin in binFiles) {
      try {
        val stem = bin.name.removeSuffix(".bin")
        val meta = metaByKey[bin.name] ?: metaByKey[stem]
        val byteSize = bin.length()
        val alignedF32 = byteSize % 4L == 0L
        val floatCount = byteSize / 4L
        val impliedFrames512 = if (floatCount % 512L == 0L) "${floatCount / 512L}x512" else "non-multiple-of-512"

        var min = Float.POSITIVE_INFINITY
        var max = Float.NEGATIVE_INFINITY
        var sum = 0.0
        var finite = 0
        var nonFinite = 0
        val buf = ByteArray(32 * 1024)
        BufferedInputStream(FileInputStream(bin), 32 * 1024).use { input ->
          val rem = ByteArrayOutputStream(4)
          while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            val combined = if (rem.size() > 0) {
              val prev = rem.toByteArray()
              rem.reset()
              ByteArray(prev.size + n).also {
                System.arraycopy(prev, 0, it, 0, prev.size)
                System.arraycopy(buf, 0, it, prev.size, n)
              }
            } else {
              buf.copyOf(n)
            }
            val usable = (combined.size / 4) * 4
            val bb = ByteBuffer.wrap(combined, 0, usable).order(ByteOrder.LITTLE_ENDIAN)
            while (bb.hasRemaining()) {
              val f = bb.float
              if (f.isFinite()) {
                if (f < min) min = f
                if (f > max) max = f
                sum += f.toDouble()
                finite++
              } else {
                nonFinite++
              }
            }
            if (usable < combined.size) {
              rem.write(combined, usable, combined.size - usable)
            }
          }
        }
        val mean = if (finite > 0) sum / finite else 0.0
        val minStr = if (finite > 0) String.format(Locale.ROOT, "%.5f", min) else "n/a"
        val maxStr = if (finite > 0) String.format(Locale.ROOT, "%.5f", max) else "n/a"
        val meanStr = String.format(Locale.ROOT, "%.5f", mean)
        out.appendLine(
          "    - ${bin.name}: bytes=$byteSize alignedF32=$alignedF32 floatCount=$floatCount " +
            "shape512=$impliedFrames512 min=$minStr max=$maxStr mean=$meanStr nonFinite=$nonFinite",
        )
        out.appendLine("      meta: ${meta?.toString() ?: "(no match in voices.jsonl)"}")
      } catch (t: Throwable) {
        writeThrowable(out, bin.name, t, "    ")
      }
    }
  }

  /** Inspects Mithi `voices.json`: voice count, full key list, schema preview, shape/dtype/min/max. */
  fun dumpMithiVoicesJson(out: Appendable, file: File) {
    if (!file.isFile) {
      out.appendLine("  [VOICES_JSON] voices.json: NOT PRESENT")
      return
    }
    out.appendLine("  [VOICES_JSON] voices.json (${file.length()} B):")
    try {
      val root = JSONObject(file.readText(Charsets.UTF_8))
      val keys = root.keys().asSequence().toList().sorted()
      out.appendLine("    voiceCount: ${keys.size}")
      out.appendLine("    allKeys: $keys")
      for (k in keys) {
        val v = root.opt(k)
        val rawStr = v?.toString().orEmpty()
        val schemaPreview = if (rawStr.length > 200) rawStr.take(200) + "..." else rawStr
        val stats = summarizeJsonValueStats(v)
        out.appendLine("    - $k : $stats")
        out.appendLine("      schema(<=200): $schemaPreview")
      }
    } catch (t: Throwable) {
      writeThrowable(out, "voices.json", t, "    ")
    }
  }

  /** Decompresses `depth.bin.gz` to verify exact byte size against `depth.json` max(offset+size). */
  fun dumpMithiDepthBinCheck(out: Appendable, depthBinGz: File, depthJson: File) {
    if (!depthBinGz.isFile) {
      out.appendLine("  [DEPTH_BIN] depth.bin.gz: NOT PRESENT")
      return
    }
    out.appendLine("  [DEPTH_BIN] depth.bin.gz (${depthBinGz.length()} B compressed):")
    try {
      var decompressedBytes = 0L
      val buf = ByteArray(32 * 1024)
      GZIPInputStream(BufferedInputStream(FileInputStream(depthBinGz), 32 * 1024)).use { gz ->
        while (true) {
          val n = gz.read(buf)
          if (n <= 0) break
          decompressedBytes += n.toLong()
        }
      }
      out.appendLine("    decompressedBytes: $decompressedBytes")

      if (!depthJson.isFile) {
        out.appendLine("    depth.json: NOT PRESENT (cannot cross-check offsets)")
        return
      }
      val jsonText = depthJson.readText(Charsets.UTF_8)
      val root = if (jsonText.trimStart().startsWith("[")) JSONArray(jsonText) else JSONObject(jsonText)
      var maxEnd = -1L
      var entryCount = 0
      val foundDetails = mutableListOf<String>()
      fun scanNode(node: Any?, path: String) {
        when (node) {
          is JSONObject -> {
            val hasOffset = node.has("offset")
            val sizeKey = listOf("size", "nbytes", "bytes", "length", "byte_length").firstOrNull { node.has(it) }
            if (hasOffset && sizeKey != null) {
              val off = node.optLong("offset", -1L)
              val sz = node.optLong(sizeKey, -1L)
              if (off >= 0L && sz >= 0L) {
                entryCount++
                val end = off + sz
                if (end > maxEnd) maxEnd = end
                if (foundDetails.size < 12) foundDetails += "$path: off=$off+$sz=$end"
              }
            }
            for (k in node.keys()) scanNode(node.opt(k), if (path.isEmpty()) k else "$path.$k")
          }
          is JSONArray -> {
            for (i in 0 until node.length()) scanNode(node.opt(i), "$path[$i]")
          }
        }
      }
      scanNode(root, "")
      if (entryCount == 0) {
        out.appendLine("    depth.json cross-check: no {offset, size/nbytes/length} pairs found")
      } else {
        val status = if (maxEnd == decompressedBytes) "EXACT_MATCH" else "MISMATCH (diff=${decompressedBytes - maxEnd})"
        out.appendLine("    depth.json entriesWithOffsetSize: $entryCount, max(offset+size): $maxEnd -> $status")
        foundDetails.forEach { out.appendLine("      - $it") }
      }
    } catch (t: Throwable) {
      writeThrowable(out, "depth.bin.gz", t, "    ")
    }
  }

  /** Parses NumPy `.npy` inside `.npy.gz`: header fields + first 20 + last 10 + min/max. */
  fun dumpNumpyNpyGz(out: Appendable, file: File) {
    if (!file.isFile) {
      out.appendLine("  [NPY] ${file.name}: NOT PRESENT")
      return
    }
    out.appendLine("  [NPY] ${file.name} (${file.length()} B compressed):")
    try {
      val bytes = GZIPInputStream(BufferedInputStream(FileInputStream(file), 32 * 1024)).use { it.readBytes() }
      out.appendLine("    decompressedBytes: ${bytes.size}")
      if (bytes.size < 10) {
        out.appendLine("    ERROR: too short for .npy header")
        return
      }
      val magicHex = bytes.take(6).joinToString(" ") { String.format(Locale.ROOT, "%02X", it) }
      val validMagic = bytes[0] == 0x93.toByte() &&
        bytes[1] == 'N'.code.toByte() && bytes[2] == 'U'.code.toByte() &&
        bytes[3] == 'M'.code.toByte() && bytes[4] == 'P'.code.toByte() && bytes[5] == 'Y'.code.toByte()
      val major = bytes[6].toInt() and 0xFF
      val minor = bytes[7].toInt() and 0xFF
      out.appendLine("    magic: [$magicHex] valid=$validMagic version=$major.$minor")
      if (!validMagic) return

      val (headerLen, dataStart) = if (major == 1) {
        val len = ByteBuffer.wrap(bytes, 8, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        len to (10 + len)
      } else {
        val len = ByteBuffer.wrap(bytes, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
        len to (12 + len)
      }
      val headerText = String(bytes, dataStart - headerLen, headerLen, Charsets.US_ASCII).trim()
      val descr = Regex("""'descr'\s*:\s*'([^']+)'""").find(headerText)?.groupValues?.getOrNull(1) ?: "(unknown)"
      val fortran = Regex("""'fortran_order'\s*:\s*(True|False)""").find(headerText)?.groupValues?.getOrNull(1) ?: "(unknown)"
      val shape = Regex("""'shape'\s*:\s*\(([^)]*)\)""").find(headerText)?.groupValues?.getOrNull(1)?.trim() ?: "(unknown)"
      out.appendLine("    headerRaw: $headerText")
      out.appendLine("    descr=$descr fortran_order=$fortran shape=($shape)")

      val payloadLen = bytes.size - dataStart
      val byteOrder = if (descr.startsWith(">")) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
      val typeCode = descr.removePrefix("<").removePrefix(">").removePrefix("|")
      val bb = ByteBuffer.wrap(bytes, dataStart, payloadLen).order(byteOrder)

      when (typeCode) {
        "i4", "i8", "i2", "i1", "u1", "u2", "u4" -> {
          val elemBytes = when (typeCode) {
            "i8" -> 8
            "i4", "u4" -> 4
            "i2", "u2" -> 2
            else -> 1
          }
          val count = payloadLen / elemBytes
          var min = Long.MAX_VALUE
          var max = Long.MIN_VALUE
          val first20 = mutableListOf<Long>()
          val last10 = ArrayDeque<Long>()
          for (i in 0 until count) {
            val v = when (typeCode) {
              "i8" -> bb.long
              "i4" -> bb.int.toLong()
              "u4" -> bb.int.toLong() and 0xFFFF_FFFFL
              "i2" -> bb.short.toLong()
              "u2" -> bb.short.toLong() and 0xFFFFL
              "i1" -> bb.get().toLong()
              else -> bb.get().toLong() and 0xFFL
            }
            if (v < min) min = v
            if (v > max) max = v
            if (first20.size < 20) first20 += v
            if (last10.size == 10) last10.removeFirst()
            last10.addLast(v)
          }
          out.appendLine("    elementCount: $count (payloadBytes=$payloadLen)")
          out.appendLine("    min=$min max=$max")
          out.appendLine("    first20: $first20")
          out.appendLine("    last10: ${last10.toList()}")
        }
        "f4", "f8" -> {
          val elemBytes = if (typeCode == "f8") 8 else 4
          val count = payloadLen / elemBytes
          var min = Double.POSITIVE_INFINITY
          var max = Double.NEGATIVE_INFINITY
          val first20 = mutableListOf<String>()
          val last10 = ArrayDeque<String>()
          for (i in 0 until count) {
            val v = if (typeCode == "f8") bb.double else bb.float.toDouble()
            if (v.isFinite()) {
              if (v < min) min = v
              if (v > max) max = v
            }
            val fmt = String.format(Locale.ROOT, "%.5g", v)
            if (first20.size < 20) first20 += fmt
            if (last10.size == 10) last10.removeFirst()
            last10.addLast(fmt)
          }
          out.appendLine("    elementCount: $count (payloadBytes=$payloadLen)")
          out.appendLine("    min=$min max=$max")
          out.appendLine("    first20: $first20")
          out.appendLine("    last10: ${last10.toList()}")
        }
        else -> {
          out.appendLine("    unsupported dtype=$typeCode payloadBytes=$payloadLen")
        }
      }
    } catch (t: Throwable) {
      writeThrowable(out, file.name, t, "    ")
    }
  }

  /** Gunzips `spiece.model.gz`, checks protobuf wire-format header tags, hex + printable sample. */
  fun dumpSentencePieceProtoGz(out: Appendable, file: File) {
    if (!file.isFile) {
      out.appendLine("  [SPIECE] ${file.name}: NOT PRESENT")
      return
    }
    out.appendLine("  [SPIECE] ${file.name} (${file.length()} B compressed):")
    try {
      var total = 0L
      val headBuf = ByteArrayOutputStream(256)
      val buf = ByteArray(32 * 1024)
      GZIPInputStream(BufferedInputStream(FileInputStream(file), 32 * 1024)).use { gz ->
        while (true) {
          val n = gz.read(buf)
          if (n <= 0) break
          if (headBuf.size() < 256) {
            headBuf.write(buf, 0, minOf(n, 256 - headBuf.size()))
          }
          total += n.toLong()
        }
      }
      val head = headBuf.toByteArray()
      val hex32 = head.take(32).joinToString(" ") { String.format(Locale.ROOT, "%02X", it) }
      val firstTagValid = checkProtobufFirstTag(head)
      val printable = head.map { b ->
        val c = b.toInt() and 0xFF
        if (c in 32..126) c.toChar() else '.'
      }.joinToString("").take(160)
      out.appendLine("    decompressedBytes: $total")
      out.appendLine("    first32Hex: $hex32")
      out.appendLine("    protobufWireCheck: $firstTagValid")
      out.appendLine("    printableSample: $printable")
    } catch (t: Throwable) {
      writeThrowable(out, file.name, t, "    ")
    }
  }

  private fun summarizeJsonValueStats(value: Any?): String =
    when (value) {
      is JSONArray -> summarizeJsonArray(value)
      is JSONObject -> {
        val subKeys = value.keys().asSequence().toList().sorted()
        val parts = subKeys.map { sk ->
          val sv = value.opt(sk)
          val desc = when (sv) {
            is JSONArray -> summarizeJsonArray(sv)
            is JSONObject -> "object(keys=${sv.length()})"
            is Number -> "number($sv)"
            is String -> "string(len=${sv.length})"
            is Boolean -> "bool($sv)"
            else -> sv?.javaClass?.simpleName ?: "null"
          }
          "$sk=$desc"
        }
        "object(keys=${subKeys.size}): ${parts.joinToString(", ")}"
      }
      is Number -> "number($value)"
      is String -> "string(len=${value.length})"
      is Boolean -> "bool($value)"
      else -> value?.javaClass?.simpleName ?: "null"
    }

  private fun summarizeJsonArray(arr: JSONArray): String {
    if (arr.length() == 0) return "array[0]"
    val dims = mutableListOf(arr.length())
    var sample: Any? = arr.opt(0)
    while (sample is JSONArray && sample.length() > 0) {
      dims += sample.length()
      sample = sample.opt(0)
    }
    var min = Double.POSITIVE_INFINITY
    var max = Double.NEGATIVE_INFINITY
    var numCount = 0
    fun collect(a: JSONArray) {
      for (i in 0 until a.length()) {
        when (val el = a.opt(i)) {
          is Number -> {
            val d = el.toDouble()
            if (d.isFinite()) {
              if (d < min) min = d
              if (d > max) max = d
              numCount++
            }
          }
          is JSONArray -> collect(el)
        }
      }
    }
    if (sample is Number) {
      collect(arr)
      val dtype = if (sample is Int || sample is Long) "int" else "float"
      val range = if (numCount > 0) String.format(Locale.ROOT, "min=%.5g max=%.5g", min, max) else "empty"
      return "array${dims.joinToString(prefix = "[", postfix = "]", separator = "x")} dtype=$dtype n=$numCount $range"
    }
    return "array${dims.joinToString(prefix = "[", postfix = "]", separator = "x")} elem=${sample?.javaClass?.simpleName ?: "null"}"
  }

  private fun checkProtobufFirstTag(bytes: ByteArray): String {
    if (bytes.isEmpty()) return "EMPTY"
    var idx = 0
    fun readVarint(): Long? {
      var shift = 0
      var result = 0L
      while (idx < bytes.size && shift <= 63) {
        val b = bytes[idx++].toInt() and 0xFF
        result = result or ((b and 0x7F).toLong() shl shift)
        if ((b and 0x80) == 0) return result
        shift += 7
      }
      return null
    }
    val tag = readVarint() ?: return "INVALID_VARINT"
    val fieldNumber = tag ushr 3
    val wireType = (tag and 0x7L).toInt()
    val wireName = when (wireType) {
      0 -> "varint"
      1 -> "fixed64"
      2 -> "length_delimited"
      5 -> "fixed32"
      else -> "unexpected($wireType)"
    }
    return if (fieldNumber > 0L && wireType in setOf(0, 1, 2, 5)) {
      val lenInfo = if (wireType == 2) {
        val len = readVarint()
        " len=$len"
      } else {
        ""
      }
      "VALID_HEADER (field=$fieldNumber, wire=$wireName$lenInfo)"
    } else {
      "SUSPECT_HEADER (field=$fieldNumber, wire=$wireName)"
    }
  }

  private fun formatCountMap(map: Map<String, Int>): String =
    if (map.isEmpty()) "{}"
    else map.entries.sortedByDescending { it.value }.joinToString(prefix = "{", postfix = "}", separator = ", ") {
      "${it.key}=${it.value}"
    }

  private fun quoteTok(s: String): String =
    "\"" + s.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""
}
