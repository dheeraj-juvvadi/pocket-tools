# Pocket

Native Android tools for photos, documents and video, plus a small macOS menu bar downloader.

## Mac

Use macOS 14 or newer with Xcode command-line tools, yt-dlp and FFmpeg installed. The app looks for Homebrew executables in the standard Apple Silicon and Intel locations.

```sh
brew install yt-dlp ffmpeg
swift test --package-path Mac
./scripts/build-mac.sh
open "dist/Pocket Bar.app"
```

Click the menu bar download icon to paste or drop a link. You can also paste up to twelve full URLs together or choose a supported browser tab. Option-click pastes immediately. Choose the clip and quality before saving. Right-click for the downloads folder, settings and quit. The app follows the Mac appearance. Choose a completion sound in Settings to hear a small pop or one of the nine voices.

If Sift is installed, choose **Find in Sift** beside a saved MP4 or MOV in Downloads. This opens the selected local video for searchable frame indexing. The rest of the folder stays out of the library unless you choose to watch it.

Only save material you are allowed to keep. Pages requiring authentication, copy protection or preview-only access may be unavailable. Tests use generated local media. Internet examples are opt-in.

## Android

Requires Android 8.0 or newer. The two editions have separate package IDs and can coexist on one device.

- **Lite** uses the platform codecs, native HTTP downloads, embedded video discovery and supported HLS and DASH playlists.
- **Full** runs on ARM64. It adds a pinned yt-dlp site extractor and optional on-device Gemini Nano suggestions on supported devices. Full includes a Latin-script text recognition model for offline use. Lite downloads that model through Google Play services. Both editions can use the document camera provided by Google Play services. The app can also import photos and let you correct page corners yourself.

Share a link or files with Pocket, or open a file from the home screen. Tap a recent file to see compatible tools. Pin your favourites in All tools. Try searching for “photo under 75 KB”, “300x400 0.075 MB total”, “PDF to JPG” or “remove sound from a video”. Pocket matches common phrases on the device and shows recognised limits and dimensions before opening a tool. The app follows the system appearance and has optional voices and touch feedback.

- **Photo** offers curves, a colour mixer, straightening, cropping, a histogram, film and digital looks, undo and saved presets. Choose **Export → JPEG → Fit to file size** to apply a decimal KB or MB limit to a finished edit. The encoder measures each attempt and saves the successful bytes. The film looks are original interpretations for processed sRGB images. No third-party camera profiles are included.
- **Fit to size** saves a new copy under a decimal KB or MB limit. A 50 KB upload accepts at most 49,999 bytes. With one photo, crop to fill or fit the whole image inside exact pixel dimensions. With several, choose **Each photo** or **Together**. A combined 0.073 MB limit keeps all the files below 73,000 bytes in total. For exact dimensions, Fit inside keeps the original with white margins. Crop to fill trims the edges instead. Inspect each result before saving to a folder. The single-photo JPEG tool supports up to 10 MB. For a batch, choose up to 100 photos and a limit up to 100 MB.
- **Documents** includes scanning, OCR, page ordering, merging, splitting, handwritten signatures, image conversion, compression and password protection. To open a protected document, supply its password. Sign PDF draws a visible mark on a new copy and does not certify the document.
- **Download** can preview a direct MP4 when its first frame is available in the bytes already read for format detection (Android 8.1 and newer). If Pocket detects an AAC track, you can save just the audio as M4A. This still transfers the source movie unless the site offers a separate audio stream.
- **Video** includes keyframe-aligned trimming, audio extraction, muting and frame export. The timeline uses the display density for its thumbnails. Portrait movies keep their orientation when trimmed. File support depends on the codecs in the source and on the device.
- **Other tools** include screenshot actions, a colour picker, joining scrolling screenshots with adjustable overlaps, opaque redaction, batch image processing, metadata removal, and QR code creation and reading.

