package Gateway.api;

import Gateway.model.BackendServer;
import Gateway.model.ServerMetrics;
import Gateway.registry.ServerRegistry;
import Gateway.utils.AppLogger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;

public class DashboardApiServer {
    private final ServerRegistry registry;
    private final String bindHost;
    private final int dashboardPort;
    private final DashboardSecurityConfig securityConfig;
    private HttpServer httpServer;
    private ExecutorService executor;

    public DashboardApiServer(ServerRegistry registry, String bindHost, int dashboardPort) {
        this(registry, bindHost, dashboardPort, DashboardSecurityConfig.defaultForPort(dashboardPort));
    }

    public DashboardApiServer(ServerRegistry registry,
                              String bindHost,
                              int dashboardPort,
                              DashboardSecurityConfig securityConfig) {
        this.registry = registry;
        this.bindHost = bindHost;
        this.dashboardPort = dashboardPort;
        this.securityConfig = securityConfig != null
                ? securityConfig
                : DashboardSecurityConfig.defaultForPort(dashboardPort);
    }

    public void start() throws IOException {
        httpServer = HttpServer.create(
                new InetSocketAddress(bindHost, dashboardPort),
                0);

        httpServer.createContext("/", this::handleRequest);
        executor = Executors.newFixedThreadPool(4);
        httpServer.setExecutor(executor);
        httpServer.start();

        int boundPort = getPort();
        if (securityConfig.isAuthEnabled() && securityConfig.getAdminToken().isEmpty()) {
            AppLogger.LOGGER.severe(
                    "event=DASHBOARD_AUTH_MISCONFIGURED reason=MISSING_ADMIN_TOKEN "
                    + "message=\"Set DASHBOARD_ADMIN_TOKEN environment variable or dashboard.auth.token\"");
        }

        AppLogger.LOGGER.info(
                "event=DASHBOARD_STARTED bind_host=" + bindHost
                + " port=" + boundPort
                + " acl_enabled=" + securityConfig.getIpAcl().isEnabled()
                + " acl_default_policy=" + securityConfig.getIpAcl().getDefaultPolicy()
                + " auth_enabled=" + securityConfig.isAuthEnabled());

        System.out.printf(
                "Dashboard API port: %d (/, /api/servers)%n",
                boundPort
        );
    }

