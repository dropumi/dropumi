// SPDX-License-Identifier: MPL-2.0
//
// The iPad and iPhone main menu (hardware keyboards, the iPadOS menu bar).
// UIKit's File menu has a document "Open…" with ⌘O. Dropumi has no documents
// to open, so its ⌘O command, Send Files…, takes that place here. It used to
// come from SwiftUI (DropumiCommands), which added a second ⌘O next to
// UIKit's: UIKit logged "Keyboard Shortcut (duplicate modifierFlags: command,
// input: O)" and ⌘O could run either command. The Mac keeps the SwiftUI command.

import UIKit

enum MainMenu {
    static let sendFilesTitle = "Send Files…"

    /// The menu that replaces UIKit's Open menu: Send Files… on ⌘O.
    static func sendFilesMenu(action: Selector) -> UIMenu {
        let command = UIKeyCommand(title: sendFilesTitle, action: action, input: "o", modifierFlags: .command)
        return UIMenu(title: "", identifier: .open, options: .displayInline, children: [command])
    }
}

/// Builds the main menu; everything else stays with SwiftUI.
final class MenuAppDelegate: UIResponder, UIApplicationDelegate {
    /// Set by the app once its router exists.
    var sendFiles: (() -> Void)?

    override func buildMenu(with builder: UIMenuBuilder) {
        super.buildMenu(with: builder)
        guard builder.system == .main else { return }
        builder.replace(menu: .open, with: MainMenu.sendFilesMenu(action: #selector(sendFilesCommand(_:))))
    }

    @objc func sendFilesCommand(_ sender: Any?) {
        sendFiles?()
    }
}
