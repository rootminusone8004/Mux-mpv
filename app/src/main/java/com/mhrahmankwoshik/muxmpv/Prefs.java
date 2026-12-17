package com.mhrahmankwoshik.muxmpv;

import android.content.Context;
import android.content.SharedPreferences;

/** The few settings the player reads. */
final class Prefs {
    private static final String FILE = "mux_mpv";
    private static final String VIDEO_DELAY_MS = "video_delay_ms";
    private static final String PIP = "pip";
    private static final String SUBTITLES = "subtitles";

    private final SharedPreferences prefs;

    Prefs(Context context) {
        prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** Positive values show the picture later than mpv's sound. */
    int videoDelayMs() {
        return prefs.getInt(VIDEO_DELAY_MS, 0);
    }

    void setVideoDelayMs(int ms) {
        prefs.edit().putInt(VIDEO_DELAY_MS, ms).apply();
    }

    boolean pip() {
        return prefs.getBoolean(PIP, true);
    }

    void setPip(boolean on) {
        prefs.edit().putBoolean(PIP, on).apply();
    }

    boolean subtitles() {
        return prefs.getBoolean(SUBTITLES, true);
    }

    void setSubtitles(boolean on) {
        prefs.edit().putBoolean(SUBTITLES, on).apply();
    }
}
