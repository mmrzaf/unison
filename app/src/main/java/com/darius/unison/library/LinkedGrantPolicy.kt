package com.darius.unison.library

/** Admission rule for persisted linked-document grants. */
internal object LinkedGrantPolicy {
    /**
     * An existing grant may always be referenced again. A new grant is admitted only while the
     * union of durable references and in-flight grant owners stays within [maxGrants].
     */
    fun allows(
        grantKey: String,
        existingGrants: Set<String>,
        activeGrants: Set<String>,
        maxGrants: Int,
    ): Boolean =
        grantKey in existingGrants || (existingGrants + activeGrants + grantKey).size <= maxGrants
}