    public void stop() {
        if (httpServer != null) {
            httpServer.stop(0);
        }
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    public int getPort() {
        if (httpServer != null && httpServer.getAddress() != null) {
            return httpServer.getAddress().getPort();
        }
        return dashboardPort;
    }

    private void handleRequest(HttpExchange exchange) {
        String method = safeStr(exchange.getRequestMethod()).toUpperCase(Locale.ROOT);
        String path = exchange.getRequestURI() != null ? safeStr(exchange.getRequestURI().getPath()) : "/";
        String rawQuery = exchange.getRequestURI() != null ? exchange.getRequestURI().getRawQuery() : null;
        InetAddress remoteAddr = exchange.getRemoteAddress() != null ? exchange.getRemoteAddress().getAddress() : null;

        try {
            // 1. Kiem tra Host header de chong DNS rebinding
            String hostHeader = exchange.getRequestHeaders().getFirst("Host");
            if (hostHeader == null || hostHeader.isBlank()
                    || !securityConfig.getAllowedHosts().contains(hostHeader.trim().toLowerCase(Locale.ROOT))) {
                logAccess("DENY", "HOST_NOT_ALLOWED",
                        remoteAddr != null ? remoteAddr.getHostAddress() : "unknown",
                        remoteAddr != null ? remoteAddr.getHostAddress() : "unknown",
                        method, path, 403);
                sendJsonError(exchange, 403, "forbidden", "Host header khong hop le");
                return;
            }

            // 2. Kiem tra IP ACL (va chong gia mao X-Forwarded-For)
            String xff = exchange.getRequestHeaders().getFirst("X-Forwarded-For");
            IpAcl.AclDecision aclDecision = securityConfig.getIpAcl().evaluate(remoteAddr, xff);
            if (aclDecision.isForwardedHeaderIgnored()) {
                AppLogger.LOGGER.warning(
                        "event=DASHBOARD_XFF_IGNORED remote_ip=" + aclDecision.getRemoteIp()
                        + " path=" + path + " reason=UNTRUSTED_PROXY");
            }
            if (!aclDecision.isAllowed()) {
                logAccess("DENY", aclDecision.getReason(), aclDecision.getRemoteIp(),
                        aclDecision.getEffectiveIp(), method, path, 403);
                sendJsonError(exchange, 403, "forbidden", "Truy cap bi tu choi boi chinh sach ACL");
                return;
            }

            // 3. Chan truyen token qua URL query string tren moi endpoint
            if (containsTokenInQuery(rawQuery)) {
                logAccess("DENY", "TOKEN_IN_URL_REJECTED", aclDecision.getRemoteIp(),
                        aclDecision.getEffectiveIp(), method, path, 400);
                sendJsonError(exchange, 400, "invalid_request", "Khong duoc truyen token xac thuc trong URL");
                return;
            }

            // 4. Dinh tuyen theo duong dan chinh xac (exact path)
            if ("/".equals(path) || "/dashboard".equals(path) || "/server-dashboard.html".equals(path)) {
                handleDashboardHtml(exchange, method, path, aclDecision);
                return;
            }

            if ("/api/servers".equals(path)) {
                handleServersApi(exchange, method, path, aclDecision);
                return;
            }

            logAccess("DENY", "NOT_FOUND", aclDecision.getRemoteIp(),
                    aclDecision.getEffectiveIp(), method, path, 404);
            sendJsonError(exchange, 404, "not_found", "Khong tim thay tai nguyen yeu cau");
        } catch (Exception e) {
            AppLogger.LOGGER.log(Level.SEVERE,
                    "event=DASHBOARD_INTERNAL_ERROR method=" + method + " path=" + path, e);
            try {
                sendJsonError(exchange, 500, "internal_error", "Da xay ra loi noi bo khi xu ly yeu cau");
            } catch (IOException ignored) {
            }
        } finally {
            exchange.close();
        }
    }

    private void handleDashboardHtml(HttpExchange exchange,
                                     String method,
                                     String path,
                                     IpAcl.AclDecision aclDecision) throws IOException {
        if (!"GET".equals(method)) {
            exchange.getResponseHeaders().set("Allow", "GET");
            logAccess("DENY", "METHOD_NOT_ALLOWED", aclDecision.getRemoteIp(),
                    aclDecision.getEffectiveIp(), method, path, 405);
            sendJsonError(exchange, 405, "method_not_allowed", "Phuong thuc HTTP khong duoc ho tro");
            return;
        }

        Path htmlPath = securityConfig.getDashboardHtmlPath();
        if (htmlPath == null || !Files.isRegularFile(htmlPath) || !Files.isReadable(htmlPath)) {
            AppLogger.LOGGER.warning("event=DASHBOARD_HTML_MISSING path=" + htmlPath);
            logAccess("DENY", "HTML_UNAVAILABLE", aclDecision.getRemoteIp(),
                    aclDecision.getEffectiveIp(), method, path, 503);
            sendJsonError(exchange, 503, "service_unavailable", "Giao dien Dashboard hien khong kha dung");
            return;
        }

        byte[] htmlBytes = Files.readAllBytes(htmlPath);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("X-Frame-Options", "DENY");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        exchange.getResponseHeaders().set("Content-Security-Policy",
                "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'");

        exchange.sendResponseHeaders(200, htmlBytes.length);
        exchange.getResponseBody().write(htmlBytes);
        logAccess("ALLOW", aclDecision.getReason(), aclDecision.getRemoteIp(),
                aclDecision.getEffectiveIp(), method, path, 200);
    }

    private void handleServersApi(HttpExchange exchange,
                                  String method,
                                  String path,
                                  IpAcl.AclDecision aclDecision) throws IOException {
        // Kiem tra CORS Origin truoc cho ca OPTIONS va GET
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin != null && !origin.isBlank()) {
            String trimmedOrigin = origin.trim();
            if (!securityConfig.getAllowedOrigins().contains(trimmedOrigin)) {
                logAccess("DENY", "CORS_ORIGIN_DENIED", aclDecision.getRemoteIp(),
                        aclDecision.getEffectiveIp(), method, path, 403);
                sendJsonError(exchange, 403, "cors_denied", "Origin khong duoc phep truy cap Dashboard API");
                return;
            }
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", trimmedOrigin);
            exchange.getResponseHeaders().set("Vary", "Origin");
            exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, OPTIONS");
            exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Authorization, Content-Type");
            exchange.getResponseHeaders().set("Access-Control-Max-Age", "600");
        }

        if ("OPTIONS".equals(method)) {
            exchange.getResponseHeaders().set("Allow", "GET, OPTIONS");
            exchange.sendResponseHeaders(204, -1);
            logAccess("ALLOW", "CORS_PREFLIGHT", aclDecision.getRemoteIp(),
                    aclDecision.getEffectiveIp(), method, path, 204);
            return;
        }

        if (!"GET".equals(method)) {
            exchange.getResponseHeaders().set("Allow", "GET, OPTIONS");
            logAccess("DENY", "METHOD_NOT_ALLOWED", aclDecision.getRemoteIp(),
                    aclDecision.getEffectiveIp(), method, path, 405);
            sendJsonError(exchange, 405, "method_not_allowed", "Chi ho tro phuong thuc GET cho /api/servers");
            return;
        }

        // Xac thuc Admin Bearer Token (Defense-in-Depth)
        if (securityConfig.isAuthEnabled()) {
            String expectedToken = securityConfig.getAdminToken();
            if (expectedToken.isEmpty()) {
                logAccess("DENY", "AUTH_NOT_CONFIGURED", aclDecision.getRemoteIp(),
                        aclDecision.getEffectiveIp(), method, path, 503);
                sendJsonError(exchange, 503, "auth_not_configured", "Dashboard chua duoc cau hinh token xac thuc");
                return;
            }

            String providedToken = extractBearerToken(exchange.getRequestHeaders().getFirst("Authorization"));
            if (providedToken == null || !constantTimeEquals(expectedToken, providedToken)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"GatewayDashboard\"");
                logAccess("DENY", "AUTH_FAILED", aclDecision.getRemoteIp(),
                        aclDecision.getEffectiveIp(), method, path, 401);
                sendJsonError(exchange, 401, "unauthorized", "Token xac thuc khong hop le hoac bi thieu");
                return;
            }
        }

