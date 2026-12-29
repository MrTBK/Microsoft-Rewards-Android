# Microsoft Rewards (Android)

Standalone native Android app built with Kotlin & Jetpack Compose to automate Microsoft Rewards tasks directly from your phone — no PC required.

## Features

- **Full Rewards Engine**
  - **Desktop & Mobile Searches** via rendered Chromium `WebView` search mode or HTTP fallback using localized trending queries
  - **Daily Set & More Promotions** via the Bing Rewards flyout API
  - **Punchcards & `/earn` Quests** with dynamic Next.js server-action discovery and silent `WebView` session refresh when `/earn` redirects to `login.live.com`
  - **Daily Check-In & Read to Earn** via the Microsoft Rewards mobile app API (`OAuth2` + refresh token)
  - **Streak Protection** automatic check & toggle
- **Multi-Account & Live Completion Checks**
  - Sign in to multiple Microsoft accounts (`WebView` login captures Bing, Rewards `/earn`, `login.live.com`, and mobile OAuth tokens)
  - Per-account deterministic device identity and optional **HTTP / SOCKS5 proxy**
  - **Live completion verification** in `Run All` / scheduled auto-runs so newly reset tasks (Daily Set, Read to Earn, Check-In, Searches) are never skipped due to stale cached state
- **Anti-Ban & PC-Safe Pacing**
  - Configurable Search (`45–90s`), Read to Earn (`35–75s`), Task (`15–30s`), and Account (`2–5m`) delays with a one-tap **PC Preset**
  - Automatic stop on Microsoft bot warnings, HTTP `429`/`403` rate limits, or CAPTCHA challenges
  - Optional 15-minute cooldown auto-resume
- **Scheduling, Widget & Notifications**
  - **Daily Auto-Start** using `AlarmManager` exact alarms + `BootReceiver` reboot recovery + `WorkManager` foreground service (`WakeLock` & `WifiLock`)
  - Home screen widget (`RewardsWidgetProvider`)
  - **Discord**, **Telegram**, and **ntfy** webhook run summaries
  - 7-day earnings chart, run history, and categorized logs (`System`, `Points`, `Failures`)
- **Encrypted Local Storage & Backups**
  - Accounts, cookies, and OAuth tokens stored encrypted with **Android Keystore AES-256-GCM**
  - Passphrase-encrypted vault export/import (**PBKDF2WithHmacSHA256 + AES-GCM**)

## Tech Stack

- **Language & UI:** Kotlin, Jetpack Compose, Material 3, Navigation 3
- **Background & Scheduling:** WorkManager (`CoroutineWorker`), `AlarmManager`, `BroadcastReceiver`
- **Networking & Auth:** OkHttp, Kotlinx Serialization, Android `WebView` & `CookieManager`
- **Requirements:** Android 8.0+ (`minSdk 26`, `targetSdk 36`), JDK 17 to build

## Building from Source

```bash
# Run unit tests
./gradlew testDebugUnitTest

# Build debug APK
./gradlew assembleDebug

# Build release APK (configure your own keystore or KS_PASS / KS_ALIAS / KS_KEY_PASS env vars)
./gradlew assembleRelease
```

## Download

Grab the latest APK from [Releases](https://github.com/MrTBK/Microsoft-Rewards-Android/releases).

## Support

Built by **tbk** — if this project saves you time, you can support development on [Ba9chich](https://ba9chich.com/fr/aziz_tabakh).
