package tests;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

public class RetryTestBackend {
    private static final AtomicInteger ORDER_COUNT = new AtomicInteger(0);

    public static void main(String[] args) throws IOException {
        String name = args.length > 0 ? args[0] : "TestServer";
        int port = args.length > 1 ? Integer.parseInt(args[1]) : 8086;
        // normal | fail503 | fail500 | fail429
        String mode = args.length > 2 ? args[2] : "normal";

        System.out.println("[" + name + "] Listening on port " + port + " (mode=" + mode + ")");
        try (ServerSocket server = new ServerSocket(port)) {
            while (true) {
                Socket socket = server.accept();
                new Thread(() -> handle(socket, name, mode)).start();
            }
        }
    }

    private static void handle(Socket socket, String name, String mode) {
        try (Socket s = socket) {
            s.setSoTimeout(15000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;

            String[] parts = requestLine.split("\\s+");
            if (parts.length < 3) return;
            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];

            Map<String, String> headers = new HashMap<>();
            int contentLength = 0;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String v = line.substring(colon + 1).trim();
                    headers.put(k, v);
                    if ("content-length".equals(k)) {
                        contentLength = Integer.parseInt(v);
                    }
                }
            }

            byte[] body = readExactly(in, contentLength);
            String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
            String query = target.contains("?") ? target.substring(target.indexOf('?') + 1) : "";
            String key = headers.getOrDefault("idempotency-key", "-");

            // Health check metrics cho Gateway
            if (path.contains("metrics")) {
                send(out, method, 200, "OK", "15.0 30.0", null);
                return;
            }

            // Test Partial Response (gửi dở header+body rồi cắt socket)
            if ("/partial".equals(path)) {
                System.out.println("[" + name + "] " + method + " " + target + " -> PARTIAL");
                String partial = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 100\r\nConnection: close\r\n\r\nHALF";
                out.write(partial.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                return;
            }

            // Test trả mã lỗi tùy ý: /status?code=429&retryAfter=1
            if ("/status".equals(path)) {
                int code = getIntParam(query, "code", 200);
                String retryAfter = getParam(query, "retryAfter");
                Map<String, String> extra = new HashMap<>();
                if (retryAfter != null) extra.put("Retry-After", retryAfter);
                System.out.println("[" + name + "] " + method + " " + target + " -> " + code);
                send(out, method, code, statusText(code), "from=" + name + " code=" + code, extra);
                return;
            }

            // Test delay / timeout: /delay?ms=12000
            int delayMs = getIntParam(query, "ms", 0);
            if (delayMs > 0) {
                System.out.println("[" + name + "] " + method + " " + target + " sleeping " + delayMs + "ms");
                Thread.sleep(delayMs);
            }

            // Nếu đang ở chế độ giả lập lỗi cho endpoint nghiệp vụ
            if ("fail503".equals(mode)) {
                System.out.println("[" + name + "] " + method + " " + target + " key=" + key + " -> 503");
                send(out, method, 503, "Service Unavailable", "fail from " + name, null);
                return;
            }
            if ("fail500".equals(mode)) {
                System.out.println("[" + name + "] " + method + " " + target + " key=" + key + " -> 500");
                send(out, method, 500, "Internal Server Error", "fail from " + name, null);
                return;
            }
            if ("fail429".equals(mode)) {
                System.out.println("[" + name + "] " + method + " " + target + " key=" + key + " -> 429");
                Map<String, String> extra = Map.of("Retry-After", "1");
                send(out, method, 429, "Too Many Requests", "rate limited by " + name, extra);
                return;
            }

            if ("POST".equals(method) && "/orders".equals(path)) {
                int count = ORDER_COUNT.incrementAndGet();
                String resp = "server=" + name + " orderCount=" + count + " key=" + key
                        + " body=" + new String(body, StandardCharsets.UTF_8);
                System.out.println("[" + name + "] " + resp);
                send(out, method, 200, "OK", resp, null);
                return;
            }

            String resp = "server=" + name + " method=" + method + " path=" + path + " key=" + key;
            System.out.println("[" + name + "] " + resp);
            send(out, method, 200, "OK", resp, null);
        } catch (Exception e) {
            System.out.println("[" + name + "] error: " + e.getMessage());
        }
    }

    private static void send(OutputStream out, String method, int code, String text,
                             String body, Map<String, String> extraHeaders) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(" ").append(text).append("\r\n");
        sb.append("Content-Type: text/plain; charset=UTF-8\r\n");
        sb.append("Content-Length: ").append(bytes.length).append("\r\n");
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        if (!"HEAD".equals(method)) {
            out.write(bytes);
        }
        out.flush();
    }

    private static String statusText(int code) {
        return switch (code) {
            case 200 -> "OK";
            case 400 -> "Bad Request";
            case 429 -> "Too Many Requests";
            case 500 -> "Internal Server Error";
            case 502 -> "Bad Gateway";
            case 503 -> "Service Unavailable";
            case 504 -> "Gateway Timeout";
            default -> "Status " + code;
        };
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
        }
        if (c == -1 && buf.size() == 0) return null;
        return buf.toString(StandardCharsets.ISO_8859_1);
    }

    private static byte[] readExactly(InputStream in, int len) throws IOException {
        byte[] data = new byte[len];
        int read = 0;
        while (read < len) {
            int n = in.read(data, read, len - read);
            if (n == -1) break;
            read += n;
        }
        return data;
    }

    private static String getParam(String query, String key) {
        if (query == null || query.isEmpty()) return null;
        for (String p : query.split("&")) {
            String[] kv = p.split("=", 2);
            if (kv.length == 2 && key.equals(kv[0])) return kv[1];
        }
        return null;
    }

    private static int getIntParam(String query, String key, int def) {
        String v = getParam(query, key);
        if (v == null) return def;
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return def;
        }
    }
}