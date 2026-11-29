package moe.shizuku.manager.home

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import moe.shizuku.manager.MainActivity
import moe.shizuku.manager.app.AppActivity
import moe.shizuku.manager.comput.agent.AgentWorkspace
import moe.shizuku.manager.ui.compose.ShizukuExpressiveTheme

/**
 * Full-screen home for the Shevery agent. The old Q&A/diagnostics card is
 * gone: this hosts the same autonomous workspace as the Comput agent sheet,
 * with privileged ADB execution, connected apps and ADB modules.
 */
class HomeAgentActivity : AppActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ShizukuExpressiveTheme {
                Surface(Modifier.fillMaxSize()) {
                    AgentWorkspace(
                        modifier = Modifier.fillMaxSize().safeDrawingPadding(),
                        showHeader = true,
                        onClose = { finish() },
                        onConfigureProvider = {
                            startActivity(
                                Intent(this@HomeAgentActivity, MainActivity::class.java)
                                    .putExtra(EXTRA_OPEN_AI_SETTINGS, true)
                                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            )
                            finish()
                        },
                    )
                }
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_AI_SETTINGS = "open_ai_settings"

        // Kept for the existing HomeActivity result handler.
        const val EXTRA_DESTINATION = "agent_destination"
        const val DESTINATION_MODULES = "modules"
        const val DESTINATION_CONSOLE = "console"
    }
}
