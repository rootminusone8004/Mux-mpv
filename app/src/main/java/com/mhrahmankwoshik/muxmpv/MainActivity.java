package com.mhrahmankwoshik.muxmpv;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.mhrahmankwoshik.muxmpv.databinding.ActivityMainBinding;
import com.mhrahmankwoshik.muxmpv.databinding.ItemCommandBinding;
import com.mhrahmankwoshik.muxmpv.databinding.ItemSetupStepBinding;

import java.util.ArrayList;
import java.util.List;

/**
 * Setup and settings. The player itself is never opened from here: it starts only when
 * Termux mpv loads a file with video.
 */
public class MainActivity extends AppCompatActivity {

    private static final String ACTION_RESULT = BuildConfig.APPLICATION_ID + ".TERMUX_RESULT";
    private static final String EXTRA_KIND = "kind";
    private static final int KIND_CHECK = 1;
    private static final int KIND_INSTALL_HOOK = 2;

    private enum State { UNKNOWN, CHECKING, OK, WARN, BAD }

    private ActivityMainBinding b;
    private Prefs prefs;
    private String bundledHookVersion;

    private ItemSetupStepBinding stepTermux, stepPermission, stepExternal, stepPackages, stepHook;

    // Results of the last check in Termux
    private State externalState = State.UNKNOWN;
    private State packagesState = State.UNKNOWN;
    private State hookState = State.UNKNOWN;
    private String missingPackages = "";
    private boolean hookOutdated;

