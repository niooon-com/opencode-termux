package com.niooon.opencodetermux;

import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.View;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.niooon.opencodetermux.chat.ChatAdapter;
import com.niooon.opencodetermux.chat.ChatMessage;
import com.niooon.opencodetermux.chat.OpenCodeClient;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native chat UI. All shell work is delegated to the official Termux app through its
 * RUN_COMMAND API; this app only talks to the local opencode HTTP server.
 */
public final class ChatActivity extends AppCompatActivity {

    private enum Stage {
        PREPARING,
        NEEDS_TERMUX,
        NEEDS_PERMISSION,
        NEEDS_ALLOW_EXTERNAL,
        NEEDS_INSTALL,
        INSTALLING,
        STARTING_SERVER,
        READY,
        ERROR
    }

    private static final String PREFS_NAME = "opencode_chat";
    private static final String PREF_SESSION_ID = "session_id";
    private static final String PREF_INSTALLING = "install_in_progress";

    private static final int REQ_RUN_COMMAND = 1001;
    private static final long MAX_REPLY_WAIT_MS = 300_000L;
    private static final long CHECK_TIMEOUT_MS = 30_000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExecutorService io;

    private SharedPreferences prefs;
    private ChatAdapter adapter;

    private Toolbar toolbar;
    private RecyclerView messageList;
    private View emptyState;
    private TextView emptyModel;
    private View inputBar;
    private EditText input;
    private MaterialButton sendButton;
    private MaterialCardView setupCard;
    private TextView setupTitle;
    private TextView setupBody;
    private ScrollView logScroll;
    private TextView setupProgress;
    private TextView setupHint;
    private MaterialButton setupButton;
    private MaterialButton setupButtonSecondary;

    private Stage stage = Stage.PREPARING;
    private boolean destroyed;
    private boolean flowInProgress;
    private boolean checkPending;
    private String checkPurpose = "flow";
    private Runnable checkTimeout;

    private String sessionId;
    private String modelFullId;

    private boolean waitingForReply;
    private long replyStartedAt;
    private int idlePolls;

