package com.flow.yandexmusic.data.auth

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Coordinates lifecycle callbacks across audio, rotor, likes, playlists, and offline services
 * downstream of [AuthService], breaking all Hilt/Dagger circular dependencies.
 */
@Singleton
class SessionCoordinator @Inject constructor(
    private val authService: AuthService,
    private val listeners: Set<@JvmSuppressWildcards SessionLifecycleListener>
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collectJob: Job? = null

    @Synchronized
    fun start() {
        if (collectJob != null) return
        collectJob = scope.launch {
            authService.sessionEvents.collect { event ->
                when (event) {
                    is SessionLifecycleEvent.Authenticated -> {
                        listeners.forEach { listener ->
                            try {
                                listener.onSessionAuthenticated(event.uid)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    is SessionLifecycleEvent.SignedOut -> {
                        listeners.forEach { listener ->
                            try {
                                listener.onSessionSignOut()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                            }
                        }
                    }
                }
            }
        }
    }
}
