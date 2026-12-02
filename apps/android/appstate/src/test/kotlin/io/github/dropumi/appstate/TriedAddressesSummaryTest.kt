// SPDX-License-Identifier: MPL-2.0
package io.github.dropumi.appstate

import io.github.dropumi.ffi.DialAttempt
import io.github.dropumi.ffi.DialOutcome
import io.github.dropumi.ffi.Direction
import io.github.dropumi.ffi.ErrorCode
import io.github.dropumi.ffi.TimeoutPhase
import io.github.dropumi.ffi.TransferResult
import io.github.dropumi.ffi.TransferStatus
import org.junit.Assert.assertEquals
import org.junit.Test

/** A send that ran out of time says which addresses it tried (local history only). */
class TriedAddressesSummaryTest {
    private val a = DialAttempt("192.168.18.195:47321", DialOutcome.TIMED_OUT)
    private val b = DialAttempt("192.168.139.3:47321", DialOutcome.TIMED_OUT)

    private fun failed(error: ErrorCode, phase: TimeoutPhase?, attempts: List<DialAttempt>) = TransferResult(
        status = TransferStatus.FAILED,
        transferId = "aa",
        filesStored = 0u,
        filesFailed = 0u,
        bytes = 0u,
        elapsedMs = 5u,
        rejectCause = null,
        cancelledBy = null,
        cancelCause = null,
        error = error,
        timeoutPhase = phase,
        attempts = attempts,
    )

    @Test
    fun timeoutSummaryNamesTheAddressesTried() {
        val r = failed(ErrorCode.TIMEOUT, TimeoutPhase.CONNECT, listOf(a, b))
        assertEquals(
            ErrorCatalog.text(ErrorCode.TIMEOUT).title + ". Tried 192.168.18.195:47321 and 192.168.139.3:47321: no reply.",
            ErrorCatalog.summary(r, Direction.OUTGOING),
        )
    }

    @Test
    fun handshakeTimeoutSummarySaysItWasReached() {
        val reached = DialAttempt("192.168.18.195:47321", DialOutcome.CONNECTED)
        val r = failed(ErrorCode.TIMEOUT, TimeoutPhase.HANDSHAKE, listOf(reached))
        assertEquals(
            ErrorCatalog.text(ErrorCode.TIMEOUT).title + ". Reached 192.168.18.195:47321, but it did not answer in time.",
            ErrorCatalog.summary(r, Direction.OUTGOING),
        )
    }

    @Test
    fun otherFailuresAndIncomingKeepTheCatalogTitle() {
        val lost = failed(ErrorCode.CONNECTION_LOST, null, listOf(a))
        assertEquals(ErrorCatalog.text(ErrorCode.CONNECTION_LOST).title, ErrorCatalog.summary(lost, Direction.OUTGOING))
        val incoming = failed(ErrorCode.TIMEOUT, TimeoutPhase.CONNECT, listOf(a))
        assertEquals(ErrorCatalog.text(ErrorCode.TIMEOUT).title, ErrorCatalog.summary(incoming, Direction.INCOMING))
    }
}
