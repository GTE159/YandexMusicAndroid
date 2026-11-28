package com.flow.yandexmusic.ui.auth

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.flow.yandexmusic.R
import com.flow.yandexmusic.data.auth.AuthService
import com.flow.yandexmusic.data.auth.YMDeviceAuthState
import com.flow.yandexmusic.domain.crypto.TokenExtractor
import com.flow.yandexmusic.ui.components.FlowAmbientGlow
import com.flow.yandexmusic.ui.components.flowSafeTopPadding
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject

private enum class LoginMethod(val title: String) {
    DEVICE_CODE("Устройство"),
    BROWSER("Яндекс ID"),
    MANUAL("Токен")
}

@HiltViewModel
class AuthViewModel @Inject constructor(
    val authService: AuthService
) : ViewModel() {
    val deviceAuthState = authService.deviceAuthState
    val isAuthenticating = authService.isAuthenticating
    val errorMessage = authService.errorMessage

    fun startDeviceAuth(preferMinimalScope: Boolean = true) {
        authService.startDeviceAuth(preferMinimalScope)
    }

    fun cancelDeviceAuth() {
        authService.cancelDeviceAuth()
    }

    fun submitManualToken(rawInput: String) {
        viewModelScope.launch {
            authService.submitManualToken(rawInput)
        }
    }

    fun clearError() {
        authService.clearError()
    }
}

@Composable
fun AuthScreen(
    viewModel: AuthViewModel = hiltViewModel()
) {
    val palette = FlowTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val deviceState by viewModel.deviceAuthState.collectAsStateWithLifecycle()
    val isAuthenticating by viewModel.isAuthenticating.collectAsStateWithLifecycle()
    val errorMessage by viewModel.errorMessage.collectAsStateWithLifecycle()

    var selectedMethod by remember { mutableStateOf(LoginMethod.DEVICE_CODE) }
    var manualInput by remember { mutableStateOf("") }
    var didCopyCode by remember { mutableStateOf(false) }
    var showRawVerificationUrl by remember { mutableStateOf(false) }

    LaunchedEffect(selectedMethod) {
        if (selectedMethod == LoginMethod.DEVICE_CODE) {
            if (deviceState is YMDeviceAuthState.Idle && !isAuthenticating) {
                viewModel.startDeviceAuth()
            }
        } else {
            viewModel.cancelDeviceAuth()
            didCopyCode = false
            showRawVerificationUrl = false
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.cancelDeviceAuth()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .imePadding()
    ) {
        // Subtle ambient atmospheric background behind hero (bleeds edge-to-edge behind cutout & status bar)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(360.dp)
        ) {
            FlowAmbientGlow(
                primaryColor = palette.accent,
                secondaryColor = Color(0xFFFF7D29),
                isActive = true
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .flowSafeTopPadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(14.dp))

            Image(
                painter = painterResource(id = R.drawable.ic_flow_logo),
                contentDescription = "flow~",
                modifier = Modifier
                    .size(82.dp)
                    .shadow(
                        elevation = 16.dp,
                        shape = RoundedCornerShape(22.dp),
                        ambientColor = palette.accent.copy(alpha = 0.4f),
                        spotColor = palette.accent.copy(alpha = 0.4f)
                    )
                    .clip(RoundedCornerShape(22.dp))
            )

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = "flow~",
                fontSize = 32.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-0.8).sp,
                color = palette.fg
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Нативный клиент Яндекс Музыки",
                fontSize = 14.5.sp,
                color = palette.fg60,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(26.dp))

            if (!errorMessage.isNullOrBlank() && selectedMethod != LoginMethod.DEVICE_CODE) {
                ErrorCard(
                    message = errorMessage.orEmpty(),
                    onDismiss = viewModel::clearError
                )
                Spacer(modifier = Modifier.height(14.dp))
            }

            Column(
                modifier = Modifier
                    .widthIn(max = 460.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(palette.surface.copy(alpha = 0.94f))
                    .border(0.75.dp, palette.borderHover.copy(alpha = 0.5f), RoundedCornerShape(22.dp))
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                MethodSegmentedSwitcher(
                    selected = selectedMethod,
                    onSelect = { selectedMethod = it }
                )

                HorizontalDivider(color = palette.border)

                when (selectedMethod) {
                    LoginMethod.DEVICE_CODE -> {
                        DeviceCodeTab(
                            state = deviceState,
                            didCopyCode = didCopyCode,
                            showVerificationLink = showRawVerificationUrl,
                            onCopyCode = { code ->
                                copyToClipboard(context, "Код flow~", code)
                                didCopyCode = true
                                scope.launch {
                                    delay(3000)
                                    didCopyCode = false
                                }
                            },
                            onOpenVerificationUrl = { url ->
                                openCustomTab(context, url)
                            },
                            onToggleVerificationLink = {
                                showRawVerificationUrl = !showRawVerificationUrl
                            },
                            onStartOrRefresh = {
                                viewModel.startDeviceAuth()
                            }
                        )
                    }

                    LoginMethod.BROWSER -> {
                        BrowserOAuthTab(
                            tokenInput = manualInput,
                            onTokenInputChange = { manualInput = it },
                            onOpenBrowserAuth = {
                                openCustomTab(
                                    context,
                                    TokenExtractor.oauthAuthorizeUrl(minimalScope = true, forceConfirm = true)
                                )
                            },
                            onPasteClipboard = {
                                readClipboardText(context)?.let { manualInput = it }
                            },
                            onSubmit = {
                                viewModel.submitManualToken(manualInput)
                            },
                            isBusy = isAuthenticating
                        )
                    }

                    LoginMethod.MANUAL -> {
                        ManualTokenTab(
                            tokenInput = manualInput,
                            onTokenInputChange = { manualInput = it },
                            onPasteClipboard = {
                                readClipboardText(context)?.let { manualInput = it }
                            },
                            onSubmit = {
                                viewModel.submitManualToken(manualInput)
                            },
                            isBusy = isAuthenticating
                        )
                    }
                }
            }

            if (isAuthenticating) {
                Spacer(modifier = Modifier.height(18.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = palette.accent
                    )
                    Text(
                        text = "Проверка сессии через api.music.yandex.net…",
                        fontSize = 12.5.sp,
                        color = palette.fg60
                    )
                }
            }
        }
    }
}

