package com.niooon.opencodetermux;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;

/**
 * Talks to the official Termux app through its public RUN_COMMAND API. All shell work
 * (installing opencode, running the HTTP server) happens inside Termux, never in this app.
 */
public final class TermuxBridge {

    public static final String TERMUX_PACKAGE = "com.termux";
    public static final String RUN_COMMAND_PERMISSION = "com.termux.permission.RUN_COMMAND";

    public static final String ID_CHECK = "check";
    public static final String ID_INSTALL = "install";

    private static final String RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService";
    private static final String ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND";

    private static final String EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH";
    private static final String EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS";
    private static final String EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR";
    private static final String EXTRA_RUNNER = "com.termux.RUN_COMMAND_RUNNER";
    private static final String EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND";
    private static final String EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION";
    private static final String EXTRA_COMMAND_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL";
    private static final String EXTRA_COMMAND_DESCRIPTION = "com.termux.RUN_COMMAND_COMMAND_DESCRIPTION";
    private static final String EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT";

    private static final String RUNNER_APP_SHELL = "app-shell";
    private static final String RUNNER_TERMINAL_SESSION = "terminal-session";

    private static final String BASH = "/data/data/com.termux/files/usr/bin/bash";
    private static final String HOME = "/data/data/com.termux/files/home";

    private static final String RESULT_ID_EXTRA = "com.niooon.opencodetermux.RESULT_ID";
    private static final String RESULT_ACTION_PREFIX = "com.niooon.opencodetermux.RUN_RESULT.";

    private TermuxBridge() {
    }

    public static boolean isTermuxInstalled(Context context) {
        try {
            context.getPackageManager().getPackageInfo(TERMUX_PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    public static boolean hasRunCommandPermission(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        return context.checkSelfPermission(RUN_COMMAND_PERMISSION)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean openTermux(Context context) {
        Intent intent = context.getPackageManager().getLaunchIntentForPackage(TERMUX_PACKAGE);
        if (intent == null) {
            return false;
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean openTermuxDownload(Context context) {
        Intent intent = new Intent(Intent.ACTION_VIEW,
                Uri.parse("https://github.com/termux/termux-app/releases/latest"));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static PendingIntent createResultPendingIntent(Context context, String id) {
        Intent intent = new Intent(context, RunResultReceiver.class);
        intent.setAction(RESULT_ACTION_PREFIX + id);
        intent.putExtra(RESULT_ID_EXTRA, id);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        return PendingIntent.getBroadcast(context, id.hashCode(), intent, flags);
    }

    /**
     * Runs a capture-able background command in Termux (used for setup checks and installs).
     * The result is delivered to {@link RunResultReceiver}.
     */
    public static void runBackground(Context context, String label, String script,
                                     PendingIntent resultIntent) {
        Intent intent = baseIntent(label, script, RUNNER_APP_SHELL);
        intent.putExtra(EXTRA_BACKGROUND, true);
        intent.putExtra(EXTRA_PENDING_INTENT, resultIntent);
        startTermuxService(context, intent);
    }

    /**
     * Starts a long-running terminal session in Termux (used for the opencode HTTP server).
     */
    public static void startServer(Context context, String label, String script) {
        Intent intent = baseIntent(label, script, RUNNER_TERMINAL_SESSION);
        intent.putExtra(EXTRA_BACKGROUND, false);
        intent.putExtra(EXTRA_SESSION_ACTION, "2");
        startTermuxService(context, intent);
    }

    private static Intent baseIntent(String label, String script, String runner) {
        Intent intent = new Intent();
        intent.setComponent(new ComponentName(TERMUX_PACKAGE, RUN_COMMAND_SERVICE));
        intent.setAction(ACTION_RUN_COMMAND);
        intent.putExtra(EXTRA_COMMAND_PATH, BASH);
        intent.putExtra(EXTRA_ARGUMENTS, new String[]{"-c", script});
        intent.putExtra(EXTRA_WORKDIR, HOME);
        intent.putExtra(EXTRA_RUNNER, runner);
        intent.putExtra(EXTRA_COMMAND_LABEL, label);
        intent.putExtra(EXTRA_COMMAND_DESCRIPTION, "OpenCode Termux setup command");
        return intent;
    }

    private static void startTermuxService(Context context, Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }
}
