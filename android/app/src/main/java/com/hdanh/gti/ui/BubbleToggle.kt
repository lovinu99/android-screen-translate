package com.hdanh.gti.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import com.hdanh.gti.settings.AppSettings

/**
 * Central power button for the floating bubble / notification mode.
 *
 * Green with mode-aware label while the service is running, neutral otherwise.
 */
@Composable
fun BubbleToggle(
    enabled: Boolean,
    onToggle: () -> Unit,
    label: String = "",
    currentMode: String = AppSettings.MODE_BUBBLE,
    modifier: Modifier = Modifier
) {
    val color by animateColorAsState(
        targetValue = if (enabled) Color(0xFF16A36A) else Color(0xFF9CA3AF),
        label = "bubbleColor"
    )

    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        label = "bubbleScale"
    )

    val displayLabel = if (label.isNotBlank()) {
        label
    } else if (currentMode == AppSettings.MODE_NOTIFICATION) {
        if (enabled) "Active" else "Tap to start"
    } else {
        if (enabled) "Active" else "Tap to start"
    }

    val contentDesc = if (currentMode == AppSettings.MODE_NOTIFICATION) {
        if (enabled) "Stop notification mode" else "Start notification mode"
    } else {
        if (enabled) "Stop floating bubble" else "Start floating bubble"
    }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Surface(
            onClick = onToggle,
            modifier = Modifier
                .size(152.dp)
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                },
            shape = CircleShape,
            color = color,
            shadowElevation = 12.dp,
            border = BorderStroke(5.dp, Color.White),
            interactionSource = interaction
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Default.PowerSettingsNew,
                    contentDescription = contentDesc,
                    tint = Color.White,
                    modifier = Modifier.size(68.dp)
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = displayLabel,
            style = MaterialTheme.typography.titleMedium,
            color = if (enabled) Color(0xFF16A36A) else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}