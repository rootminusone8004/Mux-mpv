# Mux-mpv

![License: MIT](https://img.shields.io/badge/License-MIT-800000.svg)
&nbsp;&nbsp;
![release: 1.0.0](https://img.shields.io/badge/release-1.0.0-blue.svg)

<img src="fastlane/metadata/android/en-US/images/icon.png" alt="Mux-mpv" width="50">

Video for [Termux](https://termux.dev)'s `mpv` package. Run `mpv video.mp4` in Termux and the
picture opens in Mux-mpv; mpv keeps playing the sound. The app only appears when mpv plays
something with a video track — audio files stay in the terminal.

## How it works

```
Termux                                         Android
┌──────────────────────────────┐               ┌──────────────────────────────┐
│ mpv ── mux-mpv.lua (hook)    │  am start     │ PlayerActivity               │
│  │     · video track? ───────┼──────────────▶│  Media3, muted, no audio     │
│  │     · pause until ready   │               │  follows mpv's clock         │
│  └─ IPC socket ◀── socat ────┼── 127.0.0.1 ─▶│  sends controls back to mpv  │
└──────────────────────────────┘               └──────────────────────────────┘
```

1. `~/.config/mpv/scripts/mux-mpv.lua` runs inside mpv. When a file with a real video track
   loads (not cover art, not a still image) it opens mpv's JSON IPC socket, links it to the app
   on `127.0.0.1` with `socat`, and starts the player with `am start`.
2. The player accepts the connection only after it proves it knows a random token the hook put
   in the launch intent, so other apps can't pose as mpv. mpv itself never listens on TCP.
3. mpv stays the master: sound, clock, pause, speed, playlist. The player opens the same file
   through Termux's file provider (`content://com.termux.files/…`), plays it muted and keeps it
   in step with mpv's `playback-time` — small drift is absorbed by nudging the video speed;
   after a seek mpv waits briefly for the picture so both resume together.
4. Every control in the player (play/pause, seek, ±10 s, previous/next, speed, quit) is an
   mpv command. Closing the player pauses mpv; resuming mpv in Termux reopens the player at
   that point. Quitting mpv closes the player.

Also: picture-in-picture, subtitles from mpv's `sub-text`, per-video orientation, a video delay
setting, network streams and yt-dlp sources (except fragmented DASH formats).

## Setup

Install the app, open it, and follow the checklist. It can do steps 3–4 for you.

1. Grant **Run commands in Termux environment** to Mux-mpv.
2. Let Termux accept commands from apps:
   `echo 'allow-external-apps = true' >> ~/.termux/termux.properties && termux-reload-settings`
3. `pkg install mpv socat`
4. Install the hook (the app's *Install* button writes `app/src/main/assets/mux-mpv.lua` to
   `~/.config/mpv/scripts/`).

If mpv starts while Termux is in the background, Termux needs *Display over other apps*, and on
Xiaomi devices also *Display pop-up windows while running in the background*.

### Hook options

`~/.config/mpv/script-opts/mux-mpv.conf`:

```
enabled=yes          # no: keep mpv in the terminal
skip_if_display=yes  # stay out of the way when DISPLAY/WAYLAND_DISPLAY is set (Termux:X11)
connect_timeout=15   # seconds the app gets to connect
pause_on_close=yes   # no: closing the player leaves mpv playing the sound only
```

Reopen the player for the current file after closing it: add
`V script-binding mux-mpv/open` to `~/.config/mpv/input.conf`.

## Build & release

```
./gradlew testDebugUnitTest
./gradlew assembleDebug        # or assembleRelease; fastlane lanes: test, build, release, beta
```

Releases are automated: add a `## [X.Y.Z]` section to `CHANGELOG.md`, commit with the message
`vX.Y.Z` (the `.githooks/post-commit` hook bumps the README badge into that commit), and push to
`main`. GitHub Actions tests, builds the signed APK and publishes the GitHub Release. Details
and the signing secrets are in [BUILD_INFO.md](BUILD_INFO.md).

Enable the hook once per clone: `git config core.hooksPath .githooks`

Java, minSdk 24, Media3 ExoPlayer. Colours and layout follow Chessy.
