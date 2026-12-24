package Server;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public class RequestHandler implements Runnable {
    private final Socket clientSocket;
    private final String serverName;
    private final SystemMonitor systemMonitor;

    public RequestHandler(Socket clientSocket, String serverName, SystemMonitor systemMonitor) {
        this.clientSocket = clientSocket;
        this.serverName = serverName;
        this.systemMonitor = systemMonitor;
    }

    @Override
    public void run() {
        try (Socket socket = clientSocket;
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
             OutputStream output = socket.getOutputStream()) {

            socket.setSoTimeout(20000);

            // One worker owns a socket and handles sequential HTTP/1.1 requests.
            while (!socket.isClosed()) {
                String requestLine = reader.readLine();
                if (requestLine == null) {
                    break;
                }
                if (requestLine.isBlank()) {
                    continue;
                }

                String[] parts = requestLine.trim().split("\\s+", 3);
                if (parts.length != 3) {
                    sendResponse(output, 400, "Bad Request", "Invalid HTTP request", "text/plain; charset=UTF-8", true);
                    break;
                }

                String method = parts[0];
                String target = parts[1];
                String version = parts[2];
                boolean clientAskedClose = false;
                boolean invalidHeaders = false;
                int contentLength = 0;

                String header;
                while ((header = reader.readLine()) != null && !header.isEmpty()) {
                    int colon = header.indexOf(':');
                    if (colon <= 0) {
                        invalidHeaders = true;
                        continue;
                    }
                    String key = header.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String value = header.substring(colon + 1).trim().toLowerCase(Locale.ROOT);
                    if ("connection".equals(key) && value.contains("close")) {
                        clientAskedClose = true;
                    }
                    if ("content-length".equals(key)) {
                        try {
                            contentLength = Math.max(0, Integer.parseInt(value));
                        } catch (NumberFormatException e) {
                            invalidHeaders = true;
                        }
                    }
                }

                if (invalidHeaders) {
                    sendResponse(output, 400, "Bad Request", "Invalid HTTP headers", "text/plain; charset=UTF-8", true);
                    break;
                }

                // Đọc bỏ body để không làm hỏng request kế tiếp trên cùng kết nối keep-alive
                long toSkip = contentLength;
                while (toSkip > 0) {
                    long skipped = reader.skip(toSkip);
                    if (skipped <= 0) break;
                    toSkip -= skipped;
                }

                boolean closeAfterResponse = clientAskedClose || !"HTTP/1.1".equalsIgnoreCase(version);
                if (!"GET".equalsIgnoreCase(method)) {
                    sendResponse(output, 405, "Method Not Allowed", "Only GET is supported",
                            "text/plain; charset=UTF-8", closeAfterResponse);
                } else {
                    String path = target;
                    String query = "";
                    int questionMark = target.indexOf('?');
                    if (questionMark >= 0) {
                        path = target.substring(0, questionMark);
                        query = target.substring(questionMark + 1);
                    }

                    if ("/".equals(path)) {
                        sendResponse(output, 200, "OK", "Hello from " + serverName, "text/plain; charset=UTF-8", closeAfterResponse);
                    } else if ("/test".equals(path)) {
                        sendResponse(output, 200, "OK", "Backend test successful: " + serverName,
                                "text/plain; charset=UTF-8", closeAfterResponse);
                    } else if ("/delay".equals(path)) {
                        int delay = getDelay(query);
                        if (delay < 0) {
                            sendResponse(output, 400, "Bad Request", "Invalid delay", "text/plain; charset=UTF-8", closeAfterResponse);
                        } else {
                            Thread.sleep(delay);
                            sendResponse(output, 200, "OK", "Delayed " + delay + " ms by " + serverName,
                                    "text/plain; charset=UTF-8", closeAfterResponse);
                        }
                    } else if ("/metrics".equals(path)
                            || "/OnlineExam/api/metrics".equals(path) && "METRICS".equalsIgnoreCase(getQueryParameter(query, "cmd"))
                            || "METRICS".equalsIgnoreCase(path)) {
                        SystemMonitor.Metrics metrics = systemMonitor.getCurrentMetrics();
                        String body = metrics.cpuPercent() + " " + metrics.ramPercent();
                        sendResponse(output, 200, "OK", body, "text/plain; charset=UTF-8", closeAfterResponse);
                    } else {
                        sendResponse(output, 404, "Not Found", "Endpoint not found",
                                "text/plain; charset=UTF-8", closeAfterResponse);
                    }
                }

                if (closeAfterResponse) {
                    break;
                }
            }
        } catch (java.net.SocketTimeoutException e) {
            // Idle keep-alive socket expired; this is expected pool lifecycle behavior.
        } catch (Exception e) {
            System.err.println("[" + serverName + "] Request error: " + e.getMessage());
        }
    }

    private String getQueryParameter(String query, String name) {
        if (query == null || query.isEmpty()) return null;
        for (String parameter : query.split("&")) {
            int equals = parameter.indexOf('=');
            String key = equals >= 0 ? parameter.substring(0, equals) : parameter;
            String value = equals >= 0 ? parameter.substring(equals + 1) : "";
            try {
                if (name.equals(URLDecoder.decode(key, StandardCharsets.UTF_8))) {
                    return URLDecoder.decode(value, StandardCharsets.UTF_8);
                }
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        return null;
    }

    private int getDelay(String query) {
        String value = getQueryParameter(query, "ms");
        if (value == null) return -1;
        try {
            int delay = Integer.parseInt(value);
            return delay >= 0 && delay <= 60000 ? delay : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void sendResponse(OutputStream output, int statusCode, String statusText,
                              String body, String contentType, boolean close) throws Exception {
        byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
        String response = "HTTP/1.1 " + statusCode + " " + statusText + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + bodyBytes.length + "\r\n"
                + "X-Backend-Name: " + serverName + "\r\n"
                + "Connection: " + (close ? "close" : "keep-alive") + "\r\n\r\n";

        output.write(response.getBytes(StandardCharsets.US_ASCII));
        output.write(bodyBytes);
        output.flush();
    }
}
