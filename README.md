# Canon USB Print (iR3225 / iR3235) — Standalone v2.5.0

Lightweight, offline-first **Android app (Kotlin + Pure Android Views, `minSdk 19` Android 4.4 KitKat → `targetSdk 35` Android 15/16)** for printing **PDF, Word (`.doc`/`.docx`), and PowerPoint (`.ppt`/`.pptx`)** directly to a **Canon imageRUNNER iR3225 / iR3235** (plus Xerox, HP, Brother, Epson, Ricoh, Kyocera, Konica Minolta, Sharp, Samsung, Lexmark) over **USB OTG** — **zero Canon Direct Connect app needed**, zero ads, zero cloud, rock-solid duplex orientation handling.

## What's New in v2.5.0
- **Settings Gear Icon:** Replaced the top-right **`SET`** text button with a crisp, resolution-independent gear icon (`GearIconDrawable`, API 19–36; highlights yellow when an update is ready).
- **Direct Green `INSTALL` Update Banner:** When a newer release is available on GitHub Releases, the top update banner shows `"New version vX.Y.Z available on GitHub Releases"` with a **green `INSTALL` button** (no `×` dismiss cross, no `"Tap SET"` text). Tapping **`INSTALL`** downloads straight into `cacheDir/updates/update.apk` with live progress, verifies ZIP + `SHA-256`, opens Android's installer, and auto-deletes the APK after updating.

## Previous v2.4.0 Highlights
- **Live Green/Red Connection Status in Header:** Replaced the `"Standalone OTG • Share • Auto-Update"` subtitle under **`CANON USB PRINT`** with a bold, unmistakable live status label: **`● Connected`** (green), **`● Tap ALLOW USB`** (yellow), **`● USB Error`** (red), or **`● Not Connected`** (red). Tap the status text anytime to open USB Diagnostics.

## Previous v2.3.0 Highlights
- **Decluttered Top Workspace:**
  - **Auto-Hidden Disconnected USB Card:** When no printer is plugged in, the entire `Disconnected / Check OTG adapter` box is hidden — leaving just a compact status dot (`●`) next to `DIAG` & `SET` (tapping opens Diagnostics). When a printer needs permission or connects, a sleek actionable bar appears automatically.
  - **Compact Loaded File Bar:** Once a document is selected or shared, the large `1. DOCUMENT / SELECT FILE` card collapses completely into a compact yellowish top bar displaying the filename, metadata, a **`SELECT`** button (to pick another PDF/DOC/DOCX/PPT/PPTX), and a **`×`** button (to clear it).
- **Large Razor-Sharp Interactive Flip Preview:**
  - Main preview boosted from `192dp` → **`380dp`** with crisp **`720px` `ARGB_8888`** active thumbnails (and `CUSTOM` cards boosted `158dp` → **`290dp`** with `320px` `RGB_565` thumbnails).
- **Dual Swipe Zones (Flip vs. Switch Physical Paper):**
  - **Double-Sided / Custom Duplex:** Tap or swipe the **center page** to flip Front ↔ Back in 3D; swipe or tap the **left/right `‹` `›` side strips** to move to the previous/next physical paper **without flipping**.
  - **Single-Sided:** Swipe left/right **anywhere** on the page to move smoothly to the next/previous page!

## Previous v2.2.0 Highlights
- **In-App GitHub Releases Updater (`AppUpdater.kt`, top-right `SET` menu):**
  - Checks `parthasdey2304/canon-usb-print` GitHub Releases automatically on launch (and on demand via **`CHECK UPDATES`**). Highlights **`SET •`** in yellow whenever a newer version is available.
  - Downloads the latest `.apk` strictly into **`cacheDir/updates/update.apk`** with live progress (`MB / MB`, `%`), verifies ZIP magic bytes + **`SHA-256`** checksum from release notes, drops `Authorization` headers on cross-host CDN redirects, and launches Android's installer safely via **`FileProvider`** (`API 19 → API 36`, plus `canRequestPackageInstalls()` prompt on API 26+).
  - **Automatic Post-Update Cache Cleanup:** On the first launch after updating (or for APKs > 24h old), **automatically deletes the downloaded `.apk`** and stale conversion temp files so the app stays ultra-lean. Includes a live **`Cache:`** readout and one-tap **`CLEAR CACHE`** button.
  - **Private Repo Note:** Never hardcodes any token in the APK. Includes an optional local-only **`Private Repo Token`** field inside Settings so private-repo releases work securely (or works zero-config if the repo is made public).

