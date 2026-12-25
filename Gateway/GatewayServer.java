package Gateway;

import Gateway.api.DashboardApiServer;
import Gateway.api.DashboardSecurityConfig;
import Gateway.connection.BackendConnectionPool;
import Gateway.forwarding.RequestForwarder;
import Gateway.handler.ClientHandler;
import Gateway.loadbalancer.DynamicLoadBalancer;
import Gateway.loadbalancer.LoadBalancer;
import Gateway.loadbalancer.LeastConnectionLoadBalancer;
import Gateway.loadbalancer.WeightedLeastConnectionLoadBalancer;
import Gateway.loadbalancer.RoundRobinLoadBalancer;
import Gateway.loadbalancer.AdaptiveLoadBalancer;
import Gateway.loadbalancer.PeakEWMALoadBalancer;
import Gateway.model.BackendServer;
import Gateway.monitoring.HealthMonitor;
import Gateway.registry.ServerRegistry;

import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.logging.Level;
import Gateway.utils.AppLogger;
import Gateway.utils.SSLContextHelper;

import Gateway.retry.IdempotencyStore;
import Gateway.retry.RetryPolicy;


public class GatewayServer {
    
    private final ConfigLoader config = new ConfigLoader();
    private final int gatewayPort;
    private final int dashboardPort;
    private final String algorithm;
    private final String gatewayHost;
    private final String dashboardHost;

