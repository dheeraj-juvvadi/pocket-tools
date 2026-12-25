# Pocket

Native Android tools for photos, documents and video, plus a small macOS menu bar downloader.

## Mac

Use macOS 14 or newer with Xcode command-line tools, yt-dlp and FFmpeg installed. The app looks for Homebrew executables in the standard Apple Silicon and Intel locations.

```sh
brew install yt-dlp ffmpeg
swift test --package-path Mac
swift run --package-path Mac PocketBar
```

Click the menu bar download icon to paste a link. Option-click pastes immediately. Choose the clip and quality before saving. Right-click for the downloads folder, settings and quit.

Only save material you are allowed to keep. Pages requiring authentication, copy protection or preview-only access may be unavailable. Tests use generated local media. Internet examples are opt-in.

## Android

The Android application is in development. The project supports a native Lite build and a Full build with a local site extractor. Installation notes and measured release sizes will follow with the application sources.
