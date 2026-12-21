package com.darius.unison.ui

import kotlin.random.Random

enum class QueueSelectionMode {
    ALL,
    FIRST_N,
    RANDOM_N,
}

data class QueueSelectionSpec(
    val mode: QueueSelectionMode = QueueSelectionMode.ALL,
    val count: Int? = null,
    val seed: Long = 0L,
)

data class PendingQueueSelection(
    val id: Long,
    val title: String,
    val totalCount: Int,
    val availableSlots: Int,
) {
    val maxSelectable: Int
        get() = minOf(totalCount, availableSlots)
}

/** Deterministic subset/order policy for large source lists and folder queue additions. */
internal object QueueSelectionPolicy {
    fun <T> select(items: List<T>, availableSlots: Int, spec: QueueSelectionSpec): List<T> {
        val unique = items.distinct()
        if (availableSlots <= 0 || unique.isEmpty()) return emptyList()
        val limit = minOf(unique.size, availableSlots)
        return when (spec.mode) {
            QueueSelectionMode.ALL -> unique.take(availableSlots)
            QueueSelectionMode.FIRST_N -> unique.take((spec.count ?: limit).coerceIn(1, limit))
            QueueSelectionMode.RANDOM_N -> {
                val count = (spec.count ?: limit).coerceIn(1, limit)
                // Select across the full source, then keep the shuffled insertion order.
                unique.shuffled(Random(spec.seed)).take(count)
            }
        }
    }
}
