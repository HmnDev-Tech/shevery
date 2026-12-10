package moe.shizuku.manager.module

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import moe.shizuku.manager.R

enum class ModuleTab { INSTALLED, CATALOG }

@Composable
fun ModuleTabsSwitcher(
    selectedTab: ModuleTab,
    selection: Float,
    onSelectInstalled: () -> Unit,
    onSelectCatalog: () -> Unit
) {
    Box(
        Modifier.clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(2.dp)
    ) {
        Box(
            Modifier.offset(x = 48.dp * selection.coerceIn(0f, 1f))
                .size(width = 48.dp, height = 48.dp)
                .background(MaterialTheme.colorScheme.secondaryContainer, CircleShape)
        )
        Row(Modifier.selectableGroup()) {
            ModuleTabSegment(
                selectedTab == ModuleTab.INSTALLED,
                Icons.Rounded.CheckCircle,
                stringResource(R.string.modules_tab_installed),
                onSelectInstalled
            )
            ModuleTabSegment(
                selectedTab == ModuleTab.CATALOG,
                Icons.Rounded.Apps,
                stringResource(R.string.modules_tab_catalog),
                onSelectCatalog
            )
        }
    }
}

@Composable
private fun ModuleTabSegment(
    selected: Boolean,
    icon: ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Box(
        Modifier.size(48.dp)
            .clip(CircleShape)
            .selectable(selected = selected, role = Role.Tab, onClick = { if (!selected) onClick() }),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            icon, label, Modifier.size(20.dp),
            tint = if (selected) MaterialTheme.colorScheme.onSecondaryContainer
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
