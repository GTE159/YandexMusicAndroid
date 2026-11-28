package com.flow.yandexmusic.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.Eco
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.Nightlight
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Work
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flow.yandexmusic.domain.model.SavedWaveAnchorTrack
import com.flow.yandexmusic.domain.model.SavedWaveIcon
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.launch

fun SavedWaveIcon.toImageVector(): ImageVector = when (this) {
    SavedWaveIcon.BRIEFCASE -> Icons.Filled.Work
    SavedWaveIcon.HEADPHONES -> Icons.Filled.Headphones
    SavedWaveIcon.MOON -> Icons.Filled.Nightlight
    SavedWaveIcon.BOLT -> Icons.Filled.Bolt
    SavedWaveIcon.FLAME -> Icons.Filled.LocalFireDepartment
    SavedWaveIcon.LEAF -> Icons.Filled.Eco
    SavedWaveIcon.CAR -> Icons.Filled.DirectionsCar
    SavedWaveIcon.GAME_CONTROLLER -> Icons.Filled.SportsEsports
    SavedWaveIcon.SPARKLES -> Icons.Filled.Star
    SavedWaveIcon.HEART -> Icons.Filled.Favorite
    SavedWaveIcon.CUP -> Icons.Filled.LocalCafe
    SavedWaveIcon.WAVEFORM -> Icons.Filled.GraphicEq
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SaveWaveSheet(
    suggestedName: String,
    suggestedAnchors: List<SavedWaveAnchorTrack>,
    vibeTitle: String,
    onDismiss: () -> Unit,
    onSave: suspend (name: String, icon: SavedWaveIcon, anchors: List<SavedWaveAnchorTrack>) -> Result<*>
) {
    val palette = FlowTheme.palette
    val scope = rememberCoroutineScope()

    var name by remember(suggestedName) { mutableStateOf(suggestedName) }
    var selectedIcon by remember { mutableStateOf(SavedWaveIcon.WAVEFORM) }
    val selectedIds = remember(suggestedAnchors) {
        mutableStateListOf<String>().apply { addAll(suggestedAnchors.map { it.id }) }
    }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var isSaving by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        contentColor = palette.fg
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "Сохранить волну",
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold,
                color = palette.fg
            )
            Text(
                text = "Настрой: $vibeTitle · Якоря фиксируют текущий вкус без влияния последующих запусков.",
                fontSize = 12.5.sp,
                color = palette.fg60
            )

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Название волны") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = palette.accent,
                    unfocusedBorderColor = palette.border,
                    focusedTextColor = palette.fg,
                    unfocusedTextColor = palette.fg,
                    cursorColor = palette.accent,
                    focusedLabelColor = palette.accent,
                    unfocusedLabelColor = palette.fg60
                )
            )

            Text(
                text = "Иконка",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.fg80
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SavedWaveIcon.entries.forEach { icon ->
                    val active = icon == selectedIcon
                    Box(
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (active) palette.accent else palette.surfaceComponent)
                            .clickable { selectedIcon = icon },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = icon.toImageVector(),
                            contentDescription = null,
                            tint = if (active) palette.onAccent else palette.fg80,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            if (suggestedAnchors.isNotEmpty()) {
                Text(
                    text = "Якорные треки (${selectedIds.size}/${suggestedAnchors.size})",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.fg80
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    suggestedAnchors.forEach { anchor ->
                        val picked = selectedIds.contains(anchor.id)
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                                .background(if (picked) palette.accent.copy(alpha = 0.16f) else palette.surfaceComponent)
                                .border(
                                    1.dp,
                                    if (picked) palette.accent.copy(alpha = 0.6f) else palette.border,
                                    RoundedCornerShape(FlowDesignTokens.PillRadius)
                                )
                                .clickable {
                                    if (picked) selectedIds.remove(anchor.id) else selectedIds.add(anchor.id)
                                }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (picked) {
                                Icon(Icons.Filled.Check, null, tint = palette.accent, modifier = Modifier.size(13.dp))
                            }
                            Text(
                                text = "${anchor.artistName} — ${anchor.title}",
                                fontSize = 12.sp,
                                color = palette.fg,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            if (!errorMsg.isNullOrBlank()) {
                Text(text = errorMsg.orEmpty(), fontSize = 12.sp, color = FlowDesignTokens.HeartRed)
            }

            Spacer(modifier = Modifier.height(4.dp))

            Button(
                onClick = {
                    if (isSaving) return@Button
                    isSaving = true
                    val chosen = suggestedAnchors.filter { selectedIds.contains(it.id) }
                    scope.launch {
                        val res = onSave(name.ifBlank { "Моя волна" }, selectedIcon, chosen)
                        isSaving = false
                        if (res.isSuccess) {
                            onDismiss()
                        } else {
                            errorMsg = res.exceptionOrNull()?.message ?: "Не удалось сохранить волну"
                        }
                    }
                },
                enabled = name.isNotBlank() && !isSaving,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accent,
                    contentColor = palette.onAccent
                )
            ) {
                Text("Сохранить волну", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
