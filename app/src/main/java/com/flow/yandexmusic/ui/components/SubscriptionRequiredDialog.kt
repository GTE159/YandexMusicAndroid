package com.flow.yandexmusic.ui.components

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontWeight
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme

@Composable
fun SubscriptionRequiredDialog(
    onDismiss: () -> Unit
) {
    val palette = FlowTheme.palette
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        icon = {
            Icon(
                imageVector = Icons.Filled.WorkspacePremium,
                contentDescription = null,
                tint = palette.accent
            )
        },
        title = {
            Text(
                text = "Нужна подписка Яндекс Плюс",
                color = palette.fg,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Text(
                text = "Воспроизведение полных треков, Моей волны и офлайн-загрузка в Яндекс Музыке доступны только для аккаунтов с активной подпиской Плюс.",
                color = palette.fg80
            )
        },
        confirmButton = {
            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accent,
                    contentColor = palette.onAccent
                )
            ) {
                Text("Понятно")
            }
        }
    )
}
