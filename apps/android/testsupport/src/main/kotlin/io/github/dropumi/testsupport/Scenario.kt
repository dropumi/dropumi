// SPDX-License-Identifier: MPL-2.0
//
// UI state test scenarios (a port of the Apple app's UITestScenarios): what
// the fake core and the settings hold when MainActivity starts. A rule in
// the app's androidTest applies one to a fresh fake graph before the
// activity launches. Results are labelled "UI state test (fake core)"; they
// say nothing about the real core.

package io.github.dropumi.testsupport

import io.github.dropumi.appstate.AppModel
import io.github.dropumi.appstate.HistoryEntry
import io.github.dropumi.appstate.OutgoingFile
import io.github.dropumi.appstate.SettingsStore
import io.github.dropumi.core.discovery.AdvertiseState
import io.github.dropumi.core.discovery.Advertising
import io.github.dropumi.ffi.CodePurpose
import io.github.dropumi.ffi.Direction
import io.github.dropumi.ffi.ErrorCode
import io.github.dropumi.ffi.NodeEvent
import io.github.dropumi.ffi.OfferedFile
import io.github.dropumi.ffi.PairingResult
import io.github.dropumi.ffi.Progress
import io.github.dropumi.ffi.PromptCloseReason
import io.github.dropumi.ffi.SendTarget
import io.github.dropumi.ffi.TransferStatus
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Every scenario but [ADVERTISING_OFF] runs with advertising allowed and
 * registered, so its screens show no "Not listed nearby" card.
 */
enum class Scenario {
    /** First launch: onboarding, nothing received or paired. */
    ONBOARDING,

    /** Onboarded, receiving from paired devices, nothing nearby. */
    NEARBY_EMPTY,

    /** Three devices nearby: one not paired, one whose name hints at a paired alias, one more not paired. */
    NEARBY,

    /** As NEARBY_EMPTY, but advertising is not allowed on this Android version (the R21 gate is closed). */
    ADVERTISING_OFF,

    /** An offer from a device that is not paired, with a code to compare. */
    OFFER_UNVERIFIED,

    /** An offer from a paired device (alias "Studio Mac"); no code. */
    OFFER_PAIRED,

    /** A pairing code. */
    CODE_PAIRING,

    /** A pair request (ADR-0015) from a device that is not paired, under Paired only: no "Accept once" (prompt [PAIR_REQUEST_PROMPT]). */
    OFFER_PAIR_REQUEST,

    /** As OFFER_PAIR_REQUEST, where the core also allows "Accept once" (Everyone mode). */
    OFFER_PAIR_REQUEST_ONCE,

    /** The sender's code for a pair and send. */
    CODE_PAIR_AND_SEND,

    /** An offer of 1500 files: the prompt carries 200, the rest are paged from the core. */
    OFFER_1500_FILES,

    /** A finished receive in the history and a receive in progress. */
    TRANSFERS,

    /** Two documents handed over by the share target ([sharedItems]), waiting for a device. */
    SHARED_ITEMS,

    /**
     * Pairing like the core: Maya's phone and a device whose name hints at
     * Studio Mac nearby, and this device on 192.168.1.20. Pair requests are
     * never answered; the test delivers what the other device does.
     */
    PAIRING,

    /** As PAIRING, with no device nearby. */
    PAIRING_EMPTY,

    /** As PAIRING; the device asked is not ready to pair (its pairing ends NOT_AUTHORIZED before a code). */
    PAIRING_NOT_READY,

    /**
     * As PAIRING; the device asked shows a code (prompt 7). Once this device
     * answers it, the core closes the prompt and the pairing ends
     * PAIRING_REJECTED, as it does when anyone says no.
     */
    PAIRING_CODES,

    /**
     * `toast-success`: the test sends two files to Studio Mac ([send]); the
     * core finishes the send as completed before the call returns.
     */
    TOAST_SUCCESS,

    /** `toast-failure`: as TOAST_SUCCESS, but the send fails (connection lost). */
    TOAST_FAILURE,

    /**
     * `transfers-history`: six finished transfers over five days ([history]),
     * both directions, mixed outcomes; nothing running.
     */
    TRANSFERS_HISTORY,
    ;

    /** Content URIs waiting in the share hand-off when the model starts. */
    val sharedItems: List<String>
        get() = if (this == SHARED_ITEMS) listOf(SHARED_PHOTO, SHARED_NOTES) else emptyList()

    /** This device's local IPv4 addresses (the model's localAddresses). */
    val localAddresses: List<String>
        get() = if (isPairing) listOf("192.168.1.20") else emptyList()

    private val isPairing: Boolean
        get() = this == PAIRING || this == PAIRING_EMPTY || this == PAIRING_NOT_READY || this == PAIRING_CODES

    /** The advertiser the model starts with. */
    fun advertising(): Advertising = if (this == ADVERTISING_OFF) Advertising.CLOSED else RegisteredAdvertising()

