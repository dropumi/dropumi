// SPDX-License-Identifier: MPL-2.0
//
// The result of a send, shown briefly at the bottom of every tab. Banners
// stay for warnings that need attention; a toast only reports.

import DropumiBindings
import Foundation

public struct Toast: Equatable, Identifiable, Sendable {
    public enum Style: Sendable { case success, failure }
    public enum Action: Equatable, Sendable { case openTransfers }

    public let id = UUID()
    public let style: Style
    public let title: String
    public let message: String
    public let action: Action?

    public init(style: Style, title: String, message: String, action: Action? = .openTransfers) {
        self.style = style
        self.title = title
        self.message = message
        self.action = action
    }

    public static func == (a: Toast, b: Toast) -> Bool { a.id == b.id }

    /// The toast for a finished send to `name`, or nil when this device
    /// cancelled it (the user already knows). `paired`: the send also paired
    /// the devices (pair and send).
    public static func forSend(_ result: TransferResult, to name: String, paired: Bool) -> Toast? {
        switch result.status {
        case .completed:
            let title = paired
                ? String(localized: "Paired and sent to “\(name)”")
                : String(localized: "Sent to “\(name)”")
            return Toast(style: .success, title: title,
                         message: String(AttributedString(
                            localized: "^[\(result.filesStored) file](inflect: true) sent and checked.").characters))
        case .completedWithFailures:
            let total = result.filesStored + result.filesFailed
            return Toast(style: .failure, title: String(localized: "Some files weren't sent"),
                         message: String(localized: "\(result.filesStored) of \(total) files arrived at “\(name)”."))
        case .rejected:
            return Toast(style: .failure, title: String(localized: "Declined by “\(name)”"),
                         message: String(localized: "Nothing was sent."))
        case .failed:
            return Toast(style: .failure, title: String(localized: "Not sent to “\(name)”"),
                         message: ErrorCatalog.text(for: result.error ?? .internal).message)
        case .cancelled:
            guard result.cancelledBy != .local else { return nil }
            return Toast(style: .failure, title: String(localized: "Cancelled by “\(name)”"),
                         message: String(localized: "The other device stopped the transfer."))
        }
    }
}
