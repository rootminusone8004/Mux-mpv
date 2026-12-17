package com.mhrahmankwoshik.muxmpv;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Base64;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Talking to Termux: detection, the RUN_COMMAND service and the hook script. */
@SuppressLint("SdCardPath") // Termux's own fixed paths, not this app's
final class Termux {

    static final String PACKAGE = "com.termux";
    static final String PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND";
    static final String FDROID_URL = "https://f-droid.org/packages/com.termux/";

    static final String HOME = "/data/data/com.termux/files/home";
    static final String BASH = "/data/data/com.termux/files/usr/bin/bash";
    static final String HOOK_ASSET = "mux-mpv.lua";
    static final String HOOK_PATH = "$HOME/.config/mpv/scripts/mux-mpv.lua";

    static final String ALLOW_EXTERNAL_COMMAND =
            "mkdir -p ~/.termux && echo 'allow-external-apps = true' >> ~/.termux/termux.properties && termux-reload-settings";
    static final String PACKAGES_COMMAND = "pkg install -y mpv socat";

    /** Prints mpv=0|1, socat=0|1 and hook=&lt;version or empty&gt;. */
    static final String CHECK_SCRIPT =
            "command -v mpv >/dev/null && echo mpv=1 || echo mpv=0\n"
            + "command -v socat >/dev/null && echo socat=1 || echo socat=0\n"
            + "f=\"" + HOOK_PATH + "\"\n"
            + "if [ -f \"$f\" ]; then echo \"hook=$(sed -n 's/^-- mux-mpv-version: //p' \"$f\" | head -n 1)\"; "
            + "else echo hook=; fi\n";

    private static final String RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService";
    private static final String ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND";
    private static final String EXTRA_PATH = "com.termux.RUN_COMMAND_PATH";
    private static final String EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS";
    private static final String EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR";
    private static final String EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND";
    private static final String EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION";
    private static final String EXTRA_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL";
    private static final String EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT";

    /** Termux puts the command's outcome under this bundle extra of the pending intent. */
    static final String RESULT_BUNDLE = "result";

    private Termux() {}

    static boolean isInstalled(Context context) {
        try {
            context.getPackageManager().getPackageInfo(PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    static boolean hasRunCommandPermission(Context context) {
        return ContextCompat.checkSelfPermission(context, PERMISSION_RUN_COMMAND)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Runs {@code script} with bash in Termux.
     *
     * @param background run without a terminal; the result arrives through {@code result}
     * @return null on success, else why Android refused to start the command
     */
    static String run(Context context, String label, String script, boolean background, PendingIntent result) {
        Intent intent = new Intent(ACTION_RUN_COMMAND);
        intent.setClassName(PACKAGE, RUN_COMMAND_SERVICE);
        intent.putExtra(EXTRA_PATH, BASH);
        intent.putExtra(EXTRA_ARGUMENTS, new String[] {"-c", script});
        intent.putExtra(EXTRA_WORKDIR, HOME);
        intent.putExtra(EXTRA_BACKGROUND, background);
        intent.putExtra(EXTRA_LABEL, label);
        // Foreground sessions: open the new session and switch Termux to it.
        if (!background) intent.putExtra(EXTRA_SESSION_ACTION, "0");
        if (result != null) intent.putExtra(EXTRA_PENDING_INTENT, result);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
            return null;
        } catch (SecurityException | IllegalStateException e) {
            return e.getMessage() != null ? e.getMessage() : e.toString();
        }
    }

    /** Outcome of a background command, read from Termux's result bundle. */
    static final class Result {
        final String stdout;
        final String stderr;
        final int exitCode;
        final String errmsg;

        Result(Bundle bundle) {
            stdout = bundle != null ? bundle.getString("stdout", "") : "";
            stderr = bundle != null ? bundle.getString("stderr", "") : "";
            exitCode = bundle != null ? bundle.getInt("exitCode", -1) : -1;
            int err = bundle != null ? bundle.getInt("err", -1) : -1;
            String msg = bundle != null ? bundle.getString("errmsg", "") : "no result";
            // Termux reports err = -1 (RESULT_CODE_OK) when it ran the command.
            errmsg = err == -1 ? "" : (msg == null || msg.isEmpty() ? "error " + err : msg);
        }

        boolean ran() {
            return errmsg.isEmpty();
        }

        boolean blockedByExternalApps() {
            return errmsg.contains("allow-external-apps");
        }
    }

    // ---- hook script -----------------------------------------------------------------------

    static String hookScript(Context context) {
        try (InputStream in = context.getAssets().open(HOOK_ASSET)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (IOException e) {
            throw new IllegalStateException("missing asset " + HOOK_ASSET, e);
        }
    }

    static String hookVersion(String script) {
        Matcher m = Pattern.compile("^-- mux-mpv-version: (\\S+)", Pattern.MULTILINE).matcher(script);
        return m.find() ? m.group(1) : "";
    }

    /** A bash script that writes the hook into mpv's scripts folder. */
    static String installHookScript(Context context) {
        String b64 = Base64.encodeToString(
                hookScript(context).getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        return "set -e\nmkdir -p \"$HOME/.config/mpv/scripts\"\n"
                + "echo '" + b64 + "' | base64 -d > \"" + HOOK_PATH + "\"\n"
                + "echo installed\n";
    }

    /** The same, as a heredoc a person can paste into Termux. */
    static String manualHookCommand(Context context) {
        return "mkdir -p ~/.config/mpv/scripts && cat > ~/.config/mpv/scripts/mux-mpv.lua <<'MUX_MPV_EOF'\n"
                + hookScript(context).trim() + "\nMUX_MPV_EOF\n";
    }

    // ---- small helpers ---------------------------------------------------------------------

    static void openTermuxOrStore(Context context) {
        Intent launch = context.getPackageManager().getLaunchIntentForPackage(PACKAGE);
        Intent intent = launch != null ? launch : new Intent(Intent.ACTION_VIEW, Uri.parse(FDROID_URL));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(context, e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    static void openAppSettings(Context context) {
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.getPackageName(), null));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
        Toast.makeText(context,
                "Permissions → Additional permissions → Run commands in Termux environment → Allow",
                Toast.LENGTH_LONG).show();
    }

    static void copy(Context context, String label, String text) {
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText(label, text));
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, context.getString(R.string.copied, label), Toast.LENGTH_SHORT).show();
        }
    }
}
