package com.termux.app.mcp;

import android.os.Handler;
import android.os.Looper;

import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;
import com.termux.shared.termux.shell.command.runner.terminal.TermuxSession;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalSession;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class TermuxMcpTools {

    public static JSONArray buildToolsList() throws JSONException {
        JSONArray tools = new JSONArray();

        tools.put(toolDef("list_sessions",
            "List all open Termux terminal sessions with index, title, PID, working directory, and running status.",
            new JSONObject().put("type", "object").put("properties", new JSONObject())));

        JSONObject readProps = new JSONObject();
        readProps.put("session_index", prop("integer", "Session index from list_sessions (default: 0, or active session if omitted)."));
        readProps.put("max_lines", prop("integer", "Maximum number of trailing lines to return (default: 120)."));
        tools.put(toolDef("read_terminal",
            "Read the terminal screen and scrollback buffer of a Termux session (works for local shell and active SSH sessions).",
            new JSONObject().put("type", "object").put("properties", readProps)));

        JSONObject sendCmdProps = new JSONObject();
        sendCmdProps.put("command", prop("string", "Command text to type into the terminal session."));
        sendCmdProps.put("session_index", prop("integer", "Target session index (default: active session or 0)."));
        sendCmdProps.put("press_enter", prop("boolean", "Append newline/Enter after command (default: true)."));
        sendCmdProps.put("wait_ms", prop("integer", "Milliseconds to wait before reading terminal output (default: 800, max: 15000)."));
        sendCmdProps.put("max_lines", prop("integer", "Max trailing lines to return after execution (default: 100)."));
        tools.put(toolDef("send_command",
            "Write a command directly into an interactive Termux terminal session (including active SSH/Docker/vim sessions) and return the updated terminal output.",
            new JSONObject().put("type", "object").put("properties", sendCmdProps)
                .put("required", new JSONArray().put("command"))));

        JSONObject keysProps = new JSONObject();
        keysProps.put("keys", prop("string", "Key name or sequence: CTRL_C, CTRL_D, CTRL_Z, CTRL_L, ENTER, TAB, ESC, UP, DOWN, LEFT, RIGHT, BACKSPACE, or raw text."));
        keysProps.put("session_index", prop("integer", "Target session index (default: active session or 0)."));
        keysProps.put("wait_ms", prop("integer", "Milliseconds to wait before reading output (default: 400)."));
        tools.put(toolDef("send_keys",
            "Send control keys or navigation keys to an interactive terminal session.",
            new JSONObject().put("type", "object").put("properties", keysProps)
                .put("required", new JSONArray().put("keys"))));

        JSONObject execProps = new JSONObject();
        execProps.put("command", prop("string", "Bash command to execute in the Termux environment."));
        execProps.put("cwd", prop("string", "Optional working directory path."));
        execProps.put("timeout_sec", prop("integer", "Execution timeout in seconds (default: 30, max: 120)."));
        tools.put(toolDef("exec_shell",
            "Run a non-interactive shell command directly in Termux bash and return structured stdout, stderr, and exit_code.",
            new JSONObject().put("type", "object").put("properties", execProps)
                .put("required", new JSONArray().put("command"))));

        JSONObject newSessProps = new JSONObject();
        newSessProps.put("name", prop("string", "Optional name for the new Termux session."));
        newSessProps.put("command", prop("string", "Optional initial command to run after session starts."));
        tools.put(toolDef("new_session",
            "Create and open a new Termux terminal session.",
            new JSONObject().put("type", "object").put("properties", newSessProps)));

        JSONObject closeProps = new JSONObject();
        closeProps.put("session_index", prop("integer", "Index of the Termux session to close."));
        tools.put(toolDef("close_session",
            "Close/terminate a Termux terminal session by index.",
            new JSONObject().put("type", "object").put("properties", closeProps)
                .put("required", new JSONArray().put("session_index"))));

        return tools;
    }

    private static JSONObject prop(String type, String desc) throws JSONException {
        return new JSONObject().put("type", type).put("description", desc);
    }

    private static JSONObject toolDef(String name, String desc, JSONObject schema) throws JSONException {
        return new JSONObject()
            .put("name", name)
            .put("description", desc)
            .put("inputSchema", schema);
    }

    public static String callTool(String name, JSONObject args) throws Exception {
        if (args == null) args = new JSONObject();
        switch (name) {
            case "list_sessions":
                return listSessions();
            case "read_terminal":
                return readTerminal(args);
            case "send_command":
                return sendCommand(args);
            case "send_keys":
                return sendKeys(args);
            case "exec_shell":
                return execShell(args);
            case "new_session":
                return newSession(args);
            case "close_session":
                return closeSession(args);
            default:
                throw new IllegalArgumentException("Unknown tool: " + name);
        }
    }

    private static TermuxService requireService() {
        TermuxService service = TermuxMcpManager.getInstance().getTermuxService();
        if (service == null) {
            throw new IllegalStateException("TermuxService is not attached yet. Open Termux on the phone.");
        }
        return service;
    }

    private static TerminalSession resolveSession(TermuxService service, JSONObject args) {
        List<TermuxSession> sessions = service.getTermuxSessions();
        if (sessions == null || sessions.isEmpty()) {
            throw new IllegalStateException("No open Termux sessions.");
        }
        if (args.has("session_index") && !args.isNull("session_index")) {
            int idx = args.optInt("session_index", 0);
            if (idx < 0 || idx >= sessions.size()) {
                throw new IllegalArgumentException("Invalid session_index " + idx + " (available: 0.." + (sessions.size() - 1) + ")");
            }
            return sessions.get(idx).getTerminalSession();
        }
        TermuxActivity act = TermuxMcpManager.getInstance().getTermuxActivity();
        if (act != null) {
            TerminalSession cur = act.getCurrentSession();
            if (cur != null) return cur;
        }
        return sessions.get(0).getTerminalSession();
    }

    private static String listSessions() throws JSONException {
        TermuxService service = requireService();
        List<TermuxSession> sessions = service.getTermuxSessions();
        TermuxActivity act = TermuxMcpManager.getInstance().getTermuxActivity();
        TerminalSession active = act != null ? act.getCurrentSession() : null;

        JSONArray arr = new JSONArray();
        for (int i = 0; i < sessions.size(); i++) {
            TerminalSession ts = sessions.get(i).getTerminalSession();
            JSONObject obj = new JSONObject();
            obj.put("index", i);
            obj.put("handle", ts.mHandle);
            obj.put("name", ts.mSessionName != null ? ts.mSessionName : "");
            obj.put("title", ts.getTitle() != null ? ts.getTitle() : "");
            obj.put("pid", ts.getPid());
            obj.put("cwd", ts.getCwd() != null ? ts.getCwd() : "");
            obj.put("running", ts.isRunning());
            obj.put("active", active != null && active == ts);
            arr.put(obj);
        }
        return new JSONObject().put("count", arr.length()).put("sessions", arr).toString(2);
    }

    private static String readSessionTranscript(TerminalSession session, int maxLines) {
        TerminalEmulator emu = session.getEmulator();
        if (emu == null || emu.getScreen() == null) {
            return "(terminal emulator not initialized yet)";
        }
        String text = emu.getScreen().getTranscriptText();
        if (text == null) return "";
        String[] lines = text.split("\\r?\\n");
        int end = lines.length;
        while (end > 0 && lines[end - 1].trim().isEmpty()) {
            end--;
        }
        int start = Math.max(0, end - Math.max(1, maxLines));
        StringBuilder sb = new StringBuilder();
        for (int i = start; i < end; i++) {
            if (i > start) sb.append('\n');
            sb.append(lines[i]);
        }
        return sb.toString();
    }

    private static String readTerminal(JSONObject args) {
        TermuxService service = requireService();
        TerminalSession session = resolveSession(service, args);
        int maxLines = Math.min(1000, Math.max(1, args.optInt("max_lines", 120)));
        return readSessionTranscript(session, maxLines);
    }

    private static String sendCommand(JSONObject args) throws Exception {
        TermuxService service = requireService();
        TerminalSession session = resolveSession(service, args);
        String command = args.getString("command");
        boolean pressEnter = args.optBoolean("press_enter", true);
        int waitMs = Math.min(15000, Math.max(50, args.optInt("wait_ms", 800)));
        int maxLines = Math.min(500, Math.max(1, args.optInt("max_lines", 100)));

        String payload = pressEnter ? (command + "\r") : command;
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        session.write(bytes, 0, bytes.length);

        Thread.sleep(waitMs);
        return readSessionTranscript(session, maxLines);
    }

    private static String sendKeys(JSONObject args) throws Exception {
        TermuxService service = requireService();
        TerminalSession session = resolveSession(service, args);
        String keys = args.getString("keys");
        int waitMs = Math.min(10000, Math.max(50, args.optInt("wait_ms", 400)));

        String seq;
        switch (keys.toUpperCase()) {
            case "CTRL_C": seq = "\u0003"; break;
            case "CTRL_D": seq = "\u0004"; break;
            case "CTRL_Z": seq = "\u001A"; break;
            case "CTRL_L": seq = "\u000C"; break;
            case "ENTER": seq = "\r"; break;
            case "TAB": seq = "\t"; break;
            case "ESC": seq = "\u001B"; break;
            case "UP": seq = "\u001B[A"; break;
            case "DOWN": seq = "\u001B[B"; break;
            case "RIGHT": seq = "\u001B[C"; break;
            case "LEFT": seq = "\u001B[D"; break;
            case "BACKSPACE": seq = "\u007F"; break;
            default: seq = keys; break;
        }
        byte[] bytes = seq.getBytes(StandardCharsets.UTF_8);
        session.write(bytes, 0, bytes.length);

        Thread.sleep(waitMs);
        return readSessionTranscript(session, 80);
    }

    private static String execShell(JSONObject args) throws Exception {
        String command = args.getString("command");
        String cwd = args.optString("cwd", "");
        int timeoutSec = Math.min(120, Math.max(1, args.optInt("timeout_sec", 30)));

        File termuxBash = new File("/data/data/com.termux/files/usr/bin/bash");
        File termuxSh = new File("/data/data/com.termux/files/usr/bin/sh");
        String shell = termuxBash.canExecute() ? termuxBash.getAbsolutePath()
            : (termuxSh.canExecute() ? termuxSh.getAbsolutePath() : "/system/bin/sh");

        ProcessBuilder pb = new ProcessBuilder(shell, "-c", command);
        File homeDir = new File("/data/data/com.termux/files/home");
        if (!cwd.trim().isEmpty()) {
            pb.directory(new File(cwd));
        } else if (homeDir.isDirectory()) {
            pb.directory(homeDir);
        }

        pb.environment().put("HOME", homeDir.getAbsolutePath());
        pb.environment().put("PREFIX", "/data/data/com.termux/files/usr");
        pb.environment().put("PATH", "/data/data/com.termux/files/usr/bin:/system/bin:/system/xbin");
        pb.environment().put("TMPDIR", "/data/data/com.termux/files/usr/tmp");
        pb.environment().put("TERM", "xterm-256color");

        Process proc = pb.start();
        final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();

        Thread tOut = new Thread(() -> copyStream(proc.getInputStream(), outBuf));
        Thread tErr = new Thread(() -> copyStream(proc.getErrorStream(), errBuf));
        tOut.start();
        tErr.start();

        long deadline = System.currentTimeMillis() + (timeoutSec * 1000L);
        boolean finished = false;
        int exitCode = -1;
        while (System.currentTimeMillis() < deadline) {
            try {
                exitCode = proc.exitValue();
                finished = true;
                break;
            } catch (IllegalThreadStateException e) {
                Thread.sleep(50);
            }
        }
        if (!finished) {
            proc.destroy();
        }
        tOut.join(1000);
        tErr.join(1000);

        JSONObject res = new JSONObject();
        res.put("exit_code", exitCode);
        res.put("timed_out", !finished);
        res.put("stdout", new String(outBuf.toByteArray(), StandardCharsets.UTF_8));
        res.put("stderr", new String(errBuf.toByteArray(), StandardCharsets.UTF_8));
        return res.toString(2);
    }

    private static void copyStream(InputStream in, ByteArrayOutputStream out) {
        try {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() < 262144) {
                    out.write(buf, 0, n);
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static String newSession(JSONObject args) throws Exception {
        final TermuxService service = requireService();
        final String name = args.optString("name", "");
        final String initialCmd = args.optString("command", "");
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<TermuxSession> created = new AtomicReference<>();

        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                TermuxSession s = service.createTermuxSession(null, null, null, null, false,
                    name.trim().isEmpty() ? null : name.trim());
                created.set(s);
                TermuxActivity act = TermuxMcpManager.getInstance().getTermuxActivity();
                if (act != null && s != null && act.getTermuxTerminalSessionClient() != null) {
                    act.getTermuxTerminalSessionClient().setCurrentSession(s.getTerminalSession());
                }
            } finally {
                latch.countDown();
            }
        });

        latch.await(5, TimeUnit.SECONDS);
        TermuxSession s = created.get();
        if (s == null) {
            throw new IllegalStateException("Failed to create Termux session.");
        }
        int idx = service.getIndexOfSession(s.getTerminalSession());
        if (!initialCmd.trim().isEmpty()) {
            Thread.sleep(500);
            byte[] bytes = (initialCmd + "\r").getBytes(StandardCharsets.UTF_8);
            s.getTerminalSession().write(bytes, 0, bytes.length);
        }
        return new JSONObject()
            .put("session_index", idx)
            .put("handle", s.getTerminalSession().mHandle)
            .put("pid", s.getTerminalSession().getPid())
            .toString(2);
    }

    private static String closeSession(JSONObject args) throws Exception {
        final TermuxService service = requireService();
        int idx = args.getInt("session_index");
        TermuxSession s = service.getTermuxSession(idx);
        if (s == null) {
            throw new IllegalArgumentException("Session not found at index " + idx);
        }
        final TerminalSession ts = s.getTerminalSession();
        final CountDownLatch latch = new CountDownLatch(1);
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                ts.finishIfRunning();
                service.removeTermuxSession(ts);
            } finally {
                latch.countDown();
            }
        });
        latch.await(5, TimeUnit.SECONDS);
        return new JSONObject().put("closed_index", idx).put("status", "ok").toString(2);
    }
}
