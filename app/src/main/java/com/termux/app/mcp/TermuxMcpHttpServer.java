package com.termux.app.mcp;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class TermuxMcpHttpServer {

    private final int port;
    private final String secretToken;
    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private ExecutorService pool;
    private Thread acceptThread;

    public TermuxMcpHttpServer(int port, String secretToken) {
        this.port = port;
        this.secretToken = secretToken;
    }

    public synchronized void start() throws IOException {
        if (running) return;
        serverSocket = new ServerSocket(port, 50, InetAddress.getByName("127.0.0.1"));
        pool = Executors.newCachedThreadPool();
        running = true;
        acceptThread = new Thread(() -> {
            while (running) {
                try {
                    Socket client = serverSocket.accept();
                    pool.submit(() -> handleClient(client));
                } catch (IOException e) {
                    if (running) {
                        try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                    }
                }
            }
        }, "TermuxMcpAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) {}
            serverSocket = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.trim().isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].trim().toUpperCase(Locale.US);
            String rawPath = parts[1].trim();
            String path = rawPath.contains("?") ? rawPath.substring(0, rawPath.indexOf('?')) : rawPath;
            if (path.length() > 1 && path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(line.substring(0, idx).trim().toLowerCase(Locale.US),
                        line.substring(idx + 1).trim());
                }
            }

            // Handle Expect: 100-continue if sent by HTTP/1.1 clients
            String expect = headers.get("expect");
            if (expect != null && expect.toLowerCase(Locale.US).contains("100-continue")) {
                out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }

            if ("OPTIONS".equals(method)) {
                sendResponse(out, 204, "No Content", "text/plain", "", null, "POST, DELETE, OPTIONS");
                return;
            }

            if ("/health".equals(path)) {
                sendResponse(out, 200, "OK", "application/json", "{\"status\":\"ok\",\"server\":\"termux-mcp\"}", null, null);
                return;
            }

            if (!isAuthorized(path, headers)) {
                sendResponse(out, 401, "Unauthorized", "application/json",
                    "{\"error\":\"Unauthorized\"}", null, null);
                return;
            }

            // Per MCP Streamable HTTP spec: return 405 on GET when server does not open an unsolicited GET SSE stream
            if ("GET".equals(method)) {
                sendResponse(out, 405, "Method Not Allowed", "application/json",
                    "{\"error\":\"Method Not Allowed\"}", null, "POST, DELETE, OPTIONS");
                return;
            }

            if ("DELETE".equals(method)) {
                sendResponse(out, 204, "No Content", "text/plain", "", null, null);
                return;
            }

            if (!"POST".equals(method)) {
                sendResponse(out, 405, "Method Not Allowed", "application/json",
                    "{\"error\":\"Method not allowed\"}", null, "POST, DELETE, OPTIONS");
                return;
            }

            byte[] bodyBytes = readRequestBody(in, headers);
            String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8).trim();
            if (bodyStr.isEmpty()) {
                sendResponse(out, 400, "Bad Request", "application/json",
                    "{\"error\":\"Empty body\"}", null, null);
                return;
            }

            String sessionHeader = headers.get("mcp-session-id");

            if (bodyStr.startsWith("[")) {
                JSONArray batch = new JSONArray(bodyStr);
                JSONArray responses = new JSONArray();
                for (int i = 0; i < batch.length(); i++) {
                    JSONObject item = batch.getJSONObject(i);
                    String m = item.optString("method", "");
                    Object id = item.has("id") ? item.get("id") : null;
                    if (id == null || m.startsWith("notifications/")) continue;
                    if ("initialize".equals(m) && (sessionHeader == null || sessionHeader.isEmpty())) {
                        sessionHeader = UUID.randomUUID().toString();
                    }
                    responses.put(handleJsonRpc(m, id, item.optJSONObject("params")));
                }
                if (responses.length() == 0) {
                    sendResponse(out, 202, "Accepted", "application/json", "", sessionHeader, null);
                } else {
                    sendResponse(out, 200, "OK", "application/json", responses.toString(), sessionHeader, null);
                }
                return;
            }

            JSONObject req = new JSONObject(bodyStr);
            String rpcMethod = req.optString("method", "");
            Object id = req.has("id") ? req.get("id") : null;

            if (id == null || "notifications/initialized".equals(rpcMethod) || rpcMethod.startsWith("notifications/")) {
                sendResponse(out, 202, "Accepted", "application/json", "", sessionHeader, null);
                return;
            }

            JSONObject rpcResp = handleJsonRpc(rpcMethod, id, req.optJSONObject("params"));
            if ("initialize".equals(rpcMethod) && (sessionHeader == null || sessionHeader.isEmpty())) {
                sessionHeader = UUID.randomUUID().toString();
            }
            sendResponse(out, 200, "OK", "application/json", rpcResp.toString(), sessionHeader, null);
        } catch (Exception e) {
            try {
                OutputStream out = socket.getOutputStream();
                JSONObject err = new JSONObject()
                    .put("jsonrpc", "2.0")
                    .put("id", JSONObject.NULL)
                    .put("error", new JSONObject().put("code", -32603).put("message", String.valueOf(e.getMessage())));
                sendResponse(out, 500, "Internal Server Error", "application/json", err.toString(), null, null);
            } catch (Exception ignored) {}
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private boolean isAuthorized(String path, Map<String, String> headers) {
        if (("/mcp/" + secretToken).equals(path)) return true;
        if ("/mcp".equals(path)) {
            String auth = headers.get("authorization");
            if (auth != null && auth.equals("Bearer " + secretToken)) return true;
        }
        return false;
    }

    private JSONObject handleJsonRpc(String method, Object id, JSONObject params) throws JSONException {
        JSONObject resp = new JSONObject();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);

        try {
            if ("initialize".equals(method)) {
                String clientVersion = params != null ? params.optString("protocolVersion", "2025-03-26") : "2025-03-26";
                if (clientVersion == null || clientVersion.trim().isEmpty()) {
                    clientVersion = "2025-03-26";
                }
                JSONObject result = new JSONObject();
                result.put("protocolVersion", clientVersion);
                result.put("capabilities", new JSONObject().put("tools", new JSONObject().put("listChanged", false)));
                result.put("serverInfo", new JSONObject().put("name", "termux-mcp").put("version", "1.0.2"));
                resp.put("result", result);
            } else if ("ping".equals(method)) {
                resp.put("result", new JSONObject());
            } else if ("tools/list".equals(method)) {
                resp.put("result", new JSONObject().put("tools", TermuxMcpTools.buildToolsList()));
            } else if ("resources/list".equals(method)) {
                resp.put("result", new JSONObject().put("resources", new JSONArray()));
            } else if ("prompts/list".equals(method)) {
                resp.put("result", new JSONObject().put("prompts", new JSONArray()));
            } else if ("tools/call".equals(method)) {
                String toolName = params != null ? params.optString("name", "") : "";
                JSONObject toolArgs = params != null ? params.optJSONObject("arguments") : new JSONObject();
                try {
                    String textOut = TermuxMcpTools.callTool(toolName, toolArgs);
                    JSONArray content = new JSONArray().put(new JSONObject().put("type", "text").put("text", textOut));
                    resp.put("result", new JSONObject().put("content", content).put("isError", false));
                } catch (Exception toolErr) {
                    JSONArray content = new JSONArray().put(new JSONObject()
                        .put("type", "text")
                        .put("text", "Error: " + toolErr.getMessage()));
                    resp.put("result", new JSONObject().put("content", content).put("isError", true));
                }
            } else {
                resp.put("error", new JSONObject().put("code", -32601).put("message", "Method not found: " + method));
            }
        } catch (Exception e) {
            resp.put("error", new JSONObject().put("code", -32603).put("message", String.valueOf(e.getMessage())));
        }
        return resp;
    }

    private static byte[] readRequestBody(InputStream in, Map<String, String> headers) throws IOException {
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.US).contains("chunked")) {
            return readChunkedBody(in);
        }
        int contentLength = 0;
        if (headers.containsKey("content-length")) {
            try {
                contentLength = Integer.parseInt(headers.get("content-length"));
            } catch (NumberFormatException ignored) {}
        }
        return readFixedBytes(in, contentLength);
    }

    private static byte[] readChunkedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            sizeLine = sizeLine.trim();
            if (sizeLine.isEmpty()) continue;
            int chunkSize;
            try {
                chunkSize = Integer.parseInt(sizeLine, 16);
            } catch (NumberFormatException e) {
                break;
            }
            if (chunkSize == 0) {
                // Consume trailing headers / final CRLF
                while (true) {
                    String trailer = readLine(in);
                    if (trailer == null || trailer.isEmpty()) break;
                }
                break;
            }
            byte[] chunk = readFixedBytes(in, chunkSize);
            out.write(chunk);
            readLine(in); // consume CRLF after chunk
        }
        return out.toByteArray();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] readFixedBytes(InputStream in, int length) throws IOException {
        if (length <= 0) return new byte[0];
        byte[] buf = new byte[length];
        int read = 0;
        while (read < length) {
            int n = in.read(buf, read, length - read);
            if (n == -1) break;
            read += n;
        }
        if (read == length) return buf;
        byte[] trimmed = new byte[read];
        System.arraycopy(buf, 0, trimmed, 0, read);
        return trimmed;
    }

    private static void sendResponse(OutputStream out, int code, String status, String contentType,
                                     String body, String sessionId, String allowHeader) throws IOException {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(" ").append(status).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("; charset=utf-8\r\n");
        sb.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n");
        sb.append("Access-Control-Allow-Headers: Content-Type, Authorization, Accept, Mcp-Session-Id, MCP-Protocol-Version, ngrok-skip-browser-warning\r\n");
        sb.append("Access-Control-Expose-Headers: Mcp-Session-Id\r\n");
        if (allowHeader != null && !allowHeader.isEmpty()) {
            sb.append("Allow: ").append(allowHeader).append("\r\n");
        }
        if (sessionId != null && !sessionId.isEmpty()) {
            sb.append("Mcp-Session-Id: ").append(sessionId).append("\r\n");
        }
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        if (bodyBytes.length > 0) {
            out.write(bodyBytes);
        }
        out.flush();
    }
}
