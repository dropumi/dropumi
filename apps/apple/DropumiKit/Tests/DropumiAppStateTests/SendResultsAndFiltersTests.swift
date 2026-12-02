// SPDX-License-Identifier: MPL-2.0
//
// Send-result toasts, the Transfers filters and the device-name suggestion
// (apps spec 2).

import DropumiBindings
import DropumiCore
import DropumiTestSupport
import Foundation
import Testing
@testable import DropumiAppState

@MainActor
private func makeModel(suggestion: String? = "Studio Mac") throws -> (AppModel, FakeCoreClient) {
    let core = FakeCoreClient()
    let paths = try AppPaths.temporary()
    try paths.prepare()
    let defaults = UserDefaults(suiteName: "dropumi-tests-\(UUID().uuidString)")!
    let model = AppModel(
        core: core, paths: paths, settings: SettingsStore(defaults: defaults), inbox: nil,
        deviceNameSuggestion: { suggestion })
    return (model, core)
}

private func result(
    _ status: TransferStatus, stored: UInt32 = 2, failed: UInt32 = 0, cancelledBy: CancelledBy? = nil,
    error: ErrorCode? = nil, timeoutPhase: TimeoutPhase? = nil, attempts: [DialAttempt] = []
) -> TransferResult {
    TransferResult(
        status: status, transferId: "aa", filesStored: stored, filesFailed: failed, bytes: 10, elapsedMs: 5,
        rejectCause: nil, cancelledBy: cancelledBy, cancelCause: nil, error: error,
        timeoutPhase: timeoutPhase, attempts: attempts)
}

@MainActor
@Suite struct SendResultToastTests {
    /// Starts a send to "Maya" and returns its operation.
    private func send(_ model: AppModel) async throws -> UInt64 {
        let file = model.paths.outgoingDir.appendingPathComponent("x.bin")
        try Data([1]).write(to: file)
        model.addToDraft([OutgoingFile(url: file, securityScoped: false, staged: true)])
        await model.sendDraft(to: .nearby(instance: "i"), targetName: "Maya", pair: true)
        return try #require(model.active.first?.operation)
    }

    @Test func aCompletedSendSaysSentWithView() async throws {
        let (model, _) = try makeModel()
        let op = try await send(model)
        model.apply([.transferFinished(operation: op, direction: .outgoing, result: result(.completed))])
        let toast = try #require(model.toast)
        #expect(toast.style == .success)
        #expect(toast.title == "Sent to “Maya”")
        #expect(toast.message == "2 files sent and checked.")
        #expect(toast.action == .openTransfers)
    }

    @Test func aSendThatPairedSaysPairedAndSentWithoutABanner() async throws {
        let (model, _) = try makeModel()
        let op = try await send(model)
        model.apply([
            .devicePaired(operation: op, peer: Fixtures.peer(name: "Maya", trusted: true, alias: "Maya")),
            .transferFinished(operation: op, direction: .outgoing, result: result(.completed, stored: 1)),
        ])
        #expect(model.toast?.title == "Paired and sent to “Maya”")
        #expect(model.toast?.message == "1 file sent and checked.")
        #expect(model.banner == nil, "the toast says it")
    }

    @Test func failuresSayWhatHappened() async throws {
        let cases: [(TransferResult, String, String)] = [
            (result(.completedWithFailures, stored: 1, failed: 2), "Some files weren't sent",
             "1 of 3 files arrived at “Maya”."),
            (result(.rejected, stored: 0), "Declined by “Maya”", "Nothing was sent."),
            (result(.failed, stored: 0, error: .pairRequestUnsupported), "Not sent to “Maya”",
             ErrorCatalog.text(for: .pairRequestUnsupported).message),
            (result(.cancelled, stored: 0, cancelledBy: .peer), "Cancelled by “Maya”",
             "The other device stopped the transfer."),
        ]
        for (outcome, title, message) in cases {
            let (model, _) = try makeModel()
            let op = try await send(model)
            model.apply([.transferFinished(operation: op, direction: .outgoing, result: outcome)])
            let toast = try #require(model.toast, "\(outcome.status)")
            #expect(toast.style == .failure)
            #expect(toast.title == title)
            #expect(toast.message == message)
            #expect(toast.action == .openTransfers)
        }
    }

