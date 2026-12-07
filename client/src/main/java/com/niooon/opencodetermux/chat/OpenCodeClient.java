package com.niooon.opencodetermux.chat;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal HTTP client for the local opencode server that runs inside Termux.
 * Mirrors the calls used by the web workspace: sessions, messages, prompts and status.
 */
public final class OpenCodeClient {

    public static final String BASE_URL = "http://127.0.0.1:4096";

    private static final int CONNECT_TIMEOUT_MS = 2500;

    private OpenCodeClient() {
    }

    public static boolean isHealthy() {
        try {
            JSONObject json = new JSONObject(request("GET", "/global/health", null, 2500));
            return json.optBoolean("healthy", false);
        } catch (Exception e) {
            return false;
        }
    }

    public static String getConfigModel() throws IOException {
        try {
            JSONObject config = new JSONObject(request("GET", "/config", null, 10000));
            String model = config.optString("model", "");
            return model.isEmpty() ? null : model;
        } catch (JSONException e) {
            return null;
        }
    }

    public static JSONArray listSessions() throws IOException {
        try {
            return new JSONArray(request("GET", "/session", null, 10000));
        } catch (JSONException e) {
            throw new IOException("Invalid session list: " + e.getMessage(), e);
        }
    }

    public static String createSession(String title) throws IOException {
        try {
            JSONObject payload = new JSONObject();
            if (title != null && !title.isEmpty()) {
                payload.put("title", title);
            }
            JSONObject session = new JSONObject(
                    request("POST", "/session", payload.toString(), 15000));
            String id = session.optString("id", "");
            if (id.isEmpty()) {
                throw new IOException("opencode did not return a session id");
            }
            return id;
        } catch (JSONException e) {
            throw new IOException("Invalid session response: " + e.getMessage(), e);
        }
    }

    public static List<ChatMessage> fetchMessages(String sessionId) throws IOException {
        try {
            JSONArray array = new JSONArray(
                    request("GET", "/session/" + encode(sessionId) + "/message", null, 30000));
            return parseMessages(array);
        } catch (JSONException e) {
            throw new IOException("Invalid message response: " + e.getMessage(), e);
        }
    }

    public static boolean isSessionBusy(String sessionId) {
        try {
            JSONObject statuses = new JSONObject(request("GET", "/session/status", null, 5000));
            JSONObject status = statuses.optJSONObject(sessionId);
            if (status == null) {
                return false;
            }
            String type = status.optString("type", "");
            return "busy".equals(type) || "retry".equals(type);
        } catch (Exception e) {
            return false;
        }
    }

    public static void sendPrompt(String sessionId, String text, String modelFullId)
            throws IOException {
        try {
            JSONObject payload = new JSONObject();

            JSONArray parts = new JSONArray();
            JSONObject part = new JSONObject();
            part.put("type", "text");
            part.put("text", text);
            parts.put(part);
            payload.put("parts", parts);

            if (modelFullId != null) {
                int slash = modelFullId.indexOf('/');
                if (slash > 0 && slash < modelFullId.length() - 1) {
                    JSONObject model = new JSONObject();
                    model.put("providerID", modelFullId.substring(0, slash));
                    model.put("modelID", modelFullId.substring(slash + 1));
                    payload.put("model", model);
                }
            }

            request("POST", "/session/" + encode(sessionId) + "/prompt_async",
                    payload.toString(), 30000);
        } catch (JSONException e) {
            throw new IOException("Could not build prompt: " + e.getMessage(), e);
        }
    }

    public static void abort(String sessionId) {
        try {
            request("POST", "/session/" + encode(sessionId) + "/abort", "", 5000);
        } catch (Exception ignored) {
        }
    }

    private static List<ChatMessage> parseMessages(JSONArray array) {
        List<ChatMessage> messages = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) {
            JSONObject message = array.optJSONObject(i);
            if (message == null) {
                continue;
            }

            JSONObject info = message.optJSONObject("info");
            String role = info == null ? "" : info.optString("role", "");

            StringBuilder text = new StringBuilder();
            JSONArray parts = message.optJSONArray("parts");
            if (parts != null) {
                for (int j = 0; j < parts.length(); j++) {
                    JSONObject part = parts.optJSONObject(j);
                    if (part == null) {
                        continue;
                    }
                    if (!"text".equals(part.optString("type", ""))) {
                        continue;
                    }
                    if (part.optBoolean("synthetic", false)) {
                        continue;
                    }
                    String value = part.optString("text", "");
                    if (value.isEmpty()) {
                        continue;
                    }
                    if (text.length() > 0) {
                        text.append('\n');
                    }
                    text.append(value);
                }
            }

            String error = extractError(info);
            if (text.length() > 0) {
                if ("user".equals(role)) {
                    messages.add(ChatMessage.user(text.toString()));
                } else if ("assistant".equals(role)) {
                    messages.add(ChatMessage.assistant(text.toString()));
                }
            } else if (error != null) {
                messages.add(ChatMessage.error(error));
            }
        }
        return messages;
    }

    private static String extractError(JSONObject info) {
        if (info == null) {
            return null;
        }
        JSONObject error = info.optJSONObject("error");
        if (error == null) {
            return null;
        }
        JSONObject data = error.optJSONObject("data");
        if (data != null) {
            String message = data.optString("message", "");
            if (!message.isEmpty()) {
                return message;
            }
        }
        String message = error.optString("message", "");
        return message.isEmpty() ? null : message;
    }

    private static String request(String method, String path, String body, int readTimeoutMs)
            throws IOException {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(BASE_URL + path).openConnection();
            connection.setRequestMethod(method);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(readTimeoutMs);
            connection.setRequestProperty("Accept", "application/json");
            connection.setUseCaches(false);

            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }

            int code = connection.getResponseCode();
            InputStream stream = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String response = readAll(stream);
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + (response.isEmpty() ? "" : ": " + response));
            }
            return response;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String readAll(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        try (InputStream in = stream) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) > 0) {
                buffer.write(chunk, 0, read);
            }
            return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }
}