        byte[] response = buildServersJson().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(200, response.length);
        exchange.getResponseBody().write(response);

        logAccess("ALLOW", aclDecision.getReason(), aclDecision.getRemoteIp(),
                aclDecision.getEffectiveIp(), method, path, 200);
    }

    private String buildServersJson() {
        List<BackendServer> servers = registry.getServers();
        StringBuilder json = new StringBuilder("[");

        for (int i = 0; i < servers.size(); i++) {
            BackendServer server = servers.get(i);
            ServerMetrics metrics = server.getMetrics();

            double cpu = metrics == null ? 0 : metrics.getCpuUsage();
            double ram = metrics == null ? 0 : metrics.getRamUsage();
            double latency = metrics == null ? 0 : metrics.getLatency();

            json.append("{")
                    .append("\"name\":\"").append(jsonEscape(server.getName())).append("\",")
                    .append("\"host\":\"").append(jsonEscape(server.getHost())).append(":").append(server.getPort()).append("\",")
                    .append("\"alive\":").append(server.isAlive()).append(",")
                    .append("\"cpu\":").append(cpu).append(",")
                    .append("\"ram\":").append(ram).append(",")
                    .append("\"latency\":").append(latency).append(",")
                    .append("\"connections\":").append(server.getActiveConnections()).append(",")
                    .append("\"totalRequests\":").append(server.getTotalRequests())
                    .append("}");

            if (i < servers.size() - 1) {
                json.append(",");
            }
        }

        json.append("]");
        return json.toString();
    }

    private static void sendJsonError(HttpExchange exchange, int status, String errorCode, String message)
            throws IOException {
        String body = "{\"error\":\"" + jsonEscape(errorCode)
                + "\",\"message\":\"" + jsonEscape(message) + "\"}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String extractBearerToken(String authHeader) {
        if (authHeader == null) {
            return null;
        }
        String trimmed = authHeader.trim();
        if (trimmed.length() <= 7) {
            return null;
        }
        if (!trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        String token = trimmed.substring(7).trim();
        return token.isEmpty() ? null : token;
    }

    private static boolean constantTimeEquals(String expected, String actual) {
        byte[] expectedBytes = expected.getBytes(StandardCharsets.UTF_8);
        byte[] actualBytes = actual.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedBytes, actualBytes);
    }

    private static boolean containsTokenInQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return false;
        }
        for (String param : rawQuery.split("&")) {
            int eqIdx = param.indexOf('=');
            String key = (eqIdx >= 0 ? param.substring(0, eqIdx) : param).trim().toLowerCase(Locale.ROOT);
            if ("token".equals(key) || "access_token".equals(key) || "auth".equals(key)) {
                return true;
            }
        }
        return false;
    }

    private static void logAccess(String decision,
                                  String reason,
                                  String remoteIp,
                                  String effectiveIp,
                                  String method,
                                  String path,
                                  int status) {
        AppLogger.LOGGER.info(
                "event=DASHBOARD_ACCESS"
                + " decision=" + decision
                + " reason=" + reason
                + " remote_ip=" + remoteIp
                + " effective_ip=" + effectiveIp
                + " method=" + method
                + " path=" + path
                + " status=" + status);
    }

    private static String safeStr(String value) {
        return value == null ? "" : value;
    }

    private static String jsonEscape(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (char ch : value.toCharArray()) {
            switch (ch) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (ch < 0x20) out.append(String.format("\\u%04x", (int) ch));
                    else out.append(ch);
            }
        }
        return out.toString();
    }
}
