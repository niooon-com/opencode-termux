package com.niooon.opencodetermux.chat;

/**
 * A single message shown in the OpenCode chat screen.
 */
public final class ChatMessage {

    public static final int ROLE_USER = 0;
    public static final int ROLE_ASSISTANT = 1;

    public final int role;
    public final String text;
    public final boolean pending;
    public final boolean error;

    public ChatMessage(int role, String text, boolean pending, boolean error) {
        this.role = role;
        this.text = text == null ? "" : text;
        this.pending = pending;
        this.error = error;
    }

    public static ChatMessage user(String text) {
        return new ChatMessage(ROLE_USER, text, false, false);
    }

    public static ChatMessage assistant(String text) {
        return new ChatMessage(ROLE_ASSISTANT, text, false, false);
    }

    public static ChatMessage pendingAssistant() {
        return new ChatMessage(ROLE_ASSISTANT, "", true, false);
    }

    public static ChatMessage error(String text) {
        return new ChatMessage(ROLE_ASSISTANT, text, false, true);
    }
}
