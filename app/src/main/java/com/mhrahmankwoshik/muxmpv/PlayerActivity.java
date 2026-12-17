package com.mhrahmankwoshik.muxmpv;

import android.annotation.SuppressLint;
import android.app.PictureInPictureParams;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Rational;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.SeekBar;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.lifecycle.Lifecycle;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.exoplayer.ExoPlayer;

import com.mhrahmankwoshik.muxmpv.databinding.ActivityPlayerBinding;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Shows the video of whatever Termux mpv is playing.
 *
 * <p>mpv is the master: it plays the sound and owns the clock, pause, speed and playlist.
 * This activity plays the same file muted, without audio decoding, and keeps it in step
 * with mpv's {@code playback-time}: small drifts are absorbed by nudging the playback
 * speed, large ones by seeking. Every control is sent to mpv, never applied locally first,
 * so mpv and the picture can't disagree for long.
 */
public class PlayerActivity extends AppCompatActivity implements MpvBridge.Listener {

    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_TOKEN = "token";
    public static final String EXTRA_RESUME = "resume";

    private static final long POLL_MS = 200;
    private static final long CONTROLS_TIMEOUT_MS = 3500;
    private static final long READY_TIMEOUT_MS = 12_000;
    /** Drift beyond this, seen twice in a row (or once beyond HOLD_NOW_MS), holds mpv. */
    private static final long HOLD_DRIFT_MS = 300;
    private static final long HOLD_NOW_MS = 1500;
    private static final long HOLD_TIMEOUT_MS = 3000;
    private static final long SOFT_DRIFT_MS = 35;
    private static final long PAUSED_DRIFT_MS = 80;
    private static final long SETTLE_MS = 250;
    private static final long SEEK_TIMEOUT_MS = 3000;
    /** A report further than this from our clock is a real jump (seek), not jitter. */
    private static final double CLOCK_JUMP_MS = 400;
    /**
     * mpv's playback-time advances in audio-buffer steps (~250 ms on Android) and can repeat
     * a value, so a report is never ahead of the true clock but may lag it. Reports ahead of
     * our clock are therefore trusted much more than reports behind it.
     */
    private static final double CLOCK_GAIN_AHEAD = 0.5, CLOCK_GAIN_BEHIND = 0.05;
    private static final double[] SPEEDS = {1.0, 1.25, 1.5, 2.0, 0.5, 0.75};

    // observe_property ids
    private static final int OBS_PAUSE = 1, OBS_SPEED = 2, OBS_TITLE = 3, OBS_DURATION = 4,
            OBS_SUB = 5, OBS_PL_POS = 6, OBS_PL_COUNT = 7, OBS_SEEKING = 8, OBS_CACHE = 9;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private ActivityPlayerBinding b;
    private ExoPlayer player;
    private MpvBridge bridge;
    private Prefs prefs;
    private GestureDetector gestures;

    // What mpv reports
    private boolean mpvPaused = true;
    private boolean mpvSeeking;
    private boolean mpvCacheWait;
    private double mpvSpeed = 1.0;
    private double mpvDuration;
    private double mpvTime;
    private long mpvTimeAt;
    private boolean haveTime;
    private int playlistPos = -1;
    private int playlistCount;
    private String mediaTitle = "";

    // Our side
    private boolean attached;
    private String currentSource;
    private boolean exoReady;
    private boolean resumeOnReady;
    private boolean firstFile = true;
    private boolean pendingResume;
    private boolean pollInFlight;
    private boolean visible;
    private boolean userSeeking;
    private long settleUntil;
    private double lastReportedMs = -1;
    private double pendingJumpErr = Double.NaN;
    private boolean seekPending;
    /** mpv is paused by us while the picture seeks to it (after a jump, e.g. a seek). */
    private boolean holding;
    private long holdStartedAt;
    private int driftStrikes;
    /** The picture ran ahead of mpv and is frozen until mpv's sound reaches it. */
    private boolean videoWaiting;
    private float appliedSpeed = 1f;
    private int videoDelayMs;
    private boolean showSubtitles = true;
    private String subtitleText = "";

    private final Runnable pollRunnable = this::pollTime;
    private final Runnable hideControlsRunnable = () -> setControlsVisible(false);
    private final Runnable readyTimeout = () -> {
        // The picture never came; don't leave mpv paused on our account.
        if (!exoReady) releaseHeldPlayback();
    };

