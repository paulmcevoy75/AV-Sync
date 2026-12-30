# AV Sync

Film with your phone, record the sound properly on something else, and AV Sync puts the good sound on the video, lined up automatically.

## Download

| For | Download | How to start |
|---|---|---|
| **Android phone** (Android 7 or later) | [AVSync-2.4.apk](https://github.com/paulmcevoy75/AV-Sync/releases/download/v2.4/AVSync-2.4.apk) | Open the file on your phone and tap Install. Allow installing from your browser if asked. |
| **Windows** | [AVSync-Windows-1.1.zip](https://github.com/paulmcevoy75/AV-Sync/releases/download/v2.4/AVSync-Windows-1.1.zip) | Right-click the zip and choose Extract All, then double-click `AVSync-Computer.exe`. If Windows warns you, choose More info, then Run anyway. |
| **Mac** (macOS 13 or later) | [AVSync-Mac-1.1.zip](https://github.com/paulmcevoy75/AV-Sync/releases/download/v2.4/AVSync-Mac-1.1.zip) | Follow the READ ME inside. **Not tested on a Mac yet.** Needs FFmpeg installed separately. |
| **iPhone** | Nothing to install | Run the Windows or Mac version, click **Switch on phone access**, and point the iPhone's camera at the code. Both must be on the same Wi-Fi. Not tested on a real iPhone yet. |

## How to use it

1. Choose the phone video.
2. Choose the separate sound recording.
3. Tap **Sync & Mux** (Android) or **Sync** (computer), check the preview, then save.

Your original files aren't changed, unless you choose "Replace original" in the Android app. Everything runs on your own phone or computer.

Once a day the app asks GitHub for the newest version number, and shows a small note if there's a newer one. It sends nothing about you or your files, and never downloads or installs anything itself. Untick **Check for new versions** at the bottom of the screen to switch it off.

## Licence

[MIT](LICENSE). The libraries it uses keep their own licences; see [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).

# For developers

You only need this part to change or build AV Sync yourself. The Android app is in `app/` and the computer version is in `computer/`.

## Build the computer version

Use [Go](https://go.dev) 1.24 or later:

    cd computer
    go build -ldflags "-H windowsgui" -o AVSync-Computer.exe .    (Windows)
    go run ./macpackage AVSync-Mac.zip                            (Mac app for Apple and Intel chips; not tested on a Mac yet)
    go build -o avsync-computer .                                 (Linux, not tested yet)

It needs [FFmpeg](https://ffmpeg.org), either in the same folder or installed on the computer. Run the tests with `go test ./...`.

Only the computer itself can open the screen until you click **Switch on phone access**. Phones then need the code shown on the computer. The connection is ordinary HTTP, so use it only on a network you trust.

## Build the Android app

With JDK 17, the Android SDK (platform 35) and Gradle 9.5 or later installed:

    gradle :app:assembleDebug

## Releases and the update check

Each app reads its newest version from the file names in the latest release, so every release must hold all three files, named `AVSync-<version>.apk`, `AVSync-Windows-<version>.zip` and `AVSync-Mac-<version>.zip`. Leave the update check out of any app store version.

## Signing

Builds are signed with your own Android debug key, so an APK you build can't install over one signed with a different key. Uninstall the other one first.

## Review notes

- The project uses FFmpegKit Maintained 8.1.7, whose Android native libraries are built with 16 KB ELF alignment. Its Java package and API remain compatible with the app code.
- Any offset is found, as long as the recordings overlap by at least a quarter of the shorter one, so a short clip inside a long computer recording is handled. Silent tracks are rejected.
- The app requires Android 7.0 (API 24) or newer. It does not request broad storage access; it uses Android's document picker.
- End-to-end tests live in `app/src/androidTest`. Run them on a device or emulator with `gradle :app:connectedDebugAndroidTest`.

# Changes

## Computer version 1.2

- A small "Version X is available" note when there's a newer version, checked at most once a day, with a switch to turn it off. It only links to the download page.

## Android v2.5

- The same new-version note and switch.

## Computer version 1.1

- The same small tip card, on the computer's own screen only, and a "Support AV Sync" link.

## Computer version 1.0

- First version, for Windows and Mac, with access from a phone on the same Wi-Fi.

## Android v2.4

- A small tip card can appear in the corner after saving a video, once you've used the app on five different days. "Maybe later" waits two months; "Don't ask again" stops it for good. It never shows while a video is playing.
- "Support AV Sync" link at the bottom of the screen.

## Android v2.3

Bug fixes only; nothing new to learn.
- Old synced previews are cleaned up. Each Sync & Mux left a full-size copy (often hundreds of MB) in the app's storage that was never deleted.
- The cached copy made while saving is deleted once the save finishes.
- Picking a new video or audio while the preview was updating to a new volume could bring the old video back as the output. Fixed.
- A file received from the computer during a sync or save no longer swaps the audio mid-job; it waits in the Received list.
- The player pauses when you leave the app instead of playing on in the background.
- Turning the phone while recording no longer stops the recording, and turning it while watching no longer sends the player back to the start.

## v2.2

- Player controls stay inside the video when scrolling (TextureView).
- "Original audio" checkbox next to Output for comparing.
- Volume and limiter changes update the preview automatically; no Apply button.
- Video file size choices show the size of each option; 540p added; 1080p is the default.

## v2.1

- New player (Media3) with a Synced audio / Phone audio switch that keeps your place, for comparing.
- File size when saving or sharing: Original, 1080p or 720p, made with the phone's own video encoder; audio unchanged.

## v2.0

- Record video in the app (front/back camera, zoom); saved to DCIM/Camera so it shows in Google Photos.
- Volume modes: Pristine (default, loudest with no limiter), Match video, As recorded; the screen says when the limiter would act.
- Save to Photos, Save to Drive or folder, or both. A details dialog fills in artist (remembered), date (recording date), title and tags.
- Photos copies are saved in the original video's folder; optional "Replace original" moves the original to the trash (with confirmation).
- The Drive/folder save screen opens in the last folder used.
- Receive from computer: a web page on the phone for sending audio over Wi-Fi from any browser.
- "Newest recording … Yes, use it" suggestion for the audio folder and received files.

## v1.9

- Default audio folder: chosen once, remembered, and its audio files are listed newest first.
- Pick from Google Drive opens the Drive app picker; Other location opens the file browser.

## v1.8

- Pick video opens Google Photos (falls back to the Android photo picker); "Browse files instead" keeps the file browser.

## v1.7

- Title and tags fields, written into the saved video; the title is also the file name.
- Save to Photos: saves to Movies/AV Sync in the gallery with the original recording date.
- Save to Drive or folder: system save screen, so any Drive folder can be chosen.

## v1.6

- Built-in player for the synced video.
- Auto volume: the computer audio is brought to -14 LUFS (normal video loudness) with a limiter so peaks do not clip.
- Volume slider (−10 to +30 dB) with Apply, which re-saves the video without re-syncing.

## v1.5

- Every build is signed with the same key, so updates install over the previous version.

## v1.4

- Fixed the crash on Sync & Mux: added the missing smart-exception-java library that FFmpegKit needs.

## v1.3

- Errors are shown on screen instead of closing the app; a problem report is kept for the next launch.
- Automated emulator test of the full Sync & Mux flow on every push.

## v1.2

- Version number shown in the app title.

## Fixes (v1.1)

- Screen state and the running job now live in a ViewModel, so rotating the phone, switching dark mode or briefly leaving the app no longer kills the job or wipes the result.
- Offset search is no longer capped at ±2 minutes; "Match strength" is now a real 0–1 correlation score, with a warning when it is weak.
- FFmpeg is called with an argument list instead of a quoted string, and the output is capped to the video's length instead of relying on `apad` + `-shortest`.
- Output audio is resampled to 48 kHz, so 88.2/96/192 kHz computer recordings no longer make the AAC encoder fail.
- Only the first video stream is copied, and output uses `+faststart`.
- Clear messages for: video with no audio track, silent file, too-short files, out of storage, out of memory, lost file permission.
- Temporary copies of the inputs (which can be gigabytes) are deleted after every run.
- FFT twiddle factors are computed in double precision; the old float recurrence drifted on long recordings.
- Added a Cancel button; file pickers are filtered to video/audio files; Share no longer crashes if no app can handle it.
