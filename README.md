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

If Sift is installed, choose **Find in Sift** beside a saved MP4 or MOV in Downloads. This opens the selected local video for searchable frame indexing. This command adds only the selected movie to Sift’s detailed search index. All media can list other visible files separately.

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

### Photo and video sync with Sift

Pocket and Pocket Lite 1.2 work with the separate Sift 1.3 app on macOS. Pocket Bar is optional.

1. In Sift, open **All media**. Sift finds supported files in visible personal folders and the folders you add. Select **Connect Apple Photos** to include the Mac Photos library. Give Sift access to the folders and photos you want to share.
2. Open **Pocket sync**. Leave **Share Mac photos and videos with Pocket** enabled. With a configured private relay you can also enable **Sync anywhere** to pair and sync across networks. Select **Show pairing code**.
3. In Pocket, select **Settings → Photo & video sync → Choose photos & videos**. Grant access to all photos and videos or just a selection. A single screenshot folder is also available. Choose **Scan Sift code** or import a QR image. Keep the code private. It expires in five minutes and works once.

**Browse first.** Look through either device's photos and movies. Names, sizes, dates and small previews travel first. Open a file to save its original, or choose **Save all** in the gallery menu to keep saving current and future items from the other device. Enable that separately on each device after checking free space. Originals resume in 2 MiB chunks. Source files must be accessible, including any cloud downloads. The receiving device keeps completed files when you delete a source or disconnect.

**Find it again.** Sift can send an encrypted search index through the private relay. Pocket searches received entries offline, including text, topics and indexed video moments. The file gallery can also match names, dates and available visual labels. Recognition is incremental. A file can appear before its text has been recognised. Optional smart sorting uses short masked hints and limits calls to the owner's Claude Code subscription. See the [relay notes](Relay/README.md).

**Save locations.** Android saves photos under Pictures/Sift and videos under Movies/Sift. The Mac saves them under Pictures/Pocket Media. Screenshots in supported JPEG, PNG, WebP and HEIC formats up to 32 MiB copy automatically, with incoming Mac copies under Pictures/Pocket Screenshots. Android 8 and 9 require storage access and can use the selected folder for screenshots.

Keep Sift running. Local pairing uses certificate-pinned TLS on a reachable private network. Allow local network access if prompted. With **Sync anywhere**, a private Azure mailbox queues encrypted transfers for up to 14 days. A new request for an original needs the source to come online. Background checks use Android's unmetered network scheduling and may be delayed. Use **Sync now** for a manual transfer. To stop, disconnect both devices if offline. Changing phones or editions needs a new pairing.

### In-app updates

Configured builds show **Settings → App updates** on Android and **Check for Updates…** on the Mac. Pocket verifies signed release information, the download digest, package, version and installed app signer before opening the Android installer. Pocket Bar uses Sparkle with signed feeds and archives. Installation requires your approval. The first upgrade from an older build without an updater needs a manual install.

Public builds work without private Azure configuration and leave the owner's update channel disabled. Signing keys, relay settings, user libraries and the separate Sift source stay outside this repository. The public workflows run on standard GitHub-hosted runners, including Android 9 and Android 15 emulators and a macOS build.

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