## Previous v2.1.0 Highlights
- **Three-Option Sides Selector (`SINGLE` | `DOUBLE` | `CUSTOM`):**
  - **`CUSTOM` All-Pages Flip Studio:** Displays **all pages/sheets** below the controls with real rendered thumbnails (compact `RGB_565`). Toggle **`DUPLEX SHEETS`** vs **`SINGLE SHEETS`**, switch flip axis live between **`⇄ HORIZONTAL (Book Flip)`** and **`⇅ VERTICAL (Calendar Flip)`** (updating both the 3D flip axis AND PJL `LONGEDGE`/`SHORTEDGE` binding immediately!), swipe or tap any sheet to flip Front ↔ Back in 3D, and toggle **`↻ F 180°` / `↻ B 180°`** per individual page (applied visually AND inside PCL/PS output!).
- **Animated Stack & Live Print Visualizer (`FlipSheetView.kt`):**
  - **`▶ ANIMATE ALL`** plays the physical sequence right in Preview: **Single-Sided** slides each page off the stack to reveal the next; **Double-Sided / Custom** flips each sheet horizontally or vertically to inspect the Back before sliding it off for the next sheet.
  - **Live Print Monitor:** When you tap **`PRINT NOW`**, a real-time dialog animates the exact pages/sheets being sent to the printer (Front → Flip → Back → Slide off stack), with live `KB sent`, binding readout, progress bar, and **`CANCEL PRINT`**.
- **Android Share Sheet & "Open With" (`WhatsApp`, `Google Drive`, `Gmail`, `Files`):**
  - Share any PDF, DOC, DOCX, PPT, or PPTX straight to **`Canon USB Print`** (`ACTION_SEND` + `ACTION_VIEW` with `content://`, `file://`, and `application/octet-stream` magic-byte detection!). Automatically displays the shared filename in the Document card ready to print.

## Previous v2.0.0 Highlights (Universal Standalone Engine)
- **Zero External App Dependency:** Works 100% standalone on any OTG-capable Android phone — fixes the `v1.0.0` issue where devices without Canon's Direct Connect app failed to detect or print.
- **Android 4.4 KitKat (API 19) → Android 16 Support:** Removed Jetpack Compose/Material3 (`minSdk = 26`) in favor of pure programmatic Android `View`/`Canvas` Neo-Brutalist UI with legacy `mipmap-*/ic_launcher.png` icons (`mdpi`–`xxxhdpi`), `StaticLayout` API 19–22 compat, and guarded `UsbDevice` API 21+ calls.
- **Real-Time USB Detection Across All OEM ROMs:**
  - Dual `BroadcastReceiver` registration (`RECEIVER_EXPORTED` for system `USB_DEVICE_ATTACHED`/`DETACHED`, `RECEIVER_NOT_EXPORTED` for permission on API 33+).
  - **`1200ms` foreground polling** so phones that suppress USB broadcasts still detect hot-plugs immediately.
  - Handles `UsbManager.EXTRA_DEVICE` in both `onCreate` and `onNewIntent`, refreshes in `onResume`, and **auto-requests USB permission once per newly attached device**.
- **4-Tier Universal USB Interface Selector (`UsbEndpointSelector.kt`):**
  1. USB Printer Class `0x07` Bidirectional (`protocol=2`)
  2. USB Printer Class `0x07` Unidirectional / IEEE 1284.4 (`protocol=1/3`)
  3. Generic `0x07` or Known Copier Vendor (`Canon`, `Xerox`, `HP`, `Ricoh`, etc.) `0xFF`/`0x00` `BULK OUT`
  4. Manual override (`USE` button in Diagnostics) for non-standard `BULK OUT` interfaces (always rejects hubs, HID, storage, audio, video).
