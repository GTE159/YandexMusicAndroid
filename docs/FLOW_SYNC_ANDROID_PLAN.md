# FlowSync v1 — План реализации для Android (`FlowAndroid`)

> **Единый контракт:** `docs/FLOW_SYNC_PROTOCOL.md` (должен оставаться идентичным с `YandexMusicMac/docs/FLOW_SYNC_PROTOCOL.md`).
> **Стратегия:** выполнять строго по фазам в отдельных чистых чатах Antigravity (после macOS Фаз 1–2: сначала Фаза 3, затем Фаза 4, затем Фаза 5 E2E).

---

## Фаза 3 — Сетевой слой, Безопасность, NSD и Wake-on-LAN (`data/sync`)

### Задачи
1. Определить интерфейс `FlowSyncTransport` (для расширяемости в v2 под BLE GATT / Ynison).
2. Реализовать `kotlinx.serialization` модели сообщений строго по `docs/FLOW_SYNC_PROTOCOL.md` (`FlowSyncEnvelope`, `StateSnapshot`, `CommandPayload`, `HandoffPrepare`, `HandoffReady`, `HandoffCommit`, `HandoffAbort`, `PairRequest`, `PairConfirm`, `AuthChallenge`, `AuthResponse`, `AuthOk`, `FlowSyncError`).
3. Реализовать `FlowSyncPairingStore`:
   - Хранение `{ peerDeviceId, peerName, sharedSecret, peerMacAddress }` через существующий `data/local/SecureVault.kt` (Android Keystore `AES/GCM/NoPadding`, **не** `EncryptedSharedPreferences`).
   - Вычисление `uidHash` (первые 12 hex-символов `SHA256(ownerUid)`) и HMAC-SHA256 для `auth_response`.
4. Реализовать `FlowSyncNsdDiscovery` (`NsdManager`):
   - Поиск `_flowsync._tcp.` в локальной сети.
   - Фильтрация по совпадению `uidHash` (либо пометка несовпадения аккаунта с запретом синка).
5. Реализовать `FlowSyncWebSocketClient` (через `OkHttp`):
   - Подключение к найденному Mac, обработка `pair_request`/`pair_confirm` и challenge-response (`auth_challenge` → `auth_response` → `auth_ok`, обработка `4001`/`4002`).
   - Heartbeat (`ping`/`pong`) и переподключение с backoff.
6. Реализовать `WakeOnLanSender`:
   - Отправка UDP Magic Packet (`6x 0xFF` + `16x MAC`) на широковещательный адрес подсети для пробуждения сопряжённого Mac.
7. Проверить permissions в `AndroidManifest.xml` (например, `CHANGE_WIFI_MULTICAST_STATE` / `ACCESS_WIFI_STATE` при необходимости для NSD/WoL и `BLUETOOTH_CONNECT` для API 31+ — подготовить к Фазе 4).
8. Написать unit-тесты в `app/src/test` (сериализация конвертов, HMAC-SHA256, сборка WoL Magic Packet, фильтр `uidHash`) и прогнать `./gradlew testDebugUnitTest assembleDebug`.

### Готовый промт для Фазы 3 (скопируй в новый чат Antigravity в `FlowAndroid`)
```text
Прочитай `.agent/STATE.md` и `docs/FLOW_SYNC_PROTOCOL.md`.
Реализуй **Фазу 3 (FlowSync v1 — Transport, NsdManager, OkHttp WebSocket, SecureVault & Wake-on-LAN)** строго по `docs/FLOW_SYNC_PROTOCOL.md` и `docs/FLOW_SYNC_ANDROID_PLAN.md` (раздел «Фаза 3»).

Ограничения:
- Не трогай `FlowPlaybackService`, `CrossfadeOrchestrator`, `RotorService` и Compose UI на этом шаге (их интеграция будет в Фазе 4).
- Соблюдай правила DI из `.agent/STATE.md` (без циклов с `AuthService`; при необходимости используй `SessionCoordinator`).
- Для хранения `sharedSecret` используй существующий `SecureVault.kt` (без `EncryptedSharedPreferences`).
- Оставь интерфейс `FlowSyncTransport` для расширяемости в v2.
- Добавь unit-тесты и прогони `./gradlew testDebugUnitTest assembleDebug`.
```

---

## Фаза 4 — Координатор Hand-off, `SimpleBasePlayer` (Doze), Rotor, Bluetooth и UI

