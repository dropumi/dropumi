// SPDX-License-Identifier: MPL-2.0
//
// The name Android gives this device, for the model to suggest (apps spec
// 2, section A): the user's device name in Settings, else the model name.
// Read once when the model is built, off the main thread. It is only a
// suggestion: the user confirms it at onboarding, or takes it in Settings ›
// This device with one tap; nothing is renamed by itself. Never logged.

package io.github.dropumi

import android.content.ContentResolver
import android.content.Context
import android.os.Build
import android.provider.Settings
import io.github.dropumi.appstate.DeviceName

object AndroidDeviceName {
    /** The trimmed name, or null if Android gives none that is not blank. */
    fun read(context: Context): String? {
        val resolver = context.contentResolver
        return DeviceName.suggestion(
            global(resolver, "device_name"),
            // The same key as above today (Settings.Global.DEVICE_NAME, API 25+); kept as the spec's second source.
            global(resolver, Settings.Global.DEVICE_NAME),
            Build.MODEL,
        )
    }

    private fun global(resolver: ContentResolver, key: String): String? = try {
        Settings.Global.getString(resolver, key)
    } catch (_: SecurityException) {
        null
    }
}