    private final RunResultReceiver.Listener resultListener = this::onRunResult;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_chat);

        io = Executors.newSingleThreadExecutor();
        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        sessionId = prefs.getString(PREF_SESSION_ID, null);

        toolbar = findViewById(R.id.toolbar);
        messageList = findViewById(R.id.message_list);
        emptyState = findViewById(R.id.empty_state);
        emptyModel = findViewById(R.id.empty_model);
        inputBar = findViewById(R.id.input_bar);
        input = findViewById(R.id.message_input);
        sendButton = findViewById(R.id.send_button);
        setupCard = findViewById(R.id.setup_card);
        setupTitle = findViewById(R.id.setup_title);
        setupBody = findViewById(R.id.setup_body);
        logScroll = findViewById(R.id.log_scroll);
        setupProgress = findViewById(R.id.setup_progress);
        setupHint = findViewById(R.id.setup_hint);
        setupButton = findViewById(R.id.setup_button);
        setupButtonSecondary = findViewById(R.id.setup_button_secondary);

        toolbar.setTitle(R.string.chat_app_name);
        toolbar.setSubtitle(R.string.chat_status_starting);
        toolbar.inflateMenu(R.menu.chat_menu);
        toolbar.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == R.id.action_new_chat) {
                startNewChat();
                return true;
            }
            if (id == R.id.action_terminal) {
                openTermux();
                return true;
            }
            if (id == R.id.action_about) {
                showAbout();
                return true;
            }
            return false;
        });

        adapter = new ChatAdapter(this);
        messageList.setLayoutManager(new LinearLayoutManager(this));
        messageList.setAdapter(adapter);

        setupButton.setOnClickListener(view -> handlePrimaryAction());
        setupButtonSecondary.setOnClickListener(view -> handleSecondaryAction());
        sendButton.setOnClickListener(view -> sendMessage());

        RunResultReceiver.listener = resultListener;

        setChatEnabled(false);
        showSetup(getString(R.string.chat_preparing_title),
                getString(R.string.chat_preparing_body), null, null, false, null);

        handleIncomingFile(getIntent());
        startFlow();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (stage == Stage.NEEDS_TERMUX || stage == Stage.NEEDS_PERMISSION
                || stage == Stage.NEEDS_ALLOW_EXTERNAL) {
            startFlow();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingFile(intent);
    }

    private void handleIncomingFile(Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        Uri uri = null;
        int count = 0;

        if (Intent.ACTION_SEND.equals(action)) {
            uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            count = uri == null ? 0 : 1;
        } else if (Intent.ACTION_VIEW.equals(action)) {
            uri = intent.getData();
            count = uri == null ? 0 : 1;
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> uris = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (uris != null && !uris.isEmpty()) {
                uri = uris.get(0);
                count = uris.size();
            }
        }

        if (count == 0 || uri == null) {
            return;
        }

        if (count > 1) {
            toast(getString(R.string.chat_received_files, count));
        } else {
            toast(getString(R.string.chat_received_file, displayName(uri)));
        }
    }

    private String displayName(Uri uri) {
        String name = null;
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    name = cursor.getString(index);
                }
            }
        } catch (Exception ignored) {
        }
        if (name == null || name.isEmpty()) {
            name = uri.getLastPathSegment();
        }
        return name == null || name.isEmpty() ? uri.toString() : name;
    }

    private void startFlow() {
        if (flowInProgress || stage == Stage.INSTALLING
                || stage == Stage.STARTING_SERVER || stage == Stage.READY) {
            return;
        }
        flowInProgress = true;
        setStage(Stage.PREPARING);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_starting);
        showSetup(getString(R.string.chat_preparing_title),
                getString(R.string.chat_checking_body), null, null, false, null);

        if (!TermuxBridge.isTermuxInstalled(this)) {
            showNeedsTermux();
            return;
        }
        if (!TermuxBridge.hasRunCommandPermission(this)) {
            showNeedsPermission();
            return;
        }

        io.execute(() -> {
            boolean healthy = OpenCodeClient.isHealthy();
            runOnUiThread(() -> {
                if (destroyed) {
                    return;
                }
                if (healthy) {
                    onReady();
                } else if (prefs.getBoolean(PREF_INSTALLING, false)) {
                    showInstallingResume(null);
                    checkInstalled("install");
                } else {
                    checkInstalled("flow");
                }
            });
        });
    }

    private void showNeedsTermux() {
        flowInProgress = false;
        setStage(Stage.NEEDS_TERMUX);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_setup);
        showSetup(getString(R.string.chat_termux_title),
                getString(R.string.chat_termux_body),
                getString(R.string.chat_termux_button),
                getString(R.string.chat_check_again),
                false, getString(R.string.chat_termux_hint));
    }

    private void showNeedsPermission() {
        flowInProgress = false;
        setStage(Stage.NEEDS_PERMISSION);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_setup);
        showSetup(getString(R.string.chat_permission_title),
                getString(R.string.chat_permission_body),
                getString(R.string.chat_permission_button),
                null, false, getString(R.string.chat_permission_hint));
    }

    private void showNeedsAllowExternal() {
        flowInProgress = false;
        setStage(Stage.NEEDS_ALLOW_EXTERNAL);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_setup);
        showSetup(getString(R.string.chat_external_title),
                getString(R.string.chat_external_body),
                getString(R.string.chat_external_button),
                getString(R.string.chat_check_again),
                false, getString(R.string.chat_external_hint));
    }

    private void showNeedsInstall() {
        flowInProgress = false;
        setStage(Stage.NEEDS_INSTALL);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_setup);
        showSetup(getString(R.string.chat_install_title),
                getString(R.string.chat_install_body),
                getString(R.string.chat_install_button),
                null, false, getString(R.string.chat_install_hint));
    }

    private void showInstalling() {
        flowInProgress = false;
        setStage(Stage.INSTALLING);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_installing);
        showSetup(getString(R.string.chat_installing_title),
                getString(R.string.chat_installing_body), null, null,
                false, getString(R.string.chat_installing_hint));
    }

    private void showInstallingResume(String extra) {
        flowInProgress = false;
        setStage(Stage.INSTALLING);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_installing);
        String body = getString(R.string.chat_install_running_body);
        if (extra != null && !extra.isEmpty()) {
            body = body + "\n\n" + extra;
        }
        showSetup(getString(R.string.chat_install_running_title), body,
                getString(R.string.chat_install_check_button),
                getString(R.string.chat_install_retry_button),
                false, getString(R.string.chat_install_running_hint));
    }

    private void handlePrimaryAction() {
        switch (stage) {
            case NEEDS_TERMUX:
                if (!TermuxBridge.openTermuxDownload(this)) {
                    toast(R.string.chat_termux_open_failed);
                }
                break;
            case NEEDS_PERMISSION:
                requestRunCommandPermission();
                break;
            case NEEDS_ALLOW_EXTERNAL:
                openTermux();
                break;
            case NEEDS_INSTALL:
                startInstall();
                break;
            case INSTALLING:
                checkInstalled("install");
                break;
            case ERROR:
                startFlow();
                break;
            default:
                startFlow();
                break;
        }
    }

    private void handleSecondaryAction() {
        switch (stage) {
            case NEEDS_TERMUX:
            case NEEDS_ALLOW_EXTERNAL:
                startFlow();
                break;
            case INSTALLING:
                prefs.edit().putBoolean(PREF_INSTALLING, false).apply();
                startInstall();
                break;
            case ERROR:
                openTermux();
                break;
            default:
                break;
        }
    }

    private void requestRunCommandPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            startFlow();
            return;
        }
        requestPermissions(new String[]{TermuxBridge.RUN_COMMAND_PERMISSION}, REQ_RUN_COMMAND);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_RUN_COMMAND) {
            return;
        }
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startFlow();
        } else {
            showError(getString(R.string.chat_permission_denied), null);
        }
    }

    private void checkInstalled(String purpose) {
        if (checkPending) {
            return;
        }
        checkPending = true;
        checkPurpose = purpose;
        cancelCheckTimeout();

        String script = "if [ -f \"$HOME/.opencode-termux/opencode-path\" ]; then "
                + "echo INSTALLED; else echo MISSING; fi";
        try {
            TermuxBridge.runBackground(this, "OpenCode setup check", script,
                    TermuxBridge.createResultPendingIntent(this, TermuxBridge.ID_CHECK));
        } catch (Exception e) {
            checkPending = false;
            showError(getString(R.string.chat_termux_start_failed, safeMessage(e)), null);
            return;
        }

        checkTimeout = () -> {
            if (!checkPending) {
                return;
            }
            checkPending = false;
            if ("install".equals(checkPurpose)) {
                showInstallingResume(getString(R.string.chat_termux_no_response));
            } else {
                showError(getString(R.string.chat_termux_no_response), null);
            }
        };
        handler.postDelayed(checkTimeout, CHECK_TIMEOUT_MS);
    }

    private void startInstall() {
        if (stage == Stage.INSTALLING && checkPending) {
            return;
        }
        prefs.edit().putBoolean(PREF_INSTALLING, true).apply();
        showInstalling();

        String script;
        try {
            script = readAsset("opencode/install-opencode.sh");
        } catch (IOException e) {
            prefs.edit().putBoolean(PREF_INSTALLING, false).apply();
            showError(getString(R.string.chat_install_failed), safeMessage(e));
            return;
        }

        try {
            TermuxBridge.runBackground(this, "OpenCode install", script,
                    TermuxBridge.createResultPendingIntent(this, TermuxBridge.ID_INSTALL));
        } catch (Exception e) {
            prefs.edit().putBoolean(PREF_INSTALLING, false).apply();
            showError(getString(R.string.chat_termux_start_failed, safeMessage(e)), null);
        }
    }

    private void startServerFlow() {
        flowInProgress = false;
        if (stage == Stage.READY || stage == Stage.STARTING_SERVER) {
            return;
        }
        setStage(Stage.STARTING_SERVER);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_starting_server);
        showSetup(getString(R.string.chat_server_title),
                getString(R.string.chat_server_body), null, null, false, null);

        io.execute(() -> {
            boolean healthy = OpenCodeClient.isHealthy();
            runOnUiThread(() -> {
                if (destroyed) {
                    return;
                }
                if (healthy) {
                    onReady();
                    return;
                }
                String script;
                try {
                    script = readAsset("opencode/start-opencode-server.sh");
                } catch (IOException e) {
                    showError(getString(R.string.chat_server_failed), safeMessage(e));
                    return;
                }
                try {
                    TermuxBridge.startServer(this, "opencode-server", script);
                } catch (Exception e) {
                    showError(getString(R.string.chat_termux_start_failed, safeMessage(e)), null);
                    return;
                }
                pollHealth(0);
            });
        });
    }

    private void pollHealth(final int attempt) {
        if (destroyed || stage != Stage.STARTING_SERVER) {
            return;
        }
        io.execute(() -> {
            boolean healthy = OpenCodeClient.isHealthy();
            runOnUiThread(() -> {
                if (destroyed || stage != Stage.STARTING_SERVER) {
                    return;
                }
                if (healthy) {
                    onReady();
                } else if (attempt >= 90) {
                    showError(getString(R.string.chat_server_failed), null);
                } else {
                    handler.postDelayed(() -> pollHealth(attempt + 1), 2000);
                }
            });
        });
    }

    private void onRunResult(String id, RunResultReceiver.Result result) {
        if (destroyed) {
            return;
        }
        if (TermuxBridge.ID_CHECK.equals(id)) {
            checkPending = false;
            cancelCheckTimeout();
            if (isAllowExternalError(result)) {
                showNeedsAllowExternal();
                return;
            }
            if ("install".equals(checkPurpose) || stage == Stage.INSTALLING) {
                if (result.success() && result.stdout.contains("INSTALLED")) {
                    prefs.edit().putBoolean(PREF_INSTALLING, false).apply();
                    startServerFlow();
                } else {
                    showInstallingResume(getString(R.string.chat_install_missing_after_resume));
                }
                return;
            }
            if (!result.success()) {
                showError(getString(R.string.chat_check_failed, firstLine(result)),
                        tail(result.describe()));
            } else if (result.stdout.contains("INSTALLED")) {
                startServerFlow();
            } else {
                showNeedsInstall();
            }
            return;
        }

        if (TermuxBridge.ID_INSTALL.equals(id)) {
            checkPending = false;
            cancelCheckTimeout();
            prefs.edit().putBoolean(PREF_INSTALLING, false).apply();
            if (isAllowExternalError(result)) {
                showNeedsAllowExternal();
            } else if (result.success()) {
                startServerFlow();
            } else {
                showError(getString(R.string.chat_install_failed), tail(result.describe()));
            }
        }
    }

    private boolean isAllowExternalError(RunResultReceiver.Result result) {
        String text = (result.errmsg + "\n" + result.stderr + "\n" + result.stdout)
                .toLowerCase(Locale.ROOT);
        return text.contains("allow-external-apps");
    }

    private void cancelCheckTimeout() {
        if (checkTimeout != null) {
            handler.removeCallbacks(checkTimeout);
            checkTimeout = null;
        }
    }

    private void onReady() {
        if (stage == Stage.READY) {
            return;
        }
        flowInProgress = false;
        prefs.edit().putBoolean(PREF_INSTALLING, false).apply();
        setStage(Stage.READY);
        toolbar.setSubtitle(R.string.chat_status_connected);
        setupCard.setVisibility(View.GONE);
        setChatEnabled(true);
        updateEmptyState();

        io.execute(() -> {
            String model = null;
            try {
                model = OpenCodeClient.getConfigModel();
            } catch (Exception ignored) {
            }
            final String activeModel = model;
            runOnUiThread(() -> {
                if (destroyed) {
                    return;
                }
                modelFullId = activeModel;
                updateEmptyModel();
            });
            loadCurrentSession();
        });
    }

    private void loadCurrentSession() {
        try {
            List<ChatMessage> messages = new ArrayList<>();
            boolean valid = false;

            if (sessionId != null) {
                try {
                    org.json.JSONArray sessions = OpenCodeClient.listSessions();
                    for (int i = 0; i < sessions.length(); i++) {
                        org.json.JSONObject session = sessions.optJSONObject(i);
                        if (session != null && sessionId.equals(session.optString("id", ""))) {
                            valid = true;
                            break;
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            if (!valid) {
                sessionId = OpenCodeClient.createSession("OpenCode chat");
                prefs.edit().putString(PREF_SESSION_ID, sessionId).apply();
            } else {
                messages = OpenCodeClient.fetchMessages(sessionId);
            }

            final List<ChatMessage> loaded = messages;
            runOnUiThread(() -> {
                if (destroyed) {
                    return;
                }
                adapter.setMessages(loaded);
                updateEmptyState();
                scrollToBottom();
            });
        } catch (Exception e) {
            runOnUiThread(() -> {
                if (!destroyed) {
                    showError(getString(R.string.chat_session_failed, safeMessage(e)), null);
                }
            });
        }
    }

    private void sendMessage() {
        if (stage != Stage.READY || waitingForReply) {
            return;
        }
        final String text = input.getText().toString().trim();
        if (text.isEmpty()) {
            return;
        }

        input.setText("");
        List<ChatMessage> local = adapter.getMessages();
        local.add(ChatMessage.user(text));
        local.add(ChatMessage.pendingAssistant());
        adapter.setMessages(local);
        updateEmptyState();
        scrollToBottom();

        waitingForReply = true;
        idlePolls = 0;
        replyStartedAt = System.currentTimeMillis();
        sendButton.setEnabled(false);

        io.execute(() -> {
            try {
                ensureSession();
                OpenCodeClient.sendPrompt(sessionId, text, modelFullId);
                runOnUiThread(() -> {
                    if (!destroyed && waitingForReply) {
                        handler.postDelayed(pollTick, 900);
                    }
                });
            } catch (Exception e) {
                waitingForReply = false;
                runOnUiThread(() -> {
                    if (destroyed) {
                        return;
                    }
                    List<ChatMessage> list = adapter.getMessages();
                    if (!list.isEmpty() && list.get(list.size() - 1).pending) {
                        list.remove(list.size() - 1);
                    }
                    list.add(ChatMessage.error(
                            getString(R.string.chat_send_failed, safeMessage(e))));
                    adapter.setMessages(list);
                    updateEmptyState();
                    scrollToBottom();
                    sendButton.setEnabled(true);
                    toast(R.string.chat_send_failed_toast);
                });
            }
        });
    }

    private void ensureSession() throws IOException {
        if (sessionId != null) {
            return;
        }
        sessionId = OpenCodeClient.createSession("OpenCode chat");
        prefs.edit().putString(PREF_SESSION_ID, sessionId).apply();
    }

    private final Runnable pollTick = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !waitingForReply) {
                return;
            }
            final String activeSession = sessionId;
            if (activeSession == null) {
                waitingForReply = false;
                return;
            }
            final long elapsed = System.currentTimeMillis() - replyStartedAt;

            io.execute(() -> {
                List<ChatMessage> fetched = null;
                boolean busy = false;
                Exception failure = null;
                try {
                    fetched = OpenCodeClient.fetchMessages(activeSession);
                    busy = OpenCodeClient.isSessionBusy(activeSession);
                } catch (Exception e) {
                    failure = e;
                }

                final List<ChatMessage> result = fetched;
                final boolean isBusy = busy;
                final Exception error = failure;
                runOnUiThread(() -> {
                    if (destroyed || !waitingForReply) {
                        return;
                    }
                    if (sessionId == null || !sessionId.equals(activeSession)) {
                        return;
                    }

                    boolean hasAssistantText = false;
                    if (result != null) {
                        List<ChatMessage> display = new ArrayList<>(result);
                        for (ChatMessage message : display) {
                            if (message.role == ChatMessage.ROLE_ASSISTANT && !message.pending) {
                                hasAssistantText = true;
                            }
                        }
                        if (!hasAssistantText) {
                            display.add(ChatMessage.pendingAssistant());
                        }
                        adapter.setMessages(display);
                        updateEmptyState();
                        scrollToBottom();
                    }

                    if (elapsed > 1200) {
                        if (isBusy) {
                            idlePolls = 0;
                        } else {
                            idlePolls++;
                        }
                    }

                    boolean looksFinished = hasAssistantText && idlePolls >= 2;
                    boolean timedOut = elapsed > MAX_REPLY_WAIT_MS;

                    if (looksFinished || timedOut) {
                        waitingForReply = false;
                        sendButton.setEnabled(stage == Stage.READY);
                        if (timedOut && !hasAssistantText) {
                            List<ChatMessage> list = new ArrayList<>(adapter.getMessages());
                            if (!list.isEmpty() && list.get(list.size() - 1).pending) {
                                list.remove(list.size() - 1);
                            }
                            list.add(ChatMessage.error(getString(R.string.chat_reply_timeout)));
                            adapter.setMessages(list);
                            updateEmptyState();
                            scrollToBottom();
                        }
                        if (error != null) {
                            toast(R.string.chat_reply_error_toast);
                        }
                        return;
                    }
                    handler.postDelayed(this, 1200);
                });
            });
        }
    };

    private void startNewChat() {
        if (stage != Stage.READY) {
            return;
        }
        waitingForReply = false;
        idlePolls = 0;
        input.setText("");
        sendButton.setEnabled(true);
        io.execute(() -> {
            try {
                String created = OpenCodeClient.createSession("New chat");
                sessionId = created;
                prefs.edit().putString(PREF_SESSION_ID, created).apply();
                runOnUiThread(() -> {
                    if (destroyed) {
                        return;
                    }
                    adapter.setMessages(new ArrayList<>());
                    updateEmptyState();
                    toast(R.string.chat_new_chat_toast);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (!destroyed) {
                        toast(R.string.chat_new_chat_failed);
                    }
                });
            }
        });
    }

    private void openTermux() {
        if (!TermuxBridge.openTermux(this)) {
            toast(R.string.chat_termux_open_failed);
        }
    }

    private void showAbout() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.chat_about_title)
                .setMessage(R.string.chat_about_body)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void showError(String message, String detail) {
        flowInProgress = false;
        setStage(Stage.ERROR);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_error);
        boolean hasDetail = detail != null && !detail.trim().isEmpty();
        showSetup(getString(R.string.chat_error_title), message,
                getString(R.string.chat_retry), getString(R.string.chat_open_termux),
                hasDetail, getString(R.string.chat_error_hint));
        if (hasDetail) {
            setupProgress.setText(tail(detail));
        }
    }

    private void showSetup(String title, String body, String primaryText,
                           String secondaryText, boolean showLog, String hint) {
        setupCard.setVisibility(View.VISIBLE);
        setupTitle.setText(title);
        setupBody.setText(body);

        if (primaryText == null) {
            setupButton.setVisibility(View.GONE);
        } else {
            setupButton.setVisibility(View.VISIBLE);
            setupButton.setText(primaryText);
            setupButton.setEnabled(true);
        }

        if (secondaryText == null) {
            setupButtonSecondary.setVisibility(View.GONE);
        } else {
            setupButtonSecondary.setVisibility(View.VISIBLE);
            setupButtonSecondary.setText(secondaryText);
            setupButtonSecondary.setEnabled(true);
        }

        logScroll.setVisibility(showLog ? View.VISIBLE : View.GONE);
        if (hint == null) {
            setupHint.setVisibility(View.GONE);
        } else {
            setupHint.setVisibility(View.VISIBLE);
            setupHint.setText(hint);
        }
    }

    private void setStage(Stage newStage) {
        stage = newStage;
        updateEmptyState();
    }

    private void setChatEnabled(boolean enabled) {
        input.setEnabled(enabled);
        sendButton.setEnabled(enabled && !waitingForReply);
        inputBar.setAlpha(enabled ? 1f : 0.45f);
        if (enabled) {
            emptyState.setVisibility(adapter.getItemCount() == 0 ? View.VISIBLE : View.GONE);
        } else {
            emptyState.setVisibility(View.GONE);
        }
    }

    private void updateEmptyState() {
        boolean show = stage == Stage.READY && adapter.getItemCount() == 0;
        emptyState.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            updateEmptyModel();
        }
    }

    private void updateEmptyModel() {
        if (modelFullId == null || modelFullId.isEmpty()) {
            emptyModel.setText(R.string.chat_empty_default_model);
        } else {
            emptyModel.setText(getString(R.string.chat_empty_model, modelFullId));
        }
    }

    private void scrollToBottom() {
        int count = adapter.getItemCount();
        if (count > 0) {
            messageList.post(() -> messageList.scrollToPosition(adapter.getItemCount() - 1));
        }
    }

    private void toast(int resId) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show();
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    private String readAsset(String name) throws IOException {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private String tail(String text) {
        if (text == null) {
            return "";
        }
        String value = text.trim();
        if (value.length() > 12000) {
            value = value.substring(value.length() - 12000);
            int newline = value.indexOf('\n');
            if (newline >= 0) {
                value = value.substring(newline + 1);
            }
        }
        String[] lines = value.split("\n");
        if (lines.length > 80) {
            StringBuilder builder = new StringBuilder();
            for (int i = lines.length - 80; i < lines.length; i++) {
                builder.append(lines[i]).append('\n');
            }
            value = builder.toString();
        }
        return value;
    }

    private String firstLine(RunResultReceiver.Result result) {
        String text = result.describe().trim();
        int newline = text.indexOf('\n');
        if (newline > 0) {
            text = text.substring(0, newline);
        }
        return text.isEmpty() ? "unknown error" : text;
    }

    private String safeMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (RunResultReceiver.listener == resultListener) {
            RunResultReceiver.listener = null;
        }
        cancelCheckTimeout();
        handler.removeCallbacksAndMessages(null);
        if (io != null) {
            io.shutdownNow();
        }
        super.onDestroy();
    }
}
