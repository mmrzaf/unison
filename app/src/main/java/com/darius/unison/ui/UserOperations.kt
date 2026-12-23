package com.darius.unison.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Counts [block] as one running operation, so overlapping work keeps the busy state until the last.
 */
internal suspend fun <T> MutableStateFlow<Int>.withBusyOperation(block: suspend () -> T): T {
    update { it + 1 }
    return try {
        block()
    } finally {
        update { it - 1 }
    }
}

/**
 * Kotlin's standard runCatching also captures CancellationException. UI operations must let
 * structured cancellation propagate so Activity/ViewModel teardown never becomes a fake error.
 */
internal suspend fun <T> userResult(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }
