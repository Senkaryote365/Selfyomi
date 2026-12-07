<div align="center">

# Selfyomi Beta

### Mobile-Native Manga, Comic & Motion-Picture Reader for Android

An open-source Android fork of [Mihon](https://github.com/mihonapp/mihon) (Tachiyomi lineage) built to play **motion pictures natively inside chapters** — including mixed image and video panels packed inside `.cbz` archives, local directories, downloaded chapters, and online streams.

*Requires Android 8.0 (API 26) or higher.*

</div>

---

## Why Selfyomi Beta?

Standard Tachiyomi / Mihon forks filter chapter pages strictly through static image decoders and reject video files inside `.cbz` archives or folders. **Selfyomi Beta** extends the archive, directory, download, and reader pipelines so motion clips and animated panels play inline right beside manga/comic pages.

## Key Features

- **Native In-Chapter Motion Playback** (`TextureView` + hardware `MediaPlayer`):
  - **Video containers**: `.mp4`, `.m4v`, `.webm`, `.mkv`, `.mov`, `.3gp` (by filename or ISO-BMFF / EBML magic-byte sniffing)
  - **Animated images**: `.gif`, multi-frame `.webp` & `.heif` (Android 9+), and animated `.avif` (Android 12+)
- **Archive & Mixed-Format Chapters**:
  - Reads `.cbz`, `.zip`, `.cb7`, `.cbr`, and local folders containing mixed static images + motion videos in natural sort order while skipping metadata files (`ComicInfo.xml`, `.nomedia`)
  - Lazily extracts archive video streams via bounded cache (`ReaderMotionCache`) and plays local folder / downloaded video URIs directly without loading large videos into RAM
- **Reader Integration**:
  - Works in **Webtoon / Long Strip**, **Continuous Vertical**, and **Paged** (`LTR`, `RTL`, `Vertical`) viewers with automatic fallback from the experimental WebGPU image renderer when chapters contain video
  - Aspect-ratio-aware sizing, seamless looping, play/pause + session-wide mute controls, bottom progress bar, color-filter compatibility, and automatic pause/resume on scroll, page change, or app backgrounding
  - Supports **Save** (`MediaStore.Video.Media`), **Share** (`video/*`), and **Set as cover** (extracts a keyframe from video pages; `LocalSource` cover discovery continues picking static images cleanly)

## Building & Testing

```powershell
# Run formatting/lint checks, unit tests, migration checks, and build debug APKs
.\gradlew.bat spotlessCheck testDebugUnitTest verifySqlDelightMigration assembleDebug
```

Debug APKs are generated under `app/build/outputs/apk/debug/` (`app-arm64-v8a-debug.apk`, `app-universal-debug.apk`, etc.).

## Repository Highlights

- `core/common/.../util/system/MediaUtil.kt` & `ImageUtil.kt` — case-insensitive media detection and video container sniffing
- `app/.../ui/reader/loader/` — `ChapterMediaSelector`, `ArchivePageLoader`, `DirectoryPageLoader`, `DownloadPageLoader`, `HttpPageLoader`, `ReaderMotionCache`
- `app/.../ui/reader/viewer/` — `ReaderVideoView`, `MotionPlaybackState`, `ReaderPageImageView`, and `PagerViewer` / `WebtoonViewer` lifecycle sync

## Attribution & License

Selfyomi Beta is forked from [Mihon](https://github.com/mihonapp/mihon) under the Apache License, Version 2.0, with distinct `applicationId` (`app.selfyomi.beta`), branding (`Selfyomi Beta`), and disabled upstream update checks.

```
Copyright © 2015 Javier Tomás
Copyright © 2024 Mihon Open Source Project

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```