    /** Sets up [core] and [settings]; the events wait in the fake core for the model's start. */
    fun configure(core: FakeCoreClient, settings: SettingsStore) {
        settings.onboarded = this != ONBOARDING
        if (isPairing) core.scriptPairingLikeTheCore()
        if (isPairing && this != PAIRING_EMPTY) {
            core.emit(
                NodeEvent.PeerFound(Fixtures.nearby("Maya's phone", "dropumi-00000001")),
                NodeEvent.PeerFound(Fixtures.nearby("Studio Mac", "dropumi-00000002", hintAlias = "Studio Mac")),
            )
        }
        when (this) {
            ONBOARDING, NEARBY_EMPTY, ADVERTISING_OFF, SHARED_ITEMS, PAIRING, PAIRING_EMPTY, TRANSFERS_HISTORY -> Unit
            TOAST_SUCCESS, TOAST_FAILURE -> {
                val result = if (this == TOAST_SUCCESS) {
                    Fixtures.result(TransferStatus.COMPLETED).copy(filesStored = 2u)
                } else {
                    Fixtures.result(TransferStatus.FAILED).copy(error = ErrorCode.CONNECTION_LOST)
                }
                core.emitBeforeReturning("send") { op -> listOf(NodeEvent.TransferFinished(op, Direction.OUTGOING, result)) }
            }
            PAIRING_NOT_READY -> core.emitBeforeReturning("pair") { op ->
                listOf(NodeEvent.PairingFinished(op, PairingResult.Failed(ErrorCode.NOT_AUTHORIZED)))
            }
            PAIRING_CODES -> {
                var request: ULong? = null
                core.emitBeforeReturning("pair") { op ->
                    request = op
                    listOf(NodeEvent.PromptOpened(Fixtures.code(id = CODE_PROMPT, operation = op)))
                }
                core.onCall = { call ->
                    val op = request
                    if (call is FakeCoreClient.Call.AnswerCode && call.promptId == CODE_PROMPT && op != null) {
                        core.emit(
                            NodeEvent.PromptClosed(CODE_PROMPT, PromptCloseReason.ANSWERED),
                            NodeEvent.PairingFinished(op, PairingResult.Failed(ErrorCode.PAIRING_REJECTED)),
                        )
                    }
                }
            }
            NEARBY -> core.emit(
                NodeEvent.PeerFound(Fixtures.nearby("Maya's phone", "dropumi-00000001")),
                NodeEvent.PeerFound(Fixtures.nearby("Studio Mac", "dropumi-00000002", hintAlias = "Studio Mac")),
                NodeEvent.PeerFound(Fixtures.nearby("Pixel 8", "dropumi-00000003")),
            )
            OFFER_UNVERIFIED -> {
                val offer = Fixtures.offer(
                    files = listOf(
                        OfferedFile("Beach-trip.mov", 18_200_000u),
                        OfferedFile("IMG_2041.heic", 4_100_000u),
                        OfferedFile("Lease-draft.pdf", 2_300_000u),
                    ),
                )
                core.emit(
                    NodeEvent.OfferReceived("aa", Fixtures.peer(), 3u, 24_600_000u),
                    NodeEvent.PromptOpened(offer),
                )
            }
            OFFER_PAIRED -> {
                val paired = Fixtures.peer(name = "MacBook", trusted = true, alias = "Studio Mac")
                core.emit(
                    NodeEvent.OfferReceived("bb", paired, 1u, 2_300_000u),
                    NodeEvent.PromptOpened(
                        Fixtures.offer(
                            id = 3u,
                            transferId = "bb",
                            peer = paired,
                            code = null,
                            files = listOf(OfferedFile("Lease-draft.pdf", 2_300_000u)),
                        ),
                    ),
                )
            }
            CODE_PAIRING -> core.emit(NodeEvent.PromptOpened(Fixtures.code()))
            OFFER_PAIR_REQUEST, OFFER_PAIR_REQUEST_ONCE -> {
                val files = listOf(OfferedFile("Beach-trip.mov", 18_200_000u), OfferedFile("IMG_2041.heic", 4_100_000u))
                core.emit(
                    NodeEvent.OfferReceived("pp", Fixtures.peer(), 2u, 22_300_000u),
                    NodeEvent.PromptOpened(
                        Fixtures.offer(
                            id = PAIR_REQUEST_PROMPT,
                            transferId = "pp",
                            pairRequest = true,
                            canAcceptOnce = this == OFFER_PAIR_REQUEST_ONCE,
                            files = files,
                        ),
                    ),
                )
            }
            CODE_PAIR_AND_SEND -> core.emit(
                NodeEvent.PromptOpened(Fixtures.code(purpose = CodePurpose.PAIR_AND_SEND, peer = Fixtures.peer(name = "Pixel 8"))),
            )
            OFFER_1500_FILES -> {
                val inline = (0 until INLINE_FILES).map { OfferedFile("file-$it.bin", 1u) }
                core.emit(NodeEvent.PromptOpened(Fixtures.offer(files = inline, fileCount = 1_500u)))
            }
            TRANSFERS -> {
                val paired = Fixtures.peer(name = "MacBook", trusted = true, alias = "Studio Mac")
                core.emit(
                    NodeEvent.OfferReceived("cc", paired, 1u, 4_100_000u),
                    NodeEvent.TransferAccepted(null, "cc"),
                    NodeEvent.FileSaved("cc", 0u, "IMG_2041.heic", 4_100_000u, "00"),
                    NodeEvent.TransferFinished(null, Direction.INCOMING, Fixtures.result(TransferStatus.COMPLETED, "cc")),
                    NodeEvent.OfferReceived("dd", paired, 1u, 18_200_000u),
                    NodeEvent.TransferAccepted(null, "dd"),
                    NodeEvent.TransferProgress(null, "dd", Progress(11_300_000u, 18_200_000u, 0u, 1u)),
                )
            }
        }
    }

