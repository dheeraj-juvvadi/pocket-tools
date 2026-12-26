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
- **Full** runs on ARM64. It adds a pinned yt-dlp site extractor and optional on-device Gemini Nano suggestions on supported devices. Full includes a Latin-script text recognition model for offline use. Lite downloads that model through Google Play services. Auto scan uses Pocket’s own camera and offline page detection. It asks for camera access when you start scanning. Use the manual shutter, import photos or files, and correct the corners in the page editor.

Share a link or files with Pocket, or open a file from the home screen. Tap a recent file to view it. Press and hold to see compatible tools. Pin your favourites in All tools. Try searching for “photo under 75 KB”, “300x400 0.075 MB total”, “PDF to JPG” or “remove sound from a video”. Pocket matches common phrases on the device and shows recognised limits and dimensions before opening a tool. The app follows the system appearance and has optional voices and touch feedback.

- **Photo** offers curves, a colour mixer, straightening, cropping, a histogram, film and digital looks, undo and saved presets. Choose **Export → JPEG → Fit to file size** to apply a decimal KB or MB limit to a finished edit. The encoder measures each attempt and saves the successful bytes. The film looks are original interpretations for processed sRGB images. No third-party camera profiles are included.
- **Fit to size** saves a new copy under a decimal KB or MB limit. A 50 KB upload accepts at most 49,999 bytes. With one photo, crop to fill or fit the whole image inside exact pixel dimensions. With several, choose **Each photo** or **Together**. A combined 0.073 MB limit keeps all the files below 73,000 bytes in total. For exact dimensions, Fit inside keeps the original with white margins. Crop to fill trims the edges instead. Inspect each result before saving to a folder. The single-photo JPEG tool supports up to 10 MB. For a batch, choose up to 100 photos and a limit up to 100 MB.
- **Documents** includes scanning, OCR, page ordering, merging, splitting, handwritten signatures, image conversion, compression and password protection. To open a protected document, supply its password. Sign PDF draws a visible mark on a new copy and does not certify the document.
- **Download** can preview a direct MP4 when its first frame is available in the bytes already read for format detection (Android 8.1 and newer). If Pocket detects an AAC track, you can save just the audio as M4A. This still transfers the source movie unless the site offers a separate audio stream.
- **Video** includes keyframe-aligned trimming, audio extraction, muting and frame export. The timeline uses the display density for its thumbnails. Portrait movies keep their orientation when trimmed. File support depends on the codecs in the source and on the device.
- **Other tools** include screenshot actions, a colour picker, joining scrolling screenshots with adjustable overlaps, opaque redaction, batch image processing, metadata removal, and QR code creation and reading.

If Android restarts Pocket while a save picker is open, Photo, Fit to size and the file tools can recover prepared copies from private cache. Photo also keeps the edit history and export settings. If Android clears the cached copy too, reopen the original and export again. Video editing restores the source and trim points, so keep the source available until the save finishes.

### Photo and video sync with Sift

Pocket and Pocket Lite 1.3.5 work with the separate Sift 1.4.7 app on macOS. Pocket Bar is optional.

**Excluded folders.** Sift keeps excluded locations out of discovery, folder monitoring, previews and transfers. Pocket Bar 1.2.1 checks the same local rules before offering a file to Sift or starting a download. Pocket removes withdrawn Mac items from search and discards unreferenced previews when the phone syncs. Files you saved yourself stay on the phone.

1. In Sift, open **All media**. Sift finds supported files in visible personal folders and the folders you add. Select **Connect Apple Photos** to include the Mac Photos library. Give Sift access to the folders and photos you want to share.
2. Open **Pocket sync**. Leave **Share Mac photos and videos with Pocket** enabled. With a configured private relay you can also enable **Sync anywhere** to pair and sync across networks. Select **Show pairing code**.
3. In Pocket, select **Settings → Photo & video sync → Choose photos & videos**. Grant access to all photos and videos or just a selection. A single screenshot folder is also available. Choose **Scan Sift code** or import a QR image. Keep the code private. It expires in five minutes and works once.

**Photos** opens a local movie in a full-screen player. Swipe through the library, pinch to zoom, scrub by date or search by a detail. Full-library links send catalogue entries and small previews. Pocket loads the sharper version of the open photo on an allowed network when available. A remote video may have a short, silent preview. Confirm an original to save it on Android. Originals resume in 2 MiB chunks while the source is accessible.

**Adaptive layout** gives a strong photo or video more space within its date group. Pocket uses the cached cover score and the picture’s shape. Scrolling never calls a model. Switch it off under **Photos → Library options** to keep a uniform grid.

**Save a photo.** Open a photo and tap **Save**. The button starts at **Save original**. Moving the quality, dimensions or size limit slider changes it to **Save copy** and shows the measured JPEG size. Reset restores the original option. On a remote photo, a copy uses the displayed preview. Request the original from the Mac for full resolution.

**Ready** shows verified requests and upcoming deadlines above your chosen files. If your private worker is configured, you can enable Gmail and WhatsApp separately in Sift and authorise Ready for the paired phone. Sonnet 5.6 checks the selected sources every five hours on the VM, even with both devices asleep. The two devices share one result. **Ready → Request options** shows the next check in local time. A manual refresh leaves the schedule unchanged. Open a request to see its source, matching files and upload requirements. Pocket can prepare a smaller JPEG for a size limit. You choose what to save or submit.

**Find it again.** Sift can send an encrypted search index through the private relay. Pocket searches received entries offline, including text, topics and indexed video moments. The file gallery can also match names, dates and available visual labels. Recognition is incremental. A file can appear before its text has been recognised. Optional smart sorting uses short masked hints and limits calls to the owner's Claude Code subscription. See the [relay notes](Relay/README.md).

**Visual search on Android.** After you pair a library over the Internet and enable smart Ready, open **Settings → Photo & video sync → Visual search**. This switch starts off. It sends small previews to your private worker on an unmetered connection. Claude describes each batch, and the search terms come back to the phone. Switching it off stops new batches. Existing search terms remain available offline.

**Storage.** Full-library sync never automatically publishes Mac screenshots to Android Gallery. In sync settings, choose 0, 10, 25, 50 or 100 recent Mac screenshots for browsing. The default is 25. Older items remain discoverable by search. On Android 11 and later, **Review older copies** checks transfer receipts and hashes before asking Android to move selected unchanged legacy copies to Trash. Saved originals and favourites are excluded. Files you explicitly save in Pictures/Sift, Movies/Sift or Downloads remain yours. Mac originals you request are saved in Pictures/Pocket Media.

Pocket targets 3 GB for managed private storage and checks a 5 GB ceiling for managed writes. It reserves room for search, evicts replaceable caches and retires abandoned partial transfers. Other app data, protected work in progress and files saved outside the app can take additional space.

Keep Sift running. Local pairing uses certificate-pinned TLS on a reachable private network. Allow local network access if prompted. With **Sync anywhere**, a private Azure mailbox queues encrypted transfers for up to 14 days. A new request for an original needs the source to come online. Background checks use Android's unmetered network scheduling and may be delayed. Use **Sync now** for a manual transfer. To stop, disconnect both devices if offline. Changing phones or editions needs a new pairing.

### In-app updates

Configured builds show **Settings → App updates** on Android and **Check for Updates…** on the Mac. Pocket verifies the signed feed, digest, package, version and signer before exporting an update. Choose **Save APK** and pick a location. Open the verified copy in Files to install through Android. Pocket does not request permission to install apps or read notifications. Pocket Bar uses Sparkle with signed feeds and archives. Installation requires your approval. The first upgrade from an older build without an updater needs a manual install.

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
