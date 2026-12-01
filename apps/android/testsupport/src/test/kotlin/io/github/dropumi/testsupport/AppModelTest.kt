// SPDX-License-Identifier: MPL-2.0
//
// The Apple app's AppModelTests, ported one to one (same names), plus the
// Android prompt rules (arming, Back). Virtual time; no sleeps or polls.

package io.github.dropumi.testsupport

import io.github.dropumi.appstate.AppModel
import io.github.dropumi.appstate.Banner
import io.github.dropumi.appstate.ErrorCatalog
import io.github.dropumi.appstate.Formatting
import io.github.dropumi.appstate.HistoryEntry
import io.github.dropumi.appstate.HistoryStore
import io.github.dropumi.appstate.MemorySettingsStore
import io.github.dropumi.appstate.OutgoingFile
import io.github.dropumi.appstate.PairingFlow
import io.github.dropumi.appstate.PeerLabel
import io.github.dropumi.appstate.PendingShare
import io.github.dropumi.appstate.PromptArming
import io.github.dropumi.appstate.ReceiveVisibility
import io.github.dropumi.appstate.Route
import io.github.dropumi.appstate.Toast
import io.github.dropumi.appstate.TransferCalendar
import io.github.dropumi.appstate.TransferFilter
import io.github.dropumi.appstate.TransferPhase
import io.github.dropumi.appstate.promptId
import io.github.dropumi.core.discovery.AdvertiseState
import io.github.dropumi.core.discovery.Advertising
import io.github.dropumi.core.discovery.HostLabelGate
import io.github.dropumi.core.discovery.NsdAdapterCore
import io.github.dropumi.core.discovery.NsdPort
import io.github.dropumi.core.discovery.NsdService
import io.github.dropumi.core.files.Documents
import io.github.dropumi.core.files.ExportResult
import io.github.dropumi.core.files.ReceivedExporter
import io.github.dropumi.core.files.ReceivedFile
import io.github.dropumi.ffi.AcceptMode
import io.github.dropumi.ffi.CancelledBy
import io.github.dropumi.ffi.ConfigProblem
import io.github.dropumi.ffi.Direction
import io.github.dropumi.ffi.DropumiException
import io.github.dropumi.ffi.ErrorCode
import io.github.dropumi.ffi.FileStatus
import io.github.dropumi.ffi.ForeignFile
import io.github.dropumi.ffi.ForeignReader
import io.github.dropumi.ffi.NodeEvent
import io.github.dropumi.ffi.OfferedFile
import io.github.dropumi.ffi.PairingResult
import io.github.dropumi.ffi.PromptCloseReason
import io.github.dropumi.ffi.ReceiveOptions
import io.github.dropumi.ffi.ReceivePolicy
import io.github.dropumi.ffi.ReceiverInfo
import io.github.dropumi.ffi.ReceiverStopReason
import io.github.dropumi.ffi.SendItem
import io.github.dropumi.ffi.SendTarget
import io.github.dropumi.ffi.ServiceAd
import io.github.dropumi.ffi.TransferResult
import io.github.dropumi.ffi.TransferStatus
import java.io.File
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppModelTest {
    private val roots = mutableListOf<File>()
    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun cleanUp() {
        scopes.forEach { it.cancel() }
        roots.forEach { it.deleteRecursively() }
    }

    /**
     * The model's own scope on the test's scheduler. Not a child of the test,
     * so the model's endless event collector does not keep the test open, and
     * not the background scope, so advanceUntilIdle() runs the model's work.
     */
    private fun TestScope.modelScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)).also(scopes::add)

    private class Setup(val model: AppModel, val core: FakeCoreClient, val root: File) {
        val historyFile = File(root, "app/history.json")
        val outgoing = File(root, "outgoing").also { it.mkdirs() }
    }

    /**
     * A model on a fake core and a fresh temporary folder (never a real
     * configuration). [io] is the test's own scheduler unless a test needs a
     * fake call to block on a real thread (CallGate).
     */
    private fun TestScope.makeModel(
        io: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
        settings: MemorySettingsStore = MemorySettingsStore(sdkInt = 36),
        deviceNameSuggestion: () -> String? = { null },
    ): Setup {
        val root = Files.createTempDirectory("dropumi-appmodel").toFile().also(roots::add)
        val core = FakeCoreClient()
        val model = AppModel(
            core = core,
            settings = settings,
            historyStore = HistoryStore(File(root, "app/history.json")),
            scope = modelScope(),
            io = io,
            clock = { testScheduler.currentTime },
            deviceNameSuggestion = deviceNameSuggestion,
        )
        return Setup(model, core, root)
    }

    /** What the UI does 600 ms after a prompt appears. */
    private fun AppModel.armCurrentPrompt() {
        val arming = state.value.arming
        promptElapsed(requireNotNull(arming.promptId), arming.epoch, PromptArming.ARM_AFTER_MS)
    }

    private fun FakeCoreClient.starts() = calls.filterIsInstance<FakeCoreClient.Call.StartReceiving>()

    private companion object {
        /** Bound on the io and model rounds a test runs by hand. */
        const val MAX_ROUNDS = 10
    }

    @Test
    fun unverifiedOfferNeverAnsweredWithoutUserAction() = runTest {
        val s = makeModel()
        s.model.apply(
            listOf(
                NodeEvent.OfferReceived("aa", Fixtures.peer(), 1u, 10u),
                NodeEvent.PromptOpened(Fixtures.offer()),
            ),
        )
        advanceUntilIdle()
        assertEquals(1uL, s.model.state.value.currentPrompt?.promptId)
        assertTrue(s.core.calls.none { it is FakeCoreClient.Call.AnswerOffer })
    }

    @Test
    fun acceptingAnOfferNeverTrustsTheSender() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PromptOpened(Fixtures.offer())))
        s.model.armCurrentPrompt()
        s.model.answer(Fixtures.offer(), yes = true)
        assertEquals(listOf(FakeCoreClient.Call.AnswerOffer(1u, true)), s.core.calls)
        assertTrue(s.core.calls.none { it is FakeCoreClient.Call.Trust })
    }

    @Test
    fun promptGoesAwayOnlyWhenTheCoreClosesIt() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PromptOpened(Fixtures.offer())))
        s.model.answer(Fixtures.offer(), yes = false)
        assertEquals("still shown until PromptClosed", 1, s.model.state.value.prompts.size)
        s.model.apply(listOf(NodeEvent.PromptClosed(1u, PromptCloseReason.ANSWERED)))
        assertTrue(s.model.state.value.prompts.isEmpty())
    }

    @Test
    fun answerToAClosedPromptRemovesIt() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PromptOpened(Fixtures.offer())))
        s.model.armCurrentPrompt()
        s.core.failures["answerOffer"] = DropumiException.PromptNotFound()
        s.model.answer(Fixtures.offer(), yes = true)
        assertTrue(s.model.state.value.prompts.isEmpty())
        assertNull(s.model.state.value.banner)
    }

    @Test
    fun successOnlyAfterFinishedCompleted() = runTest {
        val s = makeModel()
        s.model.apply(
            listOf(
                NodeEvent.OfferReceived("aa", Fixtures.peer(trusted = true, alias = "Studio Mac"), 1u, 10u),
                NodeEvent.TransferAccepted(null, "aa"),
                NodeEvent.FileSaved("aa", 0u, "a.txt", 10u, "00"),
            ),
        )
        assertEquals("a saved file alone is not a finished transfer", 1, s.model.state.value.active.size)
        assertTrue(s.model.state.value.history.isEmpty())
        s.model.apply(listOf(NodeEvent.TransferFinished(null, Direction.INCOMING, Fixtures.result(TransferStatus.COMPLETED))))
        val state = s.model.state.value
        assertTrue(state.active.isEmpty())
        assertEquals(HistoryEntry.Outcome.COMPLETED, state.history.first().outcome)
        assertEquals("Studio Mac", state.history.first().peerName)
        assertEquals(listOf("a.txt"), state.history.first().savedAs)
    }

    @Test
    fun partialTransferIsNotASuccess() = runTest {
        val s = makeModel()
        s.model.apply(
            listOf(
                NodeEvent.OfferReceived("aa", Fixtures.peer(), 2u, 10u),
                NodeEvent.TransferFinished(
                    null,
                    Direction.INCOMING,
                    Fixtures.result(TransferStatus.COMPLETED_WITH_FAILURES),
                ),
            ),
        )
        assertEquals(HistoryEntry.Outcome.PARTIAL, s.model.state.value.history.first().outcome)
    }

    @Test
    fun everyErrorCodeHasCatalogText() {
        for (code in ErrorCode.entries) {
            val text = ErrorCatalog.text(code)
            assertTrue(code.name, text.title.isNotEmpty() && text.message.isNotEmpty())
        }
        assertTrue(ErrorCatalog.text(ErrorCode.PEER_IDENTITY_MISMATCH).isSecurity)
    }

    /** ADR-0015: a receiver without pair and send, and a receiver that takes only paired devices. */
    @Test
    fun pairAndSendErrorsSayWhatToDo() {
        val unsupported = ErrorCatalog.text(ErrorCode.PAIR_REQUEST_UNSUPPORTED)
        assertEquals("Update Dropumi on the other device", unsupported.title)
        assertEquals(
            "That device runs an older Dropumi that can't pair while sending. Open Pair a device on both devices instead.",
            unsupported.message,
        )
        assertFalse(unsupported.isSecurity)
        val refused = ErrorCatalog.text(ErrorCode.NOT_AUTHORIZED)
        assertEquals("Only paired devices", refused.title)
        assertEquals(
            "The other device only accepts files from devices it has paired with. Open Pair a device on both devices.",
            refused.message,
        )
    }

    @Test
    fun unverifiedPeerIsNeverLabelledWithAPairedName() {
        // A peer that claims the name of a paired device stays unverified.
        val label = PeerLabel.of(Fixtures.peer(name = "Studio Mac", trusted = false))
        assertEquals("Unverified device", label.title)
        assertEquals("Studio Mac", label.claim)
        assertFalse(label.verified)
        val paired = PeerLabel.of(Fixtures.peer(name = "MacBook", trusted = true, alias = "Studio Mac"))
        assertEquals("Studio Mac", paired.title)
        assertEquals("MacBook", paired.claim)
        assertTrue(paired.verified)
    }

    @Test
    fun peerStringsAreKeptVerbatim() {
        val label = PeerLabel.of(Fixtures.peer(name = "**bold** [link](https://example.com) %s %n <b>x</b>"))
        assertEquals("**bold** [link](https://example.com) %s %n <b>x</b>", label.claim)
    }

    @Test
    fun fileCountsArePlural() {
        assertEquals("1 file", Formatting.fileCount(1))
        assertEquals("3 files", Formatting.fileCount(3))
    }

    @Test
    fun codesAreGroupedAndSpokenDigitByDigit() {
        assertEquals("123 456", Formatting.code("123456"))
        assertEquals("1 2 3, 4 5 6", Formatting.spokenCode("123456"))
    }

    /**
     * "This device" shows the whole 52-character fingerprint that "Add by
     * fingerprint" needs, grouped in fours; the grouping is only for reading.
     */
    @Test
    fun fullFingerprintIsGroupedInFoursAndRoundTrips() {
        val full = FakeCoreClient.FINGERPRINT
        assertEquals(52, full.length)
        val grouped = Formatting.fingerprint(full)
        val groups = grouped.split("-")
        assertEquals(13, groups.size)
        assertTrue(groups.all { it.length == 4 })
        // The add screen and the core drop spaces and dashes.
        assertEquals(full, grouped.filter { !it.isWhitespace() && it != '-' })
        // It starts with the short form shown elsewhere.
        assertTrue(grouped.startsWith("ABCD-EFGH-IJKL-MNOP-QRST-UVWX"))
    }

    // Changes saved but not confirmed or not read back

    @Test
    fun warningEventShowsABanner() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.Warning("the change was saved, but the configuration directory could not be synced")))
        val banner = requireNotNull(s.model.state.value.banner)
        assertEquals("Saved, but not confirmed on disk", banner.title)
        assertTrue(banner.message.startsWith("The change was saved"))
    }

    @Test
    fun warningIsAddedToTheBannerAlreadyShowing() = runTest {
        val s = makeModel()
        s.model.refreshIdentity()
        s.model.resetIdentity()
        assertEquals("New identity", s.model.state.value.banner?.title)
        s.model.apply(listOf(NodeEvent.Warning("the change was saved, but the configuration directory could not be synced")))
        val banner = requireNotNull(s.model.state.value.banner)
        assertEquals("New identity", banner.title)
        assertTrue(banner.message.contains("must pair again"))
        assertTrue(banner.message.contains("The change was saved"))
    }

    @Test
    fun resetSavedButNotReadBackIsReportedAsDone() = runTest {
        val s = makeModel()
        s.model.refreshIdentity()
        s.core.appliedButUnreadable += "resetIdentity"
        s.model.resetIdentity()
        assertEquals(FakeCoreClient.RESET_FINGERPRINT, s.model.state.value.identity?.fingerprint)
        assertEquals("New identity", s.model.state.value.banner?.title)
    }

    @Test
    fun resetThatFailsKeepsTheIdentityAndSaysSo() = runTest {
        val s = makeModel()
        s.model.refreshIdentity()
        s.core.failures["resetIdentity"] = DropumiException.Config(ConfigProblem.CORRUPT, "bad")
        s.model.resetIdentity()
        assertEquals(FakeCoreClient.FINGERPRINT, s.model.state.value.identity?.fingerprint)
        assertEquals("The identity was not reset", s.model.state.value.banner?.title)
    }

    @Test
    fun renameSavedButNotReadBackIsNotReportedAsFailed() = runTest {
        val s = makeModel()
        s.model.refreshIdentity()
        s.core.appliedButUnreadable += "setDeviceName"
        s.model.renameDevice("Kitchen tablet")
        assertEquals("Kitchen tablet", s.model.state.value.identity?.name)
        assertNotEquals("The name was not changed", s.model.state.value.banner?.title)
    }

    @Test
    fun trustSavedButNotReadBackCountsAsAdded() = runTest {
        val s = makeModel()
        s.core.appliedButUnreadable += "trustFingerprint"
        val fp = Fixtures.PEER_FINGERPRINT
        assertTrue(s.model.trust(fp, "Maya"))
        assertTrue(s.model.state.value.trusted.any { it.fingerprint == fp })
        assertNotEquals("Not added", s.model.state.value.banner?.title)
    }

    @Test
    fun trustThatFailsIsNotAdded() = runTest {
        val s = makeModel()
        s.core.failures["trustFingerprint"] = DropumiException.Config(ConfigProblem.IO, "disk full")
        assertFalse(s.model.trust(Fixtures.PEER_FINGERPRINT, null))
        assertEquals("Not added", s.model.state.value.banner?.title)
    }

    @Test
    fun backgroundStopsAcceptingButDoesNotStopReceiving() = runTest {
        val s = makeModel()
        s.model.finishOnboarding()
        assertNotNull(s.model.state.value.receiver)
        s.model.enterBackground()
        // The stop is queued behind receiver changes; this waits for it.
        s.model.applyVisibility()
        assertTrue(FakeCoreClient.Call.StopAccepting in s.core.calls)
        assertFalse(FakeCoreClient.Call.StopReceiving in s.core.calls)
    }

    /**
     * The app went to the background while the core was still opening (the
     * loader hands the model over before start()). It does not receive until
     * it is in front again.
     */
    @Test
    fun backgroundBeforeStartNeverStartsReceiving() = runTest {
        val s = makeModelOnboarded()
        s.model.enterBackground()
        s.model.start()
        assertTrue(s.core.starts().isEmpty())
        assertNull(s.model.state.value.receiver)
        s.model.becomeActive()
        assertEquals(1, s.core.starts().size)
        assertNotNull(s.model.state.value.receiver)
    }

    /** A model whose settings say onboarding is done (as at a later launch). */
    private fun TestScope.makeModelOnboarded(): Setup {
        val root = Files.createTempDirectory("dropumi-appmodel").toFile().also(roots::add)
        val core = FakeCoreClient()
        val settings = MemorySettingsStore(sdkInt = 36).apply { onboarded = true }
        val model = AppModel(
            core,
            settings,
            HistoryStore(File(root, "app/history.json")),
            modelScope(),
            StandardTestDispatcher(testScheduler),
            clock = { testScheduler.currentTime },
        )
        return Setup(model, core, root)
    }

    /** The app goes to the background while the receiver is still starting: once it is up, it stops accepting. */
    @Test
    fun backgroundWhileTheReceiverStartsStopsAcceptingOnceItIsUp() = runTest {
        val s = makeModel(io = Dispatchers.IO)
        val gate = s.core.holdNextStartReceiving()
        val onboarding = async { s.model.finishOnboarding() }
        gate.reached()
        s.model.enterBackground()
        gate.open()
        onboarding.await()
        assertEquals("the receiver started", 1, s.core.starts().size)
        // Receiver changes run one after another; this one runs last.
        s.model.applyVisibility()
        assertTrue(FakeCoreClient.Call.StopAccepting in s.core.calls)
        assertFalse(FakeCoreClient.Call.StopReceiving in s.core.calls)
        // Not accepting: the receiver is stopping until its transfers end.
        assertNull(s.model.state.value.receiver)
        assertTrue(s.model.state.value.receiverStopping)
    }

    @Test
    fun pairedOnlyIsTheDefaultAndAutoAcceptIsOff() = runTest {
        val s = makeModel()
        s.model.finishOnboarding()
        // Not advertised until the NSD host-label gate opens (ADR-0013 D5).
        assertEquals(
            FakeCoreClient.Call.StartReceiving(ReceiveOptions(ReceivePolicy.TrustedOnly, AcceptMode.PROMPT, null, false, true)),
            s.core.calls.first(),
        )
        assertEquals(ReceiveVisibility.PAIRED_ONLY, s.model.state.value.visibility)
        assertFalse(s.model.state.value.autoAcceptPaired)
    }

    @Test
    fun everyoneRevertsWhenTheCoreEndsTheWindow() = runTest {
        val s = makeModel()
        s.model.finishOnboarding()
        s.model.setVisibility(ReceiveVisibility.EVERYONE)
        s.model.apply(listOf(NodeEvent.PolicyChanged(ReceivePolicy.TrustedOnly, AcceptMode.PROMPT, null)))
        assertEquals(ReceiveVisibility.PAIRED_ONLY, s.model.state.value.visibility)
    }

    @Test
    fun overlappingRequestsStartTheReceiverOnce() = runTest {
        val s = makeModel()
        s.model.finishOnboarding()
        val launch = async { s.model.becomeActive() }
        val active = async { s.model.becomeActive() }
        launch.await()
        active.await()
        assertEquals("one receiver; later requests only update its policy", 1, s.core.starts().size)
    }

    @Test
    fun receivingResumesWhenAStopFinishesLate() = runTest {
        val s = makeModel()
        s.model.finishOnboarding()
        s.model.setVisibility(ReceiveVisibility.OFF)
        s.model.setVisibility(ReceiveVisibility.PAIRED_ONLY)
        assertTrue(
            "a stopping receiver is never reconfigured",
            s.core.calls.none { it is FakeCoreClient.Call.SetReceivePolicy },
        )
        s.model.apply(listOf(NodeEvent.ReceiverStopped(ReceiverStopReason.STOPPED)))
        advanceUntilIdle()
        assertEquals(2, s.core.starts().size)
        assertNotNull(s.model.state.value.receiver)
    }

    @Test
    fun offStopsTheReceiver() = runTest {
        val s = makeModel()
        s.model.finishOnboarding()
        s.model.setVisibility(ReceiveVisibility.OFF)
        assertTrue(FakeCoreClient.Call.StopReceiving in s.core.calls)
    }

    @Test
    fun sendingKeepsStagedCopiesUntilTheTransferEnds() = runTest {
        val s = makeModel()
        val folder = File(s.outgoing, "copy-1").also { it.mkdirs() }
        val copy = File(folder, "photo.heic").also { it.writeBytes(byteArrayOf(1, 2, 3)) }
        s.model.addToDraft(listOf(OutgoingFile("photo.heic", 3u, OutgoingFile.Source.Path(copy.path, folder.path))))
        s.model.sendDraft(SendTarget.Nearby("dropumi-00000001"), "Pixel 8", pair = false)
        advanceUntilIdle()
        assertTrue(s.model.state.value.draft.isEmpty())
        assertEquals(1, s.model.state.value.active.size)
        assertTrue("the core still reads it", copy.exists())
        val send = s.core.calls.last() as FakeCoreClient.Call.Send
        assertEquals(listOf(copy.path), send.paths)
        assertFalse(send.allowUnverified)
        s.model.apply(listOf(NodeEvent.TransferFinished(1u, Direction.OUTGOING, Fixtures.result(TransferStatus.COMPLETED))))
        advanceUntilIdle()
        assertFalse(copy.exists())
        assertFalse(folder.exists())
    }

    @Test
    fun cancellingAnOutgoingTransferCancelsItsOperation() = runTest {
        val s = makeModel()
        val file = File(s.outgoing, "x.bin").also { it.writeBytes(byteArrayOf(1)) }
        s.model.addToDraft(listOf(OutgoingFile("x.bin", 1u, OutgoingFile.Source.Path(file.path))))
        s.model.sendDraft(SendTarget.Nearby("i"), "X", pair = false)
        val record = s.model.state.value.active.first()
        s.model.cancel(record)
        advanceUntilIdle()
        assertEquals(true, s.core.operation(1u)?.cancelled)
    }

    @Test
    fun historyPersistsAndClears() = runTest {
        val s = makeModel()
        s.model.apply(
            listOf(
                NodeEvent.OfferReceived("aa", Fixtures.peer(), 1u, 10u),
                NodeEvent.TransferFinished(null, Direction.INCOMING, Fixtures.result(TransferStatus.COMPLETED)),
            ),
        )
        advanceUntilIdle()
        assertEquals(1, HistoryStore(s.historyFile).load().size)
        s.model.clearHistory()
        advanceUntilIdle()
        assertTrue(HistoryStore(s.historyFile).load().isEmpty())
    }

    @Test
    fun historyIsCapped() {
        val root = Files.createTempDirectory("dropumi-history").toFile().also(roots::add)
        val store = HistoryStore(File(root, "history.json"), limit = 3)
        val entries = (0 until 5).map {
            HistoryEntry("$it", true, "p", true, emptyList(), 0u, HistoryEntry.Outcome.COMPLETED, "", 0, emptyList())
        }
        assertTrue(store.save(entries))
        assertEquals(listOf("0", "1", "2"), store.load().map { it.id })
    }

    @Test
    fun unpairedSenderNoticeIsRateLimited() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.SessionClosed(Fixtures.peer(), "not_authorized")))
        val first = s.model.state.value.banner
        assertNotNull(first)
        s.model.apply(listOf(NodeEvent.SessionClosed(Fixtures.peer(), "not_authorized")))
        assertEquals(first, s.model.state.value.banner)
    }

    /**
     * The core reports a refusal during the handshake with no peer, whatever
     * the reason: a device that isn't paired, but also a pairing request
     * while no window is open (paired devices too), a paired device while a
     * window is open, or an unreadable list of paired devices. Found on the
     * Tablet AVD (Android 16) with the real core and the CLI as the sender.
     * The notice says only that a device was refused, and never offers
     * Everyone (that would point a paired device's user at the wrong fix);
     * it offers Pair a device.
     */
    @Test
    fun refusedConnectionWithoutAPeerIsNeutral() = runTest {
        val s = makeModel()
        // For example a paired phone that asks to pair while this device has no window open.
        s.model.apply(listOf(NodeEvent.SessionClosed(null, "not_authorized")))
        val banner = requireNotNull(s.model.state.value.banner)
        assertEquals("A device was refused", banner.title)
        assertEquals(
            "A device on this network tried to connect and was turned away. " +
                "If it was trying to pair, open Pair a device on both devices.",
            banner.message,
        )
        assertEquals("no Everyone action", Banner.Action.OPEN_PAIRING, banner.action)
        assertFalse(banner.message.contains("everyone", ignoreCase = true))
        assertFalse(banner.message.contains("isn't paired"))
        s.model.dismissBanner()
        // Other closed sessions say nothing.
        s.model.apply(listOf(NodeEvent.SessionClosed(null, "handshake_failed")))
        assertNull(s.model.state.value.banner)
    }

    /** A paired peer is never "not paired". */
    @Test
    fun refusedPairedPeerShowsNoNotice() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.SessionClosed(Fixtures.peer(trusted = true, alias = "Maya"), "not_authorized")))
        assertNull(s.model.state.value.banner)
    }

    /** Any host on the network can cause a refusal: it never takes the place of another notice. */
    @Test
    fun refusedNoticeNeverReplacesAnotherBanner() = runTest {
        val s = makeModel()
        s.model.notice("Not saved", "There is not enough free space.")
        s.model.apply(listOf(NodeEvent.SessionClosed(null, "not_authorized")))
        s.model.apply(listOf(NodeEvent.SessionClosed(Fixtures.peer(), "not_authorized")))
        assertEquals("Not saved", s.model.state.value.banner?.title)
    }

    @Test
    fun nearbyDevicesThatLookLikePairedOnesComeFirst() = runTest {
        val s = makeModel()
        s.model.apply(
            listOf(
                NodeEvent.PeerFound(Fixtures.nearby("Zed", "a")),
                NodeEvent.PeerFound(Fixtures.nearby("Amy", "b")),
                NodeEvent.PeerFound(Fixtures.nearby("Mac", "c", hintAlias = "Studio Mac")),
            ),
        )
        assertEquals(listOf("c", "b", "a"), s.model.state.value.nearby.map { it.instance })
        s.model.apply(listOf(NodeEvent.PeerLost("c")))
        assertEquals(listOf("b", "a"), s.model.state.value.nearby.map { it.instance })
    }

    // Android: prompt arming and Back (ADR-0013 D8)

    /** AppModel enforces the 600 ms arming too: an early Accept does nothing; Decline always works. */
    @Test
    fun acceptBeforeArmingIsIgnored() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PromptOpened(Fixtures.offer())))
        s.model.answer(Fixtures.offer(), yes = true)
        assertTrue(s.core.calls.isEmpty())
        // A timer from before a resume cannot arm it either.
        val stale = s.model.state.value.arming
        s.model.promptResumed()
        s.model.promptElapsed(stale.promptId!!, stale.epoch, PromptArming.ARM_AFTER_MS)
        s.model.answer(Fixtures.offer(), yes = true)
        assertTrue(s.core.calls.isEmpty())
        s.model.armCurrentPrompt()
        s.model.answer(Fixtures.offer(), yes = true)
        assertEquals(listOf(FakeCoreClient.Call.AnswerOffer(1u, true)), s.core.calls)
    }

    /** An Accept for a prompt that is not the one on screen is ignored. */
    @Test
    fun acceptForAPromptNotOnScreenIsIgnored() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PromptOpened(Fixtures.offer(id = 1u)), NodeEvent.PromptOpened(Fixtures.code(id = 2u))))
        s.model.armCurrentPrompt()
        s.model.answer(Fixtures.code(id = 2u), yes = true)
        assertTrue(s.core.calls.isEmpty())
        // Declining it is always allowed.
        s.model.answer(Fixtures.code(id = 2u), yes = false)
        assertEquals(listOf(FakeCoreClient.Call.AnswerCode(2u, false)), s.core.calls)
    }

    @Test
    fun backOnOfferDeclines() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PromptOpened(Fixtures.offer())))
        s.model.back()
        assertEquals(listOf(FakeCoreClient.Call.AnswerOffer(1u, false)), s.core.calls)
        assertEquals("only the core closes it", 1, s.model.state.value.prompts.size)
    }

    @Test
    fun backOnCodeDeclines() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PromptOpened(Fixtures.code())))
        s.model.back()
        assertEquals(listOf(FakeCoreClient.Call.AnswerCode(2u, false)), s.core.calls)
    }

    @Test
    fun backWhileAnsweringIsIgnored() = runTest {
        val s = makeModel(io = Dispatchers.IO)
        s.model.apply(listOf(NodeEvent.PromptOpened(Fixtures.offer())))
        s.model.armCurrentPrompt()
        val gate = s.core.holdNext("answerOffer")
        val accepting = async { s.model.answer(Fixtures.offer(), yes = true) }
        gate.reached()
        s.model.back()
        gate.open()
        accepting.await()
        assertEquals(listOf(FakeCoreClient.Call.AnswerOffer(1u, true)), s.core.calls)
    }

    @Test
    fun backWithoutAPromptDoesNothing() = runTest {
        val s = makeModel()
        s.model.back()
        assertTrue(s.core.calls.isEmpty())
    }

    /**
     * ADR-0013 D8: once an answer reached the core, the prompt shows "Waiting…"
     * until the core closes it; it takes no second answer and Back does nothing.
     */
    @Test
    fun answeredPromptWaitsUntilTheCoreClosesIt() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PromptOpened(Fixtures.offer())))
        s.model.answer(Fixtures.offer(), yes = false)
        assertEquals(setOf(1uL), s.model.state.value.answered)
        assertEquals("still shown until PromptClosed", 1, s.model.state.value.prompts.size)
        s.model.back()
        s.model.armCurrentPrompt()
        s.model.answer(Fixtures.offer(), yes = true)
        assertEquals(listOf(FakeCoreClient.Call.AnswerOffer(1u, false)), s.core.calls)
        s.model.apply(listOf(NodeEvent.PromptClosed(1u, PromptCloseReason.ANSWERED)))
        assertTrue(s.model.state.value.prompts.isEmpty())
        assertTrue(s.model.state.value.answered.isEmpty())
    }

    /** An answer the core did not take can be given again; the prompt is not marked answered. */
    @Test
    fun answerThatFailedCanBeGivenAgain() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PromptOpened(Fixtures.code())))
        s.core.failures["answerCode"] = DropumiException.Internal("test")
        s.model.answer(Fixtures.code(), yes = false)
        assertTrue(s.model.state.value.answered.isEmpty())
        assertNotNull(s.model.state.value.banner)
        s.model.back()
        assertEquals(listOf(FakeCoreClient.Call.AnswerCode(2u, false)), s.core.calls)
        assertEquals(setOf(2uL), s.model.state.value.answered)
    }

    /** Offers past the 200 files a prompt carries are read in pages of at most 1000 (the core's cap). */
    @Test
    fun offerFilesArePagedAtMostAThousandAtATime() = runTest {
        val s = makeModel()
        val inline = (0 until 200).map { OfferedFile("file-$it.bin", 1u) }
        s.model.apply(listOf(NodeEvent.PromptOpened(Fixtures.offer(files = inline, fileCount = 1500u))))
        val page = s.model.offerFiles(1u, offset = 200, limit = 5000)
        assertEquals(1000, page?.size)
        assertEquals("file-200.bin", page?.first()?.name)
        assertEquals(listOf(FakeCoreClient.Call.OfferFiles(1u, 200u, 1000u)), s.core.calls)
        assertEquals(emptyList<OfferedFile>(), s.model.offerFiles(1u, offset = 1200, limit = 0))
        assertEquals("nothing asked for nothing", 1, s.core.calls.size)
    }

    /** A page of a prompt the core no longer holds is null, never an error banner. */
    @Test
    fun offerFilesOfAClosedPromptAreNull() = runTest {
        val s = makeModel()
        s.core.failures["offerFiles"] = DropumiException.PromptNotFound()
        assertNull(s.model.offerFiles(9u, offset = 200, limit = 10))
        assertNull(s.model.state.value.banner)
    }

    /** Without a name from the OS, onboarding starts with the identity's current name. */
    @Test
    fun withoutAnOsNameOnboardingSuggestsTheCurrentName() = runTest {
        val s = makeModel()
        assertNull(s.model.state.value.suggestedDeviceName)
        s.model.refreshIdentity()
        assertEquals("Dropumi-1A2B", s.model.state.value.suggestedDeviceName)
    }

    // Android: the NSD host-label gate (ADR-0013 D5)

    /** Records registrations so a test can answer for NSD. */
    private class RegistrationPort : NsdPort {
        val registrations = mutableListOf<NsdPort.RegistrationListener>()
        override val hasServiceInfoCallback = false
        override fun register(service: NsdService, listener: NsdPort.RegistrationListener) {
            registrations += listener
        }
        override fun unregister(listener: NsdPort.RegistrationListener) = Unit
        override fun discover(type: String, listener: NsdPort.DiscoveryListener) = Unit
        override fun stopDiscovery(listener: NsdPort.DiscoveryListener) = Unit
        override fun resolve(service: NsdService, listener: NsdPort.ResolveListener) = Unit
        override fun registerInfoCallback(service: NsdService, callback: NsdPort.InfoCallback) = Unit
        override fun unregisterInfoCallback(callback: NsdPort.InfoCallback) = Unit
    }

    private fun TestScope.makeModel(advertising: Advertising): Setup {
        val root = Files.createTempDirectory("dropumi-appmodel").toFile().also(roots::add)
        val core = FakeCoreClient()
        val model = AppModel(
            core,
            MemorySettingsStore(sdkInt = 36),
            HistoryStore(File(root, "app/history.json")),
            modelScope(),
            StandardTestDispatcher(testScheduler),
            clock = { testScheduler.currentTime },
            advertising = advertising,
        )
        return Setup(model, core, root)
    }

    /** On the observed pair (API 36, module 372038420) the app advertises, so other devices list it. */
    @Test
    fun observedPairReceivesWithAdvertiseTrue() = runTest {
        val adapter = NsdAdapterCore(RegistrationPort(), HostLabelGate.OBSERVED, 36, 372_038_420L, { listOf("192.168.1.5") })
        val s = makeModel(adapter)
        s.model.start()
        s.model.finishOnboarding()
        assertTrue(s.core.starts().single().options.advertise)
    }

    /** Where the gate is closed, the core is told not to advertise, and the UI says browse-only. */
    @Test
    fun gateClosedReceivesWithAdvertiseFalse() = runTest {
        val adapter = NsdAdapterCore(RegistrationPort(), HostLabelGate.OBSERVED, 36, null, { listOf("192.168.1.5") })
        val s = makeModel(adapter)
        s.model.start()
        s.model.finishOnboarding()
        val start = s.core.starts().single()
        assertFalse(start.options.advertise)
        assertEquals(AdvertiseState.GateClosed, s.model.state.value.advertising)
    }

    /** A rename after advertise() returned cannot reach the core; it reaches the model's state. */
    @Test
    fun nsdLateRegistrationFailureReachesAppModel() = runTest {
        val port = RegistrationPort()
        val gate = HostLabelGate(listOf(HostLabelGate.Observed(36, 100L..100L)))
        val adapter = NsdAdapterCore(port, gate, 36, 100L, { listOf("192.168.1.5") })
        val s = makeModel(adapter)
        s.model.start()
        s.model.finishOnboarding()
        assertTrue(s.core.starts().single().options.advertise)
        // What the core does inside startReceiving.
        adapter.advertise(ServiceAd("_dropumi._tcp", "dropumi-11111111", 47321u, emptyList()))
        adapter.awaitIdle()
        runCurrent()
        assertEquals(AdvertiseState.Registering, s.model.state.value.advertising)
        port.registrations.single().registered("dropumi-11111111 (2)")
        adapter.awaitIdle()
        runCurrent()
        assertEquals(AdvertiseState.Failed(AdvertiseState.Reason.RENAMED), s.model.state.value.advertising)
    }

    @Test
    fun connectionDetailsListEveryLanAddressWithThePort() = runTest {
        val root = Files.createTempDirectory("dropumi-appmodel").toFile().also(roots::add)
        val core = FakeCoreClient()
        val model = AppModel(
            core,
            MemorySettingsStore(sdkInt = 36),
            HistoryStore(File(root, "app/history.json")),
            modelScope(),
            StandardTestDispatcher(testScheduler),
            localAddresses = { listOf("192.168.1.5", "10.0.0.7") },
        )
        assertTrue("not receiving", model.connectionDetails().isEmpty())
        model.finishOnboarding()
        assertEquals(listOf("192.168.1.5:47321", "10.0.0.7:47321"), model.connectionDetails())
    }

    // Android: the share hand-off and content:// documents (ADR-0013 D6)

    /** Documents served by a test: `content://` ones are allowed, a `pipe` one is staged. */
    private class FakeDocuments(private val stagedFolder: File) : Documents {
        val prepared = mutableListOf<String>()

        override fun describe(uri: String): Documents.Described? =
            if (uri.startsWith("content://")) Documents.Described(uri.substringAfterLast('/'), 4u) else null

        override fun prepare(uri: String): Documents.Prepared {
            prepared += uri
            if (uri.endsWith("pipe")) {
                val copy = File(stagedFolder.also { it.mkdirs() }, "pipe").also { it.writeBytes(byteArrayOf(1)) }
                return Documents.Prepared.Staged(SendItem.Path(copy.path), stagedFolder)
            }
            return Documents.Prepared.Stream(
                SendItem.Stream(
                    object : ForeignFile {
                        override fun displayName() = "note.txt"
                        override fun size(): ULong = 4u
                        override fun modified(): Long? = null
                        override fun openReader(): ForeignReader = throw UnsupportedOperationException()
                    },
                ),
            )
        }
    }

    private fun TestScope.makeModel(documents: Documents, pendingShare: PendingShare): Setup {
        val root = Files.createTempDirectory("dropumi-appmodel").toFile().also(roots::add)
        val core = FakeCoreClient()
        val model = AppModel(
            core,
            MemorySettingsStore(sdkInt = 36),
            HistoryStore(File(root, "app/history.json")),
            modelScope(),
            StandardTestDispatcher(testScheduler),
            clock = { testScheduler.currentTime },
            documents = documents,
            pendingShare = pendingShare,
        )
        return Setup(model, core, root)
    }

    @Test
    fun sharedItemsArePickedUpAndOfferedForSending() = runTest {
        val pending = PendingShare()
        val s = makeModel(FakeDocuments(Files.createTempDirectory("staged").toFile().also(roots::add)), pending)
        pending.put(listOf("content://com.example.files/note.txt"))
        s.model.takeSharedItems()
        assertEquals(listOf("note.txt"), s.model.state.value.draft.map { it.name })
        assertEquals(Route.SEND, s.model.state.value.route)
        assertTrue(pending.take().isEmpty())
        // Nothing is sent until the user picks a device and taps Send.
        assertTrue(s.core.calls.none { it is FakeCoreClient.Call.Send })
    }

    @Test
    fun refusedDocumentsAreLeftOutOfTheDraft() = runTest {
        val pending = PendingShare()
        val s = makeModel(FakeDocuments(Files.createTempDirectory("staged").toFile().also(roots::add)), pending)
        pending.put(listOf("file:///data/user/0/io.github.dropumi/no_backup/dropumi/identity.key"))
        s.model.takeSharedItems()
        assertTrue(s.model.state.value.draft.isEmpty())
        assertNull(s.model.state.value.route)
        assertEquals("Some items can't be sent", s.model.state.value.banner?.title)
    }

    @Test
    fun documentsAreSentAsStreamsAndStagedCopiesAreReleased() = runTest {
        val folder = File(Files.createTempDirectory("outgoing").toFile().also(roots::add), "uuid-1")
        val docs = FakeDocuments(folder)
        val s = makeModel(docs, PendingShare())
        s.model.addDocuments(listOf("content://com.example.files/note.txt", "content://com.example.files/pipe"))
        s.model.sendDraft(SendTarget.Nearby("i"), "X", pair = false)
        val send = s.core.calls.single() as FakeCoreClient.Call.Send
        assertTrue(send.items[0] is SendItem.Stream)
        assertEquals(listOf(File(folder, "pipe").path), send.paths)
        assertTrue("the core still reads the copy", folder.exists())
        s.model.apply(listOf(NodeEvent.TransferFinished(1u, Direction.OUTGOING, Fixtures.result(TransferStatus.COMPLETED))))
        advanceUntilIdle()
        assertFalse(folder.exists())
    }

    // Events that arrive before the call that started their operation returns

    /**
     * A refused connection can end a send before send() returns: the event
     * collector then sees TransferFinished for an operation the model does
     * not know yet. The transfer must still end, and its staged copy go.
     */
    @Test
    fun outgoingFailureBeforeSendReturnsStillFinishes() = runTest {
        val folder = File(Files.createTempDirectory("outgoing").toFile().also(roots::add), "uuid-1")
        val s = makeModel(FakeDocuments(folder), PendingShare())
        s.model.start()
        advanceUntilIdle()
        s.model.addDocuments(listOf("content://com.example.files/pipe"))
        s.core.emitBeforeReturning("send") { op ->
            listOf(
                NodeEvent.TransferFinished(op, Direction.OUTGOING, Fixtures.result(TransferStatus.FAILED, transferId = null)),
            )
        }
        s.model.sendDraft(SendTarget.Address("192.0.2.1:47321", null), "192.0.2.1", pair = false)
        advanceUntilIdle()
        assertTrue("the send was made", s.core.calls.any { it is FakeCoreClient.Call.Send })
        assertTrue("no transfer is left connecting", s.model.state.value.active.isEmpty())
        assertEquals(HistoryEntry.Outcome.FAILED, s.model.state.value.history.single().outcome)
        assertTrue(s.model.state.value.draft.isEmpty())
        assertFalse("the staged copy is deleted", folder.exists())
    }

    /** Events that arrived early are applied in order once the record exists. */
    @Test
    fun outgoingEventsBeforeSendReturnsAreAppliedInOrder() = runTest {
        val s = makeModel()
        s.model.start()
        advanceUntilIdle()
        val file = File(s.outgoing, "x.bin").also { it.writeBytes(byteArrayOf(1)) }
        s.model.addToDraft(listOf(OutgoingFile("x.bin", 1u, OutgoingFile.Source.Path(file.path))))
        s.core.emitBeforeReturning("send") { op ->
            listOf(
                NodeEvent.Connected(op, Fixtures.peer(trusted = true, alias = "Maya")),
                NodeEvent.OfferSent(op, "bb", Fixtures.peer(trusted = true, alias = "Maya"), 1u, 1u),
            )
        }
        s.model.sendDraft(SendTarget.Nearby("i"), "Maya", pair = false)
        advanceUntilIdle()
        val record = s.model.state.value.active.single()
        assertEquals("bb", record.transferId)
        assertEquals(TransferPhase.WaitingForAcceptance, record.phase)
        // Later events still reach it, and it ends.
        s.model.apply(listOf(NodeEvent.TransferFinished(record.operation, Direction.OUTGOING, Fixtures.result(TransferStatus.COMPLETED, "bb"))))
        advanceUntilIdle()
        assertTrue(s.model.state.value.active.isEmpty())
        assertEquals(HistoryEntry.Outcome.COMPLETED, s.model.state.value.history.single().outcome)
    }

    /** What is kept early is bounded, but the event that ends the transfer is never dropped. */
    @Test
    fun earlyEventsAreBoundedButTheEndIsKept() = runTest {
        val s = makeModel()
        s.model.start()
        advanceUntilIdle()
        val file = File(s.outgoing, "x.bin").also { it.writeBytes(byteArrayOf(1)) }
        s.model.addToDraft(listOf(OutgoingFile("x.bin", 1u, OutgoingFile.Source.Path(file.path))))
        s.core.emitBeforeReturning("send") { op ->
            List(500) { NodeEvent.FileSent(op, "bb", it.toUInt(), FileStatus.STORED) } +
                NodeEvent.TransferFinished(op, Direction.OUTGOING, Fixtures.result(TransferStatus.COMPLETED, "bb"))
        }
        s.model.sendDraft(SendTarget.Nearby("i"), "Maya", pair = false)
        advanceUntilIdle()
        assertTrue(s.model.state.value.active.isEmpty())
        assertEquals(HistoryEntry.Outcome.COMPLETED, s.model.state.value.history.single().outcome)
    }

    /** A pairing window's port can arrive before openPairingWindow() returns: it is kept. */
    @Test
    fun pairingWindowPortBeforeTheCallReturnsIsKept() = runTest {
        val s = makeModel()
        s.model.start()
        advanceUntilIdle()
        s.core.emitBeforeReturning("openPairingWindow") { op -> listOf(NodeEvent.PairingWindowOpened(op, 47_999u)) }
        s.model.openPairingWindow()
        advanceUntilIdle()
        assertEquals(47_999.toUShort(), s.model.state.value.pairing?.port)
    }

    /**
     * Browse-only devices are paired by address: during a pairing window the
     * addresses carry the window's port, and there are none before it opens.
     */
    @Test
    fun pairingWindowAddressesUseTheWindowPort() = runTest {
        val root = Files.createTempDirectory("dropumi-appmodel").toFile().also(roots::add)
        val model = AppModel(
            FakeCoreClient(),
            MemorySettingsStore(sdkInt = 36),
            HistoryStore(File(root, "app/history.json")),
            modelScope(),
            StandardTestDispatcher(testScheduler),
            localAddresses = { listOf("192.168.1.5") },
        )
        model.start()
        advanceUntilIdle()
        assertTrue("no window", model.pairingAddresses().isEmpty())
        model.openPairingWindow()
        advanceUntilIdle()
        assertTrue("the window has no port yet", model.pairingAddresses().isEmpty())
        model.apply(listOf(NodeEvent.PairingWindowOpened(requireNotNull(model.state.value.pairing).operation, 47_999u)))
        assertEquals(listOf("192.168.1.5:47999"), model.pairingAddresses())
    }

    /**
     * Opening a pairing window pauses the receiver (ReceiverStopped(STOPPED))
     * and the core resumes it when the window ends. The model must not try to
     * start receiving meanwhile: the core refuses that, and the user would
     * see "Receiving could not start" each time they pair. Found on the
     * Tablet AVD (Android 16) with the real core.
     */
    @Test
    fun pairingWindowPauseDoesNotRestartReceiving() = runTest {
        val s = makeModel()
        s.model.start()
        s.model.finishOnboarding()
        advanceUntilIdle()
        assertEquals(1, s.core.starts().size)
        // The pause can be reported before openPairingWindow returns.
        s.core.emitBeforeReturning("openPairingWindow") { listOf(NodeEvent.ReceiverStopped(ReceiverStopReason.STOPPED)) }
        s.model.openPairingWindow()
        advanceUntilIdle()
        s.model.apply(listOf(NodeEvent.ReceiverStopped(ReceiverStopReason.STOPPED)))
        s.model.applyVisibility()
        advanceUntilIdle()
        assertEquals(1, s.core.starts().size)
        assertNull(s.model.state.value.banner)
        assertNull(s.model.state.value.receiver)
    }

    /** The receiver's settings as the core resumes it after a window: those it had (Paired only, ask). */
    private val resumedReceiver = ReceiverInfo(47_321u, null, ReceivePolicy.TrustedOnly, AcceptMode.PROMPT, null, true)

    /**
     * A model that receives (Paired only) and has opened a pairing window,
     * which paused the receiver as the core does (ReceiverStopped while the
     * call runs). Returns the window's operation.
     */
    private suspend fun TestScope.receivingWithAPairingWindow(): Pair<Setup, ULong> {
        val s = makeModel()
        s.model.start()
        s.model.finishOnboarding()
        advanceUntilIdle()
        assertEquals(1, s.core.starts().size)
        s.core.emitBeforeReturning("openPairingWindow") { listOf(NodeEvent.ReceiverStopped(ReceiverStopReason.STOPPED)) }
        s.model.openPairingWindow()
        advanceUntilIdle()
        assertNull(s.model.state.value.receiver)
        assertTrue(s.model.state.value.pairingWindowActive)
        return s to requireNotNull(s.model.state.value.pairing).operation
    }

    /**
     * Settings chosen during a pairing window are kept, and applied when the
     * core resumes the paused receiver (with the settings it had then).
     */
    @Test
    fun receivingSettingsChosenDuringAPairingWindowApplyWhenItEnds() = runTest {
        val (s, window) = receivingWithAPairingWindow()
        s.model.setVisibility(ReceiveVisibility.EVERYONE)
        s.model.setAutoAcceptPaired(true)
        runCurrent()
        assertEquals(ReceiveVisibility.EVERYONE, s.model.state.value.visibility)
        assertTrue(s.model.state.value.autoAcceptPaired)
        assertNull("nothing refused, nothing failed", s.model.state.value.banner)
        assertEquals("the core refuses receiver changes during the window", 1, s.core.starts().size)
        assertTrue(s.core.calls.none { it is FakeCoreClient.Call.SetReceivePolicy })
        s.model.apply(listOf(NodeEvent.PairingFinished(window, PairingResult.Cancelled)))
        s.model.apply(listOf(NodeEvent.ReceiverStarted(resumedReceiver)))
        runCurrent()
        assertFalse(s.model.state.value.pairingWindowActive)
        assertEquals(
            FakeCoreClient.Call.SetReceivePolicy(ReceivePolicy.Everyone(ReceiveVisibility.EVERYONE_MINUTES), AcceptMode.AUTO_TRUSTED),
            s.core.calls.last(),
        )
        assertEquals(1, s.core.starts().size)
    }

    /**
     * Review of C1 (#1): pair() replaced the window's session, which unlocked
     * the receiving settings while the receiver was still paused; Off then
     * did nothing, and the core resumed the receiver with Paired only. Since
     * the one-screen pairing design, a request made while this device's
     * window is open closes that window first (it is the one asking now) and
     * asks only once the window has ended; the settings wait for the
     * resumed receiver, and Off stops it.
     */
    @Test
    fun pairDuringAPairingWindowClosesItFirstAndOffStopsTheResumedReceiver() = runTest {
        val (s, window) = receivingWithAPairingWindow()
        val asking = async { s.model.pair(SendTarget.Nearby("dropumi-00000001"), "Maya's phone") }
        runCurrent()
        assertEquals(PairingFlow(PairingFlow.Phase.Switching("Maya's phone")), s.model.state.value.pairingFlow)
        assertTrue("the window is closed first", FakeCoreClient.Call.Cancel(window) in s.core.calls)
        assertTrue("no request while the window is open", s.core.calls.none { it is FakeCoreClient.Call.Pair })
        assertNull("no banner", s.model.state.value.banner)
        s.model.setVisibility(ReceiveVisibility.OFF)
        runCurrent()
        assertEquals(ReceiveVisibility.OFF, s.model.state.value.visibility)
        // The window ends; the core resumes the receiver with its old settings.
        s.model.apply(listOf(NodeEvent.PairingFinished(window, PairingResult.Cancelled)))
        s.model.apply(listOf(NodeEvent.ReceiverStarted(resumedReceiver)))
        asking.await()
        runCurrent()
        val calls = s.core.calls
        assertTrue(calls.indexOf(FakeCoreClient.Call.Cancel(window)) < calls.indexOfFirst { it is FakeCoreClient.Call.Pair })
        assertNotEquals(window, s.model.state.value.pairing?.operation)
        assertEquals(PairingFlow(PairingFlow.Phase.Asking("Maya's phone")), s.model.state.value.pairingFlow)
        assertTrue("Off stops the resumed receiver", FakeCoreClient.Call.StopReceiving in s.core.calls)
        assertNull(s.model.state.value.receiver)
        assertEquals(1, s.core.starts().size)
    }

    /**
     * Review of C1 (#1): the core reports the window's end before it resumes
     * the receiver. Off chosen in between is applied to the resumed receiver.
     */
    @Test
    fun offChosenBetweenTheWindowsEndAndTheResumeStopsTheReceiver() = runTest {
        val (s, window) = receivingWithAPairingWindow()
        s.model.apply(listOf(NodeEvent.PairingFinished(window, PairingResult.Paired(Fixtures.peer(trusted = true)))))
        runCurrent()
        assertTrue("the core is resuming the receiver", s.model.state.value.pairingWindowActive)
        s.model.setVisibility(ReceiveVisibility.OFF)
        runCurrent()
        assertFalse(FakeCoreClient.Call.StopReceiving in s.core.calls)
        s.model.apply(listOf(NodeEvent.ReceiverStarted(resumedReceiver)))
        runCurrent()
        assertTrue(FakeCoreClient.Call.StopReceiving in s.core.calls)
        assertNull(s.model.state.value.receiver)
        assertFalse(s.model.state.value.pairingWindowActive)
    }

    /**
     * Review of C1 (#1): Everyone chosen between the window's end and the
     * resume used to start a second receiver, which the core refused
     * ("Receiving could not start"). It is applied to the resumed one.
     */
    @Test
    fun everyoneChosenBeforeTheResumeIsAppliedToTheResumedReceiver() = runTest {
        val (s, window) = receivingWithAPairingWindow()
        s.model.apply(listOf(NodeEvent.PairingFinished(window, PairingResult.Cancelled)))
        s.model.setVisibility(ReceiveVisibility.EVERYONE)
        runCurrent()
        assertEquals(1, s.core.starts().size)
        assertNull(s.model.state.value.banner)
        s.model.apply(listOf(NodeEvent.ReceiverStarted(resumedReceiver)))
        runCurrent()
        assertEquals(
            FakeCoreClient.Call.SetReceivePolicy(ReceivePolicy.Everyone(ReceiveVisibility.EVERYONE_MINUTES), AcceptMode.PROMPT),
            s.core.calls.last(),
        )
        assertNull(s.model.state.value.banner)
    }

    /** A receiver the core resumes while the app is in the background stops accepting at once. */
    @Test
    fun receiverResumedInTheBackgroundStopsAccepting() = runTest {
        val (s, window) = receivingWithAPairingWindow()
        s.model.enterBackground()
        runCurrent()
        assertFalse(FakeCoreClient.Call.StopAccepting in s.core.calls)
        s.model.apply(listOf(NodeEvent.PairingFinished(window, PairingResult.Cancelled)))
        s.model.apply(listOf(NodeEvent.ReceiverStarted(resumedReceiver)))
        runCurrent()
        assertTrue(FakeCoreClient.Call.StopAccepting in s.core.calls)
    }

    /** A window that paused nothing: a choice made during it applies when it ends. */
    @Test
    fun windowWithoutAReceiverAppliesTheChoiceWhenItEnds() = runTest {
        val s = makeModel()
        s.model.start()
        s.model.finishOnboarding(ReceiveVisibility.OFF)
        advanceUntilIdle()
        s.model.openPairingWindow()
        advanceUntilIdle()
        val window = requireNotNull(s.model.state.value.pairing).operation
        s.model.setVisibility(ReceiveVisibility.PAIRED_ONLY)
        runCurrent()
        assertTrue("the core refuses a start during the window", s.core.starts().isEmpty())
        s.model.apply(listOf(NodeEvent.PairingFinished(window, PairingResult.Cancelled)))
        runCurrent()
        assertFalse(s.model.state.value.pairingWindowActive)
        assertEquals(1, s.core.starts().size)
        assertNotNull(s.model.state.value.receiver)
    }

    /** If the core's resume is never reported, the hold still ends (bounded) and the settings apply. */
    @Test
    fun pairingHoldEndsWhenTheResumeIsNeverReported() = runTest {
        val (s, window) = receivingWithAPairingWindow()
        s.model.apply(listOf(NodeEvent.PairingFinished(window, PairingResult.Cancelled)))
        runCurrent()
        assertTrue(s.model.state.value.pairingWindowActive)
        advanceUntilIdle()
        assertFalse(s.model.state.value.pairingWindowActive)
        assertEquals("receiving starts again", 2, s.core.starts().size)
    }

    /** A dropped window end (ResyncRequired) cannot keep the settings on hold. */
    @Test
    fun resyncEndsThePairingHoldWhenTheWindowsEndWasDropped() = runTest {
        val (s, _) = receivingWithAPairingWindow()
        // The fake's snapshot lists no operation (the window was forgotten)
        // and a running receiver (it was resumed).
        s.model.apply(listOf(NodeEvent.ResyncRequired))
        advanceUntilIdle()
        assertFalse(s.model.state.value.pairingWindowActive)
        assertNotNull(s.model.state.value.receiver)
        s.model.setVisibility(ReceiveVisibility.OFF)
        assertTrue(FakeCoreClient.Call.StopReceiving in s.core.calls)
    }

    /**
     * Review of C1 (#1): a second window asked for while the first call runs
     * opens no second one (it waits for the first, with no banner), and
     * does not end the hold the first one holds.
     */
    @Test
    fun secondWindowWhileTheFirstOpensSharesItAndKeepsTheHold() = runTest {
        val s = makeModel(io = Dispatchers.IO)
        s.model.finishOnboarding()
        val gate = s.core.holdNext("openPairingWindow")
        val first = async { s.model.openPairingWindow() }
        gate.reached()
        val second = async { s.model.openPairingWindow() }
        runCurrent()
        assertFalse("the second waits for the first", second.isCompleted)
        assertNull(s.model.state.value.banner)
        assertTrue(s.model.state.value.pairingWindowActive)
        // The core may be pausing the receiver right now: a change waits
        // (behind the window's open, then for the window's end).
        val off = async { s.model.setVisibility(ReceiveVisibility.OFF) }
        runCurrent()
        assertFalse(FakeCoreClient.Call.StopReceiving in s.core.calls)
        gate.open()
        first.await()
        second.await()
        off.await()
        assertEquals(1, s.core.calls.count { it == FakeCoreClient.Call.OpenPairingWindow })
        assertTrue(s.model.state.value.pairingWindowActive)
        assertEquals(ReceiveVisibility.OFF, s.model.state.value.visibility)
        assertFalse("Off waits for the window's end", FakeCoreClient.Call.StopReceiving in s.core.calls)
        assertNull(s.model.state.value.banner)
    }

    /** A window the core refuses ends the hold, and a change made meanwhile applies. */
    @Test
    fun refusedWindowEndsTheHold() = runTest {
        val s = makeModel()
        s.model.finishOnboarding()
        s.core.failures["openPairingWindow"] = DropumiException.Busy("a transfer is running")
        s.model.openPairingWindow()
        advanceUntilIdle()
        assertFalse(s.model.state.value.pairingWindowActive)
        assertEquals("Pairing could not start", s.model.state.value.banner?.title)
        s.model.setVisibility(ReceiveVisibility.OFF)
        assertTrue(FakeCoreClient.Call.StopReceiving in s.core.calls)
    }

    /**
     * A pairing request that runs opens no window, neither from a call nor
     * from the pairing screen appearing (one pairing on screen, with its
     * Cancel), and says nothing about it: the screen shows the request.
     */
    @Test
    fun windowIsNotOpenedWhileAPairingRequestRuns() = runTest {
        val s = makeModel()
        s.model.start()
        s.model.finishOnboarding()
        advanceUntilIdle()
        s.model.pair(SendTarget.Nearby("dropumi-00000001"), "Maya's phone")
        val request = requireNotNull(s.model.state.value.pairing).operation
        s.model.openPairingWindow()
        s.model.enterPairingScreen()
        advanceUntilIdle()
        assertTrue(s.core.calls.none { it == FakeCoreClient.Call.OpenPairingWindow })
        assertEquals(request, s.model.state.value.pairing?.operation)
        assertEquals(PairingFlow(PairingFlow.Phase.Asking("Maya's phone")), s.model.state.value.pairingFlow)
        assertFalse(s.model.state.value.pairingWindowActive)
        assertNull(s.model.state.value.banner)
        s.model.leavePairingScreen()
        // Once it has ended, a window can open.
        s.model.apply(listOf(NodeEvent.PairingFinished(request, PairingResult.Cancelled)))
        s.model.openPairingWindow()
        assertEquals(1, s.core.calls.count { it == FakeCoreClient.Call.OpenPairingWindow })
    }

    /** A start reported after the model asked the receiver to stop does not bring it back. */
    @Test
    fun startReportedAfterAStopIsIgnored() = runTest {
        val s = makeModel()
        s.model.finishOnboarding()
        val info = requireNotNull(s.model.state.value.receiver)
        s.model.setVisibility(ReceiveVisibility.OFF)
        s.model.apply(listOf(NodeEvent.ReceiverStarted(info)))
        advanceUntilIdle()
        assertNull(s.model.state.value.receiver)
        assertTrue(s.model.state.value.receiverStopping)
        assertEquals(1, s.core.calls.count { it == FakeCoreClient.Call.StopReceiving })
    }

    /** Paired devices: a rename or a removal the core refuses says so (Apple gap 2). */
    @Test
    fun pairedDeviceChangesThatFailAreShown() = runTest {
        val s = makeModel()
        assertTrue(s.model.trust(Fixtures.PEER_FINGERPRINT, "Maya"))
        val device = s.model.state.value.trusted.single()
        s.core.failures["renameTrusted"] = DropumiException.Config(ConfigProblem.IO, "disk full")
        assertFalse(s.model.rename(device, "Maya's laptop"))
        assertEquals("Not renamed", s.model.state.value.banner?.title)
        assertEquals(ErrorCatalog.message(DropumiException.Config(ConfigProblem.IO, "x")), s.model.state.value.banner?.message)
        s.model.dismissBanner()
        s.core.failures["untrust"] = DropumiException.Config(ConfigProblem.IO, "disk full")
        assertFalse(s.model.forget(device))
        assertEquals("Not removed", s.model.state.value.banner?.title)
        assertEquals(1, s.model.state.value.trusted.size)
        s.model.dismissBanner()
        assertTrue(s.model.forget(device))
        assertNull(s.model.state.value.banner)
        assertTrue(s.model.state.value.trusted.isEmpty())
    }

    /** A pairing that ends before pair() returns still shows its result. */
    @Test
    fun pairingResultBeforeTheCallReturnsIsKept() = runTest {
        val s = makeModel()
        s.model.start()
        advanceUntilIdle()
        val result = PairingResult.Paired(Fixtures.peer(trusted = true))
        s.core.emitBeforeReturning("pair") { op -> listOf(NodeEvent.PairingFinished(op, result)) }
        s.model.pair(SendTarget.Nearby("i"), "Maya")
        advanceUntilIdle()
        assertEquals(result, s.model.state.value.pairing?.result)
    }

    // Android: received files leave only on request (ADR-0013 D4)

    private class FakeExporter : ReceivedExporter {
        val saved = mutableListOf<List<ReceivedFile>>()
        var result: ExportResult = ExportResult.Saved(listOf("content://media/external/downloads/1"))
        override val savesToDownloads = true

        override fun saveToDownloads(files: List<ReceivedFile>): ExportResult {
            saved += files
            return result
        }

        override fun saveToFolder(treeUri: String, files: List<ReceivedFile>): ExportResult = saveToDownloads(files)
    }

    private fun TestScope.makeModel(
        exporter: ReceivedExporter,
        receiveDir: File,
        io: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): Setup {
        val root = Files.createTempDirectory("dropumi-appmodel").toFile().also(roots::add)
        val core = FakeCoreClient()
        val model = AppModel(
            core,
            MemorySettingsStore(sdkInt = 36),
            HistoryStore(File(root, "app/history.json")),
            modelScope(),
            io,
            clock = { testScheduler.currentTime },
            receiveDir = receiveDir,
            exporter = exporter,
        )
        return Setup(model, core, root)
    }

    /** A received transfer of [name] (10 bytes), as the core reports it. */
    private fun AppModel.receive(receiveDir: File, name: String = "a.txt", transferId: String = "aa"): HistoryEntry {
        File(receiveDir, name).writeBytes(ByteArray(10))
        apply(
            listOf(
                NodeEvent.OfferReceived(transferId, Fixtures.peer(trusted = true, alias = "Studio Mac"), 1u, 10u),
                NodeEvent.FileSaved(transferId, 0u, name, 10u, "00"),
                NodeEvent.TransferFinished(null, Direction.INCOMING, Fixtures.result(TransferStatus.COMPLETED, transferId)),
            ),
        )
        return state.value.history.first()
    }

    /** Runs io work only when the test says so, so the test can act while it waits. */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            synchronized(queue) { queue.addLast(block) }
        }

        fun runPending() {
            while (true) {
                val next = synchronized(queue) { queue.removeFirstOrNull() } ?: return
                next.run()
            }
        }
    }

    /**
     * Review of C1 (#3): Clear deleted the listed transfers' files one by one
     * and then emptied the whole list, so a transfer that finished meanwhile
     * lost its entry while its files stayed, unreachable. Clear now removes
     * only the entries whose files it deleted.
     */
    @Test
    fun clearKeepsATransferThatFinishesDuringTheClear() = runTest {
        val dir = Files.createTempDirectory("received").toFile().also(roots::add)
        val io = ManualDispatcher()
        val s = makeModel(FakeExporter(), dir, io)
        val first = s.model.receive(dir)
        val clearing = async { s.model.clearHistory() }
        runCurrent()
        assertFalse("the deletion waits for the io dispatcher", clearing.isCompleted)
        val second = s.model.receive(dir, "b.txt", "bb")
        assertNotEquals(first.id, second.id)
        repeat(MAX_ROUNDS) {
            if (!clearing.isCompleted) {
                io.runPending()
                runCurrent()
            }
        }
        assertTrue(clearing.isCompleted)
        assertFalse(File(dir, "a.txt").exists())
        assertTrue("its files stay with their entry", File(dir, "b.txt").exists())
        val left = s.model.state.value.history.single()
        assertEquals(second.id, left.id)
        assertEquals(listOf("b.txt"), left.savedAs)
    }

    /** Clear deletes every listed transfer's copies and then the list. */
    @Test
    fun clearDeletesTheReceivedCopies() = runTest {
        val dir = Files.createTempDirectory("received").toFile().also(roots::add)
        val s = makeModel(FakeExporter(), dir)
        s.model.receive(dir)
        s.model.receive(dir, "b.txt", "bb")
        s.model.clearHistory()
        advanceUntilIdle()
        assertTrue(s.model.state.value.history.isEmpty())
        assertTrue(dir.listFiles().isNullOrEmpty())
        assertNull(s.model.state.value.banner)
    }

    /** A file that cannot be deleted stays listed (with its size), so it can still be opened, saved or deleted. */
    @Test
    fun filesThatCannotBeDeletedStayListed() = runTest {
        val dir = Files.createTempDirectory("received").toFile().also(roots::add)
        val s = makeModel(FakeExporter(), dir)
        s.model.receive(dir)
        assertTrue(dir.setWritable(false))
        try {
            s.model.clearHistory()
            advanceUntilIdle()
        } finally {
            dir.setWritable(true)
        }
        assertTrue(File(dir, "a.txt").exists())
        val entry = s.model.state.value.history.single()
        assertEquals(listOf("a.txt"), entry.savedAs)
        assertEquals(listOf(10uL), entry.savedSizes)
        assertEquals("Not all files were deleted", s.model.state.value.banner?.title)
    }

    /**
     * Review of C1 (#4): the rename's in-progress flag lives in the model,
     * so a screen recreated during a rename shows it and sees it end. A
     * second rename while one runs is ignored.
     */
    @Test
    fun renameInProgressIsHeldByTheModel() = runTest {
        val s = makeModel(io = Dispatchers.IO)
        s.model.start()
        val gate = s.core.holdNext("setDeviceName")
        val renaming = async { s.model.renameDevice("Studio tablet") }
        gate.reached()
        assertTrue(s.model.state.value.renaming)
        s.model.renameDevice("Other name")
        gate.open()
        renaming.await()
        assertFalse(s.model.state.value.renaming)
        assertEquals("Studio tablet", s.model.state.value.identity?.name)
    }

    /** Review of C1 (#4): the onboarding page lives in the model, not in a screen's saved state. */
    @Test
    fun onboardingPageIsHeldByTheModel() = runTest {
        val s = makeModel()
        assertEquals(0, s.model.state.value.onboardingPage)
        s.model.showOnboardingPage(2)
        assertEquals(2, s.model.state.value.onboardingPage)
    }

    @Test
    fun receivedSizesAreKeptForSave() = runTest {
        val dir = Files.createTempDirectory("received").toFile().also(roots::add)
        val s = makeModel(FakeExporter(), dir)
        val entry = s.model.receive(dir)
        assertEquals(listOf("a.txt"), entry.savedAs)
        assertEquals(listOf(10uL), entry.savedSizes)
    }

    /** The first Save says who else can see saved files; Save never deletes the internal copy. */
    @Test
    fun saveShowsTheDisclosureOnceAndKeepsTheInternalCopy() = runTest {
        val dir = Files.createTempDirectory("received").toFile().also(roots::add)
        val exporter = FakeExporter()
        val s = makeModel(exporter, dir)
        val entry = s.model.receive(dir)
        s.model.saveToDownloads(entry)
        assertEquals(listOf(listOf(ReceivedFile("a.txt", 10))), exporter.saved)
        assertEquals("Saved files can be opened by other apps that can see your Downloads.", s.model.state.value.banner?.message)
        s.model.saveToDownloads(entry)
        assertEquals("1 file saved.", s.model.state.value.banner?.message)
        assertTrue(File(dir, "a.txt").exists())
        exporter.result = ExportResult.Failed(ExportResult.Reason.CHANGED, 0)
        s.model.saveToDownloads(entry)
        assertEquals("Not saved", s.model.state.value.banner?.title)
    }

    @Test
    fun saveRefusesFilesWithoutReportedSizes() = runTest {
        val dir = Files.createTempDirectory("received").toFile().also(roots::add)
        val exporter = FakeExporter()
        val s = makeModel(exporter, dir)
        val entry = s.model.receive(dir).copy(savedSizes = emptyList())
        s.model.saveToDownloads(entry)
        assertTrue(exporter.saved.isEmpty())
        assertEquals("Not saved", s.model.state.value.banner?.title)
        s.model.saveToDownloads(entry.copy(savedAs = listOf("../escape"), savedSizes = listOf(1u)))
        assertTrue(exporter.saved.isEmpty())
    }

    @Test
    fun deleteRemovesOnlyTheTransfersInternalCopies() = runTest {
        val dir = Files.createTempDirectory("received").toFile().also(roots::add)
        val s = makeModel(FakeExporter(), dir)
        val other = File(dir, "other.txt").also { it.writeText("keep") }
        val outside = File(dir.parentFile, "outside-${dir.name}.txt").also { it.writeText("keep") }
        val entry = s.model.receive(dir)
        s.model.deleteReceived(entry.copy(savedAs = entry.savedAs + "../${outside.name}"))
        assertFalse(File(dir, "a.txt").exists())
        assertTrue(other.exists())
        assertTrue("a name that is not a single component is left alone", outside.exists())
        outside.delete()
        assertTrue(s.model.state.value.history.first().savedAs.isEmpty())
    }

    // Pair and send (ADR-0015)

    private fun Setup.draftOneFile() {
        val file = File(outgoing, "x.bin").also { it.writeBytes(byteArrayOf(1)) }
        model.addToDraft(listOf(OutgoingFile("x.bin", 1u, OutgoingFile.Source.Path(file.path))))
    }

    private fun FakeCoreClient.sends() = calls.filterIsInstance<FakeCoreClient.Call.Send>()

    // "Pair again": the other device removed the pairing; this one still had it.

    /**
     * As the real core does it: the refusal replaces the responder's Hello, so no
     * Connected event comes first. [trusted]: this device has Maya paired, and the
     * nearby row's hint names her (the send pins her key). [twins]: a second paired
     * device shares the hint, so the send pins nobody.
     */
    private suspend fun Setup.refusedSend(trusted: Boolean, twins: Boolean = false): ULong {
        if (trusted) {
            core.trustFingerprint(Fixtures.PEER_FINGERPRINT, "Maya")
            if (twins) core.trustFingerprint("ZYXWVUTS" + "A".repeat(44), "Twin")
            model.refreshTrusted()
        }
        val hintAlias = if (trusted && !twins) "Maya" else null
        model.apply(listOf(NodeEvent.PeerFound(Fixtures.nearby("Maya", "dropumi-00000003", hintAlias = hintAlias))))
        draftOneFile()
        model.sendDraft(SendTarget.Nearby("dropumi-00000003"), "Maya", pair = true)
        val op = requireNotNull(model.state.value.active.first().operation)
        model.apply(
            listOf(
                NodeEvent.TransferFinished(
                    op, Direction.OUTGOING,
                    Fixtures.result(TransferStatus.FAILED).copy(error = ErrorCode.NOT_AUTHORIZED),
                ),
            ),
        )
        return op
    }

    @Test
    fun notAuthorizedFromAPairedDeviceOffersPairAgain() = runTest {
        val s = makeModel()
        s.refusedSend(trusted = true)
        val toast = requireNotNull(s.model.state.value.toast)
        assertEquals(Toast.Action.PAIR_AGAIN, toast.action)
        assertEquals("“Maya” no longer trusts this device", toast.title)
        assertTrue(toast.staysUntilDismissed)
    }

    @Test
    fun pairAgainForgetsTheDeviceAndResendsWithPair() = runTest {
        val s = makeModel()
        s.refusedSend(trusted = true)
        s.model.pairAgain()
        advanceUntilIdle()
        val calls = s.core.calls
        val untrust = calls.indexOfFirst { it is FakeCoreClient.Call.Untrust }
        val resend = calls.indexOfLast { it is FakeCoreClient.Call.Send }
        assertTrue("forget first, then send", untrust in 0 until resend)
        val send = calls[resend] as FakeCoreClient.Call.Send
        assertTrue(send.pair)
        assertFalse(send.allowUnverified)
        assertEquals("the same files", listOf("x.bin"), send.paths.map { File(it).name })
        assertNull(s.model.state.value.toast)
    }

    @Test
    fun notAuthorizedFromAnUnpairedDeviceKeepsTheCatalogToast() = runTest {
        val s = makeModel()
        s.refusedSend(trusted = false)
        assertEquals(Toast.Action.OPEN_TRANSFERS, s.model.state.value.toast?.action)
    }

    @Test
    fun aHintNamingTwoPairedDevicesDoesNotOfferPairAgain() = runTest {
        val s = makeModel()
        s.refusedSend(trusted = true, twins = true)
        assertEquals("the send pinned no key", Toast.Action.OPEN_TRANSFERS, s.model.state.value.toast?.action)
    }

    @Test
    fun aSecondRefusalDoesNotOfferPairAgain() = runTest {
        val s = makeModel()
        s.refusedSend(trusted = true)
        s.model.pairAgain()
        advanceUntilIdle()
        val op = requireNotNull(s.model.state.value.active.first().operation)
        s.model.apply(
            listOf(
                NodeEvent.TransferFinished(
                    op, Direction.OUTGOING,
                    Fixtures.result(TransferStatus.FAILED).copy(error = ErrorCode.NOT_AUTHORIZED),
                ),
            ),
        )
        assertEquals("no loop", Toast.Action.OPEN_TRANSFERS, s.model.state.value.toast?.action)
    }

    /** A device that is not paired is asked to pair; a device that looks like a paired one is not. Never allowUnverified. */
    @Test
    fun sendingToAnUnpairedDeviceAsksToPair() = runTest {
        val s = makeModel()
        s.draftOneFile()
        s.model.sendDraft(Fixtures.nearby("Pixel 8", "dropumi-00000003"))
        s.draftOneFile()
        s.model.sendDraft(Fixtures.nearby("Studio Mac", "dropumi-00000002", hintAlias = "Studio Mac"))
        s.draftOneFile()
        s.model.sendDraft(SendTarget.Address("192.0.2.1:47321", null), "192.0.2.1", pair = true)
        val sends = s.core.sends()
        assertEquals(listOf(true, false, true), sends.map { it.pair })
        assertTrue("never a plain unverified send", sends.none { it.allowUnverified })
        assertEquals(SendTarget.Nearby("dropumi-00000003"), sends[0].target)
        assertEquals(SendTarget.Nearby("dropumi-00000002"), sends[1].target)
    }

    private fun pairRequest(canAcceptOnce: Boolean = false) =
        Fixtures.offer(id = 4u, transferId = "pp", pairRequest = true, canAcceptOnce = canAcceptOnce)

    /** Pair & accept, like Accept, counts only once the prompt is armed, and nothing is answered by itself. */
    @Test
    fun pairAndAcceptCallsTheCoreOnlyOnceArmed() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.OfferReceived("pp", Fixtures.peer(), 1u, 10u), NodeEvent.PromptOpened(pairRequest())))
        advanceUntilIdle()
        assertTrue("never answered by itself", s.core.calls.isEmpty())
        s.model.pairAndAccept(pairRequest())
        assertTrue("not armed yet", s.core.calls.isEmpty())
        s.model.armCurrentPrompt()
        s.model.pairAndAccept(pairRequest())
        assertEquals(listOf(FakeCoreClient.Call.PairAndAccept(4u)), s.core.calls)
        assertEquals(setOf(4uL), s.model.state.value.answered)
        // Already answered: a second tap does nothing.
        s.model.pairAndAccept(pairRequest())
        s.model.answer(pairRequest(), yes = false)
        assertEquals(1, s.core.calls.size)
        assertTrue("trust is the core's, never the app's", s.core.calls.none { it is FakeCoreClient.Call.Trust })
    }

    @Test
    fun acceptOnceAndDeclineAnswerThePairRequest() = runTest {
        val once = makeModel()
        once.model.apply(listOf(NodeEvent.PromptOpened(pairRequest(canAcceptOnce = true))))
        once.model.armCurrentPrompt()
        once.model.answer(pairRequest(canAcceptOnce = true), yes = true)
        assertEquals(listOf(FakeCoreClient.Call.AnswerOffer(4u, true)), once.core.calls)

        val decline = makeModel()
        decline.model.apply(listOf(NodeEvent.PromptOpened(pairRequest())))
        // Decline is never held back by the arming.
        decline.model.answer(pairRequest(), yes = false)
        assertEquals(listOf(FakeCoreClient.Call.AnswerOffer(4u, false)), decline.core.calls)
    }

    /** Pair & accept is only for a pair request: an ordinary offer is never answered with it. */
    @Test
    fun pairAndAcceptIgnoresOrdinaryOffers() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PromptOpened(Fixtures.offer())))
        s.model.armCurrentPrompt()
        s.model.pairAndAccept(Fixtures.offer())
        assertTrue(s.core.calls.isEmpty())
    }

    @Test
    fun secondTapWhilePairingAndAcceptingDoesNothing() = runTest {
        val s = makeModel(io = Dispatchers.IO)
        s.model.apply(listOf(NodeEvent.PromptOpened(pairRequest(canAcceptOnce = true))))
        s.model.armCurrentPrompt()
        val gate = s.core.holdNext("pairAndAccept")
        val pairing = async { s.model.pairAndAccept(pairRequest(canAcceptOnce = true)) }
        gate.reached()
        assertEquals(setOf(4uL), s.model.state.value.answering)
        s.model.pairAndAccept(pairRequest(canAcceptOnce = true))
        s.model.answer(pairRequest(canAcceptOnce = true), yes = true)
        s.model.back()
        gate.open()
        pairing.await()
        assertEquals(listOf(FakeCoreClient.Call.PairAndAccept(4u)), s.core.calls)
    }

    @Test
    fun pairAndAcceptForAClosedPromptRemovesIt() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PromptOpened(pairRequest())))
        s.model.armCurrentPrompt()
        s.core.failures["pairAndAccept"] = DropumiException.PromptNotFound()
        s.model.pairAndAccept(pairRequest())
        assertTrue(s.model.state.value.prompts.isEmpty())
        assertNull(s.model.state.value.banner)
    }

    @Test
    fun receivingStartsWithPairRequestsFromSettings() = runTest {
        val on = makeModel()
        assertTrue("on by default", on.model.state.value.pairRequests)
        on.model.finishOnboarding()
        assertTrue(on.core.starts().single().options.pairRequests)
        assertEquals(true, on.model.state.value.receiver?.pairRequests)

        val off = makeModel(settings = MemorySettingsStore(sdkInt = 36).apply { pairRequests = false })
        assertFalse(off.model.state.value.pairRequests)
        off.model.finishOnboarding()
        assertFalse(off.core.starts().single().options.pairRequests)
    }

    /** The switch changes only the pair-request setting of a running receiver (no policy call, so Everyone's 10 minutes are not restarted). */
    @Test
    fun pairRequestsSwitchChangesTheRunningReceiver() = runTest {
        val settings = MemorySettingsStore(sdkInt = 36)
        val s = makeModel(settings = settings)
        s.model.finishOnboarding()
        s.model.setPairRequests(false)
        assertFalse(settings.pairRequests)
        assertFalse(s.model.state.value.pairRequests)
        assertEquals(FakeCoreClient.Call.SetPairRequests(false), s.core.calls.last())
        assertEquals(false, s.model.state.value.receiver?.pairRequests)
        assertTrue(s.core.calls.none { it is FakeCoreClient.Call.SetReceivePolicy })
        assertEquals(1, s.core.starts().size)
        // Not receiving: only the setting changes; the next receiver starts with it.
        s.model.setVisibility(ReceiveVisibility.OFF)
        val calls = s.core.calls.size
        s.model.setPairRequests(true)
        assertEquals(calls, s.core.calls.size)
        assertTrue(settings.pairRequests)
        assertNull(s.model.state.value.banner)
    }

    /** A receiver the core started with an older pair-request setting is brought in line. */
    @Test
    fun staleReceiverIsReconciledWithThePairRequestSetting() = runTest {
        val (s, window) = receivingWithAPairingWindow()
        s.model.setPairRequests(false)
        runCurrent()
        assertTrue("the core refuses receiver changes during the window", s.core.calls.none { it is FakeCoreClient.Call.SetPairRequests })
        s.model.apply(listOf(NodeEvent.PairingFinished(window, PairingResult.Cancelled)))
        // The core resumes the receiver with the settings it had: pair requests on.
        s.model.apply(listOf(NodeEvent.ReceiverStarted(resumedReceiver)))
        runCurrent()
        assertEquals(FakeCoreClient.Call.SetPairRequests(false), s.core.calls.last())
        assertTrue("the policy already matched", s.core.calls.none { it is FakeCoreClient.Call.SetReceivePolicy })
        assertEquals(false, s.model.state.value.receiver?.pairRequests)
    }

    /** On the receiver side (no operation): the paired list is refreshed and a banner says so. */
    @Test
    fun devicePairedByAPairRequestShowsABannerAndRefreshesThePairedList() = runTest {
        val s = makeModel()
        s.core.trustFingerprint(Fixtures.PEER_FINGERPRINT, "Maya's phone")
        assertTrue(s.model.state.value.trusted.isEmpty())
        s.model.apply(listOf(NodeEvent.DevicePaired(null, Fixtures.peer(trusted = true, alias = "Maya's phone"))))
        advanceUntilIdle()
        assertEquals(1, s.model.state.value.trusted.size)
        val banner = requireNotNull(s.model.state.value.banner)
        assertEquals(Banner.Style.INFO, banner.style)
        assertEquals("Paired with “Maya's phone”", banner.title)
        assertEquals("You can now send files to each other without a code.", banner.message)
    }

    /** On the sender side: no banner; the send's toast says it ("Paired and sent to …"). The paired list is still refreshed. */
    @Test
    fun devicePairedBySendingShowsNoBanner() = runTest {
        val s = makeModel()
        s.draftOneFile()
        s.model.sendDraft(Fixtures.nearby("Pixel 8", "dropumi-00000003"))
        val op = requireNotNull(s.model.state.value.active.single().operation)
        s.core.trustFingerprint(Fixtures.PEER_FINGERPRINT, "Pixel 8")
        s.model.apply(listOf(NodeEvent.DevicePaired(op, Fixtures.peer(name = "Pixel 8", trusted = true, alias = "Pixel 8"))))
        advanceUntilIdle()
        assertNull(s.model.state.value.banner)
        assertNull("no toast before the send ends", s.model.state.value.toast)
        assertEquals(1, s.model.state.value.trusted.size)
    }

    // Paired labels after pair and send (found on real devices: Mac and Galaxy)

    @Test
    fun devicePairedRefreshesNearbyLabels() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PeerFound(Fixtures.nearby("Maya's phone", "dropumi-00000001"))))
        assertNull(s.model.state.value.nearby.single().hintAlias)
        // The core now works out the label from the new trust entry.
        s.core.emit(NodeEvent.PeerFound(Fixtures.nearby("Maya's phone", "dropumi-00000001", hintAlias = "Maya")))
        s.model.apply(listOf(NodeEvent.DevicePaired(null, Fixtures.peer(trusted = true, alias = "Maya"))))
        advanceUntilIdle()
        assertEquals("Maya", s.model.state.value.nearby.single().hintAlias)
    }

    @Test
    fun aTrustChangeRefreshesNearbyLabels() = runTest {
        val s = makeModel()
        s.model.apply(listOf(NodeEvent.PeerFound(Fixtures.nearby("Maya's phone", "dropumi-00000001", hintAlias = "Maya"))))
        s.core.emit(NodeEvent.PeerFound(Fixtures.nearby("Maya's phone", "dropumi-00000001")))
        s.model.refreshTrusted()
        assertNull("a forgotten device is no longer labelled paired", s.model.state.value.nearby.single().hintAlias)
    }

    @Test
    fun pairAndSendHistoryUsesThePairedNameWhenReceiving() = runTest {
        val s = makeModel()
        s.model.apply(
            listOf(
                NodeEvent.OfferReceived("aa", Fixtures.peer(), 1u, 10u),
                NodeEvent.DevicePaired(null, Fixtures.peer(trusted = true, alias = "Maya")),
                NodeEvent.TransferFinished(null, Direction.INCOMING, Fixtures.result(TransferStatus.COMPLETED)),
            ),
        )
        val entry = s.model.state.value.history.first()
        assertEquals("Maya", entry.peerName)
        assertTrue(entry.peerVerified)
    }

    @Test
    fun pairAndSendHistoryUsesThePairedNameWhenSending() = runTest {
        val s = makeModel()
        s.draftOneFile()
        s.model.sendDraft(SendTarget.Nearby("dropumi-00000003"), "Maya's phone", pair = true)
        val op = requireNotNull(s.model.state.value.active.first().operation)
        s.model.apply(
            listOf(
                NodeEvent.OfferSent(op, "bb", Fixtures.peer(), 1u, 1u),
                NodeEvent.DevicePaired(op, Fixtures.peer(trusted = true, alias = "Maya")),
                NodeEvent.TransferFinished(op, Direction.OUTGOING, Fixtures.result(TransferStatus.COMPLETED, "bb")),
            ),
        )
        val entry = s.model.state.value.history.first()
        assertEquals("Maya", entry.peerName)
        assertTrue(entry.peerVerified)
    }

    /** The pairing screen shows its own result card: no banner for its request. */
    @Test
    fun devicePairedByThePairingScreenShowsNoBanner() = runTest {
        val s = makeModel()
        s.model.pair(SendTarget.Nearby("dropumi-00000001"), "Maya's phone")
        val op = requireNotNull(s.model.state.value.pairing).operation
        s.core.trustFingerprint(Fixtures.PEER_FINGERPRINT, "Maya's phone")
        s.model.apply(listOf(NodeEvent.DevicePaired(op, Fixtures.peer(trusted = true, alias = "Maya's phone"))))
        advanceUntilIdle()
        assertNull(s.model.state.value.banner)
        assertEquals("the paired list is still refreshed", 1, s.model.state.value.trusted.size)
    }

    // Device names (apps spec 2, section A)

    @Test
    fun onboardingPrefillsTheOsName() = runTest {
        val s = makeModel(deviceNameSuggestion = { "  Maya's phone " })
        assertEquals("Maya's phone", s.model.state.value.suggestedDeviceName)
        s.model.refreshIdentity()
        assertEquals("the OS's name comes first", "Maya's phone", s.model.state.value.suggestedDeviceName)
        assertTrue("nothing is renamed by itself", s.core.calls.none { it is FakeCoreClient.Call.SetDeviceName })
    }

    @Test
    fun aMissingOrBlankOsNameFallsBackToTheCurrentName() = runTest {
        for (suggestion in listOf<String?>(null, "", "   \t")) {
            val s = makeModel(deviceNameSuggestion = { suggestion })
            assertNull(s.model.state.value.osDeviceName)
            s.model.refreshIdentity()
            assertEquals("Dropumi-1A2B", s.model.state.value.suggestedDeviceName)
            assertNull(s.model.state.value.deviceNameOffer)
        }
    }

    @Test
    fun thisDeviceOffersTheOsNameOnlyForADefaultName() = runTest {
        val s = makeModel(deviceNameSuggestion = { "Galaxy A54" })
        assertNull("no identity yet", s.model.state.value.deviceNameOffer)
        s.model.refreshIdentity()
        assertEquals("Galaxy A54", s.model.state.value.deviceNameOffer)
        s.model.renameDevice("Kitchen tablet")
        assertNull("a name the user chose is kept", s.model.state.value.deviceNameOffer)
        s.model.renameDevice("Dropumi-3FA9")
        assertEquals("Galaxy A54", s.model.state.value.deviceNameOffer)
    }

    @Test
    fun usingTheOfferedNameCallsSetNameWithIt() = runTest {
        val s = makeModel(deviceNameSuggestion = { "Galaxy A54" })
        s.model.refreshIdentity()
        s.model.useOfferedDeviceName()
        assertEquals(listOf(FakeCoreClient.Call.SetDeviceName("Galaxy A54")), s.core.calls.filterIsInstance<FakeCoreClient.Call.SetDeviceName>())
        assertEquals("Galaxy A54", s.model.state.value.identity?.name)
        assertNull(s.model.state.value.deviceNameOffer)
        // Not a default name any more: a second tap does nothing.
        s.model.useOfferedDeviceName()
        assertEquals(1, s.core.calls.count { it is FakeCoreClient.Call.SetDeviceName })
    }

    // Send-result toasts (apps spec 2, section B)

    private fun result(
        status: TransferStatus,
        stored: UInt = 0u,
        failed: UInt = 0u,
        error: ErrorCode? = null,
        cancelledBy: CancelledBy? = null,
    ): TransferResult = Fixtures.result(status).copy(filesStored = stored, filesFailed = failed, error = error, cancelledBy = cancelledBy)

    /** Sends one file to "Pixel 8" (pairing first if [paired]) and finishes it with [result]; returns the toast. */
    private suspend fun Setup.sendAndFinish(result: TransferResult, paired: Boolean = false, name: String = "Pixel 8"): Toast? {
        draftOneFile()
        model.sendDraft(SendTarget.Nearby("dropumi-00000003"), name, pair = true)
        val op = requireNotNull(model.state.value.active.first().operation)
        if (paired) model.apply(listOf(NodeEvent.DevicePaired(op, Fixtures.peer(name = name, trusted = true, alias = name))))
        model.apply(listOf(NodeEvent.TransferFinished(op, Direction.OUTGOING, result)))
        return model.state.value.toast
    }

    @Test
    fun completedSendShowsASuccessToast() = runTest {
        val s = makeModel()
        val one = requireNotNull(s.sendAndFinish(result(TransferStatus.COMPLETED, stored = 1u)))
        assertEquals(Toast.Style.SUCCESS, one.style)
        assertEquals("Sent to “Pixel 8”", one.title)
        assertEquals("1 file sent and checked.", one.message)
        assertEquals(Toast.Action.OPEN_TRANSFERS, one.action)
        val three = requireNotNull(s.sendAndFinish(result(TransferStatus.COMPLETED, stored = 3u)))
        assertEquals("3 files sent and checked.", three.message)
        assertNull("a send's toast is not a banner", s.model.state.value.banner)
    }

    @Test
    fun pairedSendSaysPairedAndSent() = runTest {
        val s = makeModel()
        val toast = requireNotNull(s.sendAndFinish(result(TransferStatus.COMPLETED, stored = 2u), paired = true))
        assertEquals(Toast.Style.SUCCESS, toast.style)
        assertEquals("Paired and sent to “Pixel 8”", toast.title)
        assertEquals("2 files sent and checked.", toast.message)
        assertNull("no Paired with banner for a send", s.model.state.value.banner)
        // The next send to the same device was not paired by it.
        assertEquals("Sent to “Pixel 8”", s.sendAndFinish(result(TransferStatus.COMPLETED, stored = 1u))?.title)
    }

    @Test
    fun partialSendShowsAFailureToast() = runTest {
        val s = makeModel()
        val toast = requireNotNull(s.sendAndFinish(result(TransferStatus.COMPLETED_WITH_FAILURES, stored = 2u, failed = 1u)))
        assertEquals(Toast.Style.FAILURE, toast.style)
        assertEquals("Some files weren't sent", toast.title)
        assertEquals("2 of 3 files arrived at “Pixel 8”.", toast.message)
        assertEquals(Toast.Action.OPEN_TRANSFERS, toast.action)
    }

    @Test
    fun declinedSendShowsAFailureToast() = runTest {
        val s = makeModel()
        val toast = requireNotNull(s.sendAndFinish(result(TransferStatus.REJECTED)))
        assertEquals(Toast.Style.FAILURE, toast.style)
        assertEquals("Declined by “Pixel 8”", toast.title)
        assertEquals("Nothing was sent.", toast.message)
        assertEquals(Toast.Action.OPEN_TRANSFERS, toast.action)
    }

    @Test
    fun failedSendShowsTheCatalogsMessage() = runTest {
        val s = makeModel()
        val toast = requireNotNull(s.sendAndFinish(result(TransferStatus.FAILED, error = ErrorCode.CONNECTION_LOST)))
        assertEquals(Toast.Style.FAILURE, toast.style)
        assertEquals("Not sent to “Pixel 8”", toast.title)
        assertEquals("The connection dropped. Check that both devices are on the same network.", toast.message)
        assertEquals(ErrorCatalog.text(ErrorCode.CONNECTION_LOST).message, toast.message)
        assertEquals(Toast.Action.OPEN_TRANSFERS, toast.action)
        val unauthorized = requireNotNull(s.sendAndFinish(result(TransferStatus.FAILED, error = ErrorCode.NOT_AUTHORIZED)))
        assertEquals(ErrorCatalog.text(ErrorCode.NOT_AUTHORIZED).message, unauthorized.message)
    }

    @Test
    fun sendCancelledByThePeerShowsAFailureToast() = runTest {
        val s = makeModel()
        val toast = requireNotNull(s.sendAndFinish(result(TransferStatus.CANCELLED, cancelledBy = CancelledBy.PEER)))
        assertEquals(Toast.Style.FAILURE, toast.style)
        assertEquals("Cancelled by “Pixel 8”", toast.title)
        assertEquals("The other device stopped the transfer.", toast.message)
        assertEquals(Toast.Action.OPEN_TRANSFERS, toast.action)
    }

    @Test
    fun sendCancelledHereShowsNoToast() = runTest {
        val s = makeModel()
        assertNull(s.sendAndFinish(result(TransferStatus.CANCELLED, cancelledBy = CancelledBy.LOCAL)))
        assertEquals("still in the history", 1, s.model.state.value.history.size)
    }

    @Test
    fun incomingTransfersShowNoToast() = runTest {
        val s = makeModel()
        s.model.apply(
            listOf(
                NodeEvent.OfferReceived("cc", Fixtures.peer(trusted = true, alias = "Studio Mac"), 1u, 10u),
                NodeEvent.TransferAccepted(null, "cc"),
                NodeEvent.TransferFinished(null, Direction.INCOMING, Fixtures.result(TransferStatus.COMPLETED, "cc")),
                NodeEvent.TransferFinished(null, Direction.INCOMING, Fixtures.result(TransferStatus.FAILED, "dd")),
            ),
        )
        assertNull(s.model.state.value.toast)
        // A receive leaves a send's toast alone.
        val sent = requireNotNull(s.sendAndFinish(result(TransferStatus.COMPLETED, stored = 1u)))
        s.model.apply(listOf(NodeEvent.TransferFinished(null, Direction.INCOMING, Fixtures.result(TransferStatus.COMPLETED, "ee"))))
        assertEquals(sent, s.model.state.value.toast)
    }

    @Test
    fun aNewerToastReplacesTheOlderOne() = runTest {
        val s = makeModel()
        val first = requireNotNull(s.sendAndFinish(result(TransferStatus.COMPLETED, stored = 1u)))
        val second = requireNotNull(s.sendAndFinish(result(TransferStatus.REJECTED), name = "Studio Mac"))
        assertNotEquals(first.id, second.id)
        assertEquals("Declined by “Studio Mac”", s.model.state.value.toast?.title)
        // The first toast's timer ending does not dismiss the second.
        s.model.dismissToast(first.id)
        assertEquals(second, s.model.state.value.toast)
        s.model.dismissToast()
        assertNull(s.model.state.value.toast)
    }

    @Test
    fun toastGoesAfterSixSeconds() = runTest {
        val s = makeModel()
        val toast = requireNotNull(s.sendAndFinish(result(TransferStatus.COMPLETED, stored = 1u)))
        advanceTimeBy(5_999)
        assertEquals(toast, s.model.state.value.toast)
        advanceTimeBy(2)
        assertNull(s.model.state.value.toast)
    }

    @Test
    fun aNewerToastGetsItsOwnSixSeconds() = runTest {
        val s = makeModel()
        s.sendAndFinish(result(TransferStatus.COMPLETED, stored = 1u))
        advanceTimeBy(4_000)
        val second = requireNotNull(s.sendAndFinish(result(TransferStatus.REJECTED)))
        advanceTimeBy(4_000)
        assertEquals(second, s.model.state.value.toast)
        advanceTimeBy(2_001)
        assertNull(s.model.state.value.toast)
    }

    @Test
    fun toastStaysWhileTalkBackIsOn() = runTest {
        val s = makeModel()
        s.model.setToastsStay(true)
        val toast = requireNotNull(s.sendAndFinish(result(TransferStatus.FAILED, error = ErrorCode.TIMEOUT)))
        advanceTimeBy(60_000)
        assertEquals(toast, s.model.state.value.toast)
        // TalkBack goes off: the toast gets its 6 seconds from then.
        s.model.setToastsStay(false)
        advanceTimeBy(5_999)
        assertEquals(toast, s.model.state.value.toast)
        advanceTimeBy(2)
        assertNull(s.model.state.value.toast)
    }

    @Test
    fun turningTalkBackOnKeepsTheToastShowing() = runTest {
        val s = makeModel()
        val toast = requireNotNull(s.sendAndFinish(result(TransferStatus.COMPLETED, stored = 1u)))
        advanceTimeBy(3_000)
        s.model.setToastsStay(true)
        advanceTimeBy(60_000)
        assertEquals(toast, s.model.state.value.toast)
        s.model.dismissToast()
        assertNull(s.model.state.value.toast)
    }

    // Transfers filters (apps spec 2, section C): in the model, in memory only

    @Test
    fun transferFiltersAreKeptInMemoryAndCleared() = runTest {
        val settings = MemorySettingsStore(sdkInt = 36)
        val s = makeModel(settings = settings)
        assertFalse(s.model.state.value.transferFilter.isActive)
        val filter = TransferFilter(direction = TransferFilter.DirectionFilter.SENT, query = "lease")
        s.model.setTransferFilter(filter)
        assertEquals(filter, s.model.state.value.transferFilter)
        s.model.clearTransferFilter()
        assertEquals(TransferFilter(), s.model.state.value.transferFilter)
    }

    // The UI state scenarios of apps spec 2, checked on the host

    @Test
    fun toastScenariosEndTheSendWithTheirToast() = runTest {
        val expected = mapOf(
            Scenario.TOAST_SUCCESS to Triple(Toast.Style.SUCCESS, "Sent to “Studio Mac”", "2 files sent and checked."),
            Scenario.TOAST_FAILURE to Triple(
                Toast.Style.FAILURE,
                "Not sent to “Studio Mac”",
                "The connection dropped. Check that both devices are on the same network.",
            ),
        )
        for ((scenario, toast) in expected) {
            val s = makeModel()
            scenario.configure(s.core, MemorySettingsStore(sdkInt = 36))
            // As the UI state tests do: the toast stays, as with TalkBack on.
            s.model.setToastsStay(true)
            s.model.start()
            scenario.send(s.model)
            advanceUntilIdle()
            val shown = requireNotNull(s.model.state.value.toast)
            assertEquals(toast, Triple(shown.style, shown.title, shown.message))
            assertTrue(s.model.state.value.active.isEmpty())
        }
    }

    @Test
    fun transfersHistoryScenarioSpansDaysDirectionsAndOutcomes() {
        val zone = java.time.ZoneId.of("Europe/London")
        val now = java.time.LocalDateTime.of(2025, 10, 30, 0, 5).atZone(zone).toInstant().toEpochMilli()
        val history = Scenario.TRANSFERS_HISTORY.history(now, zone)
        val calendar = TransferCalendar(zone, java.util.Locale.UK)
        val sections = TransferFilter().sections(history, now, calendar)
        assertTrue(sections.size >= 4)
        assertEquals(listOf("Today", "Yesterday"), sections.take(2).map { it.title })
        assertEquals(setOf(true, false), history.map { it.outgoing }.toSet())
        assertTrue(history.map { it.outcome }.toSet().size >= 3)
        assertTrue(Scenario.NEARBY_EMPTY.history(now).isEmpty())
    }
}
