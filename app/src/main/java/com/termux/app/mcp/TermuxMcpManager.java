package com.termux.app.mcp;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

public class TermuxMcpManager {

    public enum State {
        STOPPED, STARTING, RUNNING, ERROR
    }

    public interface StateListener {
        void onStateChanged(State state, String statusText, String mcpUrl);
    }

    private static final String PREFS_NAME = "termux_mcp_prefs";
    private static final String KEY_NGROK_TOKEN = "ngrok_authtoken";
    private static final String KEY_MCP_SECRET = "mcp_secret";
    private static final int LOCAL_MCP_PORT = 18765;
    private static final Pattern NGROK_URL_PATTERN = Pattern.compile("url=(https://[^\\s]+)");

    private static final TermuxMcpManager INSTANCE = new TermuxMcpManager();

    private volatile TermuxService termuxService;
    private volatile WeakReference<TermuxActivity> activityRef = new WeakReference<>(null);
    private volatile StateListener stateListener;

    private volatile State state = State.STOPPED;
    private volatile String statusText = "OFF";
    private volatile String mcpUrl = null;

    private TermuxMcpHttpServer httpServer;
    private Process ngrokProcess;
    private Thread startThread;

    private TermuxMcpManager() {}

    public static TermuxMcpManager getInstance() {
        return INSTANCE;
    }

    public void attach(TermuxService service, TermuxActivity activity) {
        this.termuxService = service;
        this.activityRef = new WeakReference<>(activity);
    }

    public void detachActivity(TermuxActivity activity) {
        TermuxActivity cur = activityRef.get();
        if (cur == activity) {
            activityRef = new WeakReference<>(null);
        }
    }

    public TermuxService getTermuxService() {
        return termuxService;
    }

    public TermuxActivity getTermuxActivity() {
        return activityRef.get();
    }

    public String getMcpUrl() {
        return mcpUrl;
    }

    public boolean isRunningOrStarting() {
        return state == State.RUNNING || state == State.STARTING;
    }

    public void setStateListener(StateListener listener) {
        this.stateListener = listener;
        if (listener != null) {
            listener.onStateChanged(state, statusText, mcpUrl);
        }
    }

    public String getSavedNgrokToken(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return prefs.getString(KEY_NGROK_TOKEN, "");
    }

    private String getOrCreateSecret(Context ctx) {
        SharedPreferences prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String s = prefs.getString(KEY_MCP_SECRET, null);
        if (s == null || s.length() < 16) {
            byte[] bytes = new byte[12];
            new SecureRandom().nextBytes(bytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) {
                sb.append(String.format("%02x", b & 0xff));
            }
            s = sb.toString();
            prefs.edit().putString(KEY_MCP_SECRET, s).apply();
        }
        return s;
    }

    private void updateState(State newState, String msg, String url) {
        this.state = newState;
        this.statusText = msg;
        this.mcpUrl = url;
        StateListener l = this.stateListener;
        if (l != null) {
            l.onStateChanged(newState, msg, url);
        }
    }

