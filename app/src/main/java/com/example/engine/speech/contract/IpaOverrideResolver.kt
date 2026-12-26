package com.example.engine.speech.contract

/**
 * Ordered priority tiers for Standard-IPA pronunciation overrides.
 * Lower [priority] wins during span conflict resolution:
 * `USER_CUSTOM` > `DOMAIN_PACK` > `NAMES_HETERONYMS` > `CORE_LEXICON` > `OOV_G2P`.
 */
enum class IpaOverrideSource(val priority: Int) {
  USER_CUSTOM(0),
  DOMAIN_PACK(1),
  NAMES_HETERONYMS(2),
  CORE_LEXICON(3),
  OOV_G2P(4),
}

/**
 * Single pluggable layer providing NFC slash-free Standard IPA overrides for a text string.
 */
fun interface IpaLookupLayer {
  fun findOverrides(text: String, language: String): List<IpaSpan>
}

/**
 * An [IpaSpan] annotated with the [IpaOverrideSource] layer that produced it.
 */
data class ResolvedIpaSpan(
  val span: IpaSpan,
  val source: IpaOverrideSource,
)

/**
 * Pure-Kotlin priority resolver combining Standard-IPA override layers without any engine coupling.
 *
 * Resolution rule:
 * `User Custom Rules` > `Active Domain Pack` > `Names / Heteronyms` > `Core Lexicon` > `Rule-based OOV G2P`.
 *
 * Overlapping spans from lower-priority layers are dropped so each character belongs to at most
 * one winning override.
 */
class IpaOverrideResolver(
  private val userCustomLayer: IpaLookupLayer = EmptyLayer,
  private val domainPackLayer: IpaLookupLayer = EmptyLayer,
  private val namesHeteronymsLayer: IpaLookupLayer = EmptyLayer,
  private val coreLexiconLayer: IpaLookupLayer = EmptyLayer,
  private val oovG2pLayer: IpaLookupLayer = EmptyLayer,
) {

  fun resolve(text: String, language: String): List<ResolvedIpaSpan> {
    if (text.isEmpty()) return emptyList()
    val orderedLayers =
      listOf(
        IpaOverrideSource.USER_CUSTOM to userCustomLayer,
        IpaOverrideSource.DOMAIN_PACK to domainPackLayer,
        IpaOverrideSource.NAMES_HETERONYMS to namesHeteronymsLayer,
        IpaOverrideSource.CORE_LEXICON to coreLexiconLayer,
        IpaOverrideSource.OOV_G2P to oovG2pLayer,
      )
    val accepted = ArrayList<ResolvedIpaSpan>()
    for ((source, layer) in orderedLayers) {
      val candidates = layer.findOverrides(text, language)
      for (rawSpan in candidates) {
        if (rawSpan.start < 0 || rawSpan.end > text.length || rawSpan.end <= rawSpan.start) continue
        val clean = rawSpan.normalized()
        if (clean.standardIpa.isEmpty()) continue
        val overlaps =
          accepted.any { existing ->
            clean.start < existing.span.end && clean.end > existing.span.start
          }
        if (!overlaps) {
          accepted.add(ResolvedIpaSpan(span = clean, source = source))
        }
      }
    }
    accepted.sortBy { it.span.start }
    return accepted
  }

  /** Convenience helper returning only the winning [IpaSpan] list for [SpokenUtterance.ipaOverrides]. */
  fun resolveSpans(text: String, language: String): List<IpaSpan> =
    resolve(text, language).map { it.span }

  companion object {
    val EmptyLayer: IpaLookupLayer = IpaLookupLayer { _, _ -> emptyList() }
  }
}
