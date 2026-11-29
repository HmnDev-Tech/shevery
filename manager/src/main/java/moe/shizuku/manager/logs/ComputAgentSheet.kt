@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class
)

package moe.shizuku.manager.logs

import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import moe.shizuku.manager.comput.agent.AgentWorkspace

/**
 * Comput console entry point for the Shevery agent. The sheet is only a host:
 * the real loop and UI live in [AgentWorkspace], shared with the home Agent
 * screen, so both places run privileged ADB commands, connected apps and ADB
 * modules with the same unlimited-step behaviour.
 */
@Composable
fun ComputAgentSheet(
    onDismiss: () -> Unit,
    onConfigureProvider: () -> Unit = {},
    onCopy: (String) -> Unit = {},
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        AgentWorkspace(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.94f),
            showHeader = true,
            onClose = onDismiss,
            onConfigureProvider = onConfigureProvider,
            onCopy = onCopy,
        )
    }
}