@Composable
private fun MethodSegmentedSwitcher(
    selected: LoginMethod,
    onSelect: (LoginMethod) -> Unit
) {
    val palette = FlowTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
            .background(palette.surfaceComponent)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        LoginMethod.entries.forEach { method ->
            val isSelected = method == selected
            val icon = when (method) {
                LoginMethod.DEVICE_CODE -> Icons.Filled.Smartphone
                LoginMethod.BROWSER -> Icons.Filled.Language
                LoginMethod.MANUAL -> Icons.Filled.Key
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                    .background(if (isSelected) palette.surfaceHigh else Color.Transparent)
                    .clickable { onSelect(method) }
                    .padding(vertical = 9.dp, horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = if (isSelected) palette.accent else palette.fg60
                )
                Spacer(modifier = Modifier.width(5.dp))
                Text(
                    text = method.title,
                    fontSize = 12.sp,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (isSelected) palette.fg else palette.fg60,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun DeviceCodeTab(
    state: YMDeviceAuthState,
    didCopyCode: Boolean,
    showVerificationLink: Boolean,
    onCopyCode: (String) -> Unit,
    onOpenVerificationUrl: (String) -> Unit,
    onToggleVerificationLink: () -> Unit,
    onStartOrRefresh: () -> Unit
) {
    val palette = FlowTheme.palette
    when (state) {
        YMDeviceAuthState.Idle -> {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    text = "Безопасный вход через OAuth Device Flow без передачи пароля приложению.",
                    fontSize = 13.5.sp,
                    color = palette.fg60,
                    textAlign = TextAlign.Center
                )
                PrimaryActionButton(
                    text = "Получить код устройства",
                    onClick = onStartOrRefresh
                )
            }
        }

        YMDeviceAuthState.RequestingCode -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = palette.accent
                )
                Text(
                    text = "Запрашиваем код устройства в Яндекс ID…",
                    fontSize = 13.sp,
                    color = palette.fg80
                )
            }
        }

        is YMDeviceAuthState.AwaitingConfirmation -> {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                StepHint(
                    step = "1",
                    text = "Нажмите кнопку ниже — код скопируется, и откроется страница Яндекс ID."
                )
                StepHint(
                    step = "2",
                    text = "Вставьте код и подтвердите устройство flow~."
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(palette.surfaceComponent)
                        .border(
                            1.dp,
                            if (didCopyCode) palette.accent.copy(alpha = 0.6f) else palette.border,
                            RoundedCornerShape(14.dp)
                        )
                        .clickable { onCopyCode(state.code.userCode) }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = state.code.userCode,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 26.sp,
                        letterSpacing = 4.sp,
                        color = palette.fg,
                        maxLines = 1
                    )
                    if (didCopyCode) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(20.dp))
                                .background(palette.accent.copy(alpha = 0.16f))
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                Icons.Filled.Check,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = palette.accent
                            )
                            Text(
                                text = "Скопировано",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.accent
                            )
                        }
                    } else {
                        Icon(
                            Icons.Filled.ContentCopy,
                            contentDescription = "Скопировать код",
                            tint = palette.fg60,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                PrimaryActionButton(
                    text = "Скопировать и открыть ${shortHost(state.code.verificationUrl)}",
                    icon = Icons.AutoMirrored.Filled.OpenInNew,
                    onClick = {
                        onCopyCode(state.code.userCode)
                        onOpenVerificationUrl(state.code.verificationUrl)
                    }
                )

                var remainingSec by remember(state.expiresAtEpochMs) {
                    mutableLongStateOf(
                        ((state.expiresAtEpochMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                    )
                }
                LaunchedEffect(state.expiresAtEpochMs) {
                    while (true) {
                        val rem = ((state.expiresAtEpochMs - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                        remainingSec = rem
                        if (rem <= 0L) break
                        delay(1000L)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val m = remainingSec / 60
                    val s = remainingSec % 60
                    Text(
                        text = String.format(java.util.Locale.US, "Ожидаем подтверждение · %02d:%02d", m, s),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = palette.fg60
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = onToggleVerificationLink) {
                            Icon(
                                Icons.Filled.QrCode2,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = palette.fg60
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Ссылка", fontSize = 12.sp, color = palette.fg60)
                        }
                        TextButton(onClick = onStartOrRefresh) {
                            Icon(
                                Icons.Filled.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                                tint = palette.fg60
                            )
                        }
                    }
                }

                AnimatedVisibility(visible = showVerificationLink) {
                    Text(
                        text = state.code.verificationUrl,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = palette.fg40
                    )
                }
            }
        }

        YMDeviceAuthState.VerifyingToken -> {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = palette.accent
                )
                Text(
                    text = "Устройство подтверждено, проверяем аккаунт…",
                    fontSize = 13.sp,
                    color = palette.fg80
                )
            }
        }

        YMDeviceAuthState.Expired -> {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Срок действия кода истёк.",
                    fontSize = 13.sp,
                    color = palette.fg80
                )
                PrimaryActionButton(
                    text = "Запросить новый код",
                    icon = Icons.Filled.Refresh,
                    onClick = onStartOrRefresh
                )
            }
        }

        is YMDeviceAuthState.Failed -> {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ErrorCard(message = state.message, onDismiss = null)
                PrimaryActionButton(
                    text = "Повторить попытку",
                    icon = Icons.Filled.Refresh,
                    onClick = onStartOrRefresh
                )
            }
        }
    }
}

