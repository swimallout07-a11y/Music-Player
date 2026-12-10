/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | see git history for contributors
 */

package com.convx.music.utils

import com.atilika.kuromoji.ipadic.Tokenizer
import java.text.CollationKey
import java.text.Collator
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Title order for the library.
 *
 * SQLite's `COLLATE NOCASE` only folds ASCII, so the database put Japanese titles by raw code point.
 * This sorts the way the alphabet rail expects: digits, A-Z, kana in gojuon order, then everything else.
 * Titles written with kanji are filed under their reading (via kuromoji) once [prepareReadings] /
 * `sortedByTitle(useReadings = true)` has run for them; until then they sit in the tail bucket.
 */
object TitleOrdering {
    private const val DIGIT = 0
    private const val LATIN = 1
    private const val KANA = 2
    private const val OTHER = 3

    private val tokenizer: Tokenizer by lazy { Tokenizer() }
    private val readings = ConcurrentHashMap<String, String>()

    private fun hasHan(text: String) = text.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }

    /** Reading of a kanji title as hiragana. Slow the first time (loads the dictionary): call off the main thread. */
    private fun computeReading(title: String): String =
        runCatching {
            buildString {
                tokenizer.tokenize(title).forEach { token ->
                    val r = token.reading
                    append(if (r.isNullOrEmpty() || r == "*") token.surface else r)
                }
            }
        }.getOrDefault(title)

    /** Fills the reading cache for every kanji title in [titles]. */
    fun prepareReadings(titles: Collection<String>) {
        titles.forEach { t ->
            if (!readings.containsKey(t) && hasHan(t)) readings[t] = computeReading(t)
        }
    }

    /**
     * The text a title is filed under: width-folded, katakana turned to hiragana, leading punctuation
     * and spaces dropped, a leading accented Latin letter reduced to its base letter, and a kanji title
     * replaced by its reading when that has been prepared.
     */
    fun sectionTitle(title: String): String {
        val source = readings[title] ?: title
        val folded = foldKana(Normalizer.normalize(source, Normalizer.Form.NFKC))
        val start = folded.indexOfFirst { it.isLetterOrDigit() }
        if (start < 0) return ""
        val trimmed = folded.substring(start)
        val first = trimmed[0]
        if (first.code < 0x80 || Character.UnicodeScript.of(first.code) != Character.UnicodeScript.LATIN) return trimmed
        val base = Normalizer.normalize(first.toString(), Normalizer.Form.NFD).first()
        return base + trimmed.substring(1)
    }

    private fun foldKana(text: String): String {
        if (text.none { it in 'ァ'..'ヶ' }) return text
        return buildString(text.length) {
            for (c in text) append(if (c in 'ァ'..'ヶ') c - 0x60 else c)
        }
    }

    private val kanaRows = mapOf(
        "あ" to "あいうえおぁぃぅぇぉゔ",
        "か" to "かきくけこ",
        "さ" to "さしすせそ",
        "た" to "たちつてとっ",
        "な" to "なにぬねの",
        "は" to "はひふへほ",
        "ま" to "まみむめも",
        "や" to "やゆよゃゅょ",
        "ら" to "らりるれろ",
        "わ" to "わゐゑをんゎ",
    )
    private val kanaRowOf: Map<Char, String> =
        buildMap { kanaRows.forEach { (row, chars) -> chars.forEach { put(it, row) } } }

    /** The rail section ("0", "A".."Z", "あ".."わ", or "#") a title files under. */
    fun railSection(title: String): String {
        val filed = sectionTitle(title)
        val first = filed.firstOrNull() ?: return "#"
        return when {
            first.isDigit() -> "0"
            first in 'A'..'Z' -> first.toString()
            first in 'a'..'z' -> first.uppercaseChar().toString()
            else -> {
                val base = Normalizer.normalize(first.toString(), Normalizer.Form.NFD).first()
                kanaRowOf[base] ?: "#"
            }
        }
    }

    private fun bucketOf(filed: String): Int {
        val first = filed.firstOrNull() ?: return OTHER
        return when {
            first.isDigit() -> DIGIT
            first in 'a'..'z' || first in 'A'..'Z' -> LATIN
            railSection(filed) != "#" -> KANA
            else -> OTHER
        }
    }

    /**
     * Orders [this] by the title [titleOf] gives, then by [thenOf] when two titles file the same.
     * With [useReadings] kanji titles are first read (slow once: run on a background dispatcher).
     */
    fun <T> List<T>.sortedByTitle(
        useReadings: Boolean = false,
        titleOf: (T) -> String,
        thenOf: ((T) -> String)? = null,
    ): List<T> {
        if (size < 2) return this
        if (useReadings) {
            prepareReadings(map(titleOf))
            if (thenOf != null) prepareReadings(map(thenOf))
        }
        val collator = Collator.getInstance(Locale.JAPAN).apply { strength = Collator.TERTIARY }
        class Keyed(val item: T, val bucket: Int, val key: CollationKey, val then: CollationKey?)

        val keyed = map { item ->
            val filed = sectionTitle(titleOf(item))
            Keyed(
                item = item,
                bucket = bucketOf(filed),
                key = collator.getCollationKey(filed),
                then = thenOf?.let { collator.getCollationKey(sectionTitle(it(item))) },
            )
        }
        return keyed
            .sortedWith(
                Comparator<Keyed> { a, b ->
                    val byBucket = a.bucket.compareTo(b.bucket)
                    if (byBucket != 0) return@Comparator byBucket
                    val byKey = a.key.compareTo(b.key)
                    if (byKey != 0) return@Comparator byKey
                    if (a.then != null && b.then != null) a.then.compareTo(b.then) else 0
                },
            )
            .map { it.item }
    }
}