    @Test func cancellingHereShowsNoToast() async throws {
        let (model, _) = try makeModel()
        let op = try await send(model)
        model.apply([.transferFinished(
            operation: op, direction: .outgoing, result: result(.cancelled, stored: 0, cancelledBy: .local))])
        #expect(model.toast == nil)
    }

    @Test func receivingShowsNoToast() async throws {
        let (model, _) = try makeModel()
        model.apply([
            .offerReceived(transferId: "aa", peer: Fixtures.peer(), files: 1, totalBytes: 10),
            .transferFinished(operation: nil, direction: .incoming, result: result(.completed)),
        ])
        #expect(model.toast == nil)
    }

    @Test func aNewerToastReplacesTheOlderAndDismissClearsIt() async throws {
        let (model, _) = try makeModel()
        let first = try await send(model)
        model.apply([.transferFinished(operation: first, direction: .outgoing, result: result(.rejected, stored: 0))])
        let second = try await send(model)
        model.apply([.transferFinished(operation: second, direction: .outgoing, result: result(.completed))])
        #expect(model.toast?.title == "Sent to “Maya”")
        model.dismissToast()
        #expect(model.toast == nil)
    }
}

@Suite struct TransferFilterTests {
    private static func calendar(firstWeekday: Int = 2) -> Calendar {
        var c = Calendar(identifier: .gregorian)
        c.timeZone = TimeZone(identifier: "Asia/Jakarta")!
        c.locale = Locale(identifier: "en_GB")
        c.firstWeekday = firstWeekday
        return c
    }

    /// Thursday 30 October 2026, 10:00 in Jakarta.
    private static let now = date(2026, 10, 30, 10, 0)

    private static func date(_ y: Int, _ m: Int, _ d: Int, _ h: Int, _ min: Int) -> Date {
        calendar().date(from: DateComponents(year: y, month: m, day: d, hour: h, minute: min))!
    }

    private static func entry(
        _ id: String, at: Date, outgoing: Bool = true, peer: String = "Maya", files: [String] = ["a.txt"],
        outcome: HistoryEntry.Outcome = .completed
    ) -> HistoryEntry {
        HistoryEntry(
            id: id, outgoing: outgoing, peerName: peer, peerVerified: true, fileNames: files, totalBytes: 1,
            outcome: outcome, summary: "", finishedAt: at, savedAs: [])
    }

    private func ids(_ f: TransferFilter, _ history: [HistoryEntry], calendar: Calendar = calendar()) -> [String] {
        f.sections(history, now: Self.now, calendar: calendar).flatMap { $0.entries.map(\.id) }
    }

    @Test func todayStartsAtMidnight() {
        let history = [
            Self.entry("late-yesterday", at: Self.date(2026, 10, 29, 23, 59)),
            Self.entry("midnight", at: Self.date(2026, 10, 30, 0, 0)),
        ]
        var f = TransferFilter()
        f.date = .today
        #expect(ids(f, history) == ["midnight"])
    }

    @Test func thisWeekFollowsTheCalendarsFirstWeekday() {
        // Sunday 25 October: in this week for a Sunday-first calendar, not a Monday-first one.
        let history = [Self.entry("sunday", at: Self.date(2026, 10, 25, 12, 0))]
        var f = TransferFilter()
        f.date = .week
        #expect(ids(f, history, calendar: Self.calendar(firstWeekday: 2)).isEmpty)
        #expect(ids(f, history, calendar: Self.calendar(firstWeekday: 1)) == ["sunday"])
    }

    @Test func thisMonthEndsAtTheMonthEdge() {
        let history = [
            Self.entry("sep", at: Self.date(2026, 9, 30, 23, 59)),
            Self.entry("oct", at: Self.date(2026, 10, 1, 0, 0)),
        ]
        var f = TransferFilter()
        f.date = .month
        #expect(ids(f, history) == ["oct"])
    }