- **Hardware Probing & Adaptive Chunked Streaming (`UsbPrinterManager.kt`):**
  - `claimInterface(intf, true)` with retries + `setInterface(intf)` on API 21+.
  - Non-fatal IEEE 1284 `GET_DEVICE_ID` (`MFG`/`MDL`/`CMD`) and `GET_PORT_STATUS` (`PAPER OUT` / `ERROR` / `OFFLINE`) decoding, plus `SOFT_RESET` button.
  - Adaptive chunk sizing: **`4 KB` on API 19–25** (legacy `usbfs` drivers), **`16 KB` on API 26+**, stepping down toward `maxPacketSize` across 12 retries with backoff for sleeping copiers, periodic `BULK IN` backchannel drain, and `150ms` FIFO drain pause before releasing.
- **Live USB Diagnostics & 1-Second Quick Test Page:**
  - Tap **`TEST PAGE`** to send a pure-JVM PJL-wrapped 1-page test sheet (works on KitKat API 19 through Android 16 without picking a file!).
  - Tap **`DIAG`** to inspect Android API level, `FEATURE_USB_HOST`, **every attached USB device** (VID:PID, class, interfaces, endpoints), IEEE 1284 ID, port status, OEM OTG checklist, and timestamped live event logs with **`COPY LOG`**.

## Core Printing Features (Preserved from v1.0.0)
- **Strict Duplex Auto-Binding (`PrintModels.kt`):**
  - Landscape (`width > height`) → `@PJL SET BINDING=SHORTEDGE`.
  - Portrait (`height >= width`) → `@PJL SET BINDING=LONGEDGE`.
  - Single-Sided → `@PJL SET DUPLEX=OFF`.
  - **180° Even-Page Flip Failsafe** toggle for older firmware revisions.
  - **Live Visual Duplex Preview (`DuplexDiagramView.kt`)** with Front/Back thumbnails, dashed binding edge, and flip arrow.
- **Offline Document Pipeline (`OfficeToPdfConverter.kt`):** `.pdf` direct copy, `.docx`/`.pptx` pure OOXML `ZipFile` + `XmlPullParser` → `PdfDocument`, `.doc`/`.ppt` legacy text extraction fallback.
- **PDL Encoder (`PclRasterEncoder.kt`):** Default **PCL 5e Raster + PackBits (`*b2M`)**, **Text Threshold** vs. **Floyd-Steinberg Dithering**, **PostScript Level 2**, **Raw PDF Direct**, and **`.PRN` export** with immediate `bitmap.recycle()`.

> **Android 4.4 KitKat (API 19–20) Note:** Android's native `PdfRenderer` was introduced in Android 5.0 (API 21). On API 19–20 devices, `.pdf` jobs stream directly via **Raw PDF Direct (`@PJL ENTER LANGUAGE=PDF`)**, while **Quick Test Page** uses full PCL 5e (or PS/PDF) and Office `.docx`/`.pptx` conversion uses `PdfDocument` (API 19+). Full 300 DPI PCL 5e rasterization runs natively on **Android 5.0 (API 21) → Android 16**.

## OEM OTG Troubleshooting
- **Oppo / Realme / Vivo / OnePlus:** Enable **OTG connection** in Settings (some ROMs auto-disable it after 10 minutes of inactivity).
- **Xiaomi / Redmi / Samsung:** Ensure you use a data-capable OTG adapter/cable (charge-only cables never enumerate USB devices).
- **Copier Asleep / Wedged:** Wake the Canon iR3225/iR3235 panel, or tap **`DIAG` → `SOFT RESET`**.

## Build & Install
```powershell
$env:JAVA_HOME="C:\Users\parth\.gradle\jdks\temurin-17\jdk-17.0.20.1+1"
$env:ANDROID_HOME="$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon
adb install -r app\build\outputs\apk\debug\app-debug.apk
```
