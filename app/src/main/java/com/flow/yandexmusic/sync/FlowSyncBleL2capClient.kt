package com.flow.yandexmusic.sync

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * On-demand Android BLE L2CAP CoC (Credit-based Connection) client for high-speed asset transfer.
 * Uses `createInsecureL2capChannel(psm)` (API 29+) with application-layer AES-256-GCM E2EE
 * (`FlowSyncL2capCrypto`), auto-closes after 15 seconds of inactivity, and closes immediately
 * on Handoff or LAN upgrade.
 */
class FlowSyncBleL2capClient(
    private val hasConnectPermission: () -> Boolean
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private var activeSocket: BluetoothSocket? = null
    private var outputStream: OutputStream? = null
    private var l2capCrypto: FlowSyncL2capCrypto? = null
    private var readJob: Job? = null
    private var idleJob: Job? = null

    val isConnected: Boolean
        get() = activeSocket?.isConnected == true && l2capCrypto != null

    @SuppressLint("MissingPermission")
    suspend fun ensureConnected(
        device: BluetoothDevice,
        psm: Int,
        sharedSecret: String,
        gattNonce: String,
        localDeviceId: String,
        onAssetReceived: (L2capAssetMeta, ByteArray) -> Unit,
        onAssetError: (requestId: String, reason: String) -> Unit
    ): Boolean = mutex.withLock {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@withLock false
        if (!hasConnectPermission() || psm <= 0) return@withLock false

        if (activeSocket?.isConnected == true && l2capCrypto != null) {
            resetIdleTimerLocked()
            return@withLock true
        }

        closeLocked("RECONNECT")

        val socket = withContext(Dispatchers.IO) {
            runCatching { device.createInsecureL2capChannel(psm) }.getOrNull()
        } ?: return@withLock false

        val connected = withContext(Dispatchers.IO) {
            withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
                runCatching {
                    socket.connect()
                    true
                }.getOrDefault(false)
            } ?: false
        }

        if (!connected) {
            runCatching { socket.close() }
            return@withLock false
        }

        val crypto = runCatching {
            FlowSyncL2capCrypto(sharedSecretBase64 = sharedSecret, challengeNonce = gattNonce, isServer = false)
        }.getOrNull()
        if (crypto == null) {
            runCatching { socket.close() }
            return@withLock false
        }

        val out = runCatching { socket.outputStream }.getOrNull()
        val input = runCatching { socket.inputStream }.getOrNull()
        if (out == null || input == null) {
            runCatching { socket.close() }
            return@withLock false
        }

        val helloSent = withContext(Dispatchers.IO) {
            runCatching {
                val helloFrame = FlowSyncL2capFraming.encodeHello(
                    FlowSyncL2capHelloPayload(deviceId = localDeviceId, nonce = gattNonce),
                    crypto
                )
                out.write(helloFrame)
                out.flush()
                true
            }.getOrDefault(false)
        }

        if (!helloSent) {
            runCatching { socket.close() }
            return@withLock false
        }

        activeSocket = socket
        outputStream = out
        l2capCrypto = crypto
        startReadLoopLocked(socket, input, crypto, onAssetReceived, onAssetError)
        resetIdleTimerLocked()
        true
    }

    suspend fun sendAsset(meta: L2capAssetMeta, rawBytes: ByteArray): Boolean = mutex.withLock {
        val sock = activeSocket
        val out = outputStream
        val crypto = l2capCrypto
        if (sock == null || !sock.isConnected || out == null || crypto == null) {
            return@withLock false
        }
        val frame = runCatching {
            FlowSyncL2capFraming.encodeAssetData(meta, rawBytes, crypto)
        }.getOrNull() ?: return@withLock false

        val ok = withContext(Dispatchers.IO) {
            runCatching {
                out.write(frame)
                out.flush()
                true
            }.getOrDefault(false)
        }
        if (ok) {
            resetIdleTimerLocked()
        } else {
            closeLocked("WRITE_FAILED")
        }
        ok
    }

    fun close(reason: String = "CLOSED") {
        scope.launch {
            mutex.withLock {
                closeLocked(reason)
            }
        }
    }

    private fun startReadLoopLocked(
        socket: BluetoothSocket,
        input: InputStream,
        crypto: FlowSyncL2capCrypto,
        onAssetReceived: (L2capAssetMeta, ByteArray) -> Unit,
        onAssetError: (requestId: String, reason: String) -> Unit
    ) {
        readJob?.cancel()
        readJob = scope.launch(Dispatchers.IO) {
            val dis = DataInputStream(input)
            val header = ByteArray(FlowSyncL2capFraming.HEADER_LENGTH)
            try {
                while (isActive && socket.isConnected) {
                    dis.readFully(header)
                    if (header[0] != FlowSyncL2capFraming.MAGIC_BYTE) break
                    val frameType = header[1].toInt() and 0xFF
                    val flags = header[2].toInt() and 0xFF
                    val bodyLen = ((header[4].toInt() and 0xFF) shl 24) or
                        ((header[5].toInt() and 0xFF) shl 16) or
                        ((header[6].toInt() and 0xFF) shl 8) or
                        (header[7].toInt() and 0xFF)
                    if (bodyLen < 0 || bodyLen > FlowSyncL2capFraming.MAX_ENCRYPTED_BODY_BYTES) break

                    val body = ByteArray(bodyLen)
                    dis.readFully(body)
                    resetIdleTimerAsync()

                    when (val decoded = FlowSyncL2capFraming.decodeFrame(frameType, flags, body, crypto)) {
                        is FlowSyncL2capDecodedFrame.AssetData -> onAssetReceived(decoded.meta, decoded.data)
                        is FlowSyncL2capDecodedFrame.AssetError -> onAssetError(decoded.payload.requestId, decoded.payload.reason)
                        is FlowSyncL2capDecodedFrame.Close -> break
                        is FlowSyncL2capDecodedFrame.Hello -> Unit
                    }
                }
            } catch (_: Throwable) {
                // Socket closed or EOF
            } finally {
                mutex.withLock {
                    if (activeSocket === socket) {
                        closeLocked("READ_LOOP_ENDED")
                    }
                }
            }
        }
    }

    private fun resetIdleTimerAsync() {
        scope.launch {
            mutex.withLock {
                if (activeSocket?.isConnected == true) {
                    resetIdleTimerLocked()
                }
            }
        }
    }

    private fun resetIdleTimerLocked() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            mutex.withLock {
                closeLocked("IDLE_TIMEOUT")
            }
        }
    }

    private fun closeLocked(reason: String) {
        idleJob?.cancel()
        idleJob = null
        readJob?.cancel()
        readJob = null
        l2capCrypto = null
        runCatching { outputStream?.close() }
        outputStream = null
        runCatching { activeSocket?.close() }
        activeSocket = null
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 2_500L
        private const val IDLE_TIMEOUT_MS = 15_000L
    }
}
