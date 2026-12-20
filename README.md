# Canon USB Print (iR3225 / iR3235)

Lightweight, offline-first **Android app (Kotlin + Jetpack Compose, `minSdk 26`)** for printing **PDF, Word (`.doc`/`.docx`), and PowerPoint (`.ppt`/`.pptx`)** directly to a **Canon imageRUNNER iR3225 / iR3235** over **USB OTG** — zero ads, zero cloud, strict duplex orientation handling.

## Key Features
- **Strict Duplex Orientation Rules (`PrintModels.kt`):**
  - **Landscape (`width > height`) → `@PJL SET BINDING=SHORTEDGE`** (flip left-to-right like a book, back side stays right-side up).
  - **Portrait (`height >= width`) → `@PJL SET BINDING=LONGEDGE`**.
  - **Single-Sided → `@PJL SET DUPLEX=OFF`**.
  - **180° Even-Page Failsafe Toggle:** Rotates every even-indexed page (`pageIndex % 2 == 1`) by `180°` in software before encoding — guarantees upright back pages even on older firmware revisions.
  - **Visual Duplex Preview Diagram:** Front/Back sheet preview with dashed binding edge and flip arrow.
- **Offline Document Pipeline (`OfficeToPdfConverter.kt`):**
  - `.pdf` → Direct ingestion into `cacheDir`.
  - `.docx` → Zero-bloat OOXML `ZipFile` + `XmlPullParser` → Android `PdfDocument` (headings, bold/italic, bullets, tables, page breaks, inline images).
  - `.pptx` → Zero-bloat OOXML → `PdfDocument` (one slide per page, preserves slide aspect ratio/landscape, positioned text boxes & embedded images).
  - `.doc` / `.ppt` → Legacy OLE2 text-run extraction fallback with non-fatal fidelity notice.
- **Direct USB OTG Streaming (`UsbPrinterManager.kt`):**
  - USB Printer Class (`0x07`) + Canon vendor ID (`0x04A9`) filter in `res/xml/device_filter.xml`.
  - Permission `BroadcastReceiver` (`RECEIVER_NOT_EXPORTED` + `FLAG_MUTABLE`).
  - Streams raw job bytes to `BULK OUT` in `16 KB` chunks on `Dispatchers.IO` with cancellation & mid-job disconnect handling.
- **PCL 5e / PostScript / Raw PDF Encoder (`PclRasterEncoder.kt`):**
  - Default **PCL 5e Raster + TIFF PackBits (`*b2M`)** at 300 DPI (selectable 150/200/300 DPI).
  - Toggleable **Text Threshold** vs. **Floyd-Steinberg Dithering**.
  - Advanced Settings toggle: **PCL 5e** (default), **PostScript Level 2**, or **Raw PDF Direct** + **Export `.PRN` Test File**.
  - Strict PJL wrapper ending with `\x1B%-12345X@PJL EOJ\r\n\x1B%-12345X`.
  - **Immediate `bitmap.recycle()`** after encoding each page to prevent `OutOfMemoryError` on large PDFs.

## Build & Install
```powershell
$env:JAVA_HOME="C:\Users\parth\.gradle\jdks\temurin-17\jdk-17.0.20.1+1"
.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon
adb install -r app\build\outputs\apk\debug\app-debug.apk
```
