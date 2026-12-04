// SPDX-License-Identifier: MPL-2.0
//
// The device name the app suggests (apps spec 2, section A): the name the
// OS gives this device, which the user confirms at onboarding or takes in
// Settings › This device with one tap. Never applied silently. The core
// sanitizes the name and cuts it to 64 bytes when it is saved.

package io.github.dropumi.appstate

object DeviceName {
    private val DEFAULT = Regex("^Dropumi-[0-9A-F]{4}$")

    /** Whether [name] is still the core's own default name (`Dropumi-XXXX`). */
    fun isDefault(name: String?): Boolean = name != null && DEFAULT.matches(name)

    /** The first candidate that is not blank, trimmed; null if there is none. */
    fun suggestion(vararg candidates: String?): String? =
        candidates.firstNotNullOfOrNull { it?.trim()?.takeIf(String::isNotEmpty) }
}