    @Test func aPickedDayMatchesThatDayOnly() {
        let history = [
            Self.entry("27", at: Self.date(2026, 10, 27, 9, 0)),
            Self.entry("28", at: Self.date(2026, 10, 28, 9, 0)),
        ]
        var f = TransferFilter()
        f.date = .day(Self.date(2026, 10, 27, 18, 0))
        #expect(ids(f, history) == ["27"])
    }

    @Test func directionAndStatus() {
        let history = [
            Self.entry("sent-ok", at: Self.now, outgoing: true),
            Self.entry("got-ok", at: Self.now, outgoing: false),
            Self.entry("sent-declined", at: Self.now, outgoing: true, outcome: .rejected),
            Self.entry("got-failed", at: Self.now, outgoing: false, outcome: .failed),
        ]
        var f = TransferFilter()
        f.direction = .received
        #expect(Set(ids(f, history)) == ["got-ok", "got-failed"])
        f.direction = .sent
        f.status = .notCompleted
        #expect(ids(f, history) == ["sent-declined"])
        f.direction = .all
        f.status = .completed
        #expect(Set(ids(f, history)) == ["sent-ok", "got-ok"])
    }

    @Test func searchMatchesFileAndDeviceNamesIgnoringCase() {
        let history = [
            Self.entry("photo", at: Self.now, peer: "Studio Mac", files: ["IMG_2041.HEIC"]),
            Self.entry("maya", at: Self.now, peer: "Maya's iPhone", files: ["notes.txt"]),
        ]
        var f = TransferFilter()
        f.query = "  img_20 "
        #expect(ids(f, history) == ["photo"])
        f.query = "MAYA"
        #expect(ids(f, history) == ["maya"])
        #expect(f.isActive)
        #expect(!TransferFilter().isActive)
    }

    @Test func sectionsAreNewestFirstWithDayTitles() {
        let history = [
            Self.entry("old", at: Self.date(2025, 12, 31, 9, 0)),
            Self.entry("mon", at: Self.date(2026, 10, 26, 9, 0)),
            Self.entry("yesterday", at: Self.date(2026, 10, 29, 9, 0)),
            Self.entry("today", at: Self.date(2026, 10, 30, 8, 0)),
        ]
        let sections = TransferFilter().sections(history, now: Self.now, calendar: Self.calendar())
        #expect(sections.map(\.title) == ["Today", "Yesterday", "Mon 26 Oct", "Wed, 31 Dec 2025"])
        #expect(sections.map { $0.entries.map(\.id) } == [["today"], ["yesterday"], ["mon"], ["old"]])
    }
}

@MainActor
@Suite struct DeviceNameSuggestionTests {
    @Test func theOSNameIsOfferedOnlyForADefaultName() async throws {
        let (model, core) = try makeModel(suggestion: "  Studio Mac ")
        await model.refreshIdentity()
        #expect(model.suggestedDeviceName == "Studio Mac")
        #expect(model.hasDefaultDeviceName, "the fake core starts as Dropumi-1A2B")
        await model.renameDevice(try #require(model.suggestedDeviceName))
        #expect(model.identity?.name == "Studio Mac")
        #expect(!model.hasDefaultDeviceName)
        _ = core
    }

    @Test func aBlankSuggestionIsNone() throws {
        let (blank, _) = try makeModel(suggestion: "   ")
        #expect(blank.suggestedDeviceName == nil)
        let (none, _) = try makeModel(suggestion: nil)
        #expect(none.suggestedDeviceName == nil)
    }
}

/// Found on real devices (Mac, Galaxy): after pair and send, Nearby still
/// said "Not paired" and history said "Unverified device".
@MainActor
@Suite struct PairedLabelsTests {
    @Test func devicePairedRefreshesNearbyLabels() async throws {
        let (model, core) = try makeModel()
        model.apply([.peerFound(peer: Fixtures.nearby("Maya's iPhone", instance: "dropumi-00000001"))])
        #expect(model.nearby.first?.hintAlias == nil)
        // The core now works out the label from the new trust entry.
        core.emit(.peerFound(peer: Fixtures.nearby("Maya's iPhone", instance: "dropumi-00000001", hintAlias: "Maya")))
        model.apply([.devicePaired(operation: nil, peer: Fixtures.peer(name: "Maya's iPhone", trusted: true, alias: "Maya"))])
        await model.idle()
        #expect(model.nearby.first?.hintAlias == "Maya")
        #expect(model.nearby.count == 1, "only listed rows are relabelled")
    }

