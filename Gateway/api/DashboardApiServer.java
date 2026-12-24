package Gateway.api;

import Gateway.model.BackendServer;
import Gateway.model.ServerMetrics;
import Gateway.registry.ServerRegistry;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;

public class DashboardApiServer {
    private final ServerRegistry registry;
    private HttpServer httpServer;
    private final int dashboardPort;
    private final String bindHost;

    public DashboardApiServer(ServerRegistry registry, String bindHost, int dashboardPort) {
        this.registry = registry;
        this.bindHost = bindHost;
        this.dashboardPort = dashboardPort;
    }

    public void start() throws IOException {
        httpServer = HttpServer.create(
                new InetSocketAddress(bindHost, dashboardPort),
                0);

        httpServer.createContext(
                "/api/servers",
                this::handleServers);

        httpServer.setExecutor(
                Executors.newFixedThreadPool(2));

        httpServer.start();

        System.out.printf(
                "Dashboard API port: %d (/api/servers)%n",
                httpServer.getAddress().getPort()
        );
    }

    private void handleServers(HttpExchange exchange)
            throws IOException {

        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.sendResponseHeaders(405, -1);
            return;
        }

        StringBuilder json = new StringBuilder("[");

        for (int i = 0; i < registry.getServers().size(); i++) {
            BackendServer server = registry.getServers().get(i);

            ServerMetrics metrics = server.getMetrics();

            double cpu = metrics == null
                    ? 0
                    : metrics.getCpuUsage();

            double ram = metrics == null
                    ? 0
                    : metrics.getRamUsage();

            double latency = metrics == null
                    ? 0
                    : metrics.getLatency();

            json.append("{")
                    .append("\"name\":\"")
                    .append(jsonEscape(server.getName()))
                    .append("\",")

                    .append("\"host\":\"")
                    .append(jsonEscape(server.getHost()))
                    .append(":")
                    .append(server.getPort())
                    .append("\",")

                    .append("\"alive\":")
                    .append(server.isAlive())
                    .append(",")

                    .append("\"cpu\":")
                    .append(cpu)
                    .append(",")

                    .append("\"ram\":")
                    .append(ram)
                    .append(",")

                    .append("\"latency\":")
                    .append(latency)
                    .append(",")

                    .append("\"connections\":")
                    .append(server.getActiveConnections())
                    .append(",")

                    .append("\"totalRequests\":")
                    .append(server.getTotalRequests())

                    .append("}");

            if (i < registry.getServers().size() - 1) {
                json.append(",");
            }
        }

        json.append("]");

        byte[] response = json.toString()
                .getBytes(StandardCharsets.UTF_8);

        exchange.getResponseHeaders().set(
                "Content-Type",
                "application/json; charset=UTF-8");

        // Cho phép dashboard HTML gọi API, dù mở file trực tiếp.
        exchange.getResponseHeaders().set(
                "Access-Control-Allow-Origin",
                "*");

        exchange.sendResponseHeaders(200, response.length);

        exchange.getResponseBody().write(response);
        exchange.close();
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
