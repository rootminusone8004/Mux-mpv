# Changelog

All notable changes to the **Mux-mpv** project will be documented in this file.

## [1.0.0] - 2026-12-17
### Added
- **Video for Termux mpv.** Run `mpv video.mp4` in Termux and the picture opens in Mux-mpv. mpv keeps the sound and stays in charge of the clock, pause, speed and playlist; the app plays the same file muted and keeps in step with it.
- **Opens only for video.** An mpv hook (`~/.config/mpv/scripts/mux-mpv.lua`) starts the app when a file with a real video track loads. Audio files, cover art and still images stay in the terminal. Moving on to an audio file closes the app; the next video opens it again.
- **Controls that drive mpv:** play/pause, seek bar, ±10 s (also double-tap the sides), previous/next in the playlist, speed, quit mpv. Pausing, seeking or changing speed in the terminal shows up in the app at once.
- **Sync:** the picture stays within a few tens of milliseconds of mpv's sound. After a seek mpv waits a moment for the picture so both resume together.
- **Closing the app pauses mpv**, so the sound doesn't carry on without the picture. Resume mpv in Termux and the app comes back at that point, with sound and picture starting together. Quitting mpv closes the app. (`pause_on_close=no` in `~/.config/mpv/script-opts/mux-mpv.conf` keeps mpv playing instead.)
- Picture-in-picture when you leave the app, subtitles from mpv, a video delay setting, and orientation that follows the video.
- Local files are read through Termux, network streams and yt-dlp sources open directly (fragmented DASH formats excepted).
- **Setup screen** that checks Termux, the permission, allow-external-apps, mpv and socat, and installs or updates the hook.
