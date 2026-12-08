// SPDX-License-Identifier: MPL-2.0
//
// The R21 gate (ADR-0013 D5): advertising is allowed only on an (API level,
// Connectivity module version) pair that was observed to publish an SRV
// host label that is random per advertisement (discovery.md section 3).
// Keys are exact observed versions or ranges whose ends were both observed,
// never "this version or later": a module update can change the behaviour.
// Below API 33, NSD is the system's mdnsd and there is no module version.

package io.github.dropumi.core.discovery

class HostLabelGate(private val observed: List<Observed>) {
    /** An observed pair. [modules] is null below API 33 and required from 33. */
    data class Observed(val sdkInt: Int, val modules: LongRange?)

    /** Whether this device may advertise. An unreadable module version (null) keeps it closed from 33. */
    fun allows(sdkInt: Int, moduleVersion: Long?): Boolean = observed.any { entry ->
        entry.sdkInt == sdkInt && when {
            sdkInt < MODULE_SDK -> entry.modules == null
            else -> entry.modules != null && moduleVersion != null && moduleVersion in entry.modules
        }
    }

    companion object {
        /** The first API level whose NSD runs in the Connectivity module. */
        const val MODULE_SDK = 33

        /** The Connectivity (Tethering) module whose version the gate reads. */
        const val MODULE_PACKAGE = "com.google.android.tethering"

        /**
         * The pairs observed so far (spike S-AN2): two, from the same phone.
         *
         * - API 36, module 372038420 (one Android 16 phone, arm64-v8a,
         *   2026-10-30): two registrations from the app's adapter
         *   (`NsdInGuestTest`), watched from a Mac with `dns-sd -Z`, published
         *   the SRV host `Android_` plus 8 random-looking letters and digits,
         *   never the phone's device name. The label was the same for both
         *   registrations (stable at least within a boot), so it is a
         *   linkable identifier like the TXT `fp` hint, not the owner's name
         *   (R21).
         * - API 37, module 372038420 (the same phone after its update to
         *   Android 17, 2026-12-01): the same measurement, the same result
         *   (`Android_` plus 8 random-looking letters and digits, the same for
         *   both registrations, no part of the device name).
         *
         * Every other pair stays browse-only until observed.
         */
        val OBSERVED = HostLabelGate(
            listOf(
                Observed(36, 372_038_420L..372_038_420L),
                Observed(37, 372_038_420L..372_038_420L),
            ),
        )
    }
}
