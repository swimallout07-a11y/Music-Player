/**
 * Convx Project (C) 2026
 * Licensed under GPL-3.0 | see git history for contributors
 */

package com.convx.music.utils

import com.atilika.kuromoji.ipadic.Tokenizer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import com.convx.music.utils.TitleOrdering.sortedByTitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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

    private val vowelRows = mapOf(
        'あ' to "あかさたなはまやらわがざだばぱぁゃゎ",
        'い' to "いきしちにひみりゐぎじぢびぴぃ",
        'う' to "うくすつぬふむゆるぐずづぶぷぅゅゔっ",
        'え' to "えけせてねへめれゑげぜでべぺぇ",
        'お' to "おこそとのほもよろをごぞどぼぽぉょ",
    )
    private val vowelOf: Map<Char, Char> =
        buildMap { vowelRows.forEach { (v, chars) -> chars.forEach { put(it, v) } } }

    /**
     * Sort key for kana titles that does not depend on the device's collator: dakuten and handakuten are
     * dropped (they only break ties), a long-vowel mark repeats the vowel before it (コーヒー = こうひい),
     * and hiragana code points already run in gojuon order.
     */
    private fun kanaKey(filed: String): Pair<String, String> {
        val primary = StringBuilder(filed.length)
        for (ch in Normalizer.normalize(filed, Normalizer.Form.NFD)) {
            when {
                ch == '\u3099' || ch == '\u309A' -> Unit
                ch == 'ー' -> primary.append(primary.lastOrNull()?.let { vowelOf[it] } ?: ch)
                else -> primary.append(ch.lowercaseChar())
            }
        }
        return primary.toString() to filed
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
        val collator = Collator.getInstance(Locale.ROOT).apply { strength = Collator.TERTIARY }

        class Keyed(val item: T, val bucket: Int, val primary: String, val secondary: String, val then: String?)

        fun keyOf(title: String): Triple<Int, String, String> {
            val filed = sectionTitle(title)
            val bucket = bucketOf(filed)
            return if (bucket == KANA) {
                val (p, sec) = kanaKey(filed)
                Triple(bucket, p, sec)
            } else {
                Triple(bucket, filed, filed)
            }
        }

        val keyed = map { item ->
            val (bucket, primary, secondary) = keyOf(titleOf(item))
            Keyed(item, bucket, primary, secondary, thenOf?.let { sectionTitle(it(item)) })
        }
        return keyed
            .sortedWith(
                Comparator<Keyed> { a, b ->
                    val byBucket = a.bucket.compareTo(b.bucket)
                    if (byBucket != 0) return@Comparator byBucket
                    val byPrimary = if (a.bucket == KANA) a.primary.compareTo(b.primary) else collator.compare(a.primary, b.primary)
                    if (byPrimary != 0) return@Comparator byPrimary
                    val bySecondary = a.secondary.compareTo(b.secondary)
                    if (bySecondary != 0) return@Comparator bySecondary
                    if (a.then != null && b.then != null) collator.compare(a.then, b.then) else 0
                },
            )
            .map { it.item }
    }
}

/**
 * [items] in gojuon-style title order when [enabled] (otherwise as given). The first pass is instant;
 * a second pass reads kanji titles on a background thread and replaces it.
 */
@Composable
fun <T> rememberTitleSorted(
    items: List<T>,
    enabled: Boolean,
    descending: Boolean = false,
    titleOf: (T) -> String,
): List<T> {
    val quick = remember(items, enabled, descending) {
        if (!enabled) items
        else items.sortedByTitle(useReadings = false, titleOf = titleOf).let { if (descending) it.asReversed() else it }
    }
    val sorted by produceState(quick, quick) {
        value = quick
        if (enabled) {
            value = withContext(Dispatchers.Default) {
                items.sortedByTitle(useReadings = true, titleOf = titleOf).let { if (descending) it.asReversed() else it }
            }
        }
    }
    return sorted
}
