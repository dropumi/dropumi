// SPDX-License-Identifier: MPL-2.0
//
// The Exact app's native module on Apple platforms (ADR-0017). It owns the
// Rust core (DropumiNode, from the generated DropumiBindings.swift that
// scripts/exact/build.sh stages beside this file). Gate E1: open the core and
// report this device's identity.

import Foundation

/// Gate E1 needs no events yet.
private final class IgnoredEvents: EventListener, @unchecked Sendable {
    func onEvents(events: [NodeEvent]) throws {}
}

/// The one core of the app, opened once, off the main thread.
private final class Core: @unchecked Sendable {
    static let shared = Core()
    private let lock = NSLock()
    private var node: DropumiNode?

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
        // The core creates the folder 0700. The identity never goes to a backup (ADR-0014).
        let made = try DropumiNode(
            config: NodeConfig(configDir: config.path, receiveDir: nil),
            listener: IgnoredEvents(), discovery: nil)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? config.setResourceValues(values)
        node = made
        return made
    }
}

final class DropumiModule: ExactModule {
    override func later(_ request: [String: Any], reply: ExactReply) {
        DispatchQueue.global(qos: .userInitiated).async {
            do {
                let identity = try Core.shared.open().identity()
                reply.send(["name": identity.name, "fingerprint": identity.fingerprintDisplay])
            } catch {
                reply.fail("The core did not open.")
            }
        }
    }
}

let exactModule: ExactModule.Type = DropumiModule.self
