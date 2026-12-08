// SPDX-License-Identifier: MPL-2.0
//
// The Exact app's native module on Android (ADR-0017). It owns the Rust core
// (DropumiNode, from the generated bindings that scripts/exact/build.sh
// stages under io/github/dropumi/ffi).
//
// Gate E1: open the core and report this device's identity.
// Gate E2: receive, report a prompt, and answer it only when asked by a press
// in the UI (threat model G39: never answers by itself, never trusts a sender
// because it accepted, reports a prompt until the core closes it). While a
// prompt shows, the window drops touches that arrive through another app's
// window and, on Android 12 and later, hides other apps' overlays (R23).

package exact.app

import android.content.Context
import android.os.Build
import dev.exact.canvas.ExactApp
import dev.exact.canvas.ExactHatches
import dev.exact.canvas.ExactModule
import dev.exact.canvas.ExactReply
import io.github.dropumi.ffi.AcceptMode
import io.github.dropumi.ffi.DropumiNode
import io.github.dropumi.ffi.EventListener
import io.github.dropumi.ffi.NodeConfig
import io.github.dropumi.ffi.NodeEvent
import io.github.dropumi.ffi.Prompt
import io.github.dropumi.ffi.ReceiveOptions
import io.github.dropumi.ffi.ReceivePolicy
import java.io.File
import org.json.JSONObject

/** The one core of the app, opened once, off the main thread. */
private object Core {
    private var node: DropumiNode? = null

    /** Called on any thread when the core reports events. */
    @Volatile var changed: (() -> Unit)? = null

    @Synchronized
    fun open(app: Context): DropumiNode = node ?: run {
        val received = File(app.filesDir, "Received").apply { mkdirs() }
        DropumiNode(
            // noBackupFilesDir: the identity never goes to a backup (ADR-0014). The core creates it 0700.
            NodeConfig(File(app.noBackupFilesDir, "config").path, received.path),
            object : EventListener {
                override fun onEvents(events: List<NodeEvent>) {
                    changed?.invoke()
                }
            },
            null,
        ).also { node = it }
    }

    @Synchronized
    fun opened(): DropumiNode? = node

    /** Receiving with Dropumi's defaults: paired devices only, always asking. */
    fun startReceiving(app: Context) {
        val node = open(app)
        if (node.snapshot().receiver != null) return
        node.startReceiving(ReceiveOptions(ReceivePolicy.TrustedOnly, AcceptMode.PROMPT, null, false, false))
    }

    /** Everyone may send for 10 minutes, always with a prompt and a code (G4). */
    fun everyone(app: Context) {
        open(app).setReceivePolicy(ReceivePolicy.Everyone(10u), AcceptMode.PROMPT)
    }

    fun state(): JSONObject {
        val out = empty()
        val node = opened() ?: return out
        val snapshot = node.snapshot()
        out.put("ready", true)
        snapshot.receiver?.let {
            out.put("receiving", true).put("port", it.port.toInt())
                .put("everyoneUntil", it.everyoneUntil?.toDouble() ?: 0.0)
        }
        when (val prompt = snapshot.prompts.firstOrNull()) {
            is Prompt.Offer -> out.put("promptId", prompt.id.toString()).put("promptKind", "offer")
                .put("peer", prompt.peer.alias ?: "").put("claims", prompt.peer.claimedName)
                .put("trusted", prompt.peer.trusted).put("code", prompt.code ?: "")
                .put("files", prompt.fileCount.toInt()).put("bytes", prompt.totalBytes.toDouble())
                .put("firstFile", prompt.files.firstOrNull()?.name ?: "")
                .put("expiresAt", prompt.expiresAtMs.toDouble())
            is Prompt.Code -> out.put("promptId", prompt.id.toString()).put("promptKind", "code")
                .put("peer", prompt.peer.alias ?: "").put("claims", prompt.peer.claimedName)
                .put("trusted", prompt.peer.trusted).put("code", prompt.code)
                .put("expiresAt", prompt.expiresAtMs.toDouble())
            null -> {}
        }
        return out
    }

    fun answer(app: Context, id: ULong, kind: String, yes: Boolean) {
        val node = open(app)
        if (kind == "code") node.answerSas(id, yes) else node.answerOffer(id, yes)
    }

    private fun empty() = JSONObject()
        .put("platform", "android").put("address", "").put("ready", false).put("receiving", false).put("port", 0).put("everyoneUntil", 0.0)
        .put("promptId", "").put("promptKind", "").put("peer", "").put("claims", "").put("trusted", false)
        .put("code", "").put("files", 0).put("bytes", 0.0).put("firstFile", "").put("expiresAt", 0.0)
}

class Module : ExactModule() {
    init {
        val context = this.context
        Core.changed = { context.changed("core") }
    }

    /** Fast reads (Exact allows 100 ms): the snapshot the core already holds. */
    override fun call(request: JSONObject): JSONObject = Core.state()

    override fun later(request: JSONObject, reply: ExactReply) {
        val app = context.application
        val op = request.optString("op")
        val id = request.optString("id").toULongOrNull() ?: 0uL
        val kind = request.optString("kind")
        val yes = request.optBoolean("yes")
        Thread {
            try {
                when (op) {
                    "identity" -> {
                        val identity = Core.open(app).identity()
                        reply.send(JSONObject().put("name", identity.name).put("fingerprint", identity.fingerprintDisplay))
                        return@Thread
                    }
                    "start" -> Core.startReceiving(app)
                    "everyone" -> Core.everyone(app)
                    // Only from a press in the UI (the Contract's actions).
                    "answer" -> Core.answer(app, id, kind, yes)
                    else -> {
                        reply.fail("Unknown request.")
                        return@Thread
                    }
                }
                reply.send(JSONObject().put("ok", true).put("error", ""))
            } catch (e: Exception) {
                // Local text only; nothing reaches the peer.
                reply.send(JSONObject().put("ok", false).put("error", "That did not work. Try again."))
            }
        }.start()
    }
}

/**
 * While a prompt shows (the root's `data-prompt` is set), touches that arrive
 * through another app's window are dropped, and on Android 12 and later other
 * apps' overlay windows are hidden (R23).
 */
class Hatches : ExactHatches() {
    override fun app(app: ExactApp) {
        val window = activity?.window ?: return
        val prompting = !app.data["prompt"].isNullOrEmpty()
        window.decorView.filterTouchesWhenObscured = prompting
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(prompting)
    }
}
