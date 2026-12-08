// SPDX-License-Identifier: MPL-2.0
//
// The Exact app's native module on Apple platforms (ADR-0017). It owns the
// Rust core (DropumiNode, from the generated DropumiBindings.swift that
// scripts/exact/build.sh stages beside this file).
//
// Gate E1: open the core and report this device's identity.
// Gate E2: receive, report a prompt, and answer it only when asked by a press
// in the UI. The module never answers by itself (G34), never trusts a sender
// because it accepted, and reports a prompt until the core closes it.

import Foundation

/// The one core of the app, opened once, off the main thread.
private final class Core: @unchecked Sendable {
    static let shared = Core()
    private let lock = NSLock()
    private var node: DropumiNode?
    /// Called on any thread when the core reports events (Exact's
    /// `context.changed` may be called from any thread).
    var changed: (@Sendable () -> Void)?

    func open() throws -> DropumiNode {
        lock.lock()
        defer { lock.unlock() }
        if let node { return node }
        let support = try FileManager.default.url(
            for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
            // The app's own folder: a Mac app that is not sandboxed shares
            // Application Support with every other app.
            .appendingPathComponent(Bundle.main.bundleIdentifier ?? "io.github.dropumi.exact", isDirectory: true)
        var config = support.appendingPathComponent("config", isDirectory: true)
        let received = support.appendingPathComponent("Received", isDirectory: true)
        try FileManager.default.createDirectory(at: received, withIntermediateDirectories: true)
        // The core creates the config folder 0700. The identity never goes to a backup (ADR-0014).
        let made = try DropumiNode(
            config: NodeConfig(configDir: config.path, receiveDir: received.path),
            listener: Events(core: self), discovery: nil)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? config.setResourceValues(values)
        node = made
        return made
    }

    /// Receiving with Dropumi's defaults: paired devices only, always asking.
    /// No advertisement yet (no discovery adapter), no pair requests.
    func startReceiving() throws {
        let node = try open()
        guard node.snapshot().receiver == nil else { return }
        _ = try node.startReceiving(options: ReceiveOptions(
            policy: .trustedOnly, accept: .prompt, port: nil, advertise: false, pairRequests: false))
    }

    /// Everyone may send for 10 minutes, always with a prompt and a code (G4).
    func everyone() throws {
        _ = try open().setReceivePolicy(policy: .everyone(minutes: 10), accept: .prompt)
    }

    func state() -> [String: Any] {
        guard let node = (lock.withLock { node }) else { return Self.empty }
        let snapshot = node.snapshot()
        var out = Self.empty
        out["ready"] = true
        out["address"] = Self.wifiAddress()
        if let receiver = snapshot.receiver {
            out["receiving"] = true
            out["port"] = Int(receiver.port)
            out["everyoneUntil"] = receiver.everyoneUntil.map { Double($0) } ?? 0
        }
        if let prompt = snapshot.prompts.first {
            out.merge(Self.describe(prompt)) { _, new in new }
        }
        return out
    }

    func answer(id: UInt64, kind: String, yes: Bool) throws {
        let node = try open()
        if kind == "code" {
            try node.answerSas(promptId: id, confirmed: yes)
        } else {
            try node.answerOffer(promptId: id, accept: yes)
        }
    }

    /// This device's first IPv4 address on a Wi-Fi or Ethernet interface
    /// (`en…`), for a sender on the LAN. Shown locally only; never logged.
    private static func wifiAddress() -> String {
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0, let first = list else { return "" }
        defer { freeifaddrs(list) }
        for entry in sequence(first: first, next: { $0.pointee.ifa_next }) {
            let interface = entry.pointee
            guard let address = interface.ifa_addr, address.pointee.sa_family == UInt8(AF_INET),
                  String(cString: interface.ifa_name).hasPrefix("en"),
                  interface.ifa_flags & UInt32(IFF_UP) != 0, interface.ifa_flags & UInt32(IFF_LOOPBACK) == 0
            else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(address, socklen_t(address.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                return String(cString: host)
            }
        }
        return ""
    }

    private static let empty: [String: Any] = [
        "platform": "apple", "address": "", "ready": false, "receiving": false, "port": 0, "everyoneUntil": 0.0,
        "promptId": "", "promptKind": "", "peer": "", "claims": "", "trusted": false, "code": "",
        "files": 0, "bytes": 0.0, "firstFile": "", "expiresAt": 0.0,
    ]

    /// A prompt as flat fields. Peer strings come from the core already
    /// stripped of control, bidirectional and invisible characters.
    private static func describe(_ prompt: Prompt) -> [String: Any] {
        switch prompt {
        case let .offer(id, _, peer, code, _, _, files, fileCount, totalBytes, expiresAtMs):
            return [
                "promptId": String(id), "promptKind": "offer",
                "peer": peer.alias ?? "", "claims": peer.claimedName, "trusted": peer.trusted,
                "code": code ?? "", "files": Int(fileCount), "bytes": Double(totalBytes),
                "firstFile": files.first?.name ?? "", "expiresAt": Double(expiresAtMs),
            ]
        case let .code(id, _, peer, code, _, expiresAtMs):
            return [
                "promptId": String(id), "promptKind": "code",
                "peer": peer.alias ?? "", "claims": peer.claimedName, "trusted": peer.trusted,
                "code": code, "expiresAt": Double(expiresAtMs),
            ]
        }
    }
}

/// Core events: the UI reads the state again.
private final class Events: EventListener, @unchecked Sendable {
    private unowned let core: Core
    init(core: Core) { self.core = core }
    func onEvents(events: [NodeEvent]) throws {
        core.changed?()
    }
}

final class DropumiModule: ExactModule {
    required init(context: ExactModuleContext) {
        super.init(context: context)
        let context = self.context
        Core.shared.changed = { context.changed("core") }
    }

    /// Fast reads (Exact allows 100 ms): the snapshot the core already holds.
    override func call(_ request: [String: Any]) throws -> [String: Any] {
        Core.shared.state()
    }

    override func later(_ request: [String: Any], reply: ExactReply) {
        let op = request["op"] as? String ?? ""
        let id = UInt64(request["id"] as? String ?? "") ?? 0
        let kind = request["kind"] as? String ?? ""
        let yes = request["yes"] as? Bool ?? false
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                switch op {
                case "identity":
                    let identity = try Core.shared.open().identity()
                    reply.send(["name": identity.name, "fingerprint": identity.fingerprintDisplay])
                    return
                case "start": try Core.shared.startReceiving()
                case "everyone": try Core.shared.everyone()
                // Only from a press in the UI (the Contract's actions).
                case "answer": try Core.shared.answer(id: id, kind: kind, yes: yes)
                default: reply.fail("Unknown request."); return
                }
                reply.send(["ok": true, "error": ""])
            } catch {
                // Local text only; nothing reaches the peer.
                reply.send(["ok": false, "error": "That did not work. Try again."])
            }
        }
    }
}

let exactModule: ExactModule.Type = DropumiModule.self
