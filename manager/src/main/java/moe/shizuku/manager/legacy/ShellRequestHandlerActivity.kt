package moe.shizuku.manager.legacy

import android.app.Activity
import android.os.Bundle
import moe.shizuku.manager.shell.ShellBinderRequestHandler

class ShellRequestHandlerActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {
            ShellBinderRequestHandler.handleRequest(this, intent)
        } finally {
            finish()
        }
    }
}
