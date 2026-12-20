package com.darius.unison.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueSelectionPolicyTest {
    private val source = (1..50).map { "track-$it" }

    @Test
    fun allTakesSourceOrderUpToAvailableSlots() {
        val selected =
            QueueSelectionPolicy.select(
                source,
                availableSlots = 5,
                spec = QueueSelectionSpec(QueueSelectionMode.ALL),
            )
        assertEquals(source.take(5), selected)
    }

    @Test
    fun firstNTakesTheFirstRequestedCount() {
        val selected =
            QueueSelectionPolicy.select(
                source,
                availableSlots = 10,
                spec = QueueSelectionSpec(QueueSelectionMode.FIRST_N, count = 3),
            )
        assertEquals(source.take(3), selected)
    }

    @Test
    fun randomNUsesTheWholeSourceAndASeededShuffle() {
        val first =
            QueueSelectionPolicy.select(
                source,
                availableSlots = 8,
                spec = QueueSelectionSpec(QueueSelectionMode.RANDOM_N, count = 5, seed = 42L),
            )
        val repeated =
            QueueSelectionPolicy.select(
                source,
                availableSlots = 8,
                spec = QueueSelectionSpec(QueueSelectionMode.RANDOM_N, count = 5, seed = 42L),
            )
        val other =
            QueueSelectionPolicy.select(
                source,
                availableSlots = 8,
                spec = QueueSelectionSpec(QueueSelectionMode.RANDOM_N, count = 5, seed = 99L),
            )

        assertEquals(first, repeated)
        assertEquals(5, first.size)
        assertEquals(5, first.distinct().size)
        assertTrue(first.all(source::contains))
        assertNotEquals(source.take(5), first)
        assertNotEquals(first, other)
    }

    @Test
    fun removesDuplicatesAndClampsToRemainingQueueSpace() {
        val selected =
            QueueSelectionPolicy.select(
                listOf("a", "b", "a", "c"),
                availableSlots = 2,
                spec = QueueSelectionSpec(QueueSelectionMode.FIRST_N, count = 10),
            )
        assertEquals(listOf("a", "b"), selected)
        assertTrue(QueueSelectionPolicy.select(source, 0, QueueSelectionSpec()).isEmpty())
    }

    @Test
    fun randomSelectionCanReachItemsOutsideTheFirstAvailableWindow() {
        val seen = mutableSetOf<String>()
        repeat(40) { seed ->
            seen +=
                QueueSelectionPolicy.select(
                    source,
                    availableSlots = 3,
                    spec =
                        QueueSelectionSpec(
                            QueueSelectionMode.RANDOM_N,
                            count = 3,
                            seed = seed.toLong(),
                        ),
                )
        }
        assertTrue(seen.any { it !in source.take(10) })
    }
}