@Composable
private fun BrowserOAuthTab(
    tokenInput: String,
    onTokenInputChange: (String) -> Unit,
    onOpenBrowserAuth: () -> Unit,
    onPasteClipboard: () -> Unit,
    onSubmit: () -> Unit,
    isBusy: Boolean
) {
    val palette = FlowTheme.palette
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "Откройте страницу Яндекс ID, войдите и скопируйте ссылку из адресной строки после редиректа (содержит #access_token=...).",
            fontSize = 12.5.sp,
            color = palette.fg60
        )

        PrimaryActionButton(
            text = "Открыть Яндекс ID в браузере",
            icon = Icons.AutoMirrored.Filled.OpenInNew,
            onClick = onOpenBrowserAuth
        )

        HorizontalDivider(color = palette.border)

        TokenInputRow(
            value = tokenInput,
            onValueChange = onTokenInputChange,
            onPasteClipboard = onPasteClipboard,
            onSubmit = onSubmit,
            isBusy = isBusy
        )
    }
}

@Composable
private fun ManualTokenTab(
    tokenInput: String,
    onTokenInputChange: (String) -> Unit,
    onPasteClipboard: () -> Unit,
    onSubmit: () -> Unit,
    isBusy: Boolean
) {
    val palette = FlowTheme.palette
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "Вставьте OAuth-токен (y0_...) или полную URL-строку с параметром access_token.",
            fontSize = 12.5.sp,
            color = palette.fg60
        )
        TokenInputRow(
            value = tokenInput,
            onValueChange = onTokenInputChange,
            onPasteClipboard = onPasteClipboard,
            onSubmit = onSubmit,
            isBusy = isBusy
        )
    }
}

