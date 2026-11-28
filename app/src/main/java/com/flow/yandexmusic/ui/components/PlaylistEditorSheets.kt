package com.flow.yandexmusic.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMPlaylist
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistPickerSheet(
    playlists: List<YMPlaylist>,
    pendingTracks: List<YMTrack>,
    onDismiss: () -> Unit,
    onSelectPlaylist: (YMPlaylist) -> Unit,
    onRequestQuickCreate: () -> Unit
) {
    val palette = FlowTheme.palette
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        contentColor = palette.fg
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = if (pendingTracks.size == 1) {
                    "Добавить «${pendingTracks.first().displayTitle}» в плейлист"
                } else {
                    "Добавить треки (${pendingTracks.size}) в плейлист"
                },
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = palette.fg
            )

            OutlinedButton(
                onClick = onRequestQuickCreate,
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = palette.accent)
            ) {
                Icon(Icons.Filled.Add, null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.size(6.dp))
                Text("Создать новый плейлист и добавить", fontWeight = FontWeight.SemiBold)
            }

            HorizontalDivider(color = palette.border)

            if (playlists.isEmpty()) {
                Text(
                    text = "Плейлистов пока нет",
                    fontSize = 13.sp,
                    color = palette.fg60,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    items(playlists, key = { it.kind }) { playlist ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.surfaceComponent)
                                .clickable { onSelectPlaylist(playlist) }
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CoverImage(
                                coverUri = playlist.coverUri ?: playlist.ogImage,
                                size = YMCoverSize.SMALL,
                                cornerRadius = 9.dp,
                                modifier = Modifier.size(44.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = playlist.title,
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.fg,
                                    maxLines = 1
                                )
                                Text(
                                    text = "${playlist.trackCount ?: playlist.resolvedTracks.size} треков",
                                    fontSize = 12.sp,
                                    color = palette.fg60
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun PlaylistEditorDialog(
    initialTitle: String = "",
    initialDescription: String = "",
    initialIsPrivate: Boolean = false,
    isEditing: Boolean = false,
    pendingTracksCount: Int = 0,
    onDismiss: () -> Unit,
    onConfirm: (title: String, description: String, visibility: String) -> Unit
) {
    val palette = FlowTheme.palette
    var title by remember { mutableStateOf(initialTitle) }
    var description by remember { mutableStateOf(initialDescription) }
    var isPrivate by remember { mutableStateOf(initialIsPrivate) }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = palette.accent,
        unfocusedBorderColor = palette.border,
        focusedTextColor = palette.fg,
        unfocusedTextColor = palette.fg,
        cursorColor = palette.accent,
        focusedLabelColor = palette.accent,
        unfocusedLabelColor = palette.fg60
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        titleContentColor = palette.fg,
        textContentColor = palette.fg80,
        title = {
            Text(
                text = if (isEditing) "Редактировать плейлист" else "Новый плейлист",
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (pendingTracksCount > 0) {
                    Text(
                        text = "После создания добавится треков: $pendingTracksCount",
                        fontSize = 12.5.sp,
                        color = palette.accent
                    )
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Название") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Описание") },
                    maxLines = 3,
                    shape = RoundedCornerShape(12.dp),
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Приватный плейлист", fontSize = 14.sp, color = palette.fg)
                    Switch(
                        checked = isPrivate,
                        onCheckedChange = { isPrivate = it },
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = palette.accent,
                            checkedThumbColor = palette.onAccent
                        )
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleanTitle = title.trim()
                    if (cleanTitle.isNotEmpty()) {
                        onConfirm(
                            cleanTitle,
                            description.trim(),
                            if (isPrivate) "private" else "public"
                        )
                    }
                },
                enabled = title.isNotBlank(),
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accent,
                    contentColor = palette.onAccent
                )
            ) {
                Text(if (isEditing) "Сохранить" else "Создать")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Отмена", color = palette.fg60)
            }
        }
    )
}
