package Gateway.monitoring;

import Gateway.connection.BackendConnectionPool;
import Gateway.model.BackendServer;
import Gateway.model.ServerMetrics;
import Gateway.registry.ServerRegistry;
import Gateway.utils.AppLogger;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class HealthMonitor {

    private static final Pattern JSON_CPU = Pattern.compile("\"cpu\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)");
    private static final Pattern JSON_RAM = Pattern.compile("\"ram\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)");

    private final ServerRegistry registry;
    private final String metricsPath;
    private final BackendConnectionPool connectionPool;
    private final Set<String> metricsUnavailableBackends = ConcurrentHashMap.newKeySet();

    public HealthMonitor(ServerRegistry registry, String metricsPath) {
        this(registry, metricsPath, null);
    }

    public HealthMonitor(ServerRegistry registry, String metricsPath, BackendConnectionPool connectionPool) {
        this.registry = registry;
        this.metricsPath = metricsPath;
        this.connectionPool = connectionPool;
    }

    public void start(ScheduledExecutorService monitorPool) {
        monitorPool.scheduleAtFixedRate(this::checkAllServers, 0, 1, TimeUnit.SECONDS);
    }

    private void checkAllServers() {
        for (BackendServer server : registry.getServers()) {
            // Một lỗi bất ngờ ở một Backend không được làm chết cả HealthMonitor:
            // scheduleAtFixedRate sẽ hủy mọi lần chạy sau nếu task ném exception.
            try {
                checkOne(server);
            } catch (Throwable t) {
                AppLogger.LOGGER.log(java.util.logging.Level.WARNING,
                        "event=HEALTH_CHECK_ERROR backend=" + server.getName(), t);
            }
        }
    }

    private void checkOne(BackendServer server) {
        boolean wasAlive = server.isAlive();
        boolean alive = checkServer(server);
        server.setAlive(alive);

        if (alive != wasAlive) {
            AppLogger.LOGGER.info("event=BACKEND_STATE_CHANGED"
                    + " backend=" + server.getName()
                    + " state=" + (alive ? "UP" : "DOWN"));
            // Socket cũ có thể đã chết khi Backend khởi động lại -> bỏ các kết nối rảnh.
            if (connectionPool != null) {
                connectionPool.clearIdle(server);
            }
        }

        if (alive) {
            collectMetrics(server);
        } else {
            metricsUnavailableBackends.remove(server.getAddressKey());
            ServerMetrics metrics = server.getMetrics();
            metrics.setCpuUsage(-1);
            metrics.setRamUsage(-1);
            metrics.setLatency(-1);
            metrics.resetPeakLatency();
        }

        AppLogger.LOGGER.fine(server.getName()
                + ": " + (alive ? "UP" : "DOWN")
                + " | Connections: " + server.getActiveConnections()
                + " | CPU: " + server.getMetrics().getCpuUsage()
                + " | RAM: " + server.getMetrics().getRamUsage()
                + " | Latency: " + server.getMetrics().getLatency());
    }

    private boolean checkServer(BackendServer server) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(server.getHost(), server.getPort()), 1000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private void collectMetrics(BackendServer server) {
        HttpURLConnection connection = null;
        ServerMetrics metrics = server.getMetrics();

        try {
            URI backendBase = new URI("http", null, server.getHost(), server.getPort(), "/", null, null);
            URI metricsEndpoint = backendBase.resolve(metricsPath);
            URL url = metricsEndpoint.toURL();

            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(1000);
            connection.setReadTimeout(1000);
            connection.setRequestProperty("Accept", "text/plain, application/json");

            if (connection.getResponseCode() != 200) {
                throw new IOException("Metrics API returned HTTP " + connection.getResponseCode());
            }

            StringBuilder body = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) body.append(line).append('\n');
            }

            double[] values = parseMetrics(body.toString());
            metrics.setCpuUsage(values[0]);
            metrics.setRamUsage(values[1]);
            metricsUnavailableBackends.remove(server.getAddressKey());

        } catch (IOException | URISyntaxException | NumberFormatException e) {
            // Metrics unavailable does not mean that the backend itself is down.
            metrics.setCpuUsage(-1);
            metrics.setRamUsage(-1);
            String message = "event=METRICS_UNAVAILABLE"
                    + " backend=" + server.getName()
                    + " reason=" + e.getMessage();
            if (metricsUnavailableBackends.add(server.getAddressKey())) {
                AppLogger.LOGGER.warning(message);
            } else {
                AppLogger.LOGGER.fine(message);
            }
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private double[] parseMetrics(String response) throws IOException {
        String body = response == null ? "" : response.trim();
        if (body.isEmpty()) throw new IOException("Empty metrics response");

        double cpu;
        double ram;
        if (body.startsWith("{")) {
            Matcher cpuMatcher = JSON_CPU.matcher(body);
            Matcher ramMatcher = JSON_RAM.matcher(body);
            if (!cpuMatcher.find() || !ramMatcher.find()) {
                throw new IOException("JSON metrics must contain cpu and ram");
            }
            cpu = Double.parseDouble(cpuMatcher.group(1));
            ram = Double.parseDouble(ramMatcher.group(1));
        } else {
            String[] values = body.split("\\s+");
            if (values.length != 2) throw new IOException("Invalid metrics format");
            cpu = Double.parseDouble(values[0]);
            ram = Double.parseDouble(values[1]);
        }

        if (!Double.isFinite(cpu) || !Double.isFinite(ram)
                || cpu < 0 || cpu > 100 || ram < 0 || ram > 100) {
            throw new IOException("Invalid CPU/RAM values");
        }
        return new double[]{cpu, ram};
    }
}
