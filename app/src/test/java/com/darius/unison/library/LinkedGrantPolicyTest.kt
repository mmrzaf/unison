package com.darius.unison.library

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkedGrantPolicyTest {
    @Test
    fun existingGrantIsAlwaysAllowed() {
        val existing = (1..64).mapTo(hashSetOf()) { "grant-$it" }
        assertTrue(
            LinkedGrantPolicy.allows(
                grantKey = "grant-1",
                existingGrants = existing,
                activeGrants = emptySet(),
                maxGrants = 64,
            )
        )
    }

    @Test
    fun newGrantIsRejectedAtTheCap() {
        val existing = (1..63).mapTo(hashSetOf()) { "grant-$it" }
        assertTrue(
            LinkedGrantPolicy.allows(
                grantKey = "grant-64",
                existingGrants = existing,
                activeGrants = setOf("grant-64"),
                maxGrants = 64,
            )
        )
        assertFalse(
            LinkedGrantPolicy.allows(
                grantKey = "grant-65",
                existingGrants = existing + "grant-64",
                activeGrants = setOf("grant-65"),
                maxGrants = 64,
            )
        )
    }

    @Test
    fun sharedInFlightGrantCountsOnce() {
        val existing = (1..62).mapTo(hashSetOf()) { "grant-$it" }
        val active = setOf("grant-63", "grant-64")
        assertTrue(
            LinkedGrantPolicy.allows(
                grantKey = "grant-63",
                existingGrants = existing,
                activeGrants = active,
                maxGrants = 64,
            )
        )
        assertFalse(
            LinkedGrantPolicy.allows(
                grantKey = "grant-65",
                existingGrants = existing,
                activeGrants = active,
                maxGrants = 64,
            )
        )
    }
}
