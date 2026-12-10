package moe.shizuku.manager.ui.compose

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.IndicationNodeFactory
import androidx.compose.foundation.interaction.FocusInteraction
import androidx.compose.foundation.interaction.HoverInteraction
import androidx.compose.foundation.interaction.Interaction
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.invalidateDraw
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

internal data class TonalStateLayer(
    val color: Color,
    val reducedMotion: Boolean
) : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): Modifier.Node =
        StateLayerNode(interactionSource, color, reducedMotion)
}

private class StateLayerNode(
    private val source: InteractionSource,
    private val color: Color,
    private val reducedMotion: Boolean
) : Modifier.Node(), DrawModifierNode {
    private val active = mutableSetOf<Interaction>()
    private val opacity = Animatable(0f)

    override fun onAttach() {
        coroutineScope.launch {
            source.interactions.collectLatest { interaction ->
                when (interaction) {
                    is PressInteraction.Press, is FocusInteraction.Focus,
                    is HoverInteraction.Enter -> active.add(interaction)
                    is PressInteraction.Release -> active.remove(interaction.press)
                    is PressInteraction.Cancel -> active.remove(interaction.press)
                    is FocusInteraction.Unfocus -> active.remove(interaction.focus)
                    is HoverInteraction.Exit -> active.remove(interaction.enter)
                }
                val target = when {
                    active.any { it is FocusInteraction.Focus } -> 0.16f
                    active.any { it is PressInteraction.Press } -> 0.12f
                    active.any { it is HoverInteraction.Enter } -> 0.08f
                    else -> 0f
                }
                opacity.animateTo(
                    target,
                    if (reducedMotion) snap() else tween(if (target > opacity.value) 75 else 160)
                ) { invalidateDraw() }
            }
        }
    }

    override fun onDetach() {
        active.clear()
    }

    override fun ContentDrawScope.draw() {
        if (opacity.value > 0f) drawRect(color.copy(alpha = opacity.value))
        drawContent()
    }
}
