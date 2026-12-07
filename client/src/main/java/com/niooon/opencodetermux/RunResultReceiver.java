package com.niooon.opencodetermux;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

/**
 * Receives captured stdout/stderr for RUN_COMMAND app-shell executions from Termux.
 */
public final class RunResultReceiver extends BroadcastReceiver {

    public interface Listener {
        void onRunResult(String id, Result result);
    }

    private static final String EXTRA_RESULT = "result";
    private static final String EXTRA_STDOUT = "stdout";
    private static final String EXTRA_STDERR = "stderr";
    private static final String EXTRA_EXIT_CODE = "exitCode";
    private static final String EXTRA_ERR = "err";
    private static final String EXTRA_ERRMSG = "errmsg";
    private static final String EXTRA_RESULT_ID = "com.niooon.opencodetermux.RESULT_ID";
    private static final String RESULT_ACTION_PREFIX = "com.niooon.opencodetermux.RUN_RESULT.";

    public static volatile Listener listener;

    public static final class Result {
        public final String stdout;
        public final String stderr;
        public final String errmsg;
        public final int exitCode;
        public final int err;

        Result(String stdout, String stderr, String errmsg, int exitCode, int err) {
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
            this.errmsg = errmsg == null ? "" : errmsg;
            this.exitCode = exitCode;
            this.err = err;
        }

        public boolean success() {
            return exitCode == 0 && err == 0;
        }

        public String describe() {
            StringBuilder builder = new StringBuilder();
            append(builder, errmsg);
            append(builder, stderr);
            append(builder, stdout);
            return builder.toString();
        }

        private static void append(StringBuilder builder, String value) {
            if (value == null || value.isEmpty()) {
                return;
            }
            if (builder.length() > 0) {
                builder.append('\n');
            }
            builder.append(value);
        }
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String id = intent.getStringExtra(EXTRA_RESULT_ID);
        if (id == null || id.isEmpty()) {
            String action = intent.getAction();
            if (action != null && action.startsWith(RESULT_ACTION_PREFIX)) {
                id = action.substring(RESULT_ACTION_PREFIX.length());
            }
        }
        Bundle bundle = intent.getBundleExtra(EXTRA_RESULT);

        String stdout = "";
        String stderr = "";
        String errmsg = "";
        int exitCode = 0;
        int err = 0;

        if (bundle != null) {
            stdout = bundle.getString(EXTRA_STDOUT, "");
            stderr = bundle.getString(EXTRA_STDERR, "");
            errmsg = bundle.getString(EXTRA_ERRMSG, "");
            exitCode = bundle.getInt(EXTRA_EXIT_CODE, 0);
            err = bundle.getInt(EXTRA_ERR, 0);
        } else {
            errmsg = "Termux returned no result.";
        }

        Result result = new Result(stdout, stderr, errmsg, exitCode, err);
        Listener current = listener;
        if (current != null && id != null) {
            current.onRunResult(id, result);
        }
    }
}