    private final ActivityResultLauncher<String> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (!granted && !shouldShowRequestPermissionRationale(Termux.PERMISSION_RUN_COMMAND)) {
                    Termux.openAppSettings(this);
                }
                refresh();
            });

    private final BroadcastReceiver resultReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            Termux.Result result = new Termux.Result(intent.getBundleExtra(Termux.RESULT_BUNDLE));
            int kind = intent.getIntExtra(EXTRA_KIND, 0);
            if (kind == KIND_CHECK) onCheckResult(result);
            else if (kind == KIND_INSTALL_HOOK) onInstallResult(result);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        b = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(b.getRoot());
        prefs = new Prefs(this);
        bundledHookVersion = Termux.hookVersion(Termux.hookScript(this));

        LayoutInflater inflater = getLayoutInflater();
        stepTermux = addStep(inflater, R.string.step_termux);
        stepPermission = addStep(inflater, R.string.step_permission);
        stepExternal = addStep(inflater, R.string.step_external);
        stepPackages = addStep(inflater, R.string.step_packages);
        stepHook = addStep(inflater, R.string.step_hook);

        addCommand(inflater, R.string.manual_external, Termux.ALLOW_EXTERNAL_COMMAND, Termux.ALLOW_EXTERNAL_COMMAND);
        addCommand(inflater, R.string.manual_packages, Termux.PACKAGES_COMMAND, Termux.PACKAGES_COMMAND);
        addCommand(inflater, R.string.manual_hook,
                "cat > ~/.config/mpv/scripts/mux-mpv.lua <<'MUX_MPV_EOF' …",
                Termux.manualHookCommand(this));

        b.btnOpenTermux.setOnClickListener(v -> Termux.openTermuxOrStore(this));
        b.btnRecheck.setOnClickListener(v -> {
            refresh();
            runCheck();
        });
        setupSettings();

        ContextCompat.registerReceiver(this, resultReceiver, new IntentFilter(ACTION_RESULT),
                ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        runCheck();
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(resultReceiver);
        super.onDestroy();
    }

    // ---- steps -----------------------------------------------------------------------------

    private ItemSetupStepBinding addStep(LayoutInflater inflater, int title) {
        ItemSetupStepBinding step = ItemSetupStepBinding.inflate(inflater, b.stepList, true);
        step.title.setText(title);
        return step;
    }

    private void addCommand(LayoutInflater inflater, int label, String shown, String copied) {
        ItemCommandBinding row = ItemCommandBinding.inflate(inflater, b.commandList, true);
        row.label.setText(label);
        row.command.setText(shown);
        row.copy.setOnClickListener(v -> Termux.copy(this, getString(label), copied));
    }

    private void refresh() {
        boolean installed = Termux.isInstalled(this);
        boolean permitted = installed && Termux.hasRunCommandPermission(this);

        show(stepTermux, installed ? State.OK : State.BAD,
                getString(installed ? R.string.step_termux_ok : R.string.step_termux_missing),
                installed ? 0 : R.string.action_get, v -> Termux.openTermuxOrStore(this));

        show(stepPermission, !installed ? State.UNKNOWN : permitted ? State.OK : State.BAD,
                getString(permitted ? R.string.step_permission_ok : R.string.step_permission_missing),
                installed && !permitted ? R.string.action_grant : 0,
                v -> permissionLauncher.launch(Termux.PERMISSION_RUN_COMMAND));

        if (!permitted) {
            externalState = packagesState = hookState = State.UNKNOWN;
        }

        show(stepExternal, externalState,
                getString(externalState == State.OK ? R.string.step_external_ok
                        : externalState == State.BAD ? R.string.step_external_missing
                        : externalState == State.CHECKING ? R.string.step_checking
                        : R.string.step_external_unknown),
                externalState == State.BAD ? R.string.action_fix : 0,
                v -> runInTerminal("Allow external apps", Termux.ALLOW_EXTERNAL_COMMAND, true));

        show(stepPackages, packagesState,
                packagesState == State.OK ? getString(R.string.step_packages_ok)
                        : packagesState == State.BAD ? getString(R.string.step_packages_missing, missingPackages)
                        : stateText(packagesState),
                packagesState == State.BAD ? R.string.action_install : 0,
                v -> runInTerminal("Install mpv and socat", Termux.PACKAGES_COMMAND, false));

        show(stepHook, hookState,
                hookState == State.OK ? getString(R.string.step_hook_ok)
                        : hookState == State.WARN ? getString(R.string.step_hook_old)
                        : hookState == State.BAD ? getString(R.string.step_hook_missing)
                        : stateText(hookState),
                hookState == State.BAD ? R.string.action_install
                        : hookState == State.WARN ? R.string.action_update : 0,
                v -> installHook());

        boolean ready = installed && permitted && externalState == State.OK
                && packagesState == State.OK && hookState == State.OK;
        boolean checking = externalState == State.CHECKING;
        b.tvReady.setText(ready ? "Ready: run mpv on a video in Termux"
                : checking ? getString(R.string.step_checking) : "Setup needed");
        tintDot(b.vReadyDot, ready ? State.OK : checking ? State.CHECKING : State.WARN);
    }

    private String stateText(State state) {
        return getString(state == State.CHECKING ? R.string.step_checking : R.string.step_unknown);
    }

    private void show(ItemSetupStepBinding step, State state, String subtitle, int action,
                      View.OnClickListener onAction) {
        step.subtitle.setText(subtitle);
        tintDot(step.dot, state);
        step.done.setVisibility(state == State.OK ? View.VISIBLE : View.GONE);
        if (action != 0) {
            step.action.setVisibility(View.VISIBLE);
            step.action.setText(action);
            step.action.setOnClickListener(onAction);
        } else {
            step.action.setVisibility(View.GONE);
            step.action.setOnClickListener(null);
        }
    }

    private void tintDot(View dot, State state) {
        int color;
        switch (state) {
            case OK: color = R.color.status_green; break;
            case WARN: color = R.color.status_amber; break;
            case BAD: color = R.color.status_red; break;
            case CHECKING: color = R.color.primaryOrangeLight; break;
            default: color = R.color.status_unknown; break;
        }
        dot.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(this, color)));
    }

    // ---- Termux commands -------------------------------------------------------------------

    private PendingIntent resultIntent(int kind) {
        Intent intent = new Intent(ACTION_RESULT).setPackage(getPackageName()).putExtra(EXTRA_KIND, kind);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        // Termux adds its result extras, so the intent must stay mutable.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) flags |= PendingIntent.FLAG_MUTABLE;
        return PendingIntent.getBroadcast(this, kind, intent, flags);
    }

    private void runCheck() {
        if (!Termux.isInstalled(this) || !Termux.hasRunCommandPermission(this)) return;
        String error = Termux.run(this, "Mux-mpv check", Termux.CHECK_SCRIPT, true, resultIntent(KIND_CHECK));
        if (error != null) {
            Toast.makeText(this, getString(R.string.msg_termux_failed, error), Toast.LENGTH_LONG).show();
            return;
        }
        externalState = State.CHECKING;
        if (packagesState == State.UNKNOWN) packagesState = State.CHECKING;
        if (hookState == State.UNKNOWN) hookState = State.CHECKING;
        refresh();
    }

    private void onCheckResult(Termux.Result result) {
        if (!result.ran()) {
            externalState = result.blockedByExternalApps() ? State.BAD : State.UNKNOWN;
            packagesState = hookState = State.UNKNOWN;
            if (!result.blockedByExternalApps()) {
                Toast.makeText(this, getString(R.string.msg_termux_failed, result.errmsg), Toast.LENGTH_LONG).show();
            }
            refresh();
            return;
        }
        externalState = State.OK;
        boolean mpv = false, socat = false;
        String hook = null;
        for (String line : result.stdout.split("\n")) {
            if (line.equals("mpv=1")) mpv = true;
            else if (line.equals("socat=1")) socat = true;
            else if (line.startsWith("hook=")) hook = line.substring(5).trim();
        }
        List<String> missing = new ArrayList<>();
        if (!mpv) missing.add("mpv");
        if (!socat) missing.add("socat");
        missingPackages = String.join(", ", missing);
        packagesState = missing.isEmpty() ? State.OK : State.BAD;

        if (hook == null || hook.isEmpty()) {
            hookState = State.BAD;
        } else {
            hookOutdated = !hook.equals(bundledHookVersion);
            hookState = hookOutdated ? State.WARN : State.OK;
        }
        refresh();
    }

    private void installHook() {
        String error = Termux.run(this, "Install Mux-mpv hook", Termux.installHookScript(this), true,
                resultIntent(KIND_INSTALL_HOOK));
        if (error != null) {
            Toast.makeText(this, getString(R.string.msg_termux_failed, error), Toast.LENGTH_LONG).show();
            return;
        }
        hookState = State.CHECKING;
        refresh();
    }

    private void onInstallResult(Termux.Result result) {
        if (result.ran() && result.exitCode == 0) {
            Toast.makeText(this, R.string.msg_hook_installed, Toast.LENGTH_SHORT).show();
        } else {
            String why = !result.ran() ? result.errmsg : result.stderr.trim();
            Toast.makeText(this, getString(R.string.msg_termux_failed, why), Toast.LENGTH_LONG).show();
        }
        runCheck();
    }

    /**
     * Runs a command in a visible Termux session (package installs need a terminal).
     * {@code beforePermission}: the allow-external-apps fix can't go through RUN_COMMAND
     * while that very setting blocks it, so it is copied for pasting instead.
     */
    private void runInTerminal(String label, String command, boolean beforePermission) {
        if (beforePermission) {
            Termux.copy(this, label, command);
            Toast.makeText(this, "Paste it into Termux, then come back", Toast.LENGTH_LONG).show();
            Termux.openTermuxOrStore(this);
            return;
        }
        String error = Termux.run(this, label, command, false, null);
        if (error != null) {
            Toast.makeText(this, getString(R.string.msg_termux_failed, error), Toast.LENGTH_LONG).show();
        } else {
            Toast.makeText(this, R.string.msg_sent_to_termux, Toast.LENGTH_SHORT).show();
        }
    }

    // ---- settings --------------------------------------------------------------------------

    private void setupSettings() {
        int delay = prefs.videoDelayMs();
        b.sliderDelay.setValue(Math.max(-1000, Math.min(1000, Math.round(delay / 10f) * 10)));
        b.tvDelay.setText(getString(R.string.setting_delay_value, delay));
        b.sliderDelay.addOnChangeListener((slider, value, fromUser) -> {
            int ms = Math.round(value);
            b.tvDelay.setText(getString(R.string.setting_delay_value, ms));
            if (fromUser) prefs.setVideoDelayMs(ms);
        });

        b.switchPip.setChecked(prefs.pip());
        b.switchPip.setOnCheckedChangeListener((v, on) -> prefs.setPip(on));
        b.switchSubs.setChecked(prefs.subtitles());
        b.switchSubs.setOnCheckedChangeListener((v, on) -> prefs.setSubtitles(on));
    }
}
