// SPDX-License-Identifier: MPL-2.0

import Testing
import UIKit
@testable import Dropumi

@MainActor
struct MainMenuTests {
    /// Regression: UIKit's "Open…" and Dropumi's Send Files… both used ⌘O
    /// (UIKit logged a duplicate shortcut in CI, run 47029540528). Send Files…
    /// now replaces the Open menu, so it is the only ⌘O command.
    @Test func sendFilesReplacesTheOpenMenuOnCommandO() throws {
        let menu = MainMenu.sendFilesMenu(action: #selector(MenuAppDelegate.sendFilesCommand(_:)))
        #expect(menu.identifier == .open)
        let commands = menu.children.compactMap { $0 as? UIKeyCommand }
        #expect(commands.count == 1)
        let command = try #require(commands.first)
        #expect(command.title == "Send Files…")
        #expect(command.input == "o")
        #expect(command.modifierFlags == .command)
    }

    @Test func commandOOpensSendFiles() {
        let delegate = MenuAppDelegate()
        var opened = 0
        delegate.sendFiles = { opened += 1 }
        #expect(delegate.canPerformAction(#selector(MenuAppDelegate.sendFilesCommand(_:)), withSender: nil))
        delegate.sendFilesCommand(nil)
        #expect(opened == 1)
    }
}