    @Test func aTrustChangeRefreshesNearbyLabels() async throws {
        let (model, core) = try makeModel()
        model.apply([.peerFound(peer: Fixtures.nearby("Maya's iPhone", instance: "dropumi-00000001", hintAlias: "Maya"))])
        core.emit(.peerFound(peer: Fixtures.nearby("Maya's iPhone", instance: "dropumi-00000001")))
        await model.refreshTrusted()
        #expect(model.nearby.first?.hintAlias == nil, "a forgotten device is no longer labelled paired")
    }

    @Test func pairAndSendHistoryUsesThePairedNameWhenSending() async throws {
        let (model, _) = try makeModel()
        let file = model.paths.outgoingDir.appendingPathComponent("x.bin")
        try Data([1]).write(to: file)
        model.addToDraft([OutgoingFile(url: file, securityScoped: false, staged: true)])
        await model.sendDraft(to: .nearby(instance: "i"), targetName: "Maya's iPhone", pair: true)
        let op = try #require(model.active.first?.operation)
        model.apply([
            .offerSent(operation: op, transferId: "aa", peer: Fixtures.peer(), files: 1, totalBytes: 1),
            .devicePaired(operation: op, peer: Fixtures.peer(trusted: true, alias: "Maya")),
            .transferFinished(operation: op, direction: .outgoing, result: result(.completed, stored: 1)),
        ])
        let entry = try #require(model.history.first)
        #expect(entry.peerName == "Maya")
        #expect(entry.peerVerified)
    }

    @Test func pairAndSendHistoryUsesThePairedNameWhenReceiving() async throws {
        let (model, _) = try makeModel()
        model.apply([
            .offerReceived(transferId: "aa", peer: Fixtures.peer(), files: 1, totalBytes: 10),
            .devicePaired(operation: nil, peer: Fixtures.peer(trusted: true, alias: "Maya")),
            .transferFinished(operation: nil, direction: .incoming, result: result(.completed, stored: 1)),
        ])
        let entry = try #require(model.history.first)
        #expect(entry.peerName == "Maya")
        #expect(entry.peerVerified)
    }
}

/// The other device removed the pairing; this one still had it ("Pair again").
@MainActor
@Suite struct PairAgainTests {
    /// As the real core does it: the refusal replaces the responder's Hello, so no
    /// `connected` event comes first. `trusted`: this device has Maya paired, and the
    /// nearby row's hint names her (the send pins her key). `twins`: a second paired
    /// device shares the hint, so the send pins nobody.
    private func refusedSend(
        _ model: AppModel, _ core: FakeCoreClient, trusted: Bool, twins: Bool = false
    ) async throws -> UInt64 {
        if trusted {
            _ = try core.trustFingerprint(Fixtures.peer().fingerprint, alias: "Maya")
            if twins { _ = try core.trustFingerprint("ZYXWVUTS" + String(repeating: "A", count: 44), alias: "Twin") }
            await model.refreshTrusted()
        }
        model.apply([.peerFound(peer: Fixtures.nearby("Maya", instance: "i", hintAlias: trusted && !twins ? "Maya" : nil))])
        let file = model.paths.outgoingDir.appendingPathComponent("x.bin")
        try Data([1]).write(to: file)
        model.addToDraft([OutgoingFile(url: file, securityScoped: false, staged: true)])
        await model.sendDraft(to: .nearby(instance: "i"), targetName: "Maya", pair: true)
        let op = try #require(model.active.first?.operation)
        model.apply([
            .transferFinished(operation: op, direction: .outgoing, result: result(.failed, stored: 0, error: .notAuthorized)),
        ])
        return op
    }

    @Test func notAuthorizedFromAPairedDeviceOffersPairAgain() async throws {
        let (model, core) = try makeModel()
        _ = try await refusedSend(model, core, trusted: true)
        #expect(model.toast?.action == .pairAgain)
        #expect(model.toast?.title == "“Maya” no longer trusts this device")
        #expect(model.toast?.staysUntilDismissed == true)
    }