If Android restarts Pocket while a save picker is open, Photo, Fit to size and the file tools can recover prepared copies from private cache. Photo also keeps the edit history and export settings. If Android clears the cached copy too, reopen the original and export again. Video editing restores the source and trim points, so keep the source available until the save finishes.

### Screenshot sync with Sift

Pocket 1.1 and Pocket Lite 1.1 connect to Sift 1.2 on a Mac. Sift is a separate application. Pocket Bar is optional.

1. On the Mac, open **Sift → Pocket sync**. Choose **Add folder** if Sift does not yet watch the folder where the Mac saves screenshots. This picker watches screenshots directly in that folder. Click **Show pairing code**.
2. In Pocket, open **All tools → Screenshot sync** and choose the phone's Screenshots folder, typically under Pictures or DCIM. Check the folder and image count. Pairing copies existing screenshots as well as future ones.
3. Scan the QR with **Scan Sift code**. If the camera scanner is unavailable, select a saved QR image or paste the code from Sift. Keep the code private. It works once and expires after five minutes.

On Android 10 and later, new copies appear in Pictures/Sift, in Saved and on the sync screen. Android 8 and 9 write back to the chosen folder. The Mac stores incoming files in Pictures/Pocket Screenshots and indexes their contents. Deleting one copy leaves the other alone. JPEG, PNG, WebP and supported HEIC screenshots up to 32 MiB each are copied without recompression. In a mixed folder, Pocket filters by screenshot names. In a Screenshots album it includes the images directly inside. Neither path includes subfolders.

Keep Sift running on the same Wi-Fi or a reachable private IPv4 network. An active private VPN address can be included when pairing. Android verifies the certificate from the code before sending files over TLS. Bonjour can rediscover a paired Mac after its address changes on the LAN. There is no cloud copy or relay. Devices must be able to reach each other, and guest Wi-Fi can block that. Allow local network access on macOS if prompted.

With **Auto-sync** enabled, Pocket watches for changes in the foreground on unmetered networks. Android schedules background checks and may delay them. **Sync now** also works manually. To stop transferring, use **Disconnect**. When offline, disconnect on the Mac too. A new phone or a switch between Lite and Full requires a fresh pairing.

### Build and test

Use JDK 17 with Android SDK platform 37.0 and build tools 36.0.0. Set the Android SDK path in the environment or in the untracked local properties file.

```sh
./scripts/fetch-extractor.sh
cd Android
./gradlew :app:testLiteDebugUnitTest :app:testFullDebugUnitTest
./gradlew :app:assembleLiteDebug :app:assembleFullDebug
./gradlew :app:assembleLiteRelease :app:assembleFullRelease
python3 ../scripts/ci/check-apks.py
```

A Lite-only build can skip the extractor download. The release tasks produce unsigned, minified APKs. Run the device tests with a single compatible Android emulator or test device attached.

```sh
./gradlew :app:connectedLiteDebugAndroidTest
# ARM64 device
./gradlew :app:connectedFullDebugAndroidTest
```

GitHub Actions uses standard public runners. The Android jobs test both editions, inspect their release packages and run the Lite instrumentation suite on API 35. The Mac job builds the app bundle, checks its local signature and tests with generated media. The device suite uses a three-second H.264 colour chart and a rotated nine-second clip with widely spaced keyframes. Both stay in the test package. Test reports are temporary. APKs and signing keys are not published by these workflows.

### Third-party components

The application uses AndroidX, Kotlin, ZXing, Google Play services, Google Code Scanner and ML Kit. The Inter and Newsreader font licences are in the Android assets. Pocket's optional short voices and effects were generated with OpenAI Sound.

The Full edition depends on [youtubedl-android](https://github.com/JunkFood02/youtubedl-android) 0.18.1, which declares GPL-3.0 in its Maven metadata. The build fetches the [yt-dlp Unix zipapp](https://github.com/yt-dlp/yt-dlp#licensing) and verifies its checksum. It is excluded from source control. Review the licences and corresponding source obligations of all bundled components before redistributing binaries. Pocket Bar uses separately installed executables.
