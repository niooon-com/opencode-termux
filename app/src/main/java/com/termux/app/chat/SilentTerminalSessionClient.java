package com.termux.app.chat;

import com.termux.shared.termux.terminal.TermuxTerminalSessionClientBase;

/**
 * No-op terminal session client used for background helper shells (installer, server)
 * whose output is redirected to log files instead of a visible terminal.
 */
public final class SilentTerminalSessionClient extends TermuxTerminalSessionClientBase {
}
