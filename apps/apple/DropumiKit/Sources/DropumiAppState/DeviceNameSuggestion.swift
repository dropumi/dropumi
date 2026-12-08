// SPDX-License-Identifier: MPL-2.0
//
// The name the operating system gives this device. Dropumi only suggests it
// (at onboarding, and in Settings › This device while the name is still the
// default); the user confirms it, because it is broadcast to nearby devices
// and may contain their name.

import Foundation
#if canImport(UIKit)
import UIKit
#endif

public enum DeviceNameSuggestion {
    /// Mac: the Computer Name. iPhone and iPad: the name iOS gives apps,
    /// which is the model ("iPhone", "iPad") unless Apple granted the
    /// user-assigned-name entitlement.
    @Sendable public static func system() -> String? {
        #if os(macOS)
        return Host.current().localizedName
        #elseif canImport(UIKit)
        return MainActor.assumeIsolated { UIDevice.current.name }
        #else
        return nil
        #endif
    }
}
