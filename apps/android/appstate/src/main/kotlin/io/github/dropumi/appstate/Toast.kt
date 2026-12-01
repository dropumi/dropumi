// SPDX-License-Identifier: MPL-2.0
//
// The result of a send, as a short toast above the tab bar (apps spec 2,
// section B). Separate from Banner, which stays for warnings and notices.
// Only outgoing transfers get one; a send this user cancelled gets none.
// Every string is the app's own; the name is the one the user chose to
// send to (the record's target name), shown as literal text.

package io.github.dropumi.appstate

import io.github.dropumi.ffi.CancelledBy
import io.github.dropumi.ffi.ErrorCode
import io.github.dropumi.ffi.TransferResult
import io.github.dropumi.ffi.TransferStatus
import java.util.concurrent.atomic.AtomicLong

/** A send's result. Two toasts are equal only if they are the same toast. */
data class Toast(
    val style: Style,
    val title: String,
    val message: String,
    val action: Action? = null,
    val id: Long = nextId.incrementAndGet(),
) {
    enum class Style { SUCCESS, FAILURE }

    enum class Action {
        /** "View": dismisses the toast and selects the Transfers tab. */
        OPEN_TRANSFERS,

        /** "Pair again": the other device no longer trusts this one (AppModel.pairAgain()). */
        PAIR_AGAIN,
    }

    /** A toast with an action the user must choose stays until dismissed. */
    val staysUntilDismissed: Boolean get() = action == Action.PAIR_AGAIN

    companion object {
        private val nextId = AtomicLong()

        /** A paired device refused this one (`not_authorized`): it removed the pairing. */
        fun pairAgain(name: String): Toast = Toast(
            Style.FAILURE,
            "“$name” no longer trusts this device",
            "Pair again to send. You'll both compare a code.",
            Action.PAIR_AGAIN,
        )

        /**
         * The toast for an outgoing transfer to [name] that ended with
         * [result]; null for a send cancelled on this device. [paired]: a
         * `DevicePaired` for this send came first.
         */
        fun forSend(result: TransferResult, name: String, paired: Boolean): Toast? = when (result.status) {
            TransferStatus.COMPLETED -> Toast(
                Style.SUCCESS,
                if (paired) "Paired and sent to “$name”" else "Sent to “$name”",
                "${files(result.filesStored)} sent and checked.",
                Action.OPEN_TRANSFERS,
            )
            TransferStatus.COMPLETED_WITH_FAILURES -> Toast(
                Style.FAILURE,
                "Some files weren't sent",
                "${result.filesStored} of ${result.filesStored + result.filesFailed} files arrived at “$name”.",
                Action.OPEN_TRANSFERS,
            )
            TransferStatus.REJECTED -> Toast(
                Style.FAILURE,
                "Declined by “$name”",
                "Nothing was sent.",
                Action.OPEN_TRANSFERS,
            )
            TransferStatus.FAILED -> Toast(
                Style.FAILURE,
                "Not sent to “$name”",
                ErrorCatalog.text(result.error ?: ErrorCode.INTERNAL).message,
                Action.OPEN_TRANSFERS,
            )
            TransferStatus.CANCELLED -> if (result.cancelledBy == CancelledBy.LOCAL) {
                null
            } else {
                Toast(
                    Style.FAILURE,
                    "Cancelled by “$name”",
                    "The other device stopped the transfer.",
                    Action.OPEN_TRANSFERS,
                )
            }
        }

        private fun files(n: UInt): String = if (n == 1u) "1 file" else "$n files"
    }
}
