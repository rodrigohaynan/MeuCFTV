package com.rodrigohaynan.meucftv

import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Decide quais clipes apagar quando o espaço acaba.
 *
 * Clipes com movimento (ou de falta de energia) valem mais: ficam guardados cerca de
 * [KEEP_FACTOR] vezes mais tempo que os parados.
 */
object ClipRetention {
    const val KEEP_FACTOR = 4L

    class Item(val id: String, val stamp: String, val size: Long)

    /** Na ordem em que devem ser apagados. */
    fun order(items: List<Item>, nowMs: Long): List<Item> =
        items.map { it to effectiveAge(it.stamp, nowMs) }
            .sortedWith(compareByDescending<Pair<Item, Long>> { it.second }.thenBy { it.first.stamp })
            .map { it.first }

    /** O que apagar para caber em [limitBytes] (com 5% de folga). */
    fun toDelete(items: List<Item>, limitBytes: Long, nowMs: Long): List<Item> {
        var total = items.sumOf { it.size }
        if (total <= limitBytes) return emptyList()
        val target = (limitBytes * 0.95).toLong()
        val result = ArrayList<Item>()
        for (item in order(items, nowMs)) {
            if (total <= target) break
            total -= item.size
            result += item
        }
        return result
    }

    private fun effectiveAge(stamp: String, nowMs: Long): Long {
        val time = millis(stamp) ?: return Long.MAX_VALUE
        val age = (nowMs - time).coerceAtLeast(0L)
        return if (DvrKeys.isMotion(stamp) || DvrKeys.isOutage(stamp)) age / KEEP_FACTOR else age
    }

    /** "20261204-132048_mov" -> horário em milissegundos. */
    fun millis(stamp: String): Long? =
        runCatching { SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).parse(stamp.take(15))?.time }.getOrNull()
}
