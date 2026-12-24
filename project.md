# flow~ (`FlowAndroid`) — Архитектура, модули и реализации

> **Назначение документа:** единая актуальная карта проекта для разработчика и ИИ-ассистентов. Описывает общую архитектуру, ключевые инженерные идеи, конкретные реализации каждого модуля, контракты между ними, персистентное состояние и известные системные ограничения.
>
> **Как обновлять:** при изменении реализации любой фичи (например, логики аудиодвижка, DSP, офлайн-кэширования, UI-компонентов или протокола FlowSync) обновляйте соответствующий раздел и фиксируйте изменение в разделе **[9. Журнал изменений реализаций](#9-журнал-изменений-реализаций)** — это позволит любой новой сессии с нейросетью сразу видеть, *что именно* и *почему* сейчас работает так, а не иначе.

---

## 1. Обзор проекта и технологический стек

- **Название приложения:** `flow~` (пакет и `applicationId`: `com.flow.yandexmusic`, единственный Gradle-модуль `:app`).
- **Назначение:** нативный Android-клиент Яндекс Музыки — функциональный порт macOS-клиента `flow~` (`YandexMusicMac`) с двусторонней синхронизацией и Handoff (`FlowSync v1/v2/v2.1`).
- **Версия (текущая в сборке):** `2.1` (`versionCode = 4` в `app/build.gradle.kts`).
- **Платформа:** Android `8.0+` (`minSdk = 26`), `compileSdk = 35`, `targetSdk = 35`, JVM target `17`.
- **Язык и стек (`gradle/libs.versions.toml`):**
  - **Язык и асинхронность:** **Kotlin `2.1.21`**, `kotlinx.coroutines` `1.10.2`, `kotlinx.serialization-json` `1.8.1`.
  - **Сборка и DI:** AGP `8.13.2`, **KSP** `2.1.21-2.0.2`, **Hilt** `2.57.2` (`androidx.hilt` `1.2.0` для Navigation Compose и WorkManager).
  - **UI:** **Jetpack Compose** (BOM `2025.09.00`, Material 3, Material Icons Extended), **Navigation Compose** `2.9.5` (type-safe `@Serializable` маршруты), **Coil 3** `3.2.0` (`coil-compose` + `coil-network-okhttp`), AndroidX Browser `1.8.0` (Custom Tabs).
  - **Аудио:** **AndroidX Media3** `1.8.0` (`media3-exoplayer`, `media3-session`, `media3-datasource-okhttp`, `media3-common`), собственный `AudioProcessor` (`TenBandEqAudioProcessor`), `AudioManager` / `AudioMixerAttributes` (API 34+ Bit-Perfect USB DAC).
  - **Сеть:** **OkHttp `4.12.0`** + **Retrofit `2.12.0`** (`retrofit2-kotlinx-serialization-converter`), `NsdManager` (`_flowsync._tcp.`), Android BLE GATT + L2CAP CoC.
  - **Хранение и фон:** **Room `2.7.2`** (KSP, экспорт схем в `app/schemas/`), **Preferences DataStore `1.1.7`**, **Android Keystore** (`SecureVault` без устаревшего `EncryptedSharedPreferences`), **WorkManager `2.10.5`**.
- **Тестирование:**
  - Unit-тесты: **JUnit 4** (`4.13.2`), `kotlinx-coroutines-test`, `okhttp-mockwebserver` (`app/src/test/`, **21** тестовый файл, **93** `@Test`).
  - Instrumentation-тесты: `androidx.test.ext:junit`, `PlaybackSmokeInstrumentationTest` (`app/src/androidTest/`).

### Ключевые инженерные цели
1. **Отзывчивый UI без лишних рекомпозиций Compose:**
   - Частые обновления таймлайна (раз в `250 мс`) изолированы в `PlaybackProgressTracker` и читаются только листовыми компонентами (`PlaybackSeekSection`, `MiniPlayerProgressHairline`, `LyricsTab`).
   - Статусы ИИ-кредитов (`TrackAIMetadataStore.statusFlow`) и фазы офлайн-загрузки (`OfflineDownloadManager.phaseFlow`) вынесены в отдельные `StateFlow` на каждый трек (`TrackAIBadgeChip`, `TrackOfflineBadgeLeaf`), чтобы соседние строки `LazyColumn` не перерисовывались.
   - Усечение `YMTrack.albums` до 1-го альбома с `artists = null` при JSON-десериализации (`YMTrackSerializer`), плейсхолдеры и сжатие памяти в `LikesRepository` (`compressMemory()`).
2. **Надёжное фоновое воспроизведение и устойчивость к Doze:**
   - `FlowPlaybackService` (`MediaSessionService`) с синхронным fallback-уведомлением (отдельный ID `47820` только для холодного старта при `mediaItemCount == 0`), `WAKE_MODE_NETWORK`, `PARTIAL_WAKE_LOCK` на время переходов/загрузки волны и единым постоянным `FlowUnifiedSessionPlayer` для сохранения кнопок Next/Prev в системном плеере.
   - Предзагрузка следующего трека за `max(crossfade + 4, 14)` с (`prepareNextItem` + `promotePreparedNext`), чтобы переключение треков при выключенном экране не требовало сетевого round-trip в Doze.
3. **Аудиофильский тракт на Android без системных костылей:**
   - Собственный 10-полосный RBJ Biquad IIR `TenBandEqAudioProcessor` (без `android.media.audiofx.Equalizer`), dual-ExoPlayer equal-power кроссфейд и аппаратный Bit-Perfect USB DAC на Android 14+ (API 34+) с авто-байпасом EQ.
4. **Бесшовный кроссплатформенный Handoff (`FlowSync v1/v2/v2.1`):**
   - Единый протокол с `YandexMusicMac`: автопереключение **Wi-Fi LAN ↔ BLE GATT**, передача обложек и текстов по **BLE L2CAP CoC** (`0xF3`), 2-фазный транзакционный handoff с Wake-on-LAN, умное переключение Bluetooth-наушников и общий пул аудиоустройств.

---

## 2. Структура репозитория и карта модулей

```text
FlowAndroid/
├── gradle/libs.versions.toml           # Каталог версий зависимостей и плагинов
├── settings.gradle.kts / build.gradle.kts
├── docs/
│   ├── FLOW_SYNC_PROTOCOL.md           # Спецификация протокола FlowSync v1/v1.1 (общая с macOS)
│   └── FLOW_SYNC_ANDROID_PLAN.md       # План портирования и фазы FlowSync на Android
└── app/
    ├── build.gradle.kts                # Конфиг модуля :app (minSdk 26, targetSdk 35, KSP, Hilt, Room)
    ├── schemas/.../FlowDatabase/1.json # Схема Room DB v1
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml     # Разрешения (BT/BLE, Wi-Fi multicast, FGS mediaPlayback/dataSync, PhoneState)
        │   ├── res/xml/network_security_config.xml # Разрешение cleartext для локального ws://<mac-ip>:<port>
        │   └── java/com/flow/yandexmusic/
        │       ├── FlowApplication.kt  # @HiltAndroidApp, WorkManager HiltWorkerFactory, Coil SingletonImageLoader, SessionCoordinator
        │       ├── MainActivity.kt     # Edge-to-edge, runtime-разрешения, аппаратные кнопки громкости для remote-режима
        │       ├── audio/              # ExoPlayer crossfade, MediaSessionService, FlowUnifiedSessionPlayer, 10-band DSP, USB DAC, .ymo DataSource
        │       ├── data/               # Auth, Local (Room/DataStore/SecureVault), Network (OkHttp/Retrofit), Offline (WorkManager), Repositories, Rotor
        │       ├── di/                 # 7 Hilt-модулей (Audio, Auth, Network, Repository, Rotor, Storage, Sync)
        │       ├── domain/             # Модели данных + криптография (OfflineCrypto, YMAudioURLSigner, TokenExtractor)
        │       ├── sync/               # FlowSync v1/v2/v2.1: Coordinator, HybridTransport, LAN WS, BLE GATT, L2CAP CoC, mDNS, BT Handoff, WoL
        │       └── ui/                 # Темы, NavGraph, экраны каталога/библиотеки/волны/настроек, FullPlayer, Equalizer, FlowSync UI
        ├── debug/java/.../DebugSmokeEntryPoint.kt
        ├── androidTest/java/.../PlaybackSmokeInstrumentationTest.kt
        └── test/java/.../              # 21 unit-тест сьют (93 @Test)
```

---

## 3. Точка входа, жизненный цикл, DI и навигация

**Файлы:** `FlowApplication.kt`, `MainActivity.kt`, `AndroidManifest.xml`, `di/*.kt`, `data/auth/SessionCoordinator.kt`, `ui/navigation/FlowNavGraph.kt`

- **`FlowApplication` (`@HiltAndroidApp`, `Configuration.Provider`):**
  - Настраивает `WorkManager` через `HiltWorkerFactory` (стандартный `WorkManagerInitializer` отключён в `AndroidManifest.xml`).
  - Инициализирует `SingletonImageLoader` из `FlowImagePipeline`.
  - Запускает `SessionCoordinator.start()` — шину жизненного цикла сессии, которая разрывает циклические зависимости Hilt.
- **Развязка DI (`SessionCoordinator` + делегаты):**
  - `AuthService` публикует `SharedFlow<SessionLifecycleEvent>` (`Authenticated(uid)` / `SignedOut`).
  - `SessionCoordinator` собирает `Set<SessionLifecycleListener>` через Hilt `@IntoSet` (туда входят `PlaybackController`, `LikesRepository`, `PlaylistsRepository`, `OfflineDownloadManager`, `SavedWavePresetStore`, `WaveSessionController`, `FlowSyncCoordinator`) и доставляет им события без циклических ссылок на `AuthService`.
  - Обратная связь в `PlaybackController` идёт через три лёгких интерфейса в `PlaybackDelegates.kt`: `PlaybackWaveDelegate` (`WaveSessionController`), `PlaybackLibraryDelegate` (`OfflineDownloadManager`) и `PlaybackRemoteDelegate` (`FlowSyncCoordinator`).
- **`MainActivity` (`ComponentActivity`, `@AndroidEntryPoint`):**
  - При старте запрашивает `POST_NOTIFICATIONS` (API 33+) и `BLUETOOTH_CONNECT`/`BLUETOOTH_SCAN` (API 31+); слушает `bluetoothHandoffManager.enableBluetoothRequests` для показа системного `ACTION_REQUEST_ENABLE`.
  - Следит за `flowSyncCoordinator.activeOwnerId` и `playbackController.sessionPlatformToken`: когда Android управляет Mac (`isRemoteControlled == true`), вызывает `setMediaController(PlatformMediaController(...))`, благодаря чему аппаратные кнопки громкости телефона управляют громкостью Mac (если на Mac не зафиксирован Bit-Perfect 0 дБ), а при срабатывании до пробуждения системной сессии падает на прямой шаг `±0.05f` в `onKeyDown`.
  - В `onResume()` вызывает `flowSyncCoordinator.onAppForegrounded()` для мгновенного probe/переподключения к Mac.
  - Пробрасывает `LocalFlowImageLoader`, `LocalFlowImagePipeline`, `LocalOfflineStorageStore` через `CompositionLocalProvider` и переключает `AuthScreen()` ↔ `FlowMainShell()` по `AuthService.isAuthenticated`.
- **Навигация (`FlowMainShell` в `ui/navigation/FlowNavGraph.kt`):**
  - Type-safe `NavHost` (Kotlin Serialization routes): `WaveRoute` (стартовый), `SearchRoute`, `FavoritesRoute`, `PlaylistsRoute`, `SettingsRoute`, а также дочерние маршруты `PlaylistDetailRoute(uid, kind)`, `ArtistRoute(artistId)`, `ArtistTracksRoute(artistId, artistName)`, `AlbumRoute(albumId)`, `ChartRoute`, `OfflineDownloadsRoute`, `FlowSyncRoute`.
  - Нижняя плавающая панель (`FlowBottomBar`): `MiniPlayerBar` (появляется анимированно при `currentTrack != null`) + плавающая капсула на 5 табов (`Волна`, `Поиск`, `Любимое`, `Медиа`, `Настройки`) с `saveState = true` / `restoreState = true`.
  - `FullPlayerSheet` рендерится как полноэкранный `AnimatedVisibility` overlay поверх `Scaffold` (с перехватом `BackHandler` и свайпом вниз для сворачивания) с общими модалками в `FlowShellSheetsAndDialogs` (`FlowSyncDeviceSwitcherSheet`, `EqualizerSheet`, `SaveWaveSheet`, `PlaylistPickerSheet`, `PlaylistEditorDialog`, `SubscriptionRequiredDialog`).

---

## 4. Ключевые сквозные архитектурные решения (UI и производительность)

1. **Изоляция рекомпозиций в Compose:**
   - **`PlaybackProgressTracker`:** хранит `StateFlow<PlaybackProgressState>` (`currentTimeSec`, `durationSec`, `bufferedSec`) и флаг `isScrubbing`. Читается исключительно внутри `PlaybackSeekSection`, `MiniPlayerProgressHairline` и `LyricsTab`.
   - **Листовые индикаторы в строках (`TrackRow.kt`):** `TrackAIBadgeChip` и `TrackOfflineBadgeLeaf` подписываются на персональные `StateFlow` по `cleanTrackId`; `TrackAIBadgeChip` задерживает запрос на `180 мс` и отменяет `NORMAL`-префетч в `DisposableEffect.onDispose` при быстром скролле.
   - **Стабильные ключи списков:** `buildStableTrackKeys(tracks)` формирует ключи `track.id` / `"${track.id}#$occurrence"` независимо от индекса, предотвращая скачки состояния при вставке/удалении треков.
2. **Адаптивные атмосферные цвета (`CoverColorExtractor.kt`):**
   - `rememberCoverAccentColor(coverUri, offlineTrackId, fallback)` загружает уменьшенную `48×48` обложку (сначала локальный файл офлайна, иначе `YMCoverSize.SMALL`), выделяет насыщенный доминантный цвет (`extractDominantColor`, клампинг HSV saturation `[0.22, 0.82]` и value `[0.28, 0.78]`), кэширует в LRU `CoverColorCache` (до `120` записей) и плавно анимирует переход (`550 мс`).
   - Используется в `MiniPlayerBar`, `FullPlayerSheet`, `MyWaveScreen`, `ArtistScreen`, `AlbumScreen`, `PlaylistDetailScreen`.
3. **Энергоэффективные фоновые анимации (`FlowAmbientGlow` в `FlowUiComponents.kt`):**
   - Использует `drawWithCache`, чтобы радиальные градиенты аллоцировались только при смене размеров/цветов, и останавливает `rememberInfiniteTransition`, когда `Lifecycle.State` ниже `RESUMED` (в фоне/при свёрнутом приложении GPU не тратится).
4. **Пайплайн изображений с FlowSync-фоллбэком (`FlowImagePipeline.kt` & `CoverImage.kt`):**
   - Общий `Coil 3 ImageLoader` поверх `OkHttpClient`: настраиваемый `MemoryCache` (`16 / 32 / 48 / 64` МБ, по умолчанию `32` МБ) и `DiskCache` (`40` МБ в `cacheDir/ym_coil_images`).
   - При изменении `imageMemoryCacheMB` в настройках пересобирает `ImageLoader`.
   - Каскад источников в `CoverImage`: локальная офлайн-обложка -> локальный кэш пира (`peerCoverFileResolver`, активен только на `BLE`) -> CDN URL с `PeerCoverFallbackInterceptor` (при ошибке CDN на `BLE` сначала проверяет кэш пира, иначе запрашивает обложку у Mac через FlowSync — на `LAN` до `600px` без агрессивного сжатия, на `BLE` сжатую до `320px` через L2CAP CoC / `192px` через GATT).
5. **5 тем оформления (`FlowTheme.kt`):**
   - `YMAppTheme`: `SYSTEM`, `DARK` («Графитовая» `#101115`, акцент `#F5C430`), `MIDNIGHT` («Полночь» `#0E131F`, `#F5C642`), `LIGHT` («Светлая» `#F5F4F0`, `#D47B00`), `LATTE` («Тёплый песок» `#EFE9DE`, `#BE6416`).
   - `FlowDesignTokens.AccentFill` (`#F5C428`), `HeartRed` (`#FF4D5A`). `MainActivity` синхронизирует `SystemBarStyle` (прозрачные edge-to-edge статус- и навигационная панели) под `resolvedPalette.isLight`.

---

## 5. Детальное описание модулей

### 5.1 `audio` (`app/src/main/java/com/flow/yandexmusic/audio/`)

| Файл | Ключевые типы | Ответственность |
| :--- | :--- | :--- |
| `state/PlaybackController.kt` | `PlaybackController`, `FlowRepeatMode`, `PlayerAudioFormatBadge` | Главный `@Singleton`-фасад: очередь, shuffle/repeat, continuation, prefetch, crossfade, retry при HTTP 401/403/404/410/416, `resolveTrackArtworkUri` / `setSessionArtworkPreloader`, `restoreQueuePausedFromSnapshot`, `setLocalSessionStateObserver`, Wave/FlowSync hooks, управление `FlowPlaybackService` |
| `service/CrossfadeOrchestrator.kt` | `CrossfadeOrchestrator`, `OrchestratorListener`, `RoutingDataSource` | Два экземпляра `ExoPlayer` (`playerA`/`playerB`), equal-power кроссфейд, `onActivePlayerStateChanged()`, единый `AudioFocusRequest` и `play(): Boolean` / `loadAndFadeInForHandoff(): Boolean`, `ACTION_AUDIO_BECOMING_NOISY` (с подавлением при Handoff), маршрутизация `flow-offline://` vs `OkHttpDataSource` |
| `service/FlowPlaybackService.kt` | `FlowPlaybackService` | `MediaSessionService` с единственным постоянным `FlowUnifiedSessionPlayer`, `FlowSessionBitmapLoader`, `MediaButtonDispatchController` (перехват `KEYCODE_HEADSETHOOK` и холодного старта до `mediaNotificationControllerInfo`), `@MainThread` `updateLikeButton` (`TOGGLE_LIKE`), `super.onTaskRemoved` |
| `service/FlowUnifiedSessionPlayer.kt` | `FlowUnifiedSessionPlayer`, `UnifiedSessionCore`, `RemoteSyncPlayerDelegate` | Постоянный `Player` для `MediaSession` (`ForwardingPlayer` поверх внутреннего `SimpleBasePlayer` с наследованием встроенного `ForwardingListener`, без Kotlin `by target`): атомарное переключение `LOCAL`/`REMOTE`, `DeviceInfo`, якорный `PositionSupplier`, гарантированные команды Next/Prev/Stop и координация обложек |
| `service/FlowSessionBitmapLoader.kt` | `FlowSessionBitmapLoader`, `ArtworkBitmapLoaderEngine` | `BitmapLoader` для `MediaSession`: синхронный lookup в `artworkBytesCache` (`peekCachedArtwork`) и Coil 3 `MemoryCache` (`/400x400`, `/300x300`, `/200x200` для `avatars.*`), асинхронное JPEG-кодирование в `loadArtworkWithBytes` с прогревом `bytesCache`, офлайн-файлы `file://`, software `ARGB_8888`, LRU (`24` URI / `8` SHA-256) |
| `service/MediaButtonDispatchController.kt` | `MediaButtonDispatchController` | Детерминированный диспетчер `KEYCODE_HEADSETHOOK` (отсутствует в `MediaSessionImpl.applyMediaButtonKeyEvent` Media3 1.8.0) и холодного старта: одно/двойное нажатие, `ACTION_UP` и подавление автоповторов |
| `dsp/TenBandEqAudioProcessor.kt` | `TenBandEqAudioProcessor` | Собственный `BaseAudioProcessor` для Media3: 10 полос RBJ Biquad IIR (Low-Shelf, 8×Peaking Q=1.414, High-Shelf), поддержка `PCM_FLOAT`, `PCM_16BIT`, `PCM_24BIT`, `PCM_32BIT`, zero-allocation в `queueInput`, flushing subnormals на ARM64 |
| `dsp/EqualizerSettings.kt` & `EqualizerParameterBridge.kt` | `EqualizerPresets`, `EqPreset`, `EqualizerParameterBridge` | Частоты `[32..16000]` Гц (`±12` дБ), preamp, 9 пресетов, lock-free `AtomicReference<Snapshot>` для чтения из аудиопотока |
| `output/AndroidAudioDeviceManager.kt` | `AndroidAudioDeviceManager`, `AudioOutputDeviceUi`, `BitPerfectStatus` | Мониторинг выходов (`AudioDeviceCallback`, автоприоритет USB DAC), управление `AudioMixerAttributes` Bit-Perfect на Android 14+ (API 34+) с приоритетом exact -> `2x/4x/8x` -> выше -> максимум |
| `datasource/OfflineEncryptedDataSource.kt` | `OfflineEncryptedDataSource` | `BaseDataSource` для схемы `flow-offline://<cleanId>?file=...`: поблочная расшифровка `.ymo` (кэш 1 чанка 64 КБ в RAM, мгновенный random seek) |
| `state/PlaybackProgressTracker.kt` & `PlaybackDelegates.kt` | `PlaybackProgressTracker`, `QueueContinuationSource`, делегаты | Изолированный трекер прогресса и контракты интеграции (включая `resolveOfflineCover`) |

#### Ключевые механизмы `audio`
1. **Двойной ExoPlayer и бесшовные переходы (`CrossfadeOrchestrator`):**
   - `DefaultLoadControl`: буфер `30_000`–`90_000` мс, старт `1_500` мс, ребуфер `3_000` мс, back-buffer `5_000` мс; `WAKE_MODE_NETWORK`.
   - `LoadErrorPolicy`: до `6` ретраев при сетевых ошибках (`750 мс * attempt`, max `4 с`), но немедленный отказ (`C.TIME_UNSET`) при HTTP `401/403/404/410/416`, чтобы `PlaybackController` перезапросил свежую ссылку с CDN (`max 4` попытки; при `retryCount >= 2` или `flac-mp4` сбрасывает в `HIGH_320` + `MP3`).
   - **Prefetch и Crossfade:** за `max(crossfade + 4, 14)` с до конца трека резолвит и готовит следующий трек на standby-плеере (`prepareNextItem`). Если кроссфейд выключен, при естественном окончании трека вызывает `promotePreparedNext`, меняя активный `ExoPlayer` без сетевой задержки. При включённом кроссфейде (`> 0.1` с, длительность трека `>= crossfade * 2`, не активен Bit-Perfect) запускает шаг `40 мс` equal-power (`cos`/`sin`).
2. **USB DAC Bit-Perfect (Android 14+ / API 34+) и авто-байпас EQ:**
   - При подключении USB DAC и включённом `usbBitPerfectEnabled` запрашивает `getSupportedMixerAttributes`, фильтрует `MIXER_BEHAVIOR_BIT_PERFECT`, выбирает лучший формат (`PCM_32BIT > PCM_FLOAT > PCM_24BIT_PACKED > PCM_16BIT`) и вызывает `setPreferredMixerAttributes`.
   - Когда `bitPerfectStatus.isBitPerfectActive == true`, `EqualizerParameterBridge.setBitPerfectBypass(true)` отключает обработку EQ и кроссфейд. При `usbFixedVolumeEnabled == true` блокируется также регулировка удалённой громкости с кнопок.
3. **Handoff-анимации и защита AudioFocus:**
   - При передаче звука *с* Android: `fadeOutAndPauseForHandoff(120 мс)` плавно уводит громкость, очищает оба плеера, освобождает `AudioFocusRequest`, снимает `noisyReceiver` и ждёт `200 мс` для закрытия `AudioTrack` в `AudioFlinger` до разрыва BT A2DP.
   - При приёме звука *на* Android: `prepareHandoffItem` предбуферизует трек на standby до `1.2` с еще на фазе `handoff_prepare`, а `loadAndFadeInForHandoff` промоутит его, глушит `ACTION_AUDIO_BECOMING_NOISY` на `3` с (`suppressNoisyForHandoff`) и делает fade-in `150 мс`.

---

### 5.2 `data/local`, `data/auth`, `data/network` и `domain/crypto`

| Файл | Ключевые типы | Ответственность |
| :--- | :--- | :--- |
| `data/local/SecureVault.kt` | `SecureVault` | Шифрованное хранилище в `SharedPreferences` (`flow_secure_vault`) поверх мастер-ключа `AndroidKeyStore` (`AES/GCM/NoPadding`, 256-bit) **без** `EncryptedSharedPreferences`. Хранит токен, `userId`, снимок подписки, диагностику Rotor, `deviceId`, `flowsync_device_id`, `flowsync_paired_peers` и 256-bit ключи `offline_audio_raw_key` / `offline_meta_raw_key` |
| `data/local/SettingsDataStore.kt` | `SettingsDataStore`, `FlowUserSettings` | Preferences DataStore (`flow_settings`): тема, качество/кодек стриминга и офлайна, crossfade (`0–12` с), лимит кэша картинок и офлайна, USB DAC, EQ, режим Rotor, настройки FlowSync |
| `data/local/FlowDatabase.kt` | `FlowDatabase`, 3 `@Entity` / `@Dao` | Room v1 (`flow_music.db`): таблицы `offline_tracks`, `saved_wave_presets`, `liked_tracks` (все с `ownerUid` индексацией) |
| `data/auth/AuthService.kt` | `AuthService`, `SessionLifecycleEvent` | Сессия OAuth, восстановление из `SecureVault`, валидация `/account/status`, 14-дневный офлайн-кэш Яндекс Плюса (`OfflineEntitlementSnapshot`), Device Flow polling, `signOut()` |
| `data/auth/DeviceAuthClient.kt` | `DeviceAuthClient`, `YMDeviceAuthState` | OAuth Device Flow (`POST /device/code` & `/token`) с минимальными scope `music:content music:read music:write` и автоматическим fallback на `invalid_scope` |
| `domain/crypto/TokenExtractor.kt` | `TokenExtractor` | Парсинг OAuth-токена из сырых строк, заголовков `OAuth`/`Bearer`, redirect URL (`#access_token=` / `?access_token=`) и генерация URL для Chrome Custom Tabs |
| `domain/crypto/YMAudioURLSigner.kt` | `YMAudioURLSigner` | Подпись `/get-file-info` (HMAC-SHA256, 43 символа Base64, ключи Desktop Windows `5.95.0` и Android), `/tracks/{id}/lyrics` (HMAC-SHA256) и классических потоков `/download-info` (MD5 с солью `XGRlBW9FXlekgbPrRHuSiA`) |
| `data/network/YMNetworkClient.kt` | `YMNetworkClient`, `YandexApiHeadersInterceptor`, `TokenHolder` | HTTP-клиент (`api.music.yandex.net`), изоляция токена по доверенному хосту, двойной протокол потоков, кэш потоков (120 с, до 100 треков) и LRC (LRU 12 треков), фоллбэк текстов из офлайна и от пира FlowSync |

#### Ключевые механизмы `auth` & `network`
- **Изоляция `Authorization: OAuth`:** `YandexApiHeadersInterceptor` добавляет `Authorization`, `User-Agent: Yandex-Music-API` и `X-Yandex-Music-Client: YandexMusicAndroid/24023621` **только** если `host == api.music.yandex.net` и схема `https` (либо `localhost`/`127.0.0.1` в тестах), чтобы токен никогда не уходил на S3/CDN.
- **Разрешение аудиопотоков (`resolveAudioStream`):**
  1. Параллельно запрашивает классический `/tracks/{id}/download-info` (отфильтровывая `flac` и поддерживая JSON + безопасный XML-парсер без XXE) и `/get-file-info` для `flac,flac-mp4` (сначала с `DESKTOP_FILE_INFO_SECRET_KEY`, при ошибке кроме `401` — с `FILE_INFO_SECRET_KEY`).
  2. Если каталог не вернул нужного качества/кодека (или упал), дозапрашивает `mp3` (320), `aac,aac-mp4` (256) и `he-aac,he-aac-mp4` (64) через `/get-file-info`.
  3. Зашифрованные стримы (`isEncrypted == true`) отбрасываются; прямые CDN-ссылки отдаются сразу, а storage-ссылки доподписываются через `YMAudioURLSigner.signStream`.
- **Обогащение поиска (`searchAll` / `searchTracks` на `page = 0`):** если в ответе `/search?type=all` лучший результат — артист (или первый артист совпадает с запросом), дозагружает топ-20 треков этого артиста и смешивает с результатами поиска, а также дополняет списки артистов/альбомов из найденных треков.

---

### 5.3 `data/repository` и `data/rotor`

| Файл | Ключевые типы | Ответственность |
| :--- | :--- | :--- |
| `repository/LikesRepository.kt` | `LikesRepository`, `FavoritesPlaybackSlice` | «Любимое»: прогрев из Room, синхронизация `/users/{uid}/likes/tracks`, виртуализация плейсхолдерами (`YMTrack.placeholder`), гидратация батчами по `50` по мере скролла, срез вокруг выбранного трека (`-15..+50`) для мгновенного старта, оптимистичный `toggleLike` с откатом и `reconcileRemoteLikeState` (grace `3` с для FlowSync), `compressMemory()` |
| `repository/PlaylistsRepository.kt` | `PlaylistsRepository` | Плейлисты: список и детали с кэшем, CRUD, Quick-Create модалка (`beginQuickCreate`), вставка/удаление треков через `/change-relative` с fallback на `/change` и автоматическим ретраем при конфликте ревизий (`409`/`412`) |
| `repository/TrackAIMetadataStore.kt` | `TrackAIMetadataStore`, `NetworkTrackCreditsFetcher` | Маркировка ИИ-треков (`/tracks/{id}/credits`): `StateFlow` на трек, 2 очереди (`HIGH` FIFO + `NORMAL` LIFO до `48` элементов для видимых строк), до `4` параллельных запросов, LRU `500` треков, TTL `2 ч` (ИИ) / `30 мин` (не ИИ), cooldown ошибок (`429 -> 120 с`, `404 -> 300 с`, прочие -> `20 с`) |
| `repository/CatalogRepository.kt` & `SearchRepository.kt` | `CatalogRepository`, `SearchRepository` | Фасады для экранов артиста, альбома, чарта, текстов, похожих треков и поиска |
| `rotor/RotorService.kt` | `RotorService`, `RotorFetchBatchResult` | «Моя волна»: кэш дашборда (15 мин + 6 `EMERGENCY_STATIONS`), 4-уровневый запуск волны (`v2 full -> v2 simplified -> v1 station -> v1 user:onyourwave`), автопересоздание при `unknownSession`/`terminated`, дедупликация до `500` треков, кэш инсайтов трека и телеметрия |
| `rotor/WaveSessionController.kt` | `WaveSessionController` | Оркестрация волны: старт/смена вайба/сохранённые волны, тюнинг-сигналы (`MORE_LIKE_THIS` / `LESS_LIKE_THIS` / `MORE_DIVERSITY`), инъекция треков в активную волну, фоновая догрузка с `WakeLock` (`15` с) и ретраями при сбое, проксирование на Mac в `isRemoteControlled` |
| `rotor/WaveSessionTasteTracker.kt` | `WaveSessionTasteTracker`, `WaveDriftSuggestion` | Сессионный скоринг вкусов (`[-12, +12]`), FIFO до `30` исключённых треков, 3-проходный выбор до 5 якорных треков (`max 2` на артиста), генерация баннера дрейфа вкуса |
| `rotor/SavedWavePresetStore.kt` | `SavedWavePresetStore` | «Сохранённые волны» в Room (`ownerUid`-изоляция, лимит `24` на аккаунт), tombstones в памяти и LWW-синхронизация с Mac (`exportSyncPayload` / `mergeRemoteSync`) |
| `rotor/RotorDiagnosticsStore.kt` | `RotorDiagnosticsStore` | Диагностика активного уровня Rotor (`0..4`), seeds, batchId/sessionId, сохранённая в `SecureVault` |

---

### 5.4 `domain` (`app/src/main/java/com/flow/yandexmusic/domain/`)

- **`YMCommon.kt`:** `YMJson` (`ignoreUnknownKeys`, `isLenient`, `coerceInputValues`, `encodeDefaults`, `explicitNulls = false`), `YMCoverSize` (`SMALL 100x100`, `MEDIUM 200x200`, `ARTWORK 300x300`, `LARGE 400x400`), `YMCoverURLBuilder`, гибкие сериализаторы `FlexibleStringSerializer`, `FlexibleNullableIntSerializer`, `LossyListSerializer` (устойчивость к битым элементам массивов API) и `YMAPIException`.
- **`YMTrack.kt`:** кастомный `YMTrackSerializer` оставляет только первый альбом (`albums.take(1)`) с `artists = null` для экономии RAM; поддерживает `isPlaceholder` и `isSpacer`; `rotorTrackIdentifier` (`"{id}:{albumId}"`).
- **`YMAccountStatus.kt`:** проверка активности Яндекс Плюс по `plus.hasPlus`, `autoRenewable`, `familyAutoRenewable`, `nonAutoRenewable` и `permissions`.
- **`YMAudioQuality.kt`:** пресеты `AUTO`, `LOSSLESS`, `HIGH_320`, `MEDIUM_192`, `STANDARD_128`, `LOW_64`; предпочтения кодека `ANY`, `MP3`, `AAC`, `HE_AAC`, `FLAC`; алгоритм выбора `selectDownloadInfo`.
- **`YMSyncedLyrics.kt`:** парсер LRC (`[offset:±ms]`, мульти-таймкоды, удаление inline `<mm:ss.xx>`, вставка пауз `"•••"`) и бинарный поиск `activeLineIndex` за `O(log N)`.
- **`TrackAICredits.kt`:** разбор RU/EN значений `/credits` в `YMAIGenerationStatus` (`Unknown`, `Unlabeled`, `Possible`, `Partial`, `Full`, `Labeled`).
- **`OfflineModels.kt` & `crypto/OfflineCrypto.kt`:**
  - `OfflineEntitlementSnapshot` (офлайн-окно подписки Плюс до `14` дней).
  - Формат **`YMO1`**: 32-байтовый Big-Endian заголовок (`"YMO1"`, `version=1`, `chunkSize=65536`, `plaintextSize`, `chunkCount`, 4Б резерв) + чанки по 64 КБ, каждый с 12Б IV + AES-256-GCM ciphertext + 16Б tag и `AAD = "$cleanTrackId|$chunkIndex"`.
  - Формат **`YMS1`** для небольших блобов (офлайн-тексты с `AAD = "lyrics|$cleanId"`).
- **`RotorModels.kt` & `SavedWavePreset.kt`:** модели Rotor v1/v2, `YMWaveVibePreset` (13 пресетов настроения и характера), `YMWaveContext`, `SavedWavePreset` (`ownerUid`, `anchorTracks` до 5, `excludedTrackIds` до 30, `SavedWaveIcon`, `accentHex`).

---

### 5.5 `data/offline` (`app/src/main/java/com/flow/yandexmusic/data/offline/`)

| Файл | Ключевые типы | Ответственность |
| :--- | :--- | :--- |
| `OfflineStorageStore.kt` | `OfflineStorageStore` | Файловое хранилище `filesDir/offline_cache/` (`audio/*.ymo`, `covers/{sha256_32}.img`, `lyrics/*.lyc`, `tmp/`) + индекс в Room (`offline_tracks`); проверка целостности файлов, удаление сирот (`pruneOrphans`), дедупликация обложек по `countReferencesToCoverHash`, `evictOldestUntilUnderQuota` (FIFO вытеснение старых треков при превышении лимита) |
| `OfflineDownloadManager.kt` | `OfflineDownloadManager` | Постановка уникальных задач `WorkManager` (`flow_offline_<cleanId>`, `ExistingWorkPolicy.KEEP`, `NetworkType.CONNECTED`), `StateFlow<TrackOfflinePhase>` на каждый трек, реализация `PlaybackLibraryDelegate` (включая `resolveOfflineCover`) |
| `OfflineDownloadWorker.kt` | `OfflineDownloadWorker` | `@HiltWorker` (`FOREGROUND_SERVICE_TYPE_DATA_SYNC`): скачивание потока во временный файл с прогрессом -> шифрование в `.ymo` -> кэширование обложки и LRC/Plain текстов -> запись в `OfflineStorageStore` -> автоматическое вытеснение старейших треков под дисковую квоту |

---

### 5.6 `sync` — FlowSync v1 / v2 / v2.1 (`app/src/main/java/com/flow/yandexmusic/sync/`)

Реализует клиентскую сторону (Android) протокола **FlowSync** в паре с сервером на macOS (`flow~` / `YandexMusicMac`).

| Файл | Ключевые типы | Ответственность |
| :--- | :--- | :--- |
| `FlowSyncModels.kt` | `FlowSyncEnvelope`, `PlaybackStateSnapshot`, `CommandPayload`, `Handoff*Payload`, `SharedAudioDeviceDTO`, `FlowSyncQueueWindow`, `FlowSyncRevisionGuard` | DTO-контракт v1/v1.1/v2/v2.1 (`FlowSyncJson`), константы UUID/таймаутов/close codes, кастомный `FlowSyncEnvelopeSerializer` |
| `FlowSyncCoordinator.kt` | `FlowSyncCoordinator`, `FlowSyncHandoffState`, `FlowSyncConnectionDetails` | Главный `@Singleton` state machine (2892 строки): Single Active Owner, 2PC Handoff, Wake-on-LAN, интерполяция прогресса, `Last Active Play Wins`, `SavedWavesSync` и `AudioPoolSync`, Call-pause hook |
| `HybridFlowSyncTransport.kt` | `HybridFlowSyncTransport` | Агрегатор **LAN ↔ BLE**: режим `AUTO`/`LAN_ONLY`/`BLE_ONLY`, failover на BLE (сразу без Wi-Fi или через `3.5 с` при сбое LAN, grace `2.5 с` при обрыве), автоматический возврат на LAN при появлении Wi-Fi, закрытие BLE через `500 мс` после апгрейда, дедупликация `msgId` (`128`) |
| `FlowSyncClient.kt` | `FlowSyncClient` | WebSocket-клиент OkHttp для LAN (`ws://<host>:<port>/`), строгая проверка `isLocalLanAddress`, PIN-pairing / HMAC-SHA256 auth, RTT ping/pong, экспоненциальный backoff (`1s->2s->4s->8s->15s`), Doze sleep detection (`sleptMs > 3s`), реакции на появление Wi-Fi и включение экрана (`ACTION_SCREEN_ON`/`USER_PRESENT`) |
| `FlowSyncBleClient.kt` | `FlowSyncBleClient`, `BleGattQueue` | BLE GATT Central (`TRANSPORT_LE`, `MTU 517`): сериализованная очередь GATT-операций (`gattQueue`), автообход GATT error 133 / RPA rotation (поиск через `BleDiscoveryManager` + `refreshGattCache`), приоритетная TX-очередь с коалесцингом heartbeat `state_sync`, временный `CONNECTION_PRIORITY_HIGH` при Handoff |
| `FlowSyncBleFraming.kt` | `FlowSyncBleCrypto`, `FlowSyncBleFraming`, `FlowSyncBleReassembler` | Бинарный транспорт `0xF2`: Raw DEFLATE (порог `>= 160` Б), AES-256-GCM (`SHA256(secret + nonce + "flowsync-v2-ble")`, anti-replay, direction bytes `0x01`/`0x02`), 8Б заголовок фрагментации под ATT MTU, сборка до `8` параллельных сообщений (таймаут `10 с`) |
| `FlowSyncBleL2capClient.kt` & `FlowSyncL2capFraming.kt` | `FlowSyncBleL2capClient`, `FlowSyncL2capCrypto`, `FlowSyncL2capFraming` | On-demand BLE L2CAP CoC клиент (`createInsecureL2capChannel(psm)`, API 29+): `0xF3` framing, отдельный ключ `"flowsync-v2-l2cap"` (`0x11`/`0x12`), автозакрытие через `15 с` простоя, мгновенное закрытие при Handoff/LAN-апгрейде |
| `FlowSyncAssetManager.kt` | `FlowSyncAssetManager`, `CoverTransferChannel` | Двусторонняя передача обложек (`LAN`: `YMCoverSize.LARGE` без сжатия при `<= 512` КБ или `>= 600px` JPEG `q=92`; `BLE_L2CAP`: `320px/48КБ`; `BLE_GATT`: `192px/14КБ`; `COVER_THUMB`: `96px/6КБ`) и текстов LRC/Plain; дедупликация, лимит `1 cover + 1 lyrics`, 5-мин negative cache (`NOT_FOUND`, но не `BUSY_HANDOFF`), LRU-кэш `15` МБ |
| `MdnsDiscoveryManager.kt` & `BleDiscoveryManager.kt` | `MdnsDiscoveryManager`, `BleDiscoveryManager` | Поиск Mac по Bonjour `_flowsync._tcp.` (`NsdManager` + `ServiceInfoCallback` на API 34+ + `MulticastLock`) и по BLE UUID `F1050001-...` (быстрая фильтрация по префиксу имени `FLW:<uidHash>` и чтение `F1050004` под `infoReadMutex`) |
| `AndroidBluetoothHandoffManager.kt` | `AndroidBluetoothHandoffManager` | Детерминированный перехват наушников: audio drain (`isA2dpPlaying` + `250 мс`), `ACTION_ACL_DISCONNECTED` перед разрывом A2DP/HFP/LE Audio + `800 мс` RF-cooldown; подключение с `setConnectionPolicy(100)` + 2 попытки по `4.5 с` и ожиданием BT sink в `AudioManager`; фильтр `AUDIO_VIDEO` против HID |
| `FlowSyncKeyStore.kt` & `WakeOnLanSender.kt` & `CallStateMonitor.kt` | `FlowSyncKeyStore`, `FlowSyncCrypto`, `WakeOnLanSender`, `CallStateMonitor` | Keystore-хранилище пиров и `uidHash`, Magic Packet UDP broadcast (`9`/`7` порты, 3 повтора), отслеживание звонков через `AudioManager.OnModeChangedListener` (zero-permission API 31+) + `TelephonyCallback` (если дано `READ_PHONE_STATE`) |

#### Ключевые механизмы `FlowSync` на Android
1. **Единый владелец и Reconnect (`Last Active Play Wins`):**
   - При подключении `resolveReconnectOwner` сравнивает локальный и удалённый снапшоты: играющее устройство побеждает стоящее на паузе; если оба играют (или оба на паузе) — побеждает более свежий `lastPlayActionAtMs`; при равенстве — лексикографически меньший `deviceId`.
2. **Транзакционный 2PC Handoff (`handoff_prepare` -> `handoff_ready` -> `handoff_commit` / `handoff_abort`):**
   - **Android → Mac (`initiateHandoffToMac`):** закрывает L2CAP -> при отсутствии коннекта будит Mac через `WakeOnLanSender` (ждёт до `8 с`) -> ждёт `handoffCooldownMs` (`2.5 с` с прошлого BT-переключения) -> захватывает `HandoffWakeLock` + BLE High Priority -> шлёт `handoff_prepare` -> по `handoff_ready` затухает на `120 мс` (`fadeOutAndPauseForHandoff`), разрывает наушники (`disconnectHeadphonesCleanly`), переводит `FlowUnifiedSessionPlayer` в `REMOTE` и шлёт `handoff_commit`.
   - **Mac → Android (`initiateHandoffToLocal` или входящий push):** предзагружает трек в `standbyPlayer` (`prepareForHandoff`), затем в `completeLocalTakeover` подключает наушники (`connectHeadphonesCleanly`, если Mac ещё не подтвердил `bluetoothReleased == true` — ждёт `1000 мс`), применяет `RotorSyncDTO` и стартует с `150 мс` fade-in.
   - При ошибках или таймауте (`18 с`) выполняется `handoff_abort` и откат к предыдущему владельцу.
3. **Защита от дрейфа часов и скачков UI:**
   - Позиция интерполируется каждые `200 мс` по `SystemClock.elapsedRealtime() + rttMs / 2`.
   - На время скроллинга ползунка/громкости включаются lock-окна (`seekLockDurationMs = 700 мс`, `volumeLockDurationMs = 600 мс`) и троттлинг отправки команд (`150 мс` seek, `100 мс` volume).

---

### 5.7 `ui` (`app/src/main/java/com/flow/yandexmusic/ui/`)

| Пакет / Файл | Назначение и ключевые особенности |
| :--- | :--- |
| `ui/theme/FlowTheme.kt` | 5 тем (`SYSTEM`, `DARK`, `MIDNIGHT`, `LIGHT`, `LATTE`), типографика и дизайн-токены (`FlowDesignTokens`) |
| `ui/navigation/FlowNavGraph.kt` | `FlowMainShell` (single-activity navigation + floating capsule + `MiniPlayerBar` + `FullPlayerSheet` overlay + общие шиты) |
| `ui/auth/AuthScreen.kt` | Вход: (1) Device Code + QR-ссылка в Chrome Custom Tabs с авто-поллингом, (2) браузерный OAuth (`CustomTabsIntent`), (3) ручная вставка токена/URL; единая карточка с `FlowAmbientGlow` |
| `ui/wave/MyWaveScreen.kt` | Главный экран «Моя волна»: `MonolithicWaveTrigger` (анимированная сфера с `FlowAmbientGlow` под цветом обложки), 5 быстрых кнопок поверх трека (Сохранить, Дизлайк, Лайк, Огонёк, Next), горизонтальная лента быстрых вайбов, `WaveTuningSheetContent` (модальная настройка настроения/характера/жанров), баннер дрейфа вкуса, «Сохранённые волны», карточка Чарта |
| `ui/player/FullPlayerSheet.kt` | `MiniPlayerBar` (свайпы влево/вправо для Next/Prev, hairline прогресса, лейбл Mac при remote) и `FullPlayerSheet` (4 вкладки: `Плеер`, `Текст` LRC-караоке с 4-с паузой автоскролла при ручном скролле и кликом-перемоткой, `Волна`, `Очередь` с reorder/удалением; `ModalBottomSheet` выбора конкретного артиста при 2+ исполнителях; выбор качества/кодека потока, инсайт волны, dock «Скачать»/«Плейлист») |
| `ui/player/EqualizerSheet.kt` | Модальный 10-полосный EQ: кривая Безье `EqCurvePreview`, 9 пресетов, slider Preamp, 10 вертикальных кастомных фейдеров (`EqVerticalFader`), баннер аппаратного байпаса при активном Bit-Perfect USB DAC |
| `ui/library/FavoritesScreen.kt`, `PlaylistsScreen.kt`, `PlaylistDetailScreen.kt` | «Любимое» (ленивая подгрузка по скроллу, локальный фильтр, `selectionMode` с массовым скачиванием / добавлением в плейлист или активную волну), «Медиатека» (карточка офлайна + список плейлистов + quick create), детали плейлиста (CRUD, удаление треков) |
| `ui/catalog/SearchScreen.kt`, `ChartScreen.kt`, `ArtistScreen.kt`, `ArtistTracksScreen.kt`, `AlbumScreen.kt` | Поиск с `350 мс` debounce (карусели артистов, альбомов и пагинируемый список треков), Чарт Топ-100 с рангами, страница артиста (топ-треки, ссылка «Все треки», альбомы, похожие артисты, запуск волны по артисту), `ArtistTracksScreen` (пагинация по 20 треков с автоподгрузкой, «Слушать всё» / «Перемешать», `QueueContinuationSource.ArtistTracks`), страница альбома |
| `ui/offline/OfflineDownloadsScreen.kt` | Экран офлайн-треков: индикатор занятой квоты, прогресс активных закачек, очистка всего кэша |
| `ui/settings/SettingsScreen.kt` & `FlowSyncSettingsScreen.kt` | Настройки: профиль + статус Плюса, сводка FlowSync, превью-карточки 5 тем, качество/кодек/crossfade, USB DAC + Bit-Perfect, EQ, квота офлайна, кэш обложек, ИИ-бейджи, режим Rotor + диагностика; отдельный экран FlowSync (переключатель `AUTO`/`LAN_ONLY`/`BLE_ONLY`, статус LAN & BLE с RTT, поиск Mac, PIN-pairing, `HeadphoneMode`, пауза Mac при звонке, выбор предпочтительных BT-наушников, проверка оптимизации батареи) |
| `ui/components/` | `TrackRow.kt`, `TrackActionsHelper.kt` (`TrackRowCoordinator`), `FlowSyncComponents.kt` (`FlowSyncOutputBadgePill`, `FlowSyncStatusBanner`, `FlowSyncDeviceSwitcherSheet` с общим пулом аудиоустройств, `FlowSyncPinPairingDialog`), `SaveWaveSheet.kt`, `PlaylistEditorSheets.kt`, `SubscriptionRequiredDialog.kt`, `CoverImage.kt`, `FlowImagePipeline.kt`, `CoverColorExtractor.kt`, `FlowUiComponents.kt` |

---

### 5.8 Тесты (`app/src/test/` и `app/src/androidTest/`)

- **21 unit-тест файл (93 `@Test` метода):**
  - `audio/`: `TenBandEqAudioProcessorTest` (4), `FlowSessionBitmapLoaderAndMediaButtonTest` (5), `FlowUnifiedSessionPlayerTest` (6)
  - `data/`: `DeviceAuthClientTest` (4), `YMNetworkClientAudioStreamTest` (5), `PlaylistsRepositoryTest` (2), `TrackAIMetadataStoreTest` (3), `RotorServiceFallbackTest` (3), `SavedWaveContextTest` (2), `WaveSessionTasteTrackerTest` (4)
  - `domain/`: `OfflineCryptoTest` (4), `TokenExtractorTest` (2), `YMAudioURLSignerTest` (4), `DomainModelsSerializationTest` (6), `SelectDownloadInfoTest` (2), `TrackAICreditsTest` (3), `YMSyncedLyricsTest` (2)
  - `sync/`: `FlowSyncProtocolAndSecurityTest` (11), `FlowSyncCoordinatorAndClientTest` (7), `FlowSyncV2BleTests` (10), `FlowSyncL2capAndAssetTests` (4)
- **Instrumentation-тест (`app/src/androidTest/`):**
  - `PlaybackSmokeInstrumentationTest` (использует `DebugSmokeEntryPoint`): прогоняет полный цикл с `SecureVault`, шифрует 2 реальных WAV-файла в `.ymo` + LRC, запускает `MainActivity`, воспроизводит через `PlaybackController` + `FlowPlaybackService`, проверяет команды `MediaController`, переключение `bass_boost` EQ, кастомную команду лайка и переключение трека.

---

## 6. Карта персистентности (Файлы, БД, DataStore, SecureVault)

### Файловая система приложения
- `context.filesDir/offline_cache/`:
  - `audio/{cleanId}.ymo` — шифрованные `YMO1` контейнеры (64 КБ чанки AES-256-GCM).
  - `covers/{sha256_prefix32}.img` — дедуплицированные обложки.
  - `lyrics/{cleanId}.lyc` — шифрованные `YMS1` блобы `OfflineLyricsEnvelope`.
  - `tmp/{cleanId}_{workId}.part` — временные загрузки (очищаются в `finally` и в `pruneOrphans`).
- `context.cacheDir/ym_network_cache/` — HTTP-кэш OkHttp (`20` МБ).
- `context.cacheDir/ym_coil_images/` — дисковый кэш изображений Coil 3 (`40` МБ).
- `context.cacheDir/flowsync_peer_covers/` — LRU-кэш обложек и текстов от Mac (`15` МБ).

### База данных Room (`flow_music.db`, v1)
- `offline_tracks` (`OfflineTrackEntity`) — индекс скачанных треков (`ownerUid`, `trackJson`, метаданные кодека, `coverHash`).
- `saved_wave_presets` (`SavedWavePresetEntity`) — сохранённые волны (`ownerUid`, seeds, anchors, tuning metadata).
- `liked_tracks` (`LikedTrackEntity`) — кэш ID и гидратированных JSON-треков «Любимого» по `ownerUid` и `position`.

### `SecureVault` (`SharedPreferences` `flow_secure_vault` под мастер-ключом Keystore `flow_yandexmusic_vault_master_v1`)
- Ключи: `oauth_token`, `user_id`, `offline_entitlement`, `rotor_diagnostics`, `device_id`, `flowsync_device_id`, `flowsync_paired_peers`, `offline_audio_raw_key`, `offline_meta_raw_key`.
- При `signOut()` вызывается `clearSessionSecrets()`, который удаляет токен/uid/entitlement/diagnostics, но **сохраняет** `offline_audio_raw_key` и `offline_meta_raw_key`, чтобы скачанные треки оставались читаемыми при повторном входе в тот же аккаунт.

### `SettingsDataStore` (`Preferences DataStore` `flow_settings`)
- Ключи: `theme`, `audio_quality_preset`, `audio_codec_preference`, `crossfade_duration_sec`, `preload_all_favorites`, `image_memory_cache_mb`, `offline_quality_preset`, `offline_cache_limit_gb`, `offline_custom_limit_gb`, `preferred_audio_device_id`, `usb_bit_perfect_enabled`, `usb_fixed_volume_enabled`, `show_ai_credits_badges`, `rotor_api_mode`, `eq_enabled`, `eq_preset_id`, `eq_preamp_db`, `eq_bands_db`, `flowsync_enabled`, `flowsync_transport_mode`, `flowsync_headphone_mode`, `flowsync_pause_mac_on_call`, `flowsync_preferred_mac_id`, `flowsync_preferred_mac_name`, `flowsync_preferred_mac_host`, `flowsync_preferred_mac_port`, `flowsync_preferred_mac_addr`.

---

## 7. Известные нюансы, ограничения и Workarounds (Не ломать!)

1. **Не использовать `EncryptedSharedPreferences`:** `SecureVault` работает напрямую через `AndroidKeyStore` AES-256-GCM; замена на deprecated `EncryptedSharedPreferences` не допускается.
2. **Не заменять `TenBandEqAudioProcessor` системным `android.media.audiofx.Equalizer`:** системный EQ Android зависит от OEM-микшера и несовместим с нашим Bit-Perfect и uniform-поведением с macOS.
3. **`FlowUnifiedSessionPlayer` в `MediaSession`:** не подменять `mediaSession.player = ...` в рантайме и **не** переопределять `addListener`/`removeListener` с Kotlin-делегатом `Player.Listener by target` (в Kotlin `2.1.21` он не делегирует Java `default`-методы `Player.Listener`, что обнуляет `onTimelineChanged`/`onPlaybackStateChanged`/`onMediaMetadataChanged` в `MediaSessionImpl`). Наследовать встроенный `ForwardingPlayer.addListener` (`ForwardingListener`), сохранять команды `COMMAND_SEEK_TO_NEXT`/`PREVIOUS` при 1 элементе в плейлисте, переводить `stop()` в паузу и использовать якорный `PositionSupplier` для корректного определения `DISCONTINUITY_REASON_SEEK`.
4. **Аппаратные кнопки громкости в `MainActivity.onKeyDown`:** при `isRemoteControlled` перехватываются и проксируются на Mac (или глушатся, если `isRemoteVolumeFixed == true`), чтобы не менять локальную громкость телефона во время воспроизведения на Mac.
5. **`network_security_config.xml` + `isLocalLanAddress`:** cleartext разрешён для локальных WebSocket (`ws://<mac-ip>:<port>`), но `FlowSyncClient` жёстко отклоняет любые не-LAN/не-loopback адреса.
6. **Порядок инициализации `AuthService` -> `SessionCoordinator`:** не вводить прямых зависимостей из `AuthService` в репозитории/контроллеры — использовать `SessionLifecycleListener` и `CurrentUserIdProvider`.
7. **Сбор и подавление телеметрии при Remote-режиме:** `WaveSessionController` и `PlaybackController` при `isRemoteControlled == true` обязаны блокировать любые запросы батчей и отправку фидбэка в Rotor API.
8. **Заикание Bluetooth после ~10 циклов Handoff (`README.md`):** известная особенность некоторых BT-наушников/стеков при многократном переключении A2DP Mac ↔ Android; лечится перезапуском наушников (убрать в кейс на ~10 секунд).
9. **Room `fallbackToDestructiveMigration(dropAllTables = true)`:** при изменении схемы `FlowDatabase` (выше `version = 1`) без написания `Migration` таблицы будут пересозданы с потерей кэшей.

---

## 8. Сборка и запуск тестов

1. Укажите путь к Android SDK в `local.properties` (не коммитится):
   ```properties
   sdk.dir=/path/to/Android/sdk
   ```
2. Команды сборки и проверки:
   ```bash
   # Сборка debug APK
   ./gradlew assembleDebug

   # Запуск всех 93 unit-тестов (21 сьют)
   ./gradlew testDebugUnitTest

   # Lint-проверка
   ./gradlew lintDebug

   # Instrumentation smoke-тест на подключённом устройстве/эмуляторе
   ./gradlew connectedDebugAndroidTest
   ```
   *(Для release-подписи используются переменные окружения `RELEASE_KEYSTORE_PATH`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`.)*

---

## 9. Журнал изменений реализаций

> Добавляйте сюда краткие записи при смене подходов или переписывании подсистем (дата/версия, модуль, что было -> на что заменено -> почему).

- **v2.0 (базовый срез документа):**
  - **Аудио и DSP:** `CrossfadeOrchestrator` на двух `ExoPlayer` с equal-power кроссфейдом, `FlowSessionPlayer` для сохранения транспортных команд, `RemoteSyncPlayer` (`PLAYBACK_TYPE_REMOTE`), собственный 10-полосный RBJ Biquad `TenBandEqAudioProcessor`, `AndroidAudioDeviceManager` с поддержкой Bit-Perfect USB DAC на Android 14+ (API 34+).
  - **Офлайн и криптография:** `YMO1` 64 КБ чанкованные контейнеры AES-256-GCM + `OfflineEncryptedDataSource` (`flow-offline://`), фоновый `OfflineDownloadWorker` (WorkManager) с FIFO-вытеснением по квоте; `SecureVault` напрямую на `AndroidKeyStore` без `EncryptedSharedPreferences`.
  - **FlowSync v1/v2/v2.1:** `HybridFlowSyncTransport` (LAN WebSocket + BLE GATT `0xF2` с Raw DEFLATE и AES-GCM + BLE L2CAP CoC `0xF3`), 2PC Handoff с Wake-on-LAN, `AndroidBluetoothHandoffManager` (audio drain + `ACTION_ACL_DISCONNECTED` + RF-cooldown), `SavedWavesSync` и `AudioPoolSync`.
  - **UI и производительность:** Jetpack Compose + Navigation Compose (type-safe routes), 5 тем (`FlowPalette`), изоляция тиков в `PlaybackProgressTracker`, листовые подписки для ИИ-бейджей и офлайн-статусов, `FlowAmbientGlow` с `drawWithCache` и паузой при уходе в фон.
- **v2.0 (2026-12-09 — UX артистов, шторка при disconnect/handoff и LAN-обложки без сжатия):**
  - **Выбор артиста в плеере (`FullPlayerSheet`):** при клике на строку исполнителей с 2+ валидными артистами вместо автоматического перехода на первого открывается `ModalBottomSheet` («Исполнители») с аватарками и выбором конкретного артиста.
  - **Все треки артиста (`ArtistTracksScreen`, `ArtistScreen`, `FlowNavGraph`):** добавлен маршрут `ArtistTracksRoute` и экран всех треков с постраничной загрузкой по `20` треков, кнопками «Слушать всё» / «Перемешать» и `QueueContinuationSource.ArtistTracks`.
  - **Шторка уведомлений при отключении Mac и Handoff (`RemoteSyncPlayer`, `FlowSyncCoordinator`, `PlaybackController`, `FlowPlaybackService`):** вместо залипания в `isRemoteControlled == true` после grace-периода `PeerDisconnected` сбрасывается `RemoteSyncPlayer`, восстанавливается локальная очередь в паузе (`restoreQueuePausedFromSnapshot`), добавлен fallback-перехват из `lastRemoteSnapshot` в `initiateHandoffToLocal()`, а `switchSessionPlayer` + `setSessionNotificationRefreshObserver` принудительно обновляют `MediaSession` и системное уведомление.
  - **Обложки FlowSync на Wi-Fi (`FlowSyncCoordinator`, `FlowSyncAssetManager`, `FlowImagePipeline`):** сжатие `320px/48 КБ` и `192px/14 КБ` оставлено только для `BLE` (`BLE_L2CAP` / `BLE_GATT`); на `LAN` отключён `prefetchRemoteCoverIfNeeded`, `peerCoverFileResolver` возвращает `null` в пользу CDN, а `prepareCoverForRequest` передаёт `YMCoverSize.LARGE` без сжатия при размере `<= 512` КБ.
- **v2.0 (2026-12-11 — обновление обложек в шторке и обработка кнопок гарнитуры):**
  - **Обложки системного плеера (`FlowSessionBitmapLoader`, `PlaybackController`, `OfflineDownloadManager`, `FlowSessionPlayer`):** `CacheBitmapLoader(DataSourceBitmapLoader)` заменён на `FlowSessionBitmapLoader` поверх `FlowImagePipeline` (Coil 3 `MemoryCache` + подбор вариантов `/400x400`, `/300x300`, `/200x200` + `file://` из `resolveOfflineCover` + LRU `24` URI / `8` SHA-256 + `allowHardware(false)`), добавлена предзагрузка обложек из `PlaybackController`, приоритет `artworkUri` над embedded ID3 в `FlowSessionPlayer.getMediaMetadata()` и отказ от лишних `onUpdateNotification` поверх ожидающего колбэка обложки.
  - **Наушники и медиа-кнопки (`MediaButtonDispatchController`, `FlowPlaybackService`, `FlowSessionPlayer`, `FlowRemoteSessionPlayer`, `CrossfadeOrchestrator`):** добавлен детерминированный `MediaButtonDispatchController` (одиночный/двойной тап `KEYCODE_HEADSETHOOK` / `KEYCODE_MEDIA_PLAY_PAUSE`, `PLAY`/`PAUSE`/`STOP`/`NEXT`/`PREVIOUS`), соблюдение foreground-контракта при `ACTION_MEDIA_BUTTON` в `FlowPlaybackService.onStartCommand`, `stop()` -> pause без `super.stop()` в `FlowSessionPlayer`, возвращаемый `Boolean` из `CrossfadeOrchestrator.play()` с восстановлением `STATE_IDLE`/`STATE_ENDED`, `@MainThread` `updateLikeButton` и обёртка `FlowRemoteSessionPlayer` + `RemoteSyncPlayer.applyOptimisticPlayWhenReady` для команд шторки и гарнитуры.
- **v2.0 (2026-12-11 — единый `FlowUnifiedSessionPlayer`, стабильный Handoff и обложки в шторке):**
  - **Единый постоянный плеер (`FlowUnifiedSessionPlayer`, `FlowPlaybackService`, `FlowSyncCoordinator`, `PlaybackController`):** переключение `mediaSession.player = ...` между `FlowSessionPlayer` и `FlowRemoteSessionPlayer` заменено на один постоянный `FlowUnifiedSessionPlayer` (`ForwardingPlayer` поверх внутреннего `SimpleBasePlayer`) с атомарным переключением `LOCAL`/`REMOTE`, `DeviceInfo`, `PositionSupplier` и отказ от ручных вызовов `onUpdateNotification` поверх `MediaNotificationManager`.
  - **Обложки при Prev/Next и Handoff (`FlowSessionBitmapLoader`, `FlowUnifiedSessionPlayer`):** при смене трека на некэшированную обложку сразу сбрасывается старая `artworkData` и выставляется `artworkUri`, а по завершении асинхронной загрузки `cacheDecodedBytes` прогревает `bytesCache` и обновляет `MediaMetadata.artworkData` через `invalidateState()`, гарантируя синхронный `decodeBitmap` в Media3.
  - **Handoff и гарнитура (`CrossfadeOrchestrator`, `FlowPlaybackService`):** в `loadAndFadeInForHandoff()` убран преждевременный `cancelCrossfade(stopOutgoing = true)` до проверки `canPromoteStandby`, добавлен `OrchestratorListener.onActivePlayerStateChanged()` для всех событий активного `ExoPlayer`, а стандартные медиа-кнопки гарнитуры делегируются в Media3 при активном `mediaNotificationControllerInfo` (либо идут через `MediaButtonDispatchController` в `FlowUnifiedSessionPlayer`).
- **v2.0 (2026-12-18 — устранение исчезновения плеера из шторки `KT-4779` и очистка legacy-обёрток):**
  - **Корневая причина (`FlowUnifiedSessionPlayer`, `FlowSessionPlayer`):** Kotlin-делегат `Player.Listener by target` не делегировал Java `default`-методы `Player.Listener` (в байткоде оставались только `onAvailableCommandsChanged` и `onEvents`), из-за чего `MediaSessionImpl` не получал `onTimelineChanged`, `onPlaybackStateChanged`, `onPlayWhenReadyChanged` и `onMediaMetadataChanged`, а `MediaNotificationManager` полностью скрывал уведомление. Удалён `UnifiedListenerProxy` (используется штатный `ForwardingPlayer.ForwardingListener`), удалены неиспользуемые `FlowSessionPlayer.kt`, `RemoteSyncPlayer.kt` и `FlowSessionPlayerTest.kt` (`RemoteSyncPlayerDelegate` перенесён в `FlowUnifiedSessionPlayer.kt`).
  - **Позиция, буферизация, обложки и гарнитура (`FlowUnifiedSessionPlayer`, `FlowSessionBitmapLoader`, `FlowPlaybackService`, `PlaybackController`):** живой `PositionSupplier` заменён на якорный (`getExtrapolating` / `getConstant`) для корректного `DISCONTINUITY_REASON_SEEK`; в `loadAndStartTrack` при `autoPlay = true` сразу выставляется `_isPlaying = true` (и сброс при ошибке); в `peekCachedArtwork` убрано JPEG-кодирование на Main Thread; в `FlowPlaybackService` перехват `MediaButtonDispatchController` оставлен для `KEYCODE_HEADSETHOOK` и холодного старта до подключения `mediaNotificationControllerInfo`, а `onTaskRemoved` делегируется в `super.onTaskRemoved`.
