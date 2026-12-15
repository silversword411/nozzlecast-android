# Architecture & Design Decisions

This document captures the "why," not just the "what," behind `nozzlecast-android`, carrying over
the design decisions from the iOS app ([NozzleCast](https://github.com/hibikipr/NozzleCast))
adapted for Android. Update this file in the same change whenever you alter one of these decisions.

## Overall Shape

- **Application-scoped `AppStore` (`StateFlow`), no reducer layer.** `AppStore` is the single
  source of truth for printers, spools, queue/history, alert history, and connection state so
  Jetpack Compose UI, `UnifiedPushReceiver`, and `AlertSyncWorker` share one state holder. Unlike
  Jetpack `ViewModel` (which is tied to an Activity/NavBackStackEntry lifecycle), an
  Application-scoped store outlives screen navigation and can be updated from background push
  delivery. Keep screen `ViewModel`s thin and scoped only to ephemeral UI state (form fields,
  filters, scan steps). Avoid Redux/MVI indirection.
- **Pure-JVM `:core` module.** Domain models, URL/config stores, sync logic, scanning parsers, and
  Ktor API clients live in `:core` with zero Android framework dependencies so `./gradlew :core:test`
  runs in seconds on any JVM without an emulator or Android SDK:
  - `core/model`: `PrinterModels`, `PrinterArtSpec`, `SpoolModels`, `PrintJobModels`, `AlertModels`, `BambuddyMapper`, `MockData`.
  - `core/network`: `BambuddyApiClient`, `BambuddyEventStream`, `RelayCoverClient`, `RelayAlertClient`, `HmsCodeLookup`, `WebPushCrypto`, `BambuddyDtos`, `BambuddyApiError`.
  - `core/scan`: `FilamentCode`, `FilamentLabelReader`, `FilamentTitleParser`, `FilamentDatabaseClients` (`OfdClient`, `SpoolmanDbCommunityClient`, `FilamentLookupService`), `BambuRfidParser`.
  - `core/storage`: `CredentialStore`, `BambuddyConfigStore`, `RelayConfigStore`, `WebPushKeyStore`, `UnifiedPushTokenStore`, `AlertPersistence`.
  - `core/store`: `AppStore`, `AlertSyncEngine`.
- **Thin Android `:app` shell (`minSdk = 31`, `compileSdk = 36`, `targetSdk = 36`).**
  - Root (`NozzleCastApplication`, `MainActivity`): Application-scoped dependency graph, 5-tab
    `NavigationBar` (`monitor`, `prints`, `scan`, `inventory`, `settings`), detail routes
    (`printer/{printerId}`, `camera/{printerId}`, `notifications`), and notification tap
    deep-linking via `NotificationHelper.EXTRA_OPEN_ROUTE` / `EXTRA_OPEN_PRINTER_ID`.
  - `notifications`: `UnifiedPushManager`, `UnifiedPushReceiver`, `NotificationHelper`, `AlertSyncWorker`.
  - `scan`: `LabelImageAnalyzer`, `NfcSpoolReader`.
  - `storage`: `TinkEncryptedCredentialStore`, `FileAlertPersistence`, `FileLookupCacheStorage`.
  - `ui/*`: Jetpack Compose screens and sheets (`monitor`, `prints`, `scan`, `inventory`, `settings`, `detail`, `camera`, `notifications`, `components`, `theme` including `LocalizedStrings`), backed by 16-locale Android string resources (`values`, `values-*`, `res/xml/locales_config.xml`).
- **No backend of NozzleCast's own.** Every API call goes straight to the user's Bambuddy server,
  their own self-hosted [nozzlecast-relay](https://github.com/hibikipr/nozzlecast-relay), or
  read-only public filament catalogs during scanning.
- **Zero Google Play Services hard dependencies.** One build variant serves both Google Play and
  direct GitHub APK installs (e.g., Obtainium) and works on de-Googled devices such as GrapheneOS.
- **Mock data as the zero-config state.** Without a server configured, the UI renders demo printers
  and spools immediately rather than an empty or error screen.

## Credential Storage & Local Persistence

- **Encrypted-only credential storage.** Server URL, Bambuddy API key, and relay credentials live
  only in `TinkEncryptedCredentialStore`: Jetpack DataStore (`nozzlecast_credentials.pb`) stored in
  `context.noBackupFilesDir`, encrypted with Google Tink `AES256_GCM` using a master key in
  `AndroidKeyStore` (`masterKeyUri = "android-keystore://nozzlecast_master_key"`, keyset pref
  `nozzlecast_tink_keyset`). Plain `SharedPreferences` and plaintext files are never used for
  credentials, and `backup_rules.xml` / `data_extraction_rules.xml` exclude both the credential
  DataStore and Tink keyset prefs from cloud backup and device transfer (since Android Keystore
  keys do not transfer across devices).
- **Distinguish `NotFound` from `Unavailable`.** Carried over from a real iOS bug where a
  pre-unlock background launch read Keychain errors as "not configured" and wiped saved settings:
  `CredentialStore.read` returns `ReadResult.Found`, `ReadResult.NotFound`, or
  `ReadResult.Unavailable`. `TinkEncryptedCredentialStore` initializes Tink lazily and installs no
  DataStore corruption handler, so any Keystore/Direct Boot/IO failure yields `Unavailable` without
  erasing ciphertext or overwriting credentials with empty strings. Config stores re-read via
  `reloadIfStorageWasUnavailable()` when foregrounded.
- **Non-credential local persistence:**
  - `FileAlertPersistence`: persists `AlertFeedState` (history, cursors, mutes, generated
    `deviceKey`, UnifiedPush state) in `filesDir/alert_feed_state.json` and downloaded alert photos
    in `filesDir/alert_photos/` via atomic temp-file writes (`StandardCopyOption.ATOMIC_MOVE`).
  - `FileLookupCacheStorage`: caches Open Filament Database and SpoolmanDB-Community catalog
    responses in `cacheDir/filament_lookup/` via atomic temp-file writes.

## Networking & Self-Hosted LANs

- **Ktor (`OkHttp` engine) + `kotlinx.serialization`.** Dynamic user-entered base URLs across
  Bambuddy and `nozzlecast-relay`, plus public filament catalog lookups (`OfdClient` against
  `https://api.openfilamentdatabase.org/json/all.json`, `SpoolmanDbCommunityClient` against
  `https://icezaza2543.github.io/SpoolmanDB-Community/filaments.json`) and binary cover/ETag
  fetches, fit Ktor + OkHttp cleanly without Retrofit's static base-URL assumptions.
- **Homelab-friendly `network_security_config.xml`.** Permits cleartext HTTP for local LAN
  deployments (`http://192.168.x.x:8000`) and trusts `<certificates src="user" />` alongside
  system CAs for homelab private CAs.
- **HTTP 421 retry.** Mirrors iOS's retry with a fresh `HttpClient` on `421 Misdirected Request`
  when reverse proxies (nginx/openresty) reject coalesced HTTP/2 connections.
- **Foreground-only Bambuddy WebSocket stream.** While `MainActivity` is in the foreground,
  `BambuddyEventStream` mints a short-lived token via `POST /api/v1/auth/ws-token` (falling back
  to unauthenticated `/api/v1/ws` on HTTP 404), keeps `/api/v1/ws` alive with a `25 s` JSON
  `{"type":"ping"}` heartbeat, and reconnects with capped exponential backoff (`1s`–`30s`, minting
  a fresh token on every attempt). Incoming `printer_status` pushes update `AppStore` immediately
  while preserving REST-only metadata (`maintenance`, `smartPlug`, `obico`, AMS slot `spoolId`
  assignments), and `print_start`/`print_complete`/`archive_*`/`inventory_changed` events schedule
  debounced refreshes. `MainActivity.onStop()` closes the socket so background battery is never
  used for live polling.
- **Live camera via MJPEG `WebView`.** Bambuddy serves `multipart/x-mixed-replace` MJPEG
  authenticated by a short-lived stream token (`/api/v1/printers/camera/stream-token`), not HLS/DASH
  for Media3. `LiveCameraScreen` embeds `MjpegStreamWebView` rendering an `<img>` tag, and tears it
  down on `ON_PAUSE` and dispose (`stopLoading()`, `loadUrl("about:blank")`, `destroy()`, plus
  `appStore.stopLiveStream(printerId)`).
- **HMS code lookup, AI detection, and smart plugs.** `HmsCodeLookup` maps Bambuddy HMS codes to
  readable descriptions and Bambu Lab wiki troubleshooting links (`HmsWarningsSheet`).
  `BambuddyApiClient` also fetches AI/Obico status (`/api/v1/obico/printer-status`,
  `AiDetectionSheet`) and smart plug state/controls (`/api/v1/smart-plugs/{id}/control`).

## Alerts & Live Print Updates

UnifiedPush alert and live-print payloads delivered via `nozzlecast-relay` are end-to-end encrypted using RFC 8291 (`aes128gcm` + RFC 8188):

- `WebPushCrypto` generates P-256 ECDH keypairs and 16-byte `auth` secrets, validates keys, and decrypts incoming `aes128gcm` push byte payloads in pure JVM (`javax.crypto` + `java.security`), with plaintext JSON fallback for older relays.
- `WebPushKeyStore` persists the device P-256 keypair and `auth` secret through `CredentialStore` (Tink + `AndroidKeyStore`), preserving existing keys on transient `ReadResult.Unavailable`.
- `AppStore` sends `p256dh` and `auth` to `POST /unifiedpush/register` and automatically upgrades an existing unencrypted registration on launch, foreground, or relay reconfiguration.
- `UnifiedPushReceiver` passes `EXTRA_BYTES_MESSAGE` through `AppStore.handleIncomingPushBytes`, which decrypts ciphertext before JSON parsing.
- **No plaintext downgrade.** The first payload that decrypts sets `AlertFeedState.unifiedPushEncryptionConfirmed`; from then on plaintext JSON is dropped. The flag belongs to the endpoint and the relay: it survives a re-sent `NEW_ENDPOINT` for the same endpoint and re-saving the same relay URL, and resets when the endpoint changes, on unregistration, and when a different relay URL is saved (the new relay may be an older one), so relays that never encrypt keep working.
- **Broadcasts are authenticated by a connection token.** `UnifiedPushReceiver` has to be exported, so any installed app can send it `MESSAGE`, `NEW_ENDPOINT`, `UNREGISTERED`, or `REGISTRATION_FAILED`. `UnifiedPushManager.register` generates a random 256-bit token per registration, `UnifiedPushTokenStore` keeps it in `CredentialStore`, and the receiver drops every broadcast whose `token` extra does not match (including while storage is `Unavailable`).
- **The distributor package is stored with the token.** The UnifiedPush spec has no extra naming the distributor on `NEW_ENDPOINT`, so the package chosen in Settings is persisted in the same `CredentialStore` value as the token. Every broadcast that carries a token (`REGISTER`, `UNREGISTER`) is scoped to that package; nothing is ever sent as an implicit broadcast, which any app could read.
- **Registration callbacks are serialized and tied to their registration.** `UnifiedPushManager` runs `NEW_ENDPOINT`, `UNREGISTERED`, `REGISTRATION_FAILED`, Settings unregistration, and legacy migration under one lock, re-checking the token inside it, and cleanup uses `clearIfMatches` so a late callback for an old registration cannot delete the token of a newer one.
- **Legacy registrations are dropped on launch, never re-registered.** Registrations made before tokens were verified used the constant token `default`, whose broadcasts are now rejected. `migrateLegacyRegistration` recognises one as an endpoint in state with no stored token, clears that endpoint (so Settings is truthful and the polling fallback resumes), and tells installed distributors to forget `default`. It deliberately does not register again: legacy state cannot prove which distributor the user chose, and a guessed one would receive a valid token and supply the endpoint the relay pushes to. The user picks a distributor again in Settings.
- **Unregistering fails closed.** `UnifiedPushManager.unregister` returns false and leaves the endpoint in place when the token cannot be invalidated (storage `Unavailable` or the delete failed), so Settings never shows push as off while the receiver would still accept that token.

- **Push-driven via UnifiedPush, never a polling Foreground Service.** Android 12+ blocks starting
  Foreground Services from the background, Android 15+ enforces a 6-hour/24h cap on `dataSync`
  foreground services, and background polling of printer state violates NozzleCast's own rules.
  Instead, `UnifiedPushManager` and `UnifiedPushReceiver` implement the standard
  `org.unifiedpush.android.*` broadcast intent contract directly (no third-party UnifiedPush client
  library dependency). Registered endpoints are sent to `nozzlecast-relay` (`v1.9.0+`) via
  `POST /unifiedpush/register` and removed via `DELETE /unifiedpush/register` (optional
  `p256dh`/`auth` fields remain reserved for future encryption, not used in v1). When active, the
  relay pushes `alert`, `print_update`, and `print_end` JSON messages directly to the distributor
  endpoint.
- **WorkManager periodic fallback.** When Bambuddy is configured and `unifiedPushEndpoint == null`,
  `NozzleCastApplication` schedules `AlertSyncWorker` (15-minute `PeriodicWorkRequest` with
  `NetworkType.CONNECTED`) to poll relay `GET /alerts` or Bambuddy `/api/v1/notifications/logs` via
  `AlertSyncEngine`, cancelling the worker as soon as UnifiedPush registers. `AlertSyncEngine` tracks
  per-source cursors, deduplicates entries, and syncs per-device mutes via `PUT /muted-alerts`.
- **Android notification channels & Android 16 Live Updates.** `NotificationHelper` defines three
  channels: `nozzlecast_alerts` (`IMPORTANCE_DEFAULT`), `nozzlecast_alerts_urgent`
  (`IMPORTANCE_HIGH`), and `nozzlecast_live_prints` (`IMPORTANCE_DEFAULT`, silent, vibration and
  badge disabled — kept above `IMPORTANCE_MIN` so Android 16 can promote Ongoing Live Updates). Live
  print notifications render with `Notification.ProgressStyle` (`android.requestPromotedOngoing`) on
  Android 16+ (API 36+) and ongoing `NotificationCompat` progress notifications on API 31–35.
- **Cover image only on live notifications.** Live print notifications display the sliced plate
  cover render (`GET /cover/:printerID?bg=auto` from the relay, or Bambuddy's `/cover`), never
  the live camera snapshot.
- **HMS severity floor & `FAILED` classification.**
  - Mirrors Bambuddy's frontend and `nozzlecast-relay`: HMS severity `1` → error, `2` → warning,
    `3` (notification) and `0` (invalid) return `tier = null` so standing advisories never badge a
    print or turn a printer red.
  - Raw `FAILED` without an active qualifying HMS issue maps to `Stopped` (e.g., user-cancelled
    prints), not `Failed` / `Error`.
- **Untrusted initial `remaining_time`.** `RemainingTimeTrust` omits `estimatedFinish` when
  Bambuddy reports `< 0.5` minutes remaining before `95%` progress, matching iOS and the relay.
- **Printer matching by normalized name.** `PrinterIdNormalizer.normalizedId` strips everything
  except letters/digits lowercased so `"Vic H2C"` and `"vic-h2c"` match across app and relay.

## AMS, Inventory & Scanning

- **`assign` vs. `configure`.** NozzleCast assigns inventory spools to AMS slots and deliberately
  never calls Bambuddy's physical slot-configure endpoint. `MaterialFamily` warns on mismatched
  assignments (comparing the first space/hyphen token so `"PLA Matte"` matches `"PLA"` without
  `"Support for PLA"` matching `"PLA"`), and the assign flow notes when Developer LAN mode is off.
- **Dynamic `InventoryBackend`.** `BambuddyApiClient.inventoryBackend()` checks
  `/api/v1/spoolman/status` (falling back to `/api/v1/spoolman/inventory/spools` on 401/403) and
  keeps the prior backend on 5xx/network outages (`serverAnswered`).
- **PrintBuddy servers are tolerated, not supported.** The PrintBuddy fork of Bambuddy sends a
  `provider` per printer (`BambuddyPrinterDto.provider`, mapped to `Printer.isBambuProvider`; a
  missing value means Bambu). The "Re-read RFID" long-press is ignored for non-Bambu printers,
  because the slot-refresh route is Bambu-only. A 404 from `/printers/{id}/cover` is remembered per
  printer for the server connection (`AppStore.printersWithoutCover`) so it isn't re-requested on
  every refresh, and the notification then has no cover image (never the live camera snapshot).
  There is no SpoolBuddy or queue "Start now" UI on Android, so nothing else needs hiding.
- **`Spool.material` is a raw `String`.** Bambuddy accepts arbitrary material strings, so
  `FilamentMaterial` is only a coarse helper, never the source of truth.
- **Bambuddy 1.3.0 queue holds & per-print verdicts.** `QueueStartFilamentHoldException` parses
  409 `unmatched_filament` / `insufficient_filament` responses (`Print Anyway`), and
  `PrintRecord.markingVerdictEligibility` follows `deleted_archive_ids != null` for per-print
  verdict eligibility.
- **Direct MIFARE Classic NFC + bundled ML Kit (v1).** v1 omits Home Screen widgets and SpoolBuddy
  WebSocket mode in favor of:
  - `core/scan`: `FilamentCode`, `FilamentLabelReader`, `FilamentTitleParser`,
    `FilamentDatabaseClients`, and `BambuRfidParser` (HKDF-SHA256 16-sector Key A derivation from
    the tag UID using Bambu's salt + `"RFID-A\0"` context, parsing blocks `1, 2, 4, 5, 6, 9, 16`).
  - `app/scan` & `app/ui/scan`: `CameraScannerPreview` (CameraX `1.4.2`), `LabelImageAnalyzer`
    (bundled on-device ML Kit `barcode-scanning:17.3.0` and `text-recognition:16.0.1` — zero Play
    Services required), and `NfcSpoolReader` (direct Android `MifareClassic` reading with fallback to
    `GenericTag` UID-only linking via `AppStore.linkTag`).
- **Terminology.** Jobs the printer downloads from an `https://` link (MakerWorld, Handy, Studio)
  are always called **"HTTPS-dispatched prints"** in code, comments, logs, PRs, and UI text —
  never "cloud prints".
