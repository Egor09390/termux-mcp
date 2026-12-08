package com.termux.app.mcp;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import com.termux.app.TermuxActivity;
import com.termux.app.TermuxService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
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

        SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().putString(KEY_NGROK_TOKEN, ngrokToken).apply();
        final String secret = getOrCreateSecret(appCtx);

        updateState(State.STARTING, "INIT...", null);

        startThread = new Thread(() -> {
            try {
                // 1. Start local MCP HTTP server
                httpServer = new TermuxMcpHttpServer(LOCAL_MCP_PORT, secret);
                httpServer.start();

                // 2. Ensure ngrok binary exists
                updateState(State.STARTING, "NGROK...", null);
                File ngrokBin = ensureNgrokBinary(appCtx);

                // 3. Write ngrok config file
                File ngrokDir = new File(appCtx.getFilesDir(), "ngrok");
                if (!ngrokDir.exists()) ngrokDir.mkdirs();
                File configFile = new File(ngrokDir, "ngrok.yml");
                String yaml = "version: \"2\"\nauthtoken: " + ngrokToken.replace("\n", "").replace("\r", "") + "\n";
                try (FileOutputStream fos = new FileOutputStream(configFile)) {
                    fos.write(yaml.getBytes(StandardCharsets.UTF_8));
                }

                // 4. Launch ngrok process
                updateState(State.STARTING, "TUNNEL...", null);
                ProcessBuilder pb = new ProcessBuilder(
                    ngrokBin.getAbsolutePath(),
                    "http",
                    "127.0.0.1:" + LOCAL_MCP_PORT,
                    "--config", configFile.getAbsolutePath(),
                    "--log", "stdout"
                );
                pb.directory(ngrokDir);
                pb.redirectErrorStream(true);
                ngrokProcess = pb.start();

                // Drain ngrok stdout so process never blocks
                final Process p = ngrokProcess;
                final StringBuilder ngrokLog = new StringBuilder();
                Thread logDrainer = new Thread(() -> {
                    try (InputStream is = p.getInputStream()) {
                        byte[] buf = new byte[1024];
                        int n;
                        while ((n = is.read(buf)) != -1) {
                            if (ngrokLog.length() < 4096) {
                                ngrokLog.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                            }
                        }
                    } catch (Exception ignored) {}
                }, "NgrokLogDrainer");
                logDrainer.setDaemon(true);
                logDrainer.start();

                // 5. Poll ngrok local API http://127.0.0.1:4040/api/tunnels
                String publicUrl = pollNgrokPublicUrl(30000);
                if (publicUrl == null) {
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
                if (msg.length() > 28) msg = msg.substring(0, 28);
                updateState(State.ERROR, "ERR: " + msg, null);
            }
        }, "TermuxMcpStarter");
        startThread.setDaemon(true);
        startThread.start();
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

    private String pollNgrokPublicUrl(long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline && state == State.STARTING) {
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