    public synchronized void start(final Context appCtx, final String ngrokToken) {
        if (state == State.STARTING || state == State.RUNNING) return;

        final String cleanToken = ngrokToken.replace("\n", "").replace("\r", "").trim();
        SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().putString(KEY_NGROK_TOKEN, cleanToken).apply();
        final String secret = getOrCreateSecret(appCtx);

        updateState(State.STARTING, "INIT...", null);

        startThread = new Thread(() -> {
            try {
                httpServer = new TermuxMcpHttpServer(LOCAL_MCP_PORT, secret);
                httpServer.start();

                updateState(State.STARTING, "NGROK...", null);
                File ngrokBin = ensureNgrokBinary(appCtx);

                File ngrokDir = new File(appCtx.getFilesDir(), "ngrok");
                if (!ngrokDir.exists()) ngrokDir.mkdirs();
                File configFile = new File(ngrokDir, "ngrok.yml");
                String yaml = "version: \"2\"\n"
                    + "authtoken: " + cleanToken + "\n"
                    + "crl_noverify: true\n"
                    + "dns_resolver_ips:\n"
                    + "  - 1.1.1.1\n"
                    + "  - 8.8.8.8\n"
                    + "  - 8.8.4.4\n"
                    + "  - 1.0.0.1\n"
                    + "web_addr: 127.0.0.1:4040\n";
                try (FileOutputStream fos = new FileOutputStream(configFile)) {
                    fos.write(yaml.getBytes(StandardCharsets.UTF_8));
                }

                updateState(State.STARTING, "TUNNEL...", null);
                ProcessBuilder pb = new ProcessBuilder(
                    ngrokBin.getAbsolutePath(),
                    "http",
                    "127.0.0.1:" + LOCAL_MCP_PORT,
                    "--config", configFile.getAbsolutePath(),
                    "--log", "stdout",
                    "--log-format", "logfmt"
                );
                pb.directory(ngrokDir);
                pb.environment().put("HOME", ngrokDir.getAbsolutePath());
                pb.environment().put("TMPDIR", ngrokDir.getAbsolutePath());
                pb.redirectErrorStream(true);
                ngrokProcess = pb.start();

                final Process p = ngrokProcess;
                final AtomicReference<String> stdoutUrl = new AtomicReference<>(null);
                final AtomicReference<String> lastErr = new AtomicReference<>(null);
                Thread logDrainer = new Thread(() -> {
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            Matcher m = NGROK_URL_PATTERN.matcher(line);
                            if (m.find()) {
                                stdoutUrl.compareAndSet(null, m.group(1));
                            }
                            if (line.contains("lvl=eror") || line.contains("ERR_NGROK_") || line.contains("err=")) {
                                lastErr.set(line);
                            }
                        }
                    } catch (Exception ignored) {}
                }, "NgrokLogDrainer");
                logDrainer.setDaemon(true);
                logDrainer.start();

                String publicUrl = pollNgrokPublicUrl(p, stdoutUrl, lastErr, 35000);
                if (publicUrl == null) {
                    String errLine = lastErr.get();
                    if (errLine != null && !errLine.isEmpty()) {
                        throw new IOException(extractShortError(errLine));
                    }
                    throw new IOException("ngrok tunnel timeout");
                }
                if (publicUrl.endsWith("/")) {
                    publicUrl = publicUrl.substring(0, publicUrl.length() - 1);
                }
                String fullUrl = publicUrl + "/mcp/" + secret;
                updateState(State.RUNNING, "ONLINE", fullUrl);
            } catch (Exception e) {
                stopInternal();
                String msg = e.getMessage() != null ? e.getMessage() : "Error";
                if (msg.length() > 36) msg = msg.substring(0, 36);
                updateState(State.ERROR, "ERR: " + msg, null);
            }
        }, "TermuxMcpStarter");
        startThread.setDaemon(true);
        startThread.start();
    }

    private static String extractShortError(String line) {
        int errIdx = line.indexOf("ERR_NGROK_");
        if (errIdx >= 0) {
            return line.substring(errIdx, Math.min(line.length(), errIdx + 32));
        }
        int mIdx = line.indexOf("err=\"");
        if (mIdx >= 0) {
            int end = line.indexOf('"', mIdx + 5);
            if (end > mIdx + 5) return line.substring(mIdx + 5, end);
        }
        return line;
    }

    public synchronized void stop() {
        stopInternal();
        updateState(State.STOPPED, "OFF", null);
    }

    private void stopInternal() {
        if (ngrokProcess != null) {
            try { ngrokProcess.destroy(); } catch (Exception ignored) {}
            ngrokProcess = null;
        }
        if (httpServer != null) {
            try { httpServer.stop(); } catch (Exception ignored) {}
            httpServer = null;
        }
    }

    private File ensureNgrokBinary(Context ctx) throws IOException {
        File termuxNgrok = new File("/data/data/com.termux/files/usr/bin/ngrok");
        if (termuxNgrok.exists() && termuxNgrok.canExecute()) {
            return termuxNgrok;
        }
        File dir = new File(ctx.getFilesDir(), "ngrok");
        if (!dir.exists()) dir.mkdirs();
        File bin = new File(dir, "ngrok");
        if (bin.exists() && bin.length() > 1000000) {
            bin.setExecutable(true, false);
            return bin;
        }

        String arch = detectNgrokArch();
        String downloadUrl = "https://bin.equinox.io/c/bNyj1mQVY4c/ngrok-v3-stable-linux-" + arch + ".tgz";
        updateState(State.STARTING, "DL NGROK...", null);

        HttpURLConnection conn = (HttpURLConnection) new URL(downloadUrl).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setInstanceFollowRedirects(true);
        if (conn.getResponseCode() != 200) {
            throw new IOException("ngrok download HTTP " + conn.getResponseCode());
        }

        try (InputStream rawIn = new BufferedInputStream(conn.getInputStream());
             GZIPInputStream gzIn = new GZIPInputStream(rawIn)) {
            extractNgrokFromTar(gzIn, bin);
        } finally {
            conn.disconnect();
        }

        if (!bin.exists() || bin.length() < 1000000) {
            throw new IOException("ngrok extract failed");
        }
        bin.setExecutable(true, false);
        return bin;
    }

    private String detectNgrokArch() {
        String[] abis = Build.SUPPORTED_ABIS;
        if (abis != null && abis.length > 0) {
            String abi = abis[0];
            if (abi.contains("arm64")) return "arm64";
            if (abi.contains("armeabi")) return "arm";
            if (abi.contains("x86_64")) return "amd64";
            if (abi.contains("x86")) return "386";
        }
        return "arm64";
    }

    private void extractNgrokFromTar(InputStream tarIn, File destFile) throws IOException {
        byte[] header = new byte[512];
        while (readFully(tarIn, header, 512) == 512) {
            boolean allZero = true;
            for (int i = 0; i < 512; i++) {
                if (header[i] != 0) { allZero = false; break; }
            }
            if (allZero) break;

            String name = parseTarString(header, 0, 100);
            long size = parseTarOctal(header, 124, 12);
            long padded = ((size + 511) / 512) * 512;

            if (name.equals("ngrok") || name.endsWith("/ngrok")) {
                try (FileOutputStream fos = new FileOutputStream(destFile)) {
                    byte[] buf = new byte[8192];
                    long remaining = size;
                    while (remaining > 0) {
                        int toRead = (int) Math.min(buf.length, remaining);
                        int n = tarIn.read(buf, 0, toRead);
                        if (n == -1) break;
                        fos.write(buf, 0, n);
                        remaining -= n;
                    }
                }
                return;
            } else {
                long skip = padded;
                while (skip > 0) {
                    long s = tarIn.skip(skip);
                    if (s <= 0) {
                        if (tarIn.read() == -1) break;
                        s = 1;
                    }
                    skip -= s;
                }
            }
        }
    }

    private static int readFully(InputStream in, byte[] buf, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, total, len - total);
            if (n == -1) break;
            total += n;
        }
        return total;
    }

    private static String parseTarString(byte[] header, int offset, int length) {
        int end = offset;
        while (end < offset + length && header[end] != 0) end++;
        return new String(header, offset, end - offset, StandardCharsets.UTF_8).trim();
    }

    private static long parseTarOctal(byte[] header, int offset, int length) {
        long val = 0;
        for (int i = offset; i < offset + length; i++) {
            byte b = header[i];
            if (b == 0 || b == ' ') {
                if (val > 0) break;
                continue;
            }
            if (b >= '0' && b <= '7') {
                val = (val << 3) + (b - '0');
            }
        }
        return val;
    }

    private String pollNgrokPublicUrl(Process proc, AtomicReference<String> stdoutUrl,
                                      AtomicReference<String> lastErr, long timeoutMs) throws InterruptedException, IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline && state == State.STARTING) {
            String fromLog = stdoutUrl.get();
            if (fromLog != null && fromLog.startsWith("https://")) {
                return fromLog;
            }
            try {
                int code = proc.exitValue();
                String errLine = lastErr.get();
                if (errLine != null && !errLine.isEmpty()) {
                    throw new IOException(extractShortError(errLine));
                }
                throw new IOException("ngrok exited (" + code + ")");
            } catch (IllegalThreadStateException stillRunning) {
                // expected while running
            }
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:4040/api/tunnels").openConnection();
                conn.setConnectTimeout(1500);
                conn.setReadTimeout(1500);
                if (conn.getResponseCode() == 200) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    try (InputStream is = conn.getInputStream()) {
                        byte[] buf = new byte[2048];
                        int n;
                        while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
                    }
                    JSONObject obj = new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
                    JSONArray tunnels = obj.optJSONArray("tunnels");
                    if (tunnels != null) {
                        for (int i = 0; i < tunnels.length(); i++) {
                            JSONObject t = tunnels.getJSONObject(i);
                            String url = t.optString("public_url", "");
                            if (url.startsWith("https://")) {
                                return url;
                            }
                        }
                    }
                }
                conn.disconnect();
            } catch (Exception ignored) {}
            Thread.sleep(500);
        }
        return null;
    }
}
