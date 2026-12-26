# Auto Hotspot｜自動基地台

[繁體中文](#繁體中文) | [English](#english)

---

<a id="繁體中文"></a>
## 繁體中文

專為 **Android 12+（實測 Android 16 / 小米 HyperOS 3，無 Root）** 設計的車用自動熱點 Android App。透過 **Tesla BLE 手機鑰匙距離感應（RSSI）**，在走近車輛時自動開啟手機個人熱點，離開車輛且**沒有其他 Wi-Fi 裝置連線**時自動關閉。

> **免責聲明**：本專案為非官方開源個人工具，與 Tesla, Inc. 無任何關聯或背書關係。

### 核心功能

- **雙模式熱點控制引擎（免 Root）**
  - **Shizuku 靜默主引擎（推薦）**：利用 Shizuku（`uid=2000`）特權 `UserService` 直接呼叫系統 `TetheringManager` 開關原生熱點，口袋鎖屏完全無感切換，並透過 `onClientsChanged` 取得精確的連線裝置數。
  - **無障礙服務自動備援**：當手機重開機後尚未啟動 Shizuku 時，自動展開控制中心並檢查／切換「個人熱點 / Hotspot」磁貼。
- **Tesla BLE 專屬車身辨識與距離門檻校正**
  - 支援解析 VCSEC Service UUID（`00000211-b2d1-43f0-9b88-960cebf8b91e`）、車身 Local Name（`S<16碼雜湊>C` / `Tesla *`）與 iBeacon（`74278bda-b644-4520-8f0c-720eaf059935`）。
  - 採用 EMA 平滑化 RSSI 與雙門檻遲滯（預設進場 `-78 dBm`／離場 `-86 dBm`），App 內提供即時訊號滑桿一鍵校正。
- **智慧工作階段與防搶開關保護**
  - **平時手動開熱點不誤關**：僅接管由 Tesla 觸發開啟的工作階段。
  - **其他裝置續連保護**：離開 Tesla 滿 45 秒（可調）時，若仍有筆電／iPad 等裝置連在熱點上會保留連線；等最後一台裝置斷線滿 60 秒（可調）後再自動補關。
  - **尊重車旁手動關閉**：在車旁手動關掉熱點後暫停自動重開，直到完全離開 Tesla 訊號範圍 120 秒後下次靠近（或點擊「恢復自動」）才重新啟用。
- **自適應低功耗背景掃描**
  - 遠離車輛時使用硬體 `ScanFilter` + `SCAN_MODE_LOW_POWER`；靠近時升級為 `SCAN_MODE_BALANCED`，並每 15 分鐘自動續約掃描。

### 安裝與 HyperOS 3 首次設定

1. 前往本專案 **Releases** 下載最新 `Auto.Hotspot.apk` 並安裝（需 Android 12 / API 31 以上）。
2. 打開 App，依「權限與環境健檢」卡片完成設定：
   - **藍牙掃描與通知權限**
   - **Shizuku 靜默主引擎**：安裝並啟動 [Shizuku](https://github.com/RikkaApps/Shizuku)，回到 App 點「授權」→「始終允許」
   - **無障礙備援引擎**：建議啟用作為重開機後的備援，並將「個人熱點 / Hotspot」磁貼放在控制中心第一頁
   - **電池省電「無限制」**：避免 HyperOS 清除背景監控服務
3. 走到車輛旁 5～10 公尺內，點「**掃描並綁定**」鎖定專屬車身信標，並視需要微調觸發 `dBm` 門檻。

### 建置與測試

需要 JDK 17 與 Android SDK（`compileSdk = 35`、`minSdk = 31`）：

```bash
./gradlew testDebugUnitTest assembleDebug
```

內含 11 項單元測試（`TeslaBleAdvertParserTest` 與 `HotspotAutomationEngineTest`），完整覆蓋 BLE 封包解析、遲滯防抖動、多裝置續連補關與手動開關防衝突情境。

---

<a id="english"></a>
## English

An Android utility designed for **Android 12+ (tested on Android 16 / Xiaomi HyperOS 3, non-root)** that automatically enables your phone's portable Wi-Fi hotspot when approaching your Tesla via **BLE phone-key proximity (RSSI)**, and disables it after you walk away **and no other Wi-Fi devices remain connected**.

> **Disclaimer**: This is an unofficial personal open-source utility and is not affiliated with, endorsed by, or sponsored by Tesla, Inc.

### Key Features

- **Dual-Mode Hotspot Control Engine (No Root)**
  - **Shizuku Silent Primary Engine (Recommended)**: Runs a privileged `UserService` (`uid=2000`) to call Android's `TetheringManager` directly for silent pocket/lock-screen hotspot toggling, and reads exact connected Wi-Fi client counts via `onClientsChanged`.
  - **AccessibilityService Fallback**: Automatically expands Quick Settings and toggles the Portable Hotspot tile if the phone rebooted and Shizuku is not running yet.
- **Tesla BLE Identification & RSSI Calibration**
  - Detects VCSEC Service UUID (`00000211-b2d1-43f0-9b88-960cebf8b91e`), vehicle Local Name (`S<16-hex>C` / `Tesla *`), and iBeacon (`74278bda-b644-4520-8f0c-720eaf059935`).
  - Uses EMA-smoothed RSSI with dual-threshold hysteresis (default enter `-78 dBm` / exit `-86 dBm`) and an in-app live calibration slider.
- **Smart Session Ownership & Anti-Conflict Guards**
  - **Never shuts off unrelated manual hotspots**: Only manages hotspot sessions initiated by Tesla proximity.
  - **Connected client protection**: If a laptop, iPad, or passenger phone is still connected after the 45s leave grace period, the hotspot stays active and auto-closes 60s (configurable) after the last client disconnects.
  - **Respects manual turn-off near the car**: Turning the hotspot off manually while near the vehicle suppresses auto-reopen until you leave BLE range for 120s (or tap Resume).
- **Adaptive Low-Power Background Scanning**
  - Uses hardware `ScanFilter` + `SCAN_MODE_LOW_POWER` while away, switches to `SCAN_MODE_BALANCED` during active tracking, and refreshes scanning every 15 minutes to avoid Android's 30-minute continuous scan throttling.

### Installation & First-Time Setup (HyperOS 3)

1. Download and install the latest `Auto.Hotspot.apk` from **Releases** (Android 12 / API 31+ required).
2. Open the app and complete the setup checklist:
   - **Bluetooth & Notification permissions**
   - **Shizuku primary engine**: Install and start [Shizuku](https://github.com/RikkaApps/Shizuku), then tap Authorize → Allow all the time inside the app.
   - **Accessibility fallback**: Recommended as a post-reboot backup; keep the Hotspot tile on the first page of Quick Settings.
   - **Battery optimization**: Set to *No restrictions* to prevent HyperOS from killing the foreground monitor.
3. Stand ~5–10 meters from your vehicle, tap **Scan & Bind** to lock onto your car's BLE beacon, and adjust the `dBm` threshold if needed.

### Build & Test

Requires JDK 17 and Android SDK (`compileSdk = 35`, `minSdk = 31`):

```bash
./gradlew testDebugUnitTest assembleDebug
```

Includes 11 unit tests (`TeslaBleAdvertParserTest` and `HotspotAutomationEngineTest`) covering BLE packet parsing, hysteresis, connected-client grace periods, and manual toggle guards.

### Tech Stack

- Kotlin + Jetpack Compose (Material 3)
- Android DataStore Preferences
- Shizuku API `13.1.5` + HiddenApiBypass `4.3`
- `AccessibilityService` Quick Settings fallback
- `connectedDevice` Foreground Service + `BootCompletedReceiver`