### Задачи
1. Реализовать `FlowSyncCoordinator`:
   - Управление `activeOwnerDeviceId` и `stateRevision`.
   - Двухфазная транзакция `handoff_prepare` → `handoff_ready` → `handoff_commit` с откатом по `handoff_abort`.
   - Приём и отправка `state_sync` и `command`.
2. Интеграция с `FlowPlaybackService.kt` (`MediaSessionService`) и `SimpleBasePlayer` (Media3):
   - Когда Android в режиме **Remote Controller** (Owner = Mac), переключать активный `Player` в `MediaSession` на `RemoteFlowPlayer : SimpleBasePlayer` (Media3).
   - Это защищает WebSocket от Android Doze, отображает плеер Mac на экране блокировки и корректно пробрасывает аппаратные кнопки громкости (`set_volume`) и media-кнопки (`play`/`pause`/`next`/`previous`) на Mac.
3. Интеграция с `CrossfadeOrchestrator.kt`, `PlaybackController.kt`, `RotorService.kt` и `WaveSessionTasteTracker.kt`:
   - На `handoff_prepare`: предзагрузить трек / `.ymo` кэш на заданной позиции без разрыва игры на Mac.
   - На `handoff_commit`: передача владения без двойной телеметрии (`RotorService` и `WaveSessionTasteTracker` работают **только** у `activeOwnerDeviceId`; при уходе в Remote Controller pending `trackFinished`/`skip` немедленно отменяются).
4. Интеграция с `AndroidAudioDeviceManager.kt`:
   - Учёт ограничений Android 12–15: никаких скрытых `BluetoothA2dp` API, только официальные `AudioManager` / `BluetoothAdapter` / `BluetoothProfile` + проверка runtime-разрешения `BLUETOOTH_CONNECT` (API 31+).
5. Compose UI (минимально и в стиле precision audio-instrument из `.agent/STATE.md`):
   - В настройках / плеере: список найденных Mac-устройств, диалог ввода 6-значного PIN, кнопка «Разбудить Mac (WoL)», индикатор активного устройства и кнопка Hand-off.
6. Проверить сборку и тесты: `./gradlew testDebugUnitTest assembleDebug`.

### Готовый промт для Фазы 4 (скопируй в новый чат Antigravity в `FlowAndroid`)
```text
Прочитай `.agent/STATE.md`, `docs/FLOW_SYNC_PROTOCOL.md` и `docs/FLOW_SYNC_ANDROID_PLAN.md` (раздел «Фаза 4»).
Реализуй **Фазу 4 (FlowSync v1 — Coordinator, SimpleBasePlayer Remote Mode, Rotor Guard, Bluetooth & Compose UI)** поверх Фазы 3.

Критичные требования:
1. Защита от Doze и управление с экрана блокировки: в режиме Remote Controller `FlowPlaybackService` должен использовать Media3 `SimpleBasePlayer`, пробрасывающий команды и громкость на Mac.
2. Single Active Owner: `RotorService` и `WaveSessionTasteTracker` отправляют телеметрию только когда `activeOwnerDeviceId == localDeviceId`. При `handoff_commit` в сторону Mac pending-события отменяются.
3. Bluetooth Android 12–15: не использовать скрытые API `BluetoothA2dp`; корректно проверять `BLUETOOTH_CONNECT` на API 31+.
4. Соблюдать архитектурные правила `.agent/STATE.md` (не подписывать `LazyColumn` на `PlaybackProgressTracker`, не создавать циклов Hilt с `AuthService`).
5. Прогони `./gradlew testDebugUnitTest assembleDebug`.
```

---

## Фаза 5 — Сквозная проверка и Edge-Cases (оба проекта)

### Готовый промт для Фазы 5 (после завершения Фаз 1–4)
```text
Проверь сквозной контракт `docs/FLOW_SYNC_PROTOCOL.md` между `YandexMusicMac` и `FlowAndroid`:
1. Сравни JSON-ключи, enum-значения и коды ошибок (`4001`, `4002`, `handoff_abort` reasons) в Swift-моделях и Kotlin-моделях — устрани любые расхождения.
2. Проведи аудит edge-cases:
   - Несовпадение `uidHash` (разные аккаунты Яндекс) -> блокировка синка (`4002`).
   - Сбой/таймаут на `handoff_prepare` -> `handoff_abort` и откат без зависания UI.
   - Повторный `trackFinished` / `skip` в `RotorService` при переключении Owner -> полностью подавлен.
   - Защита HID-устройств на Mac при BT-перехвате.
3. Прогони `swift test` в `YandexMusicMac` и `./gradlew testDebugUnitTest assembleDebug` в `FlowAndroid`.
```
