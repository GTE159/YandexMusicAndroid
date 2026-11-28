# flow~ (Android)

Нативный Android-клиент Яндекс Музыки, написанный на **Kotlin**, **Jetpack Compose** и **AndroidX Media3**. Порт нативного macOS-клиента **[`YandexMusicMac` (`flow~`)](https://github.com/GTE159/YandexMusicMac)**.

> [!IMPORTANT]
> **Синхронизация с macOS (FlowSync):** приложение работает в паре с нативным macOS-клиентом **[`flow~` (YandexMusicMac)](https://github.com/GTE159/YandexMusicMac)** (начиная с версии **v3.0**) по локальной сети — поддерживаются бесшовная передача воспроизведения (State Handoff), пульт управления с экрана блокировки, синхронизация лайков, Wake-on-LAN и общий пул Bluetooth-наушников.

> [!NOTE]
> Это неофициальный клиент для личного и образовательного использования. Проект не аффилирован с ООО «Яндекс» и сервисом Яндекс Музыка.

> **ПРОШУ УЧЕСТЬ:** я не являюсь каким-либо разработчиком (тем более на Kotlin) и данное приложение было написано с помощью ИИ (так что оно попадает под определение AI-slop'а). Делал в своё свободное время для себя. Сам я не разбираюсь в технических нюансах, я лишь давал установки и обкатывал в daily-use.

> Если у вас начинает заикаться аудио (bluetooth) после десятка циклов переключения аудио между 2 устройствами (mac/android), то это можно вылечить полным выключением bluetooth устройства (на примере наушников - просто уберите в кейс на ~10 секунд и достаньте обратно).
---

## Основные возможности

- **Синхронизация и Handoff с macOS ([`YandexMusicMac`](https://github.com/GTE159/YandexMusicMac) · FlowSync v1):**
  - **Обнаружение в LAN и защищённое сопряжение:** автоматический поиск Mac по **mDNS / Bonjour** (`_flowsync._tcp.` через `NsdManager`), локальный WebSocket, первичный pairing по 6-значному PIN, проверка совпадения аккаунта (`uidHash`), challenge-response на базе **HMAC-SHA256** и хранение общего ключа в Android Keystore (`FlowSyncKeyStore`).
  - **Бесшовный State Handoff:** передача текущего трека, позиции, очереди и контекста волны между Android и Mac без перегона аудио по Bluetooth — активное устройство воспроизводит оригинальный поток (Lossless FLAC / AAC) напрямую с CDN или из своего `.ymo`-кэша, с транзакционным откатом при сбоях.
  - **Remote Control с телефона:** управление воспроизведением, громкостью и переключением треков на Mac прямо с Android (включая экран блокировки и шторку уведомлений через `MediaSessionService`).
  - **Умный Bluetooth-перехват и Wake-on-LAN:** переключение Bluetooth-наушников между телефоном и Mac при handoff (`AndroidBluetoothHandoffManager`), учёт активных звонков (`CallStateMonitor`) и пробуждение Mac по локальной сети (`WakeOnLanSender`).
- **Моя волна (Rotor API):** интерактивный поток рекомендаций, пресеты настроения, сохранённые волны (`SavedWavePreset` с изоляцией по `ownerUid`), отслеживание дрейфа вкуса и диагностика Rotor API.
- **Аудиодвижок (AndroidX Media3):**
  - Собственный 10-полосный **Biquad IIR эквалайзер** (`TenBandEqAudioProcessor`) без использования системного `android.media.audiofx.Equalizer`.
  - Плавный кроссфейд между треками (`CrossfadeOrchestrator`).
  - Поддержка вывода на внешние USB DAC / Hi-Res (включая Bit-Perfect режим на Android 14+ / API 34+).
- **Офлайн-режим (`.ymo`):** фоновая загрузка треков через `WorkManager` с контролем дисковой квоты и поблочным шифрованием **AES-256-GCM** (мастер-ключи в Android Keystore).
- **Медиатека и каталог:** «Любимое» (ленивая подгрузка батчами), плейлисты с CRUD и быстрым созданием, поиск, чарты, страницы артистов и альбомов, бейджи ИИ-кредитов.
- **Полноэкранный плеер:** обложка, синхронизированный текст (LRC-караоке), настройка волны, очередь воспроизведения, выбор качества потока и переключатель устройств воспроизведения.
- **Авторизация:** OAuth Device Flow, браузерный вход через Chrome Custom Tabs и ручной ввод токена с хранением в `SecureVault` (Android Keystore `AES/GCM/NoPadding`).
- **Темы:** монохромная тёмная палитра по умолчанию и переключаемые цветовые темы.

---

## Стек и требования

- **Язык:** Kotlin 2.1+ (`Coroutines`, `Flow`, `kotlinx.serialization`)
- **Android SDK:** `minSdk = 26`, `compileSdk = 35`, `targetSdk = 35`
- **UI:** Jetpack Compose (Material 3), Navigation Compose (type-safe маршруты), Coil 3
- **DI:** Hilt (KSP)
- **Сеть:** OkHttp 4 + Retrofit 2
- **Хранение:** Room (KSP), Preferences DataStore, Android Keystore
- **Фон и медиа:** AndroidX Media3 (`ExoPlayer`, `MediaSessionService`), WorkManager

---

## Структура проекта

```text
app/src/main/java/com/flow/yandexmusic/
├── audio/          # MediaSessionService, кроссфейд, 10-полосный DSP, USB DAC, DataSource для .ymo
├── data/           # Auth, Retrofit/OkHttp API, Rotor, офлайн-загрузки, репозитории, Room/DataStore/Keystore
├── di/             # Hilt-модули
├── domain/         # Модели данных и криптография (URL signer, AES-256-GCM .ymo)
├── sync/           # FlowSync v1: mDNS, WebSocket, HMAC-SHA256, Wake-on-LAN, Bluetooth Handoff с macOS
└── ui/             # Экраны Compose, темы, навигация, компоненты плеера
```

---

## Сборка и тестирование

1. Укажите путь к Android SDK в файле `local.properties` (не коммитится в репозиторий):
   ```properties
   sdk.dir=/path/to/Android/sdk
   ```
2. Соберите debug APK и запустите тесты:
   ```bash
   ./gradlew assembleDebug
   ./gradlew testDebugUnitTest
   ./gradlew lintDebug
   ```

---

## Безопасность

- Все пользовательские токены и ключи шифрования хранятся локально в Android Keystore (`SecureVault`).
- Локальные пути SDK, ключи подписи (`*.jks`, `*.keystore`), собранные `*.apk` / `*.aab` и кэши IDE/Gradle исключены через `.gitignore`.

## Лицензия

Проект распространяется под лицензией [MIT](LICENSE).
