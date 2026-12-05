// SPDX-License-Identifier: MPL-2.0
//
// The Exact app's native module on Android (ADR-0017). It owns the Rust core
// (DropumiNode, from the generated bindings that scripts/exact/build.sh
// stages under io/github/dropumi/ffi). Gate E1: open the core and report this
// device's identity.

package exact.app

import android.content.Context
import dev.exact.canvas.ExactModule
import dev.exact.canvas.ExactReply
import io.github.dropumi.ffi.DropumiNode
import io.github.dropumi.ffi.EventListener
import io.github.dropumi.ffi.NodeConfig
import io.github.dropumi.ffi.NodeEvent
import java.io.File
import org.json.JSONObject

/** The one core of the app, opened once, off the main thread. */
private object Core {
    private var node: DropumiNode? = null

    @Synchronized
    fun open(app: Context): DropumiNode = node ?: DropumiNode(
        // noBackupFilesDir: the identity never goes to a backup (ADR-0014). The core creates it 0700.
        NodeConfig(File(app.noBackupFilesDir, "config").path, null),
        object : EventListener {
            override fun onEvents(events: List<NodeEvent>) {}
        },
        null,
    ).also { node = it }
}

class Module : ExactModule() {
    override fun later(request: JSONObject, reply: ExactReply) {
        val app = context.application
        Thread {
            try {
                val identity = Core.open(app).identity()
                reply.send(JSONObject().put("name", identity.name).put("fingerprint", identity.fingerprintDisplay))
            } catch (e: Exception) {
                reply.fail("The core did not open.")
            }
        }.start()
    }
}