    /**
     * The history this scenario starts with, relative to [nowMs] in the
     * device's time zone: TRANSFERS_HISTORY's six entries, otherwise none.
     */
    fun history(nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): List<HistoryEntry> {
        if (this != TRANSFERS_HISTORY) return emptyList()
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        fun daysAgo(days: Long): Long = today.minusDays(days).atTime(18, 0).atZone(zone).toInstant().toEpochMilli()
        // Earlier today, but never before midnight.
        val startOfToday = today.atStartOfDay(zone).toInstant().toEpochMilli()
        fun minutesAgo(minutes: Long): Long = maxOf(startOfToday, nowMs - minutes * 60_000)
        fun entry(
            id: String,
            atMs: Long,
            outgoing: Boolean,
            peer: String,
            files: List<String>,
            outcome: HistoryEntry.Outcome,
            summary: String,
        ) = HistoryEntry(id, outgoing, peer, true, files, 1_000_000u, outcome, summary, atMs, emptyList())
        return listOf(
            entry("h1", minutesAgo(1), false, "Studio Mac", listOf("IMG_2041.heic"), HistoryEntry.Outcome.COMPLETED, "All files saved and checked"),
            entry("h2", minutesAgo(2), true, "Maya's phone", listOf("Lease-draft.pdf"), HistoryEntry.Outcome.COMPLETED, "Sent and checked"),
            entry("h3", daysAgo(1), true, "Pixel 8", listOf("Beach-trip.mov"), HistoryEntry.Outcome.REJECTED, "Declined"),
            entry("h4", daysAgo(2), false, "Maya's phone", listOf("Notes.txt"), HistoryEntry.Outcome.FAILED, "Connection lost"),
            entry("h5", daysAgo(3), false, "Studio Mac", listOf("Holiday.zip", "Map.png"), HistoryEntry.Outcome.PARTIAL, "1 of 2 files saved"),
            entry("h6", daysAgo(4), true, "Studio Mac", listOf("Budget.xlsx"), HistoryEntry.Outcome.COMPLETED, "Sent and checked"),
        )
    }

    /** TOAST_SUCCESS and TOAST_FAILURE: what the test does on the model's thread after launch. */
    suspend fun send(model: AppModel) {
        model.addToDraft(
            listOf(
                OutgoingFile("Lease-draft.pdf", 2_300_000u, OutgoingFile.Source.Path("/nonexistent/Lease-draft.pdf")),
                OutgoingFile("IMG_2041.heic", 4_100_000u, OutgoingFile.Source.Path("/nonexistent/IMG_2041.heic")),
            ),
        )
        model.sendDraft(SendTarget.Nearby("dropumi-00000002"), TOAST_PEER, pair = false)
    }

    /** Advertising allowed by the gate and registered. */
    private class RegisteredAdvertising : Advertising {
        override val gateOpen = true
        override val state: StateFlow<AdvertiseState> =
            MutableStateFlow<AdvertiseState>(AdvertiseState.Registered).asStateFlow()
    }

    companion object {
        /** The code prompt PAIRING_CODES opens. */
        val CODE_PROMPT: ULong = 7u

        /** The pair request OFFER_PAIR_REQUEST and OFFER_PAIR_REQUEST_ONCE open. */
        val PAIR_REQUEST_PROMPT: ULong = 5u

        /** The device TOAST_SUCCESS and TOAST_FAILURE send to. */
        const val TOAST_PEER = "Studio Mac"

        /** The files an offer prompt carries; the core lists the rest through offerFiles. */
        const val INLINE_FILES = 200

        /** The documents SHARED_ITEMS hands over. */
        const val SHARED_PHOTO = "content://io.github.dropumi.test.documents/document/photo"
        const val SHARED_NOTES = "content://io.github.dropumi.test.documents/document/notes"
    }
}