    // ---- lifecycle -------------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        b = ActivityPlayerBinding.inflate(getLayoutInflater());
        setContentView(b.getRoot());
        prefs = new Prefs(this);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        hideSystemBars();

        player = new ExoPlayer.Builder(this).build();
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build());
        player.setVolume(0f);
        player.setRepeatMode(Player.REPEAT_MODE_OFF);
        player.addListener(playerListener);
        b.playerView.setPlayer(player);

        setupControls();
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                detach();
            }
        });

        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
        videoDelayMs = prefs.videoDelayMs();
        showSubtitles = prefs.subtitles();
        updateSubtitle();
        settleUntil = 0;
        syncTick();
    }

    @Override
    protected void onStop() {
        super.onStop();
        visible = false;
        if (player != null) player.setPlayWhenReady(false);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (bridge != null) {
            if (!exoReady) releaseHeldPlayback();
            bridge.close();
            bridge = null;
        }
        if (player != null) {
            player.release();
            player = null;
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        // Android 12+ enters PiP by itself through setAutoEnterEnabled.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && prefs.pip() && exoReady) enterPip();
    }

    @Override
    public void onPictureInPictureModeChanged(boolean inPip, @NonNull Configuration newConfig) {
        super.onPictureInPictureModeChanged(inPip, newConfig);
        if (inPip) {
            setControlsVisible(false);
        } else if (getLifecycle().getCurrentState() == Lifecycle.State.CREATED) {
            // The PiP window was dismissed rather than expanded.
            detach();
        }
    }

    // ---- session ---------------------------------------------------------------------------

    private void handleIntent(Intent intent) {
        int port = intent.getIntExtra(EXTRA_PORT, -1);
        String token = intent.getStringExtra(EXTRA_TOKEN);
        if (port < 1024 || port > 65535 || token == null || token.isEmpty()) {
            if (bridge == null) finish();
            return;
        }
        if (bridge != null) {
            bridge.close();
            bridge = null;
        }
        resetState();
        pendingResume = intent.getBooleanExtra(EXTRA_RESUME, false);
        showStatus(getString(R.string.player_waiting), null, true, false);
        bridge = new MpvBridge(port, token, this);
        bridge.start();
    }

    private void resetState() {
        handler.removeCallbacksAndMessages(null);
        mpvPaused = true;
        mpvSeeking = false;
        mpvCacheWait = false;
        mpvSpeed = 1.0;
        mpvDuration = 0;
        haveTime = false;
        lastReportedMs = -1;
        pendingJumpErr = Double.NaN;
        seekPending = false;
        holding = false;
        videoWaiting = false;
        driftStrikes = 0;
        playlistPos = -1;
        playlistCount = 0;
        mediaTitle = "";
        attached = false;
        currentSource = null;
        exoReady = false;
        resumeOnReady = false;
        firstFile = true;
        pollInFlight = false;
        subtitleText = "";
        player.stop();
        player.clearMediaItems();
        setMpvDot(R.color.status_amber);
        updateSubtitle();
    }

    @Override
    public void onAttached() {
        attached = true;
        hideStatus();
        setMpvDot(R.color.status_green);
        bridge.command("script-message", "mux-mpv-attached");
        observe(OBS_PAUSE, "pause");
        observe(OBS_SPEED, "speed");
        observe(OBS_TITLE, "media-title");
        observe(OBS_DURATION, "duration");
        observe(OBS_SUB, "sub-text");
        observe(OBS_PL_POS, "playlist-pos");
        observe(OBS_PL_COUNT, "playlist-count");
        observe(OBS_SEEKING, "seeking");
        observe(OBS_CACHE, "paused-for-cache");
        loadCurrentFile();
        pollTime();
        setControlsVisible(true);
    }

    @Override
    public void onClosed(String error) {
        bridge = null;
        if (error == null || attached) {
            // mpv quit or the socket went away: nothing left to show.
            finishAndRemoveTask();
            return;
        }
        setMpvDot(R.color.status_red);
        String detail = getString(R.string.player_no_connection_detail,
                getIntent().getIntExtra(EXTRA_PORT, 0));
        showStatus(getString(R.string.player_no_connection), detail, false, true);
    }

    /**
     * The user closed the player. The hook pauses mpv (unless its pause_on_close option is
     * off) and reopens the player when mpv is resumed in Termux.
     */
    private void detach() {
        if (bridge != null) {
            boolean held = holding || resumeOnReady || pendingResume;
            holding = resumeOnReady = pendingResume = false;
            if (held) bridge.command("script-message", "mux-mpv-detached", "held");
            else bridge.command("script-message", "mux-mpv-detached");
            bridge.closeAfterPending();
            bridge = null;
            Toast.makeText(this, R.string.player_detached, Toast.LENGTH_SHORT).show();
        }
        finishAndRemoveTask();
    }

    /** Resumes mpv if we paused it to wait for the first frame. */
    private void releaseHeldPlayback() {
        boolean resume = resumeOnReady || pendingResume || holding;
        holding = false;
        resumeOnReady = false;
        pendingResume = false;
        if (resume && bridge != null) bridge.command("set_property", "pause", false);
    }

    private void observe(int id, String name) {
        bridge.command("observe_property", id, name);
    }

    // ---- mpv events ------------------------------------------------------------------------

    @Override
    public void onEvent(JSONObject event) {
        String name = event.optString("event");
        switch (name) {
            case "property-change":
                onPropertyChange(event.optInt("id"), event.opt("data"));
                break;
            case "file-loaded":
                loadCurrentFile();
                break;
            case "seek":
            case "playback-restart":
                pollTime();
                break;
            case "shutdown":
                finishAndRemoveTask();
                break;
            default:
                break;
        }
    }

    private void onPropertyChange(int id, Object data) {
        switch (id) {
            case OBS_PAUSE:
                anchorTime();
                mpvPaused = Boolean.TRUE.equals(data);
                b.btnPlayPause.setImageResource(mpvPaused ? R.drawable.ic_play_arrow : R.drawable.ic_pause);
                updatePipParams();
                pollTime();
                break;
            case OBS_SPEED:
                anchorTime();
                mpvSpeed = data instanceof Number ? ((Number) data).doubleValue() : 1.0;
                b.btnSpeed.setText(getString(R.string.speed_value, formatSpeed(mpvSpeed)));
                break;
            case OBS_TITLE:
                mediaTitle = data instanceof String ? (String) data : "";
                b.tvTitle.setText(mediaTitle);
                break;
            case OBS_DURATION:
                mpvDuration = data instanceof Number ? ((Number) data).doubleValue() : 0;
                b.tvDuration.setText(formatTime(mpvDuration));
                break;
            case OBS_SUB:
                subtitleText = data instanceof String ? ((String) data).trim() : "";
                updateSubtitle();
                break;
            case OBS_PL_POS:
                playlistPos = data instanceof Number ? ((Number) data).intValue() : -1;
                updatePlaylist();
                break;
            case OBS_PL_COUNT:
                playlistCount = data instanceof Number ? ((Number) data).intValue() : 0;
                updatePlaylist();
                break;
            case OBS_SEEKING:
                anchorTime();
                mpvSeeking = Boolean.TRUE.equals(data);
                if (!mpvSeeking) pollTime();
                break;
            case OBS_CACHE:
                anchorTime();
                mpvCacheWait = Boolean.TRUE.equals(data);
                break;
            default:
                break;
        }
    }

    /** Asks mpv what it is playing and loads it, unless it is already loaded. */
    private void loadCurrentFile() {
        MpvBridge br = bridge;
        if (br == null) return;
        String[] names = {"path", "stream-open-filename", "working-directory", "track-list"};
        Object[] values = new Object[names.length];
        int[] left = {names.length};
        for (int i = 0; i < names.length; i++) {
            int index = i;
            br.command((data, error) -> {
                values[index] = "success".equals(error) ? data : null;
                if (--left[0] == 0 && bridge == br) onFileInfo(values);
            }, "get_property", names[i]);
        }
    }

    private void onFileInfo(Object[] v) {
        String path = v[0] instanceof String ? (String) v[0] : null;
        String streamOpen = v[1] instanceof String ? (String) v[1] : null;
        String cwd = v[2] instanceof String ? (String) v[2] : null;
        JSONArray tracks = v[3] instanceof JSONArray ? (JSONArray) v[3] : null;
        if (path == null) return; // between files

        if (tracks != null && !hasVideo(tracks)) {
            // Audio only: mpv carries on in Termux without us.
            releaseHeldPlayback();
            finishAndRemoveTask();
            return;
        }

        String source = MpvSource.resolve(path, streamOpen, cwd);
        if (source != null && source.equals(currentSource)) return;
        currentSource = source != null ? source : "unsupported:" + path;

        // Hold mpv until the first frame is ready so sound and picture start together.
        boolean resume = firstFile ? pendingResume : !mpvPaused || resumeOnReady;
        pendingResume = false;
        firstFile = false;

        if (source == null) {
            resumeOnReady = resume;
            releaseHeldPlayback();
            player.stop();
            player.clearMediaItems();
            showStatus(getString(R.string.player_unsupported), path, false, true);
            return;
        }

        hideStatus();
        resumeOnReady = resume;
        if (resume && !mpvPaused) bridge.command("set_property", "pause", true);
        exoReady = false;
        b.pbLoading.setVisibility(View.VISIBLE);
        player.setMediaItem(MediaItem.fromUri(Uri.parse(source)));
        player.setPlayWhenReady(false);
        player.prepare();
        if (haveTime) player.seekTo(Math.max(0, targetPositionMs()));
        handler.removeCallbacks(readyTimeout);
        handler.postDelayed(readyTimeout, READY_TIMEOUT_MS);
    }

    private static boolean hasVideo(JSONArray tracks) {
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject t = tracks.optJSONObject(i);
            if (t == null || !"video".equals(t.optString("type"))) continue;
            if (t.optBoolean("albumart") || t.optBoolean("image")) continue;
            return true;
        }
        return false;
    }

    // ---- sync ------------------------------------------------------------------------------

    private void pollTime() {
        handler.removeCallbacks(pollRunnable);
        MpvBridge br = bridge;
        if (br == null) return;
        if (pollInFlight) {
            handler.postDelayed(pollRunnable, POLL_MS);
            return;
        }
        pollInFlight = true;
        br.command((data, error) -> {
            pollInFlight = false;
            if (bridge != br) return;
            if (data instanceof Number) onMpvTime(((Number) data).doubleValue() * 1000.0);
            syncTick();
            updateProgress();
            handler.postDelayed(pollRunnable, POLL_MS);
        }, "get_property", "playback-time");
    }

    /** Folds a playback-time report into the smoothed local copy of mpv's clock. */
    private void onMpvTime(double reportedMs) {
        boolean repeated = reportedMs == lastReportedMs;
        lastReportedMs = reportedMs;
        if (!haveTime || !mpvRunning()) {
            setClock(reportedMs);
            return;
        }
        if (repeated) return; // stale: mpv hasn't written new audio since the last report
        double clock = estimateMpvMs();
        double err = reportedMs - clock;
        if (Math.abs(err) > CLOCK_JUMP_MS) {
            // Seeks arrive through the seeking state; a jump during playback is usually a
            // glitch (mpv's time dips when the speed changes), so it needs a second report.
            boolean confirmed = !Double.isNaN(pendingJumpErr) && Math.abs(err - pendingJumpErr) < CLOCK_JUMP_MS;
            pendingJumpErr = err;
            if (confirmed) {
                pendingJumpErr = Double.NaN;
                setClock(reportedMs);
            }
        } else {
            pendingJumpErr = Double.NaN;
            setClock(clock + err * (err > 0 ? CLOCK_GAIN_AHEAD : CLOCK_GAIN_BEHIND));
        }
    }

    private void setClock(double ms) {
        mpvTime = ms / 1000.0;
        mpvTimeAt = SystemClock.elapsedRealtime();
        haveTime = true;
    }

    private boolean mpvRunning() {
        return !mpvPaused && !mpvSeeking && !mpvCacheWait;
    }

    /** Moves the last known time forward to now, before a state change stops extrapolation. */
    private void anchorTime() {
        if (!haveTime) return;
        setClock(estimateMpvMs());
    }

    private long estimateMpvMs() {
        double ms = mpvTime * 1000.0;
        if (mpvRunning()) ms += (SystemClock.elapsedRealtime() - mpvTimeAt) * mpvSpeed;
        return (long) ms;
    }

    private long targetPositionMs() {
        return estimateMpvMs() - videoDelayMs;
    }

    private void syncTick() {
        if (player == null || !exoReady || !haveTime) return;
        boolean play = mpvRunning() && visible;
        long target = Math.max(0, targetPositionMs());
        long drift = player.getCurrentPosition() - target;
        long now = SystemClock.elapsedRealtime();

        if (!play || drift <= 0) videoWaiting = false;
        player.setPlayWhenReady(play && !videoWaiting);
        if (now < settleUntil) return;

        if (holding && mpvRunning()) holding = false; // someone unpaused mpv meanwhile
        if (!play) {
            setSpeed((float) mpvSpeed);
            if (Math.abs(drift) > HOLD_DRIFT_MS && !mpvPaused && visible) {
                // mpv is seeking or buffering and will run on as soon as it is done:
                // hold it there until the picture has caught up.
                startHold(target);
            } else if (Math.abs(drift) > PAUSED_DRIFT_MS) {
                seekVideo(target);
            } else if (holding && mpvPaused) {
                releaseHold();
            } else if (resumeOnReady && mpvPaused && !seekPending) {
                // The picture is ready at mpv's position: start sound and picture together.
                resumeOnReady = false;
                handler.removeCallbacks(readyTimeout);
                if (bridge != null) bridge.command("set_property", "pause", false);
            }
            if (holding && now - holdStartedAt > HOLD_TIMEOUT_MS) releaseHold();
            return;
        }
        if (drift > HOLD_DRIFT_MS && drift < HOLD_NOW_MS) {
            // Ahead: stop the picture rather than mpv's sound, until mpv catches up.
            videoWaiting = true;
            driftStrikes = 0;
            player.setPlayWhenReady(false);
            setSpeed((float) mpvSpeed);
        } else if (Math.abs(drift) > HOLD_DRIFT_MS && (++driftStrikes >= 2 || Math.abs(drift) > HOLD_NOW_MS)) {
            startHold(target);
        } else if (Math.abs(drift) > SOFT_DRIFT_MS) {
            if (Math.abs(drift) <= HOLD_DRIFT_MS) driftStrikes = 0;
            // Catch up within about a second, at most 30% off mpv's speed.
            double correction = Math.max(-0.3, Math.min(0.3, drift / 1000.0));
            setSpeed((float) (mpvSpeed * (1.0 - correction)));
        } else {
            driftStrikes = 0;
            setSpeed((float) mpvSpeed);
        }
    }

    /**
     * The picture is too far from mpv to catch up smoothly (a seek, or coming back from the
     * background). A video seek takes up to a second, during which mpv's sound would run
     * ahead, so mpv waits for the picture and both resume together.
     */
    private void startHold(long target) {
        driftStrikes = 0;
        holding = true;
        holdStartedAt = SystemClock.elapsedRealtime();
        if (bridge != null) bridge.command("set_property", "pause", true);
        seekVideo(target);
    }

    private void releaseHold() {
        if (!holding) return;
        holding = false;
        if (bridge != null) bridge.command("set_property", "pause", false);
    }

    /** Seeks the picture; drift is judged again once the new frame is on screen. */
    private void seekVideo(long positionMs) {
        player.seekTo(Math.max(0, positionMs));
        seekPending = true;
        settleUntil = SystemClock.elapsedRealtime() + SEEK_TIMEOUT_MS;
    }

    private void onSeekRendered() {
        if (!seekPending) return;
        seekPending = false;
        settleUntil = SystemClock.elapsedRealtime() + SETTLE_MS;
        syncTick();
    }

    private void setSpeed(float speed) {
        if (speed <= 0 || Math.abs(speed - appliedSpeed) < 0.005f) return;
        appliedSpeed = speed;
        player.setPlaybackParameters(new PlaybackParameters(speed));
    }

    private final Player.Listener playerListener = new Player.Listener() {
        @Override
        public void onPlaybackStateChanged(int state) {
            if (state == Player.STATE_READY && !exoReady) {
                exoReady = true;
                handler.removeCallbacks(readyTimeout);
                b.pbLoading.setVisibility(View.GONE);
                settleUntil = 0;
                if (haveTime) seekVideo(Math.max(0, targetPositionMs()));
                updatePipParams();
                // mpv is resumed by syncTick once the picture shows mpv's position.
                syncTick();
            }
            b.pbLoading.setVisibility(exoReady && state == Player.STATE_BUFFERING && mpvRunning()
                    ? View.VISIBLE : View.GONE);
        }

        @Override
        public void onRenderedFirstFrame() {
            onSeekRendered();
        }

        @Override
        public void onVideoSizeChanged(@NonNull VideoSize size) {
            if (size.width == 0 || size.height == 0) return;
            boolean landscape = size.width * size.pixelWidthHeightRatio >= size.height;
            setRequestedOrientation(landscape
                    ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    : ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT);
            updatePipParams();
        }

        @Override
        public void onPlayerError(@NonNull PlaybackException error) {
            b.pbLoading.setVisibility(View.GONE);
            exoReady = false;
            releaseHeldPlayback();
            boolean denied = error.getCause() instanceof SecurityException
                    || (error.getMessage() != null && error.getMessage().contains("Permission"))
                    || error.errorCode == PlaybackException.ERROR_CODE_IO_NO_PERMISSION;
            String detail = denied
                    ? getString(R.string.player_error_permission)
                    : error.getErrorCodeName() + (error.getCause() != null
                            ? "\n" + error.getCause().getMessage() : "");
            showStatus(getString(R.string.player_error), detail, false, true);
        }
    };

    // ---- controls --------------------------------------------------------------------------

    private void setupControls() {
        b.btnBack.setOnClickListener(v -> detach());
        b.btnStatusClose.setOnClickListener(v -> detach());
        b.btnPlayPause.setOnClickListener(v -> {
            if (holding) holding = false; // mpv is already paused; keep it that way
            else send("cycle", "pause");
            bumpControls();
        });
        b.btnRewind.setOnClickListener(v -> seekRelative(-10));
        b.btnForward.setOnClickListener(v -> seekRelative(10));
        b.btnPrev.setOnClickListener(v -> {
            send("playlist-prev");
            bumpControls();
        });
        b.btnNext.setOnClickListener(v -> {
            send("playlist-next");
            bumpControls();
        });
        b.btnQuit.setOnClickListener(v -> send("quit"));
        b.btnSpeed.setText(getString(R.string.speed_value, formatSpeed(1.0)));
        b.btnSpeed.setOnClickListener(v -> {
            int next = 0;
            for (int i = 0; i < SPEEDS.length; i++) {
                if (Math.abs(SPEEDS[i] - mpvSpeed) < 0.01) {
                    next = (i + 1) % SPEEDS.length;
                    break;
                }
            }
            send("set_property", "speed", SPEEDS[next]);
            bumpControls();
        });
        b.btnPip.setVisibility(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ? View.VISIBLE : View.GONE);
        b.btnPip.setOnClickListener(v -> enterPip());

        b.seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser && mpvDuration > 0) {
                    b.tvPosition.setText(formatTime(mpvDuration * progress / bar.getMax()));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                userSeeking = true;
                handler.removeCallbacks(hideControlsRunnable);
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                userSeeking = false;
                if (mpvDuration > 0) {
                    double seconds = mpvDuration * bar.getProgress() / bar.getMax();
                    send("seek", seconds, "absolute+exact");
                    jumpTo(seconds);
                }
                bumpControls();
            }
        });

        gestures = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(@NonNull MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapConfirmed(@NonNull MotionEvent e) {
                setControlsVisible(b.controls.getVisibility() != View.VISIBLE);
                return true;
            }

            @Override
            public boolean onDoubleTap(@NonNull MotionEvent e) {
                float third = b.root.getWidth() / 3f;
                if (e.getX() < third) seekRelative(-10);
                else if (e.getX() > 2 * third) seekRelative(10);
                else send("cycle", "pause");
                return true;
            }
        });
        // Taps are handled by the gesture detector; there is no plain click to forward.
        @SuppressLint("ClickableViewAccessibility")
        View.OnTouchListener touch = (v, e) -> gestures.onTouchEvent(e);
        b.playerView.setOnTouchListener(touch);
        b.controls.setOnTouchListener(touch);
    }

    private void send(Object... args) {
        if (bridge != null) bridge.command(args);
    }

    private void seekRelative(int seconds) {
        send("seek", seconds, "relative+exact");
        if (haveTime) {
            double t = estimateMpvMs() / 1000.0 + seconds;
            jumpTo(Math.max(0, mpvDuration > 0 ? Math.min(mpvDuration, t) : t));
        }
        bumpControls();
    }

    /** Moves the picture right away; mpv's next report confirms or corrects it. */
    private void jumpTo(double seconds) {
        setClock(seconds * 1000.0);
        if (exoReady) seekVideo(Math.max(0, targetPositionMs()));
        updateProgress();
    }

    private void setControlsVisible(boolean show) {
        if (isInPip()) show = false;
        b.controls.setVisibility(show ? View.VISIBLE : View.GONE);
        handler.removeCallbacks(hideControlsRunnable);
        if (show) {
            updateProgress();
            handler.postDelayed(hideControlsRunnable, CONTROLS_TIMEOUT_MS);
        }
    }

    private void bumpControls() {
        if (b.controls.getVisibility() == View.VISIBLE) setControlsVisible(true);
    }

    private void updateProgress() {
        if (userSeeking || b.controls.getVisibility() != View.VISIBLE || !haveTime) return;
        double now = estimateMpvMs() / 1000.0;
        b.tvPosition.setText(formatTime(now));
        b.seekBar.setProgress(mpvDuration > 0
                ? (int) Math.round(b.seekBar.getMax() * Math.min(1.0, now / mpvDuration)) : 0);
    }

    private void updatePlaylist() {
        boolean multi = playlistCount > 1;
        b.btnPrev.setVisibility(multi ? View.VISIBLE : View.GONE);
        b.btnNext.setVisibility(multi ? View.VISIBLE : View.GONE);
        b.btnPrev.setEnabled(playlistPos > 0);
        b.btnPrev.setAlpha(playlistPos > 0 ? 1f : 0.4f);
        b.btnNext.setEnabled(playlistPos >= 0 && playlistPos < playlistCount - 1);
        b.btnNext.setAlpha(b.btnNext.isEnabled() ? 1f : 0.4f);
        b.tvSubtitleLine.setText(multi
                ? getString(R.string.mpv_playlist, playlistPos + 1, playlistCount)
                : getString(R.string.mpv_termux));
    }

    private void updateSubtitle() {
        boolean show = showSubtitles && !subtitleText.isEmpty() && !isInPip();
        b.tvSubtitle.setText(subtitleText);
        b.tvSubtitle.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void showStatus(String title, String detail, boolean busy, boolean closable) {
        b.statusCard.setVisibility(View.VISIBLE);
        b.tvStatusTitle.setText(title);
        b.tvStatusDetail.setText(detail);
        b.tvStatusDetail.setVisibility(detail == null || detail.isEmpty() ? View.GONE : View.VISIBLE);
        b.pbStatus.setVisibility(busy ? View.VISIBLE : View.GONE);
        b.btnStatusClose.setVisibility(closable ? View.VISIBLE : View.GONE);
        b.pbLoading.setVisibility(View.GONE);
    }

    private void hideStatus() {
        b.statusCard.setVisibility(View.GONE);
    }

    private void setMpvDot(int colorRes) {
        b.vMpvDot.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(this, colorRes)));
    }

    private void hideSystemBars() {
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        c.hide(WindowInsetsCompat.Type.systemBars());
        c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    }

    // ---- picture-in-picture ----------------------------------------------------------------

    private boolean isInPip() {
        return isInPictureInPictureMode();
    }

    private void enterPip() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            enterPictureInPictureMode(pipParams());
            setControlsVisible(false);
            updateSubtitle();
        } catch (IllegalStateException | IllegalArgumentException ignored) {
            // PiP disabled for this app in system settings
        }
    }

    private void updatePipParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            setPictureInPictureParams(pipParams());
        } catch (IllegalStateException | IllegalArgumentException ignored) {
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.O)
    private PictureInPictureParams pipParams() {
        PictureInPictureParams.Builder builder = new PictureInPictureParams.Builder();
        VideoSize size = player != null ? player.getVideoSize() : VideoSize.UNKNOWN;
        if (size.width > 0 && size.height > 0) {
            int w = Math.round(size.width * size.pixelWidthHeightRatio);
            // Android accepts aspect ratios between 1:2.39 and 2.39:1.
            double ratio = Math.max(1 / 2.39, Math.min(2.39, (double) w / size.height));
            builder.setAspectRatio(new Rational((int) Math.round(ratio * 1000), 1000));
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(prefs.pip() && exoReady);
            builder.setSeamlessResizeEnabled(true);
        }
        return builder.build();
    }

    // ---- formatting ------------------------------------------------------------------------

    static String formatTime(double seconds) {
        if (Double.isNaN(seconds) || seconds < 0) seconds = 0;
        long s = (long) seconds;
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0
                ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, sec)
                : String.format(Locale.ROOT, "%02d:%02d", m, sec);
    }

    static String formatSpeed(double speed) {
        String s = String.format(Locale.ROOT, "%.2f", speed);
        s = s.replaceAll("0+$", "");
        return s.endsWith(".") ? s + "0" : s;
    }
}
