package com.termux.app;

import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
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
import com.termux.R;
import com.termux.app.chat.ChatAdapter;
import com.termux.app.chat.ChatMessage;
import com.termux.app.chat.OpenCodeClient;
import com.termux.app.chat.SilentTerminalSessionClient;
import com.termux.shared.shell.command.ExecutionCommand;
import com.termux.shared.shell.command.ExecutionCommand.Runner;
import com.termux.shared.termux.TermuxConstants;
import com.termux.shared.termux.shell.TermuxShellManager;
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native chat experience for opencode. This is the launcher activity of the app; the original
 * Termux terminal UI stays available behind the "Terminal" menu and keeps powering the environment.
 */
public final class ChatActivity extends AppCompatActivity {

    private enum Stage {
        PREPARING,
        NEEDS_INSTALL,
        INSTALLING,
        STARTING_SERVER,
        READY,
        ERROR
    }

    private static final String PREFS_NAME = "opencode_chat";
    private static final String PREF_SESSION_ID = "session_id";
    private static final String ENV_DIR_PATH =
            TermuxConstants.TERMUX_HOME_DIR_PATH + "/.opencode-termux";
    private static final long MAX_REPLY_WAIT_MS = 300_000L;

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

    private Stage stage = Stage.PREPARING;
    private boolean destroyed;
    private String sessionId;
    private String modelFullId;

    private boolean waitingForReply;
    private long replyStartedAt;
    private int idlePolls;

    private String activeLogFile;
    private Runnable logPollRunnable;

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
                startActivity(new Intent(this, TermuxActivity.class));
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

        setupButton.setOnClickListener(view -> handleSetupAction());
        sendButton.setOnClickListener(view -> sendMessage());

        setChatEnabled(false);
        showSetup(getString(R.string.chat_preparing_title),
                getString(R.string.chat_preparing_body), null, false, null);

        try {
            startService(new Intent(this, TermuxService.class));
        } catch (Exception ignored) {
        }

        TermuxInstaller.setupBootstrapIfNeeded(this, this::onBootstrapReady);

        handleIncomingFile(getIntent());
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

    private void onBootstrapReady() {
        runOnUiThread(() -> {
            if (destroyed) {
                return;
            }
            setStage(Stage.PREPARING);
            showSetup(getString(R.string.chat_preparing_title),
                    getString(R.string.chat_checking_body), null, false, null);
        });

        io.execute(() -> {
            String error = null;
            try {
                syncBundledScripts();
            } catch (IOException e) {
                error = e.getMessage();
            }

            final String failure = error;
            final boolean installed = new File(envDir(), "installed").exists();
            runOnUiThread(() -> {
                if (destroyed) {
                    return;
                }
                if (failure != null) {
                    showError(getString(R.string.chat_prepare_failed, failure));
                } else if (installed) {
                    startServerFlow();
                } else {
                    showNeedsInstall();
                }
            });
        });
    }