@Composable
private fun TokenInputRow(
    value: String,
    onValueChange: (String) -> Unit,
    onPasteClipboard: () -> Unit,
    onSubmit: () -> Unit,
    isBusy: Boolean
) {
    val palette = FlowTheme.palette
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            label = { Text("OAuth-токен или URL") },
            placeholder = { Text("y0_AgAAA... или https://...#access_token=...") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onSubmit() }),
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

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = onPasteClipboard,
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = palette.fg80)
            ) {
                Icon(Icons.Filled.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Вставить", fontSize = 13.sp)
            }

            Button(
                onClick = onSubmit,
                enabled = value.isNotBlank() && !isBusy,
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accent,
                    contentColor = palette.onAccent
                )
            ) {
                Text("Войти", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun PrimaryActionButton(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onClick: () -> Unit
) {
    val palette = FlowTheme.palette
    Button(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp),
        shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
        colors = ButtonDefaults.buttonColors(
            containerColor = palette.accent,
            contentColor = palette.onAccent
        )
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(17.dp))
            Spacer(modifier = Modifier.width(8.dp))
        }
        Text(text = text, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1)
    }
}

@Composable
private fun StepHint(step: String, text: String) {
    val palette = FlowTheme.palette
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(palette.accent.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = step,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = palette.accent
            )
        }
        Text(
            text = text,
            fontSize = 12.5.sp,
            color = palette.fg80,
            lineHeight = 17.sp
        )
    }
}

@Composable
private fun ErrorCard(
    message: String,
    onDismiss: (() -> Unit)?
) {
    val palette = FlowTheme.palette
    Row(
        modifier = Modifier
            .widthIn(max = 460.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(FlowDesignTokens.HeartRed.copy(alpha = 0.14f))
            .border(1.dp, FlowDesignTokens.HeartRed.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            Icons.Filled.WarningAmber,
            contentDescription = null,
            tint = FlowDesignTokens.HeartRed,
            modifier = Modifier.size(18.dp)
        )
        Text(
            text = message,
            fontSize = 12.5.sp,
            color = palette.fg,
            modifier = Modifier.weight(1f)
        )
        if (onDismiss != null) {
            TextButton(onClick = onDismiss) {
                Text("ОК", color = FlowDesignTokens.HeartRed, fontSize = 12.sp)
            }
        }
    }
}

private fun shortHost(url: String): String =
    runCatching { Uri.parse(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: "yandex.ru"

private fun copyToClipboard(context: Context, label: String, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    manager.setPrimaryClip(ClipData.newPlainText(label, text))
}

private fun readClipboardText(context: Context): String? {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
    val clip = manager.primaryClip ?: return null
    if (clip.itemCount <= 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()
}

private fun openCustomTab(context: Context, url: String) {
    val uri = Uri.parse(url)
    runCatching {
        val intent = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .build()
        intent.launchUrl(context, uri)
    }.onFailure {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri))
        }
    }
}
