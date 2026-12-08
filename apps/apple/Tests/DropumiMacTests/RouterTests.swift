// SPDX-License-Identifier: MPL-2.0
//
// Navigation changes that crashed SwiftUI on macOS 27.2
// (`NavigationColumnState.boundPathChange`, run 2026-10-30): a tab switch
// right after popping a stack, and a path change in the same update as a tab
// switch. The router never does either.

import Testing
@testable import Dropumi

@MainActor
@Suite struct RouterTests {
    @Test func aSendReturnsToTheStartAndStaysOnItsTab() {
        let router = Router()
        router.nearbyPath = [.send(preselected: nil), .connectByAddress]
        router.settingsPath = [.connectByAddress]
        router.returnAfterSend()
        #expect(router.tab == .nearby, "no tab switch right after popping the stack")
        #expect(router.nearbyPath.isEmpty)
        #expect(router.settingsPath.isEmpty)
    }

    @Test func openingSendFromAnotherTabWaitsForNearbyToAppear() {
        let router = Router()
        router.tab = .transfers
        router.openSend()
        #expect(router.tab == .nearby)
        #expect(router.nearbyPath.isEmpty, "not in the same update as the tab switch")
        router.tabAppeared(.settings)
        #expect(router.nearbyPath.isEmpty, "only Nearby's own appearance applies it")
        router.tabAppeared(.nearby)
        #expect(router.nearbyPath == [.send(preselected: nil)])
        router.tabAppeared(.nearby)
        #expect(router.nearbyPath == [.send(preselected: nil)], "applied once")
    }

    @Test func openingSendOnNearbyChangesThePathAtOnce() {
        let router = Router()
        router.openSend(preselected: "dropumi-00000001")
        #expect(router.nearbyPath == [.send(preselected: "dropumi-00000001")])
    }

    @Test func thisDeviceFromAnotherTabWaitsForSettingsToAppear() {
        let router = Router()
        router.openThisDevice()
        #expect(router.tab == .settings)
        #expect(router.settingsPath.isEmpty)
        router.tabAppeared(.settings)
        #expect(router.settingsPath == [.thisDevice])
    }

    @Test func pairingFromTransfersWaitsForSettingsToAppear() {
        let router = Router()
        router.tab = .transfers
        router.openPairing()
        #expect(router.tab == .settings)
        #expect(router.settingsPath.isEmpty)
        router.tabAppeared(.settings)
        #expect(router.settingsPath == [.pairing])
    }

    /// Regression (crash on macOS 27.2.1, 2026-12-04): Pair a device on
    /// Nearby with pairing left open in Settings must not change Settings'
    /// path while it is off screen.
    @Test func pairingFromNearbyLeavesSettingsPathAlone() {
        let router = Router()
        router.settingsPath = [.pairing]
        router.tab = .nearby
        router.openPairing()
        #expect(router.nearbyPath == [.pairing])
        #expect(router.settingsPath == [.pairing], "not changed while off screen")
    }

    /// A tab selected with screens on its path starts again from its root,
    /// with a new stack, so only one pairing screen is alive.
    @Test func selectingATabWithAStalePathGivesItAFreshStack() {
        let router = Router()
        router.settingsPath = [.pairing]
        router.tab = .nearby
        let before = router.stackID[.settings, default: 0]
        router.tab = .settings
        #expect(router.settingsPath.isEmpty)
        #expect(router.stackID[.settings, default: 0] == before + 1)
    }

    @Test func selectingATabWithNoScreensKeepsItsStack() {
        let router = Router()
        router.tab = .settings
        #expect(router.stackID[.settings] == nil)
    }
}
