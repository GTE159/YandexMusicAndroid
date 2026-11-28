package com.flow.yandexmusic.data.auth

import android.os.Build
import com.flow.yandexmusic.data.local.SecureVault
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.domain.crypto.TokenExtractor
import com.flow.yandexmusic.domain.model.OfflineEntitlementSnapshot
import com.flow.yandexmusic.domain.model.YMAPIException
import com.flow.yandexmusic.domain.model.YMAccountStatus
import com.flow.yandexmusic.domain.model.YMJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates lifecycle callbacks across audio, rotor, likes, playlists, and offline services
 * cleanly without circular Hilt dependencies.
 */
interface SessionLifecycleListener {
    suspend fun onSessionAuthenticated(uid: String) {}
    suspend fun onSessionSignOut() {}
}

sealed interface SessionLifecycleEvent {
    val sequence: Long

    data class Authenticated(
        val uid: String,
        override val sequence: Long
    ) : SessionLifecycleEvent

    data class SignedOut(
        override val sequence: Long
    ) : SessionLifecycleEvent
}

fun interface CurrentUserIdProvider {
    fun currentUserId(): String?
}

@Singleton
class AuthService @Inject constructor(
    private val secureVault: SecureVault,
    private val networkClient: YMNetworkClient,
    private val deviceAuthClient: DeviceAuthClient,
    private val json: Json = YMJson
) : CurrentUserIdProvider {

    override fun currentUserId(): String? =
        currentUser.value?.userId ?: cachedEntitlement.value?.userId ?: secureVault.getUserId()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _sessionEvents = MutableSharedFlow<SessionLifecycleEvent>(
        replay = 1,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val sessionEvents: SharedFlow<SessionLifecycleEvent> = _sessionEvents.asSharedFlow()

    private val _isAuthenticated = MutableStateFlow(false)
    val isAuthenticated: StateFlow<Boolean> = _isAuthenticated.asStateFlow()

    private val _isAuthenticating = MutableStateFlow(false)
    val isAuthenticating: StateFlow<Boolean> = _isAuthenticating.asStateFlow()

    private val _currentUser = MutableStateFlow<YMAccountStatus?>(null)
    val currentUser: StateFlow<YMAccountStatus?> = _currentUser.asStateFlow()

    private val _cachedEntitlement = MutableStateFlow<OfflineEntitlementSnapshot?>(null)
    val cachedEntitlement: StateFlow<OfflineEntitlementSnapshot?> = _cachedEntitlement.asStateFlow()

    private val _deviceAuthState = MutableStateFlow<YMDeviceAuthState>(YMDeviceAuthState.Idle)
    val deviceAuthState: StateFlow<YMDeviceAuthState> = _deviceAuthState.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val sessionGeneration = AtomicLong(0L)
    private val sessionEventSeq = AtomicLong(0L)
    private val deviceAuthGeneration = AtomicLong(0L)
    @Volatile
    private var lastNotifiedUid: String? = null
    private var validationJob: Job? = null
    private var signOutJob: Job? = null
    private var deviceAuthJob: Job? = null

    val hasOfflinePlusEntitlement: Boolean
        get() {
            currentUser.value?.let { return it.hasActiveSubscription }
            val ent = cachedEntitlement.value
            return isAuthenticated.value && ent != null && ent.isValidAt()
        }

    init {
        restoreCachedSessionFromVault(validateOnline = true)
    }

    internal fun restoreCachedSessionFromVault(validateOnline: Boolean = true) {
        val savedToken = secureVault.getToken()
        if (!savedToken.isNullOrBlank()) {
            networkClient.setTokenImmediate(savedToken)
            _isAuthenticated.value = true
            val gen = sessionGeneration.get()
            val savedUid = secureVault.getUserId()
            val savedEnt = secureVault.getEntitlementJson()?.let { raw ->
                runCatching { json.decodeFromString<OfflineEntitlementSnapshot>(raw) }.getOrNull()
            }
            if (savedEnt != null && (savedUid == null || savedEnt.userId == savedUid)) {
                _cachedEntitlement.value = savedEnt
            }
            if (!savedUid.isNullOrBlank()) {
                notifyAuthenticated(savedUid)
            }
            if (validateOnline) {
                validationJob = scope.launch {
                    validateSavedSession(expectedGeneration = gen)
                }
            }
        }
    }

    fun deviceDisplayName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return if (model.isNotEmpty()) {
            "flow~ (${model.take(32)})"
        } else {
            "flow~ (Android)"
        }
    }

    fun startDeviceAuth(preferMinimalScope: Boolean = true) {
        deviceAuthJob?.cancel()
        deviceAuthJob = null
        val gen = deviceAuthGeneration.incrementAndGet()

        _errorMessage.value = null
        _deviceAuthState.value = YMDeviceAuthState.RequestingCode

        val deviceId = secureVault.getOrCreateDeviceId()
        val deviceName = deviceDisplayName()

        deviceAuthJob = scope.launch {
            val code = try {
                deviceAuthClient.requestDeviceCode(
                    deviceId = deviceId,
                    deviceName = deviceName,
                    preferMinimalScope = preferMinimalScope
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (deviceAuthGeneration.get() == gen) {
                    _deviceAuthState.value = YMDeviceAuthState.Failed(
                        t.message ?: "Не удалось получить код устройства"
                    )
                }
                return@launch
            }

            if (deviceAuthGeneration.get() != gen) return@launch
            val expiresAtMs = System.currentTimeMillis() + (code.sanitizedExpiresInSec * 1000L)
            _deviceAuthState.value = YMDeviceAuthState.AwaitingConfirmation(code, expiresAtMs)

            var pollIntervalMs = code.sanitizedIntervalSec * 1000L
            var consecutiveNetworkErrors = 0

            while (deviceAuthGeneration.get() == gen) {
                if (System.currentTimeMillis() >= expiresAtMs) {
                    _deviceAuthState.value = YMDeviceAuthState.Expired
                    return@launch
                }

                delay(pollIntervalMs)
                if (deviceAuthGeneration.get() != gen) return@launch

                try {
                    when (val result = deviceAuthClient.pollDeviceToken(code.deviceCode)) {
                        YMDevicePollResult.Pending -> {
                            consecutiveNetworkErrors = 0
                        }
                        YMDevicePollResult.SlowDown -> {
                            consecutiveNetworkErrors = 0
                            pollIntervalMs = (pollIntervalMs + 5_000L).coerceAtMost(20_000L)
                        }
                        YMDevicePollResult.Expired -> {
                            _deviceAuthState.value = YMDeviceAuthState.Expired
                            return@launch
                        }
                        YMDevicePollResult.Denied -> {
                            _deviceAuthState.value = YMDeviceAuthState.Failed(
                                YMDeviceAuthException.AccessDenied.message ?: "Доступ отклонён"
                            )
                            return@launch
                        }
                        is YMDevicePollResult.Authorized -> {
                            _deviceAuthState.value = YMDeviceAuthState.VerifyingToken
                            performValidateAndSaveToken(
                                token = result.token.accessToken,
                                cancelDeviceFlow = false
                            )
                            if (deviceAuthGeneration.get() == gen) {
                                if (_isAuthenticated.value) {
                                    _deviceAuthState.value = YMDeviceAuthState.Idle
                                } else {
                                    _deviceAuthState.value = YMDeviceAuthState.Failed(
                                        _errorMessage.value ?: "Не удалось проверить токен"
                                    )
                                }
                            }
                            return@launch
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: YMDeviceAuthException.NetworkError) {
                    consecutiveNetworkErrors++
                    if (consecutiveNetworkErrors > 3 && deviceAuthGeneration.get() == gen) {
                        _deviceAuthState.value = YMDeviceAuthState.Failed(e.message ?: "Ошибка сети")
                        return@launch
                    }
                } catch (t: Throwable) {
                    if (deviceAuthGeneration.get() == gen) {
                        _deviceAuthState.value = YMDeviceAuthState.Failed(t.message ?: "Ошибка входа")
                    }
                    return@launch
                }
            }
        }
    }

    fun cancelDeviceAuth() {
        deviceAuthGeneration.incrementAndGet()
        deviceAuthJob?.cancel()
        deviceAuthJob = null
        if (_deviceAuthState.value != YMDeviceAuthState.Idle) {
            _deviceAuthState.value = YMDeviceAuthState.Idle
        }
    }

    suspend fun submitManualToken(rawInput: String) {
        val cleanToken = TokenExtractor.extractToken(rawInput)
        if (cleanToken.length < 10) {
            _errorMessage.value =
                "Некорректный формат токена. Вставьте OAuth-токен (например, y0_AgAAA...) или ссылку с #access_token=..."
            return
        }
        cancelDeviceAuth()
        performValidateAndSaveToken(cleanToken, cancelDeviceFlow = false)
    }

    suspend fun validateAndSaveToken(token: String) {
        performValidateAndSaveToken(token, cancelDeviceFlow = true)
    }

    private suspend fun performValidateAndSaveToken(token: String, cancelDeviceFlow: Boolean) {
        if (cancelDeviceFlow) cancelDeviceAuth()
        validationJob?.cancel()
        validationJob = null
        signOutJob?.cancel()
        signOutJob = null

        val generation = sessionGeneration.incrementAndGet()
        _isAuthenticating.value = true
        _errorMessage.value = null

        networkClient.setToken(token)
        if (sessionGeneration.get() != generation) return

        try {
            val status = networkClient.getAccountStatus()
            if (sessionGeneration.get() != generation) return

            if (status.account?.registered == false ||
                (status.userId == null && status.account?.login == null)
            ) {
                throw YMAPIException.Unauthorized
            }

            secureVault.saveToken(token)
            val uid = status.userId
            if (!uid.isNullOrBlank()) {
                secureVault.saveUserId(uid)
                val snapshot = OfflineEntitlementSnapshot.fromStatus(status, uid)
                _cachedEntitlement.value = snapshot
                runCatching {
                    secureVault.saveEntitlementJson(json.encodeToString(OfflineEntitlementSnapshot.serializer(), snapshot))
                }
            }

            if (sessionGeneration.get() != generation) return
            _currentUser.value = status
            _isAuthenticated.value = true
            _isAuthenticating.value = false
            if (!uid.isNullOrBlank()) {
                notifyAuthenticated(uid)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (sessionGeneration.get() != generation) return
            val prevToken = secureVault.getToken()
            networkClient.setToken(prevToken)
            _isAuthenticating.value = false
            _errorMessage.value = "Ошибка проверки токена: ${t.message ?: t::class.java.simpleName}"
        }
    }

    suspend fun validateSavedSession() {
        validationJob?.cancel()
        val gen = sessionGeneration.incrementAndGet()
        validateSavedSession(gen)
    }

    private suspend fun validateSavedSession(expectedGeneration: Long) {
        val token = secureVault.getToken()
        if (token.isNullOrBlank()) {
            if (sessionGeneration.get() == expectedGeneration) {
                _isAuthenticated.value = false
            }
            return
        }

        networkClient.setToken(token)
        if (sessionGeneration.get() != expectedGeneration) return

        try {
            val status = networkClient.getAccountStatus()
            if (sessionGeneration.get() != expectedGeneration) return

            if (status.account?.registered == false ||
                (status.userId == null && status.account?.login == null)
            ) {
                signOut()
                return
            }

            _currentUser.value = status
            _isAuthenticated.value = true

            val uid = status.userId
            if (!uid.isNullOrBlank()) {
                secureVault.saveUserId(uid)
                val snapshot = OfflineEntitlementSnapshot.fromStatus(status, uid)
                _cachedEntitlement.value = snapshot
                runCatching {
                    secureVault.saveEntitlementJson(json.encodeToString(OfflineEntitlementSnapshot.serializer(), snapshot))
                }
                notifyAuthenticated(uid)
            }
        } catch (_: YMAPIException.Unauthorized) {
            if (sessionGeneration.get() == expectedGeneration) {
                signOut()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Keep authenticated state in offline mode until explicit 401
        }
    }

    fun signOut() {
        cancelDeviceAuth()
        val generation = sessionGeneration.incrementAndGet()
        lastNotifiedUid = null
        validationJob?.cancel()
        validationJob = null
        signOutJob?.cancel()

        secureVault.clearSessionSecrets()
        _cachedEntitlement.value = null
        _currentUser.value = null
        _errorMessage.value = null
        _isAuthenticated.value = false
        networkClient.setTokenImmediate(null)
        _sessionEvents.tryEmit(SessionLifecycleEvent.SignedOut(sessionEventSeq.incrementAndGet()))

        signOutJob = scope.launch {
            if (sessionGeneration.get() == generation) {
                networkClient.clearCache()
            }
        }
    }

    fun clearError() {
        _errorMessage.value = null
    }

    private fun notifyAuthenticated(uid: String) {
        val cleanUid = uid.trim()
        if (cleanUid.isEmpty() || lastNotifiedUid == cleanUid) return
        lastNotifiedUid = cleanUid
        _sessionEvents.tryEmit(SessionLifecycleEvent.Authenticated(cleanUid, sessionEventSeq.incrementAndGet()))
    }
}