    @Test func pairAgainForgetsTheDeviceAndResendsWithPair() async throws {
        let (model, core) = try makeModel()
        _ = try await refusedSend(model, core, trusted: true)
        await model.pairAgain()
        let calls = core.calls
        let untrust = try #require(calls.firstIndex { if case .untrust = $0 { return true } else { return false } })
        let sends = calls.indices.filter { if case .send = calls[$0] { return true } else { return false } }
        let resend = try #require(sends.last)
        #expect(untrust < resend, "forget first, then send")
        guard case let .send(_, paths, allowUnverified, pair) = calls[resend] else { Issue.record("no send"); return }
        #expect(pair && !allowUnverified)
        #expect(paths.map { URL(fileURLWithPath: $0).lastPathComponent } == ["x.bin"], "the same files")
        #expect(model.toast == nil)
    }

    @Test func notAuthorizedFromAnUnpairedDeviceKeepsTheCatalogToast() async throws {
        let (model, core) = try makeModel()
        _ = try await refusedSend(model, core, trusted: false)
        #expect(model.toast?.action == .openTransfers)
        #expect(model.toast?.title == "Not sent to “Maya”")
    }

    @Test func aHintNamingTwoPairedDevicesDoesNotOfferPairAgain() async throws {
        let (model, core) = try makeModel()
        _ = try await refusedSend(model, core, trusted: true, twins: true)
        #expect(model.toast?.action == .openTransfers, "the send pinned no key")
    }

    @Test func aSecondRefusalDoesNotOfferPairAgain() async throws {
        let (model, core) = try makeModel()
        _ = try await refusedSend(model, core, trusted: true)
        await model.pairAgain()
        let op = try #require(model.active.first?.operation)
        model.apply([
            .transferFinished(operation: op, direction: .outgoing, result: result(.failed, stored: 0, error: .notAuthorized)),
        ])
        #expect(model.toast?.action == .openTransfers, "no loop")
    }

    @Test func dismissingThePairAgainToastReleasesTheHeldFiles() async throws {
        let (model, core) = try makeModel()
        _ = try await refusedSend(model, core, trusted: true)
        let staged = model.paths.outgoingDir.appendingPathComponent("x.bin")
        #expect(FileManager.default.fileExists(atPath: staged.path), "kept for Pair again")
        model.dismissToast()
        #expect(!FileManager.default.fileExists(atPath: staged.path))
    }
}

/// A send that ran out of time says which addresses it tried (local history only).
@Suite struct TriedAddressesSummaryTests {
    private let a = DialAttempt(addr: "192.168.18.195:47321", outcome: .timedOut)
    private let b = DialAttempt(addr: "192.168.139.3:47321", outcome: .timedOut)

    @Test func timeoutSummaryNamesTheAddressesTried() {
        let r = result(.failed, error: .timeout, timeoutPhase: .connect, attempts: [a, b])
        let summary = ErrorCatalog.summary(r, direction: .outgoing)
        #expect(summary.hasPrefix(ErrorCatalog.text(for: .timeout).title))
        #expect(summary.contains("192.168.18.195:47321"))
        #expect(summary.contains("192.168.139.3:47321"))
        #expect(summary.hasSuffix("no reply."))
    }

    @Test func handshakeTimeoutSummarySaysItWasReached() {
        let reached = DialAttempt(addr: "192.168.18.195:47321", outcome: .connected)
        let r = result(.failed, error: .timeout, timeoutPhase: .handshake, attempts: [reached])
        #expect(ErrorCatalog.summary(r, direction: .outgoing).hasSuffix(
            "Reached 192.168.18.195:47321, but it did not answer in time."))
    }

    @Test func otherFailuresAndIncomingKeepTheCatalogTitle() {
        let lost = result(.failed, error: .connectionLost, attempts: [a])
        #expect(ErrorCatalog.summary(lost, direction: .outgoing) == ErrorCatalog.text(for: .connectionLost).title)
        let incoming = result(.failed, error: .timeout, timeoutPhase: .connect, attempts: [a])
        #expect(ErrorCatalog.summary(incoming, direction: .incoming) == ErrorCatalog.text(for: .timeout).title)
    }
}