    private void showNeedsInstall() {
        setStage(Stage.NEEDS_INSTALL);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_setup);
        showSetup(getString(R.string.chat_install_title),
                getString(R.string.chat_install_body),
                getString(R.string.chat_install_button), false,
                getString(R.string.chat_install_hint));
    }

    private void handleSetupAction() {
        if (stage == Stage.NEEDS_INSTALL) {
            startInstall();
        } else if (stage == Stage.ERROR) {
            if (new File(envDir(), "installed").exists()) {
                startServerFlow();
            } else {
                startInstall();
            }
        }
    }

    private void startInstall() {
        if (stage == Stage.INSTALLING || stage == Stage.STARTING_SERVER) {
            return;
        }
        setStage(Stage.INSTALLING);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_installing);

        truncate(new File(envDir(), "install.log"));
        showSetup(getString(R.string.chat_installing_title),
                getString(R.string.chat_installing_body), null, true, null);

        acquireWakeLock();
        runScript("install-opencode.sh", "opencode-install", () -> onScriptExit(true));
        startLogPoll("install.log", () -> {
            if (stage == Stage.INSTALLING && new File(envDir(), "installed").exists()) {
                stopLogPoll();
                startServerFlow();
            }
        });
    }

    private void startServerFlow() {
        if (stage == Stage.READY || stage == Stage.STARTING_SERVER) {
            return;
        }
        setStage(Stage.STARTING_SERVER);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_starting_server);
        showSetup(getString(R.string.chat_server_title),
                getString(R.string.chat_server_body), null, true, null);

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
                truncate(new File(envDir(), "server.log"));
                acquireWakeLock();
                runScript("start-opencode-server.sh", "opencode-server",
                        () -> onScriptExit(false));
                startLogPoll("server.log", () -> {
                });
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
                    stopLogPoll();
                    onReady();
                } else if (attempt >= 60) {
                    showError(getString(R.string.chat_server_failed));
                } else {
                    handler.postDelayed(() -> pollHealth(attempt + 1), 2000);
                }
            });
        });
    }

    private void onScriptExit(boolean installScript) {
        runOnUiThread(() -> {
            if (destroyed) {
                return;
            }
            if (installScript) {
                if (new File(envDir(), "installed").exists()) {
                    stopLogPoll();
                    startServerFlow();
                } else if (stage == Stage.INSTALLING) {
                    showError(getString(R.string.chat_install_failed));
                }
            } else if (stage == Stage.STARTING_SERVER) {
                io.execute(() -> {
                    boolean healthy = OpenCodeClient.isHealthy();
                    runOnUiThread(() -> {
                        if (!destroyed && !healthy && stage == Stage.STARTING_SERVER) {
                            showError(getString(R.string.chat_server_stopped));
                        }
                    });
                });
            }
        });
    }

    private void onReady() {
        stopLogPoll();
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
                    showError(getString(R.string.chat_session_failed, safeMessage(e)));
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

    private void showAbout() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.chat_about_title)
                .setMessage(R.string.chat_about_body)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void showError(String message) {
        setStage(Stage.ERROR);
        setChatEnabled(false);
        toolbar.setSubtitle(R.string.chat_status_error);
        boolean hasLog = new File(envDir(), activeLogFileOrDefault()).exists();
        showSetup(getString(R.string.chat_error_title), message,
                getString(R.string.chat_retry), hasLog,
                getString(R.string.chat_error_hint));
        if (hasLog) {
            setupProgress.setText(tail(new File(envDir(), activeLogFileOrDefault())));
        }
    }

    private String activeLogFileOrDefault() {
        if (activeLogFile != null) {
            return activeLogFile;
        }
        if (new File(envDir(), "install.log").exists()) {
            return "install.log";
        }
        return "server.log";
    }

    private void showSetup(String title, String body, String buttonText,
                           boolean showLog, String hint) {
        setupCard.setVisibility(View.VISIBLE);
        setupTitle.setText(title);
        setupBody.setText(body);

        if (buttonText == null) {
            setupButton.setVisibility(View.GONE);
        } else {
            setupButton.setVisibility(View.VISIBLE);
            setupButton.setText(buttonText);
            setupButton.setEnabled(true);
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

    private void acquireWakeLock() {
        try {
            Intent intent = new Intent(this, TermuxService.class);
            intent.setAction(TermuxConstants.TERMUX_APP.TERMUX_SERVICE.ACTION_WAKE_LOCK);
            startService(intent);
        } catch (Exception ignored) {
        }
    }

    private void runScript(String scriptName, String sessionName, Runnable onExit) {
        File script = new File(envDir(), scriptName);
        if (!script.exists()) {
            showError(getString(R.string.chat_script_missing, scriptName));
            return;
        }

        ExecutionCommand command = new ExecutionCommand(
                TermuxShellManager.getNextShellId(),
                TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash",
                new String[]{script.getAbsolutePath()},
                null,
                TermuxConstants.TERMUX_HOME_DIR_PATH,
                Runner.TERMINAL_SESSION.getName(),
                false);
        command.setShellCommandShellEnvironment = true;
        command.commandLabel = sessionName;

        TermuxSession session = TermuxSession.execute(
                this, command, new SilentTerminalSessionClient(),
                termuxSession -> onExit.run(),
                new TermuxShellEnvironment(), null, false);

        if (session == null) {
            showError(getString(R.string.chat_shell_failed));
        }
    }

    private void syncBundledScripts() throws IOException {
        File dir = envDir();
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("Cannot create " + dir.getAbsolutePath());
        }

        String[] scripts = {"install-opencode.sh", "start-opencode-server.sh"};
        for (String name : scripts) {
            File target = new File(dir, name);
            try (InputStream in = getAssets().open("opencode/" + name);
                 OutputStream out = new FileOutputStream(target)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
            }
            //noinspection ResultOfMethodCallIgnored
            target.setExecutable(true, false);
        }
    }

    private File envDir() {
        return new File(ENV_DIR_PATH);
    }

    private String tail(File file) {
        if (!file.exists()) {
            return "";
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            long start = Math.max(0, length - 12000);
            raf.seek(start);
            byte[] data = new byte[(int) (length - start)];
            raf.readFully(data);
            String text = new String(data, StandardCharsets.UTF_8);
            if (start > 0) {
                int newline = text.indexOf('\n');
                if (newline >= 0) {
                    text = text.substring(newline + 1);
                }
            }
            String[] lines = text.split("\n");
            if (lines.length > 60) {
                StringBuilder builder = new StringBuilder();
                for (int i = lines.length - 60; i < lines.length; i++) {
                    builder.append(lines[i]).append('\n');
                }
                text = builder.toString();
            }
            return text;
        } catch (IOException e) {
            return "";
        }
    }

    private void startLogPoll(String fileName, Runnable onTick) {
        stopLogPoll();
        activeLogFile = fileName;
        logPollRunnable = new Runnable() {
            @Override
            public void run() {
                if (destroyed || activeLogFile == null) {
                    return;
                }
                final String value = tail(new File(envDir(), activeLogFile));
                setupProgress.setText(value);
                logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
                onTick.run();
                if (activeLogFile != null) {
                    handler.postDelayed(this, 1000);
                }
            }
        };
        handler.post(logPollRunnable);
    }

    private void stopLogPoll() {
        activeLogFile = null;
        if (logPollRunnable != null) {
            handler.removeCallbacks(logPollRunnable);
            logPollRunnable = null;
        }
    }

    private void truncate(File file) {
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            //noinspection ResultOfMethodCallIgnored
            file.createNewFile();
            try (FileOutputStream out = new FileOutputStream(file, false)) {
                out.write(new byte[0]);
            }
        } catch (IOException ignored) {
        }
    }

    private String safeMessage(Exception e) {
        String message = e.getMessage();
        return message == null || message.isEmpty() ? e.getClass().getSimpleName() : message;
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        stopLogPoll();
        handler.removeCallbacksAndMessages(null);
        if (io != null) {
            io.shutdownNow();
        }
        super.onDestroy();
    }
}