    private final ThreadPoolExecutor requestPool = new ThreadPoolExecutor(
            20, 20, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(100),
            new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService monitorPool = Executors.newScheduledThreadPool(3);

    public GatewayServer() {
        this(null);
    }

    public GatewayServer(String algorithmOverride) {
        this.gatewayPort = config.getInt("gateway.port", 5000);
        this.dashboardPort = config.getInt("dashboard.port", 5005);
        if (algorithmOverride != null && !algorithmOverride.trim().isEmpty()) {
            this.algorithm = algorithmOverride.trim();
        } else {
            this.algorithm = config.getString("loadbalancer.algorithm", "round_robin").trim();
        }
        // Biến môi trường ưu tiên hơn file cấu hình (cần cho Docker: GATEWAY_HOST=0.0.0.0)
        this.gatewayHost = envOrConfig("GATEWAY_HOST", "gateway.host", "127.0.0.1");
        this.dashboardHost = envOrConfig("DASHBOARD_HOST", "dashboard.host", "127.0.0.1");
    }

    public void start() {
        ServerRegistry registry = new ServerRegistry();

        // Đọc danh sách server linh hoạt từ file config.properties
        int serverCount = config.getInt("server.count", 3);
        for (int i = 1; i <= serverCount; i++) {
            String name = config.getString("server." + i + ".name", "Server " + i);
            String host = config.getString("server." + i + ".host", "localhost");
            int port = config.getInt("server." + i + ".port", 5000 + i);
            int weight = config.getInt("server." + i + ".weight", 1);
            
            registry.addServer(new BackendServer(name, host, port, weight));
            AppLogger.LOGGER.info("event=BACKEND_CONFIGURED backend=" + name + " host=" + host + " port=" + port);
            System.out.println("[Gateway] Đã nạp " + name + " -> " + host + ":" + port);
        }

        LoadBalancer loadBalancer = createLoadBalancer(algorithm, registry);
        // Khởi tạo Connection Pool cho danh sách server từ registry
        BackendConnectionPool connectionPool = new BackendConnectionPool(registry.getServers());
        RequestForwarder forwarder = new RequestForwarder(connectionPool);
        String metricsPath = config.getString(
                "backend.metrics.path",
                "/OnlineExam/api/metrics?cmd=METRICS"
        );

        HealthMonitor healthMonitor = new HealthMonitor(
                registry,
                metricsPath,
                connectionPool
        );

        healthMonitor.start(monitorPool);

        DashboardSecurityConfig dashboardSecurityConfig =
                DashboardSecurityConfig.fromConfig(config, dashboardPort);
        DashboardApiServer dashboardApi = new DashboardApiServer(
                registry, dashboardHost, dashboardPort, dashboardSecurityConfig);
        try {
            dashboardApi.start();
        } catch (Exception e) {
            AppLogger.LOGGER.log(Level.SEVERE, "event=DASHBOARD_START_FAILED", e);
        }

        // Khởi tạo SSL Server Socket lắng nghe kết nối HTTPS từ Client
        try{
            String keystorePath = System.getenv("GATEWAY_TLS_KEYSTORE");
            String keystorePassword = System.getenv("GATEWAY_TLS_PASSWORD");

            if (keystorePath == null || keystorePath.isBlank()
                    || keystorePassword == null || keystorePassword.isBlank()) {
                throw new IllegalStateException(
                        "Thiếu GATEWAY_TLS_KEYSTORE hoặc GATEWAY_TLS_PASSWORD"
                );
            }

            javax.net.ssl.SSLServerSocketFactory sslFactory =
                    SSLContextHelper.createSSLServerSocketFactory(
                            keystorePath, keystorePassword
                    );

            try (ServerSocket serverSocket = sslFactory.createServerSocket(
                    gatewayPort, 50,
                    java.net.InetAddress.getByName(gatewayHost))) {
                AppLogger.LOGGER.info("event=GATEWAY_STARTED gateway_port=" + gatewayPort + " dashboard_port=" + dashboardPort
                        + " algorithm=" + loadBalancer.getClass().getSimpleName());
                System.out.println("=================================================");
                System.out.println("   Gateway đang chạy tại port " + gatewayPort);
                System.out.println("   Thuật toán: " + loadBalancer.getClass().getSimpleName());
                System.out.println("   Dashboard API tại: http://localhost:" + dashboardPort + "/api/servers");
                System.out.println("=================================================");
                IdempotencyStore idempotencyStore = new IdempotencyStore();
                Socket clientSocket;
                RetryPolicy retryPolicy = new RetryPolicy();

                while (!serverSocket.isClosed()) {
                    try {
                        clientSocket = serverSocket.accept();
                    } catch (IOException e) {
                        if (serverSocket.isClosed()) break;
                        // Lỗi thoáng qua (ví dụ hết file descriptor): ghi log và tiếp tục nhận kết nối.
                        AppLogger.LOGGER.log(Level.WARNING, "event=ACCEPT_ERROR", e);
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        continue;
                    }
                    try {
                        requestPool.execute(new ClientHandler(
                                clientSocket, loadBalancer, forwarder, retryPolicy, idempotencyStore
                        ));
                    } catch (RejectedExecutionException e) {
                        rejectClient(clientSocket);
                        AppLogger.LOGGER.warning(
                            "event=GATEWAY_OVERLOADED"
                            + " reason=THREAD_POOL_FULL"
                            + " active_workers=" + requestPool.getActiveCount()
                            + " queue_size=" + requestPool.getQueue().size()
                            + " queue_capacity=" + (requestPool.getQueue().size()
                            + requestPool.getQueue().remainingCapacity())
                        );
                    } catch (RuntimeException e) {
                        closeQuietly(clientSocket);
                        AppLogger.LOGGER.log(Level.WARNING, "event=DISPATCH_ERROR", e);
                    }
                }
            } 
        } catch (Exception e) {
            e.printStackTrace();
            // Ghi log lỗi nghiêm trọng khi gateway gặp sự cố
            AppLogger.LOGGER.log(Level.SEVERE, "event=GATEWAY_ERROR", e);
        } finally {
            requestPool.shutdown();
            monitorPool.shutdown();
        }
    }

    private void rejectClient(Socket clientSocket) {
        // Gateway đang quá tải: chỉ đóng kết nối. Ghi 503 trên SSLSocket sẽ bắt tay TLS ngay trên
        // luồng accept, và một client chậm có thể làm treo toàn bộ việc nhận kết nối mới.
        closeQuietly(clientSocket);
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private String envOrConfig(String envName, String configKey, String defaultValue) {
        String fromEnv = System.getenv(envName);
        if (fromEnv != null && !fromEnv.isBlank()) return fromEnv.trim();
        return config.getString(configKey, defaultValue).trim();
    }

    private LoadBalancer createLoadBalancer(String algo, ServerRegistry registry)
    {
        String key = algo.toLowerCase();
        switch (key) {
            case "least_connection":
            case "leastconnection":
            case "least_conn":
            case "lc":
            System.out.println("[Gateway] Kich hoat thuat toan: LEAST CONNECTION");
            return new LeastConnectionLoadBalancer(registry);

            case "dynamic":
            System.out.println("[Gateway] Kich hoat thuat toan: DYNAMIC(Multi-metrics)");
            return new DynamicLoadBalancer(registry);

            default:
                AppLogger.LOGGER.warning("event=UNKNOWN_ALGORITHM value=" + algo + " fallback=round_robin");
                System.out.println("[Gateway] Không nhận ra thuật toán '" + algo + "', dùng ROUND ROBIN");
                return new RoundRobinLoadBalancer(registry);
            case "round_robin":
            case "roundrobin":
            case "rr":
                System.out.println("[Gateway] Kich hoat thuat toan: ROUND ROBIN");
                return new RoundRobinLoadBalancer(registry);

            case "weighted_least_connection":
            case "weightedleastconnection":
            case "weighted_lc":
            case "wlc":
                System.out.println("[Gateway] Kich hoat thuat toan: WEIGHTED LEAST CONNECTION");
                return new WeightedLeastConnectionLoadBalancer(registry);
            case "adaptive":
            case "adapt":
            case "alb":
                System.out.println("[Gateway] Kích hoạt thuật toán: ADAPTIVE (Hysteresis Multi-metrics)");
                return new AdaptiveLoadBalancer(registry);
            case "peak_ewma":
            case "peakewma":
                System.out.println("[Gateway] Kích hoạt thuật toán: PEAK EWMA");
                return new PeakEWMALoadBalancer(registry);
            
        }
    }

    public static void main(String[] args) {
        String algoArg = args.length > 0 ? args[0] : null;
        new GatewayServer(algoArg).start();
    }
}