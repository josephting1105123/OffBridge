package com.EntropicSoftwareLab.ClipboardShare.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.EntropicSoftwareLab.ClipboardShare.R
import com.EntropicSoftwareLab.ClipboardShare.ui.theme.AppThemeTokens

object SendMode {
    const val LAN = "LAN"
    const val QR = "QR"
    const val NFC = "NFC"
}

@Composable
fun SendModeToggle(
    selected: String,
    onSelect: (String) -> Unit,
    nfcEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = AppThemeTokens.colors
    val dimens = AppThemeTokens.dimens
    val trackShape = RoundedCornerShape(dimens.radiusMd)
    val segmentShape = RoundedCornerShape(dimens.radiusSm)

    val segments = listOf(
        Triple(SendMode.LAN, R.string.send_mode_lan, true),
        Triple(SendMode.QR, R.string.send_mode_qr, true),
        Triple(SendMode.NFC, R.string.send_mode_nfc, nfcEnabled),
    )

    Row(
        modifier = modifier
            .height(40.dp)
            .clip(trackShape)
            .background(colors.card)
            .border(dimens.hairlineWidth, colors.divider, trackShape)
            .padding(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        segments.forEach { (mode, labelRes, enabled) ->
            val isSelected = selected == mode
            val bgColor by animateColorAsState(
                targetValue = if (isSelected) colors.green.copy(alpha = 0.15f) else Color.Transparent,
                animationSpec = tween(200),
                label = "sendModeBg",
            )
            val textColor by animateColorAsState(
                targetValue = if (isSelected) colors.greenText else colors.textSecondary,
                animationSpec = tween(200),
                label = "sendModeText",
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .alpha(if (enabled) 1f else 0.4f)
                    .clip(segmentShape)
                    .background(bgColor)
                    .then(
                        if (isSelected) Modifier.border(dimens.hairlineWidth, colors.green, segmentShape)
                        else Modifier
                    )
                    .semantics {
                        role = Role.Tab
                        this.selected = isSelected
                    }
                    .clickable(enabled = enabled) {
                        if (mode != selected) onSelect(mode)
                    }
                    .padding(horizontal = dimens.spaceMd),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(labelRes),
                    style = MaterialTheme.typography.labelLarge,
                    color = textColor,
                    maxLines = 1,
                )
            }
        }
    }
}
