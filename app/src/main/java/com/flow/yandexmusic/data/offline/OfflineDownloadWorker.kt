package com.flow.yandexmusic.data.offline

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.flow.yandexmusic.R
import com.flow.yandexmusic.data.local.SecureVault
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.domain.crypto.OfflineCrypto
import com.flow.yandexmusic.domain.model.OfflineLyricsEnvelope
import com.flow.yandexmusic.domain.model.OfflineTrackID
import com.flow.yandexmusic.domain.model.OfflineTrackRecord
import com.flow.yandexmusic.domain.model.TrackOfflinePhase
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.YMTrack
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

@HiltWorker
class OfflineDownloadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val networkClient: YMNetworkClient,
    private val okHttpClient: OkHttpClient,
    private val offlineStorageStore: OfflineStorageStore,
    private val offlineDownloadManager: OfflineDownloadManager,
    private val settingsDataStore: SettingsDataStore,
    private val secureVault: SecureVault,
    private val json: Json = YMJson
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val ownerUid = inputData.getString(KEY_OWNER_UID) ?: return Result.failure()
        val trackJson = inputData.getString(KEY_TRACK_JSON) ?: return Result.failure()
        val track = runCatching { json.decodeFromString(YMTrack.serializer(), trackJson) }.getOrNull()
            ?: return Result.failure()
        val cleanId = track.cleanTrackId

        runCatching { setForeground(createForegroundInfo(track.displayTitle, 0)) }
        offlineDownloadManager.updatePhase(cleanId, TrackOfflinePhase.Downloading(0.0))

        val tmpPlainFile = File(offlineStorageStore.tmpDir, "${cleanId}_${id}.part")
        return try {
            val settings = settingsDataStore.current()
            val resolved = networkClient.resolveAudioStream(
                trackId = track.id,
                preset = settings.offlineQualityPreset,
                codecPreference = settings.audioCodecPreference,
                forceRefresh = true
            )

            // 1. Download encrypted source audio to temp file with granular progress
            withContext(Dispatchers.IO) {
                val req = Request.Builder().url(resolved.url).get().build()
                okHttpClient.newCall(req).execute().use { resp ->
                    if (resp.code !in 200..299) {
                        throw IllegalStateException("HTTP ${resp.code} while downloading stream")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty stream body")
                    val contentLen = body.contentLength()
                    var downloaded = 0L
                    var lastReportedPct = -1

                    tmpPlainFile.outputStream().use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                if (isStopped) throw kotlinx.coroutines.CancellationException("Worker cancelled")
                                val read = input.read(buf)
                                if (read < 0) break
                                out.write(buf, 0, read)
                                downloaded += read
                                if (contentLen > 0L) {
                                    val fraction = (downloaded.toDouble() / contentLen.toDouble()).coerceIn(0.0, 1.0)
                                    val pct = (fraction * 100.0).toInt()
                                    if (pct != lastReportedPct && (pct - lastReportedPct >= 4 || pct == 100)) {
                                        lastReportedPct = pct
                                        offlineDownloadManager.updatePhase(
                                            cleanId,
                                            TrackOfflinePhase.Downloading(fraction)
                                        )
                                        setForeground(createForegroundInfo(track.displayTitle, pct))
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. Encrypt into .ymo container
            offlineDownloadManager.updatePhase(cleanId, TrackOfflinePhase.Encrypting)
            val ymoFile = offlineStorageStore.audioFileFor(cleanId)
            withContext(Dispatchers.IO) {
                tmpPlainFile.inputStream().use { input ->
                    OfflineCrypto.encryptToFile(
                        inputStream = input,
                        outputFile = ymoFile,
                        trackId = cleanId,
                        key = secureVault.getOrCreateOfflineAudioKey()
                    )
                }
            }

            // 3. Cache cover image (deduplicated)
            val coverUrl = track.coverUrl(YMCoverSize.ARTWORK)
            var coverHash: String? = null
            if (!coverUrl.isNullOrBlank()) {
                val coverBytes = withContext(Dispatchers.IO) {
                    runCatching {
                        okHttpClient.newCall(Request.Builder().url(coverUrl).get().build()).execute().use { r ->
                            if (r.isSuccessful) r.body?.bytes() else null
                        }
                    }.getOrNull()
                }
                if (coverBytes != null) {
                    coverHash = offlineStorageStore.saveCoverIfMissing(coverUrl, coverBytes)
                }
            }

            // 4. Cache synced LRC & plain lyrics encrypted if available
            val lrcText = runCatching { networkClient.fetchTrackLyricsRawLRC(cleanId) }.getOrNull()
            val plainText = runCatching {
                val l = networkClient.fetchTrackSupplement(cleanId).lyrics
                l?.fullLyrics?.takeIf { it.isNotBlank() } ?: l?.lyrics?.takeIf { it.isNotBlank() }
            }.getOrNull()
            if (!lrcText.isNullOrBlank() || !plainText.isNullOrBlank()) {
                offlineStorageStore.saveLyrics(
                    cleanTrackId = cleanId,
                    envelope = OfflineLyricsEnvelope(lrc = lrcText, plain = plainText)
                )
            }

            // 5. Commit to Room index and enforce quota
            val record = OfflineTrackRecord(
                id = cleanId,
                ownerUid = ownerUid,
                track = track,
                audioFileName = ymoFile.name,
                codec = resolved.downloadInfo.codec,
                bitrateInKbps = resolved.downloadInfo.bitrateInKbps,
                isLossless = resolved.downloadInfo.isLossless,
                fileSizeBytes = ymoFile.length(),
                coverHash = coverHash,
                hasSyncedLyrics = !lrcText.isNullOrBlank(),
                hasPlainLyrics = !plainText.isNullOrBlank(),
                downloadedAtEpochMs = System.currentTimeMillis()
            )
            offlineStorageStore.saveRecord(record)

            val limitBytes = settings.effectiveOfflineStorageLimitBytes(offlineStorageStore.availableDiskBytes())
            offlineStorageStore.evictOldestUntilUnderQuota(ownerUid, limitBytes)

            offlineDownloadManager.updatePhase(cleanId, TrackOfflinePhase.Downloaded)
            Result.success()
        } catch (e: kotlinx.coroutines.CancellationException) {
            offlineDownloadManager.updatePhase(cleanId, TrackOfflinePhase.NotDownloaded)
            Result.failure()
        } catch (t: Throwable) {
            offlineDownloadManager.updatePhase(
                cleanId,
                TrackOfflinePhase.Failed(t.message ?: "Ошибка загрузки")
            )
            Result.failure()
        } finally {
            runCatching { tmpPlainFile.delete() }
        }
    }

    private fun createForegroundInfo(trackTitle: String, progressPct: Int): ForegroundInfo {
        ensureNotificationChannel()
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Офлайн-загрузка flow~")
            .setContentText(trackTitle)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progressPct.coerceIn(0, 100), progressPct <= 0)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "Загрузки треков",
                        NotificationManager.IMPORTANCE_LOW
                    )
                )
            }
        }
    }

    companion object {
        const val KEY_OWNER_UID = "owner_uid"
        const val KEY_TRACK_JSON = "track_json"
        const val WORK_TAG_PREFIX = "flow_offline_"
        private const val CHANNEL_ID = "flow_downloads"
        private const val NOTIFICATION_ID = 44102
    }
}
