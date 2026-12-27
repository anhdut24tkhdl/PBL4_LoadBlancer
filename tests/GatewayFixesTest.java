package tests;

import Gateway.connection.BackendConnectionPool;
import Gateway.forwarding.RequestForwarder;
import Gateway.handler.ClientHandler;
import Gateway.loadbalancer.AdaptiveLoadBalancer;
import Gateway.loadbalancer.DynamicLoadBalancer;
import Gateway.loadbalancer.LeastConnectionLoadBalancer;
import Gateway.loadbalancer.LoadBalancer;
import Gateway.loadbalancer.PeakEWMALoadBalancer;
import Gateway.loadbalancer.RoundRobinLoadBalancer;
import Gateway.loadbalancer.WeightedLeastConnectionLoadBalancer;
import Gateway.model.BackendServer;
import Gateway.registry.ServerRegistry;
import Gateway.retry.IdempotencyStore;
import Gateway.retry.RetryPolicy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Automated verification suite for Gateway bug fixes (E1-E4, concurrency, thresholds, body limit, metrics ACL).
 */
public class GatewayFixesTest {

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testE1IdempotencyIsolationAndCookieAnd4xx();
        testE2RetryExcludesFailedBackend();
        testE3ChunkedErrorRetryAndOverflowStreaming();
        testE4PostWithKeyNoRetryAfterSendAndRetryBeforeSend();
        testLeastConnectionAtomicDistribution();
        testAdaptiveHighConcurrencyReachable();
        testBodySizeLimitMatchesUpload();
        testMetricsEndpointBlockedExternally();
        System.out.println("[PASS] All " + passed + " Gateway fix assertions passed.");
    }

    private static void testE1IdempotencyIsolationAndCookieAnd4xx() throws Exception {
        AtomicInteger orderCalls = new AtomicInteger(0);
        AtomicInteger badCalls = new AtomicInteger(0);
        try (MiniHttpBackend b1 = new MiniHttpBackend(req -> {
            if ("/orders".equals(req.path)) {
                int n = orderCalls.incrementAndGet();
                String user = req.cookie.contains("alice") ? "ALICE" : "BOB";
                return MiniHttpResponse.plain(200, "user=" + user + " seq=" + n,
                        "Set-Cookie: JSESSIONID=" + user.toLowerCase() + "-fresh\r\n");
            }
            if ("/bad".equals(req.path)) {
                int n = badCalls.incrementAndGet();
                return MiniHttpResponse.plain(400, "bad seq=" + n, "");
            }
            return MiniHttpResponse.plain(404, "not found", "");
        })) {
            ServerRegistry reg = singleRegistry("B1", b1.port);
            IdempotencyStore store = new IdempotencyStore();
            try (BackendConnectionPool pool = new BackendConnectionPool(reg.getServers())) {
                LoadBalancer lb = new RoundRobinLoadBalancer(reg);

                String alice1 = sendViaHandler(lb, pool, store,
                        "POST /orders HTTP/1.1\r\nHost: localhost\r\nCookie: JSESSIONID=alice\r\nIdempotency-Key: k1\r\nContent-Length: 5\r\n\r\nhello");
                assertTrue(alice1.startsWith("HTTP/1.1 200"), "Alice 1st request should return 200");
                assertTrue(alice1.contains("user=ALICE seq=1"), "Alice 1st request body");
                assertTrue(alice1.contains("Set-Cookie: JSESSIONID=alice-fresh"), "Alice 1st response keeps live Set-Cookie");

                String bob1 = sendViaHandler(lb, pool, store,
                        "POST /orders HTTP/1.1\r\nHost: localhost\r\nCookie: JSESSIONID=bob\r\nIdempotency-Key: k1\r\nContent-Length: 5\r\n\r\nhello");
                assertTrue(bob1.startsWith("HTTP/1.1 200"), "Bob request with same key must not leak Alice");
                assertTrue(bob1.contains("user=BOB seq=2"), "Bob must execute independently");
                assertFalse(bob1.contains("ALICE"), "Bob must never see Alice response");

                String aliceReplay = sendViaHandler(lb, pool, store,
                        "POST /orders HTTP/1.1\r\nHost: localhost\r\nCookie: JSESSIONID=alice\r\nIdempotency-Key: k1\r\nContent-Length: 5\r\n\r\nhello");
                assertTrue(aliceReplay.contains("user=ALICE seq=1"), "Alice replay must hit Alice cache");
                assertFalse(aliceReplay.toLowerCase().contains("set-cookie:"), "Cached hit must not replay Set-Cookie");
                assertEquals(2, orderCalls.get(), "Backend should only be called twice for Alice+Bob");

                String bad1 = sendViaHandler(lb, pool, store,
                        "POST /bad HTTP/1.1\r\nHost: localhost\r\nCookie: JSESSIONID=charlie\r\nIdempotency-Key: k-bad\r\nContent-Length: 1\r\n\r\nx");
                String bad2 = sendViaHandler(lb, pool, store,
                        "POST /bad HTTP/1.1\r\nHost: localhost\r\nCookie: JSESSIONID=charlie\r\nIdempotency-Key: k-bad\r\nContent-Length: 1\r\n\r\nx");
                assertTrue(bad1.contains("bad seq=1") && bad2.contains("bad seq=2"),
                        "4xx responses must not be cached by IdempotencyStore");
            }
        }
    }

    private static void testE2RetryExcludesFailedBackend() throws Exception {
        AtomicInteger b1Hits = new AtomicInteger(0);
        AtomicInteger b2Hits = new AtomicInteger(0);
        try (MiniHttpBackend b1 = new MiniHttpBackend(req -> {
            b1Hits.incrementAndGet();
            return MiniHttpResponse.plain(503, "down-503", "");
        });
             MiniHttpBackend b2 = new MiniHttpBackend(req -> {
                 b2Hits.incrementAndGet();
                 return MiniHttpResponse.plain(200, "ok-from-b2", "");
             })) {

            List<Function<ServerRegistry, LoadBalancer>> lbFactories = List.of(
                    DynamicLoadBalancer::new,
                    AdaptiveLoadBalancer::new,
                    LeastConnectionLoadBalancer::new,
                    WeightedLeastConnectionLoadBalancer::new,
                    RoundRobinLoadBalancer::new,
                    PeakEWMALoadBalancer::new
            );

            for (Function<ServerRegistry, LoadBalancer> factory : lbFactories) {
                b1Hits.set(0);
                b2Hits.set(0);
                ServerRegistry reg = new ServerRegistry();
                BackendServer s1 = new BackendServer("B1", "127.0.0.1", b1.port, 10);
                s1.getMetrics().setCpuUsage(5.0);
                s1.getMetrics().setRamUsage(5.0);
                s1.getMetrics().setLatency(5.0);
                s1.getMetrics().recordPeakLatencySample(5.0);

                BackendServer s2 = new BackendServer("B2", "127.0.0.1", b2.port, 1);
                s2.getMetrics().setCpuUsage(80.0);
                s2.getMetrics().setRamUsage(80.0);
                s2.getMetrics().setLatency(200.0);
                s2.getMetrics().recordPeakLatencySample(200.0);

                reg.addServer(s1);
                reg.addServer(s2);

                LoadBalancer lb = factory.apply(reg);
                try (BackendConnectionPool pool = new BackendConnectionPool(reg.getServers())) {
                    String resp = sendViaHandler(lb, pool, new IdempotencyStore(),
                            "GET /exam HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    String algoName = lb.getClass().getSimpleName();
                    assertTrue(resp.startsWith("HTTP/1.1 200") && resp.contains("ok-from-b2"),
                            algoName + " should failover from B1 to B2");
                    assertEquals(1, b1Hits.get(), algoName + " should try failed B1 only once");
                    assertEquals(1, b2Hits.get(), algoName + " should route retry to B2");
                }
            }
        }
    }

    private static void testE3ChunkedErrorRetryAndOverflowStreaming() throws Exception {
        try (MiniHttpBackend b1 = new MiniHttpBackend(req -> {
            if ("/small-chunked".equals(req.path)) {
                return MiniHttpResponse.chunked(500, "chunked-err-b1".getBytes(StandardCharsets.UTF_8));
            }
            byte[] large = new byte[300 * 1024];
            for (int i = 0; i < large.length; i++) large[i] = 'Z';
            return MiniHttpResponse.chunked(500, large);
        });
             MiniHttpBackend b2 = new MiniHttpBackend(req -> MiniHttpResponse.plain(200, "ok-b2-chunked-retry", ""))) {

            ServerRegistry reg = new ServerRegistry();
            BackendServer s1 = new BackendServer("B1", "127.0.0.1", b1.port, 1);
            s1.getMetrics().setCpuUsage(10);
            s1.getMetrics().setRamUsage(10);
            s1.getMetrics().setLatency(5);
            BackendServer s2 = new BackendServer("B2", "127.0.0.1", b2.port, 1);
            s2.getMetrics().setCpuUsage(90);
            s2.getMetrics().setRamUsage(90);
            s2.getMetrics().setLatency(500);
            reg.addServer(s1);
            reg.addServer(s2);

            LoadBalancer lb = new DynamicLoadBalancer(reg);
            try (BackendConnectionPool pool = new BackendConnectionPool(reg.getServers())) {
                String smallResp = sendViaHandler(lb, pool, new IdempotencyStore(),
                        "GET /small-chunked HTTP/1.1\r\nHost: localhost\r\n\r\n");
                assertTrue(smallResp.startsWith("HTTP/1.1 200") && smallResp.contains("ok-b2-chunked-retry"),
                        "Small chunked 500 should retry to B2");

                String largeResp = sendViaHandler(lb, pool, new IdempotencyStore(),
                        "GET /large-chunked HTTP/1.1\r\nHost: localhost\r\n\r\n");
                assertTrue(largeResp.startsWith("HTTP/1.1 500"), "Large chunked 500 (>256KB) should stream 500");
                int zCount = 0;
                for (int i = 0; i < largeResp.length(); i++) {
                    if (largeResp.charAt(i) == 'Z') zCount++;
                }
                assertEquals(300 * 1024, zCount, "Large chunked 500 body must stream completely without truncation");
            }
        }
    }

    private static void testE4PostWithKeyNoRetryAfterSendAndRetryBeforeSend() throws Exception {
        AtomicInteger slowCalls = new AtomicInteger(0);
        AtomicInteger backupCalls = new AtomicInteger(0);
        try (MiniHttpBackend slowB1 = new MiniHttpBackend(req -> {
            slowCalls.incrementAndGet();
            try {
                Thread.sleep(450);
            } catch (InterruptedException ignored) {
            }
            return MiniHttpResponse.plain(200, "late-b1", "");
        });
             MiniHttpBackend fastB2 = new MiniHttpBackend(req -> {
                 backupCalls.incrementAndGet();
                 return MiniHttpResponse.plain(200, "ok-b2", "");
             })) {

            ServerRegistry reg = new ServerRegistry();
            BackendServer s1 = new BackendServer("B1", "127.0.0.1", slowB1.port, 1);
            BackendServer s2 = new BackendServer("B2", "127.0.0.1", fastB2.port, 1);
            reg.addServer(s1);
            reg.addServer(s2);

            LoadBalancer lb = new RoundRobinLoadBalancer(reg);
            try (BackendConnectionPool pool = new BackendConnectionPool(reg.getServers(), 5, 1000, 1000, 5000, 150)) {
                String res = sendViaHandler(lb, pool, new IdempotencyStore(),
                        "POST /submit HTTP/1.1\r\nHost: localhost\r\nIdempotency-Key: submit-1\r\nContent-Length: 4\r\n\r\ndata");
                assertTrue(res.startsWith("HTTP/1.1 504"), "POST timeout after send must return 504 without retrying B2");
                assertEquals(1, slowCalls.get(), "B1 called once");
                assertEquals(0, backupCalls.get(), "B2 must NOT be called after POST already sent");
            }
        }

        // Now verify POST with Idempotency-Key DOES failover if B1 refuses connection BEFORE sending
        int closedPort = findFreePort();
        AtomicInteger b2BeforeSendCalls = new AtomicInteger(0);
        try (MiniHttpBackend healthyB2 = new MiniHttpBackend(req -> {
            b2BeforeSendCalls.incrementAndGet();
            return MiniHttpResponse.plain(200, "failover-ok", "");
        })) {
            ServerRegistry reg = new ServerRegistry();
            reg.addServer(new BackendServer("DeadB1", "127.0.0.1", closedPort, 1));
            reg.addServer(new BackendServer("HealthyB2", "127.0.0.1", healthyB2.port, 1));
            LoadBalancer lb = new RoundRobinLoadBalancer(reg);
            try (BackendConnectionPool pool = new BackendConnectionPool(reg.getServers())) {
                String res = sendViaHandler(lb, pool, new IdempotencyStore(),
                        "POST /submit HTTP/1.1\r\nHost: localhost\r\nIdempotency-Key: submit-2\r\nContent-Length: 4\r\n\r\ndata");
                assertTrue(res.startsWith("HTTP/1.1 200") && res.contains("failover-ok"),
                        "POST with Idempotency-Key must failover when connect fails before send");
                assertEquals(1, b2BeforeSendCalls.get(), "HealthyB2 should execute POST once");
            }
        }
    }

    private static void testLeastConnectionAtomicDistribution() throws Exception {
        ServerRegistry reg = new ServerRegistry();
        BackendServer s1 = new BackendServer("S1", "127.0.0.1", 8081);
        BackendServer s2 = new BackendServer("S2", "127.0.0.1", 8082);
        BackendServer s3 = new BackendServer("S3", "127.0.0.1", 8083);
        reg.addServer(s1);
        reg.addServer(s2);
        reg.addServer(s3);

        LeastConnectionLoadBalancer lb = new LeastConnectionLoadBalancer(reg);
        int threads = 90;
        ExecutorService exec = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);

        for (int i = 0; i < threads; i++) {
            exec.submit(() -> {
                ready.countDown();
                try {
                    go.await();
                    lb.selectServerForRequest(Set.of());
                } catch (InterruptedException ignored) {
                } finally {
                    done.countDown();
                }
            });
        }
        ready.await();
        go.countDown();
        done.await();
        exec.shutdown();

        assertEquals(30, s1.getActiveConnections(), "S1 should get exactly 30/90 connections atomically");
        assertEquals(30, s2.getActiveConnections(), "S2 should get exactly 30/90 connections atomically");
        assertEquals(30, s3.getActiveConnections(), "S3 should get exactly 30/90 connections atomically");
    }

    private static void testAdaptiveHighConcurrencyReachable() {
        ServerRegistry reg = new ServerRegistry();
        for (int i = 1; i <= 3; i++) {
            BackendServer s = new BackendServer("S" + i, "127.0.0.1", 8080 + i);
            s.getMetrics().setCpuUsage(20);
            s.getMetrics().setRamUsage(20);
            s.getMetrics().setLatency(20);
            for (int c = 0; c < 5; c++) s.increaseConnections(); // avgConn = 5.0 (15 total <= 20 threads)
            reg.addServer(s);
        }
        AdaptiveLoadBalancer alb = new AdaptiveLoadBalancer(reg);
        alb.selectServer();
        assertEquals(AdaptiveLoadBalancer.SystemState.HIGH_CONCURRENCY, alb.getCurrentState(),
                "Adaptive must reach HIGH_CONCURRENCY within 20 Gateway threads");

        // Drop to 4 each (avgConn = 4.0 > 3.0) -> hysteresis keeps HIGH_CONCURRENCY
        for (BackendServer s : reg.getServers()) s.decreaseConnections();
        alb.selectServer();
        assertEquals(AdaptiveLoadBalancer.SystemState.HIGH_CONCURRENCY, alb.getCurrentState(),
                "Hysteresis should hold HIGH_CONCURRENCY at avgConn=4.0");

        // Drop to 3 each (avgConn = 3.0 <= 3.0) -> returns to NORMAL
        for (BackendServer s : reg.getServers()) s.decreaseConnections();
        alb.selectServer();
        assertEquals(AdaptiveLoadBalancer.SystemState.NORMAL, alb.getCurrentState(),
                "Adaptive should return to NORMAL at avgConn=3.0");
    }

    private static void testBodySizeLimitMatchesUpload() throws Exception {
        try (MiniHttpBackend b1 = new MiniHttpBackend(req ->
                MiniHttpResponse.plain(200, "received=" + req.body.length, ""))) {
            ServerRegistry reg = singleRegistry("B1", b1.port);
            LoadBalancer lb = new RoundRobinLoadBalancer(reg);
            try (BackendConnectionPool pool = new BackendConnectionPool(reg.getServers())) {
                int fiveMb = 5 * 1024 * 1024;
                byte[] header5mb = ("POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: " + fiveMb + "\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII);
                byte[] payload5mb = new byte[header5mb.length + fiveMb];
                System.arraycopy(header5mb, 0, payload5mb, 0, header5mb.length);
                String res5mb = sendViaHandlerBytes(lb, pool, new IdempotencyStore(), payload5mb);
                assertTrue(res5mb.startsWith("HTTP/1.1 200") && res5mb.contains("received=" + fiveMb),
                        "5 MB upload must succeed through Gateway");

                int over6mb = 6 * 1024 * 1024 + 1;
                String resOver6mb = sendViaHandler(lb, pool, new IdempotencyStore(),
                        "POST /upload HTTP/1.1\r\nHost: localhost\r\nContent-Length: " + over6mb + "\r\n\r\n");
                assertTrue(resOver6mb.startsWith("HTTP/1.1 413"), "Body > 6 MB must return 413");
            }
        }
    }

    private static void testMetricsEndpointBlockedExternally() throws Exception {
        AtomicInteger backendCalls = new AtomicInteger(0);
        try (MiniHttpBackend b1 = new MiniHttpBackend(req -> {
            backendCalls.incrementAndGet();
            return MiniHttpResponse.plain(200, "99.0 99.0", "");
        })) {
            ServerRegistry reg = singleRegistry("B1", b1.port);
            LoadBalancer lb = new RoundRobinLoadBalancer(reg);
            try (BackendConnectionPool pool = new BackendConnectionPool(reg.getServers())) {
                List<String> blockedPaths = List.of(
                        "/OnlineExam/api/metrics?cmd=METRICS",
                        "/api/metrics?cmd=METRICS",
                        "/OnlineExam//api/metrics;jsessionid=ABC?cmd=METRICS",
                        "/OnlineExam/api/../api/%6d%65%74%72%69%63%73?cmd=METRICS"
                );
                for (String p : blockedPaths) {
                    String res = sendViaHandler(lb, pool, new IdempotencyStore(),
                            "GET " + p + " HTTP/1.1\r\nHost: localhost\r\n\r\n");
                    assertTrue(res.startsWith("HTTP/1.1 403"), "External access to " + p + " must return 403");
                }
                assertEquals(0, backendCalls.get(), "Backend metrics endpoint must never be invoked externally");
            }
        }
    }

    private static ServerRegistry singleRegistry(String name, int port) {
        ServerRegistry reg = new ServerRegistry();
        reg.addServer(new BackendServer(name, "127.0.0.1", port));
        return reg;
    }

    private static String sendViaHandler(LoadBalancer lb, BackendConnectionPool pool,
                                         IdempotencyStore store, String rawRequest) throws Exception {
        return sendViaHandlerBytes(lb, pool, store, rawRequest.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static String sendViaHandlerBytes(LoadBalancer lb, BackendConnectionPool pool,
                                              IdempotencyStore store, byte[] rawRequest) throws Exception {
        RequestForwarder forwarder = new RequestForwarder(pool);
        RetryPolicy policy = new RetryPolicy();
        try (ServerSocket listener = new ServerSocket(0)) {
            int port = listener.getLocalPort();
            Thread handlerThread = new Thread(() -> {
                try {
                    Socket accepted = listener.accept();
                    new ClientHandler(accepted, lb, forwarder, policy, store).run();
                } catch (IOException ignored) {
                }
            });
            handlerThread.start();

            try (Socket client = new Socket("127.0.0.1", port)) {
                client.setSoTimeout(5000);
                OutputStream out = client.getOutputStream();
                out.write(rawRequest);
                out.flush();
                byte[] resp = client.getInputStream().readAllBytes();
                handlerThread.join(5000);
                return new String(resp, StandardCharsets.ISO_8859_1);
            }
        }
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError("Assertion failed (expected true): " + msg);
        passed++;
    }

    private static void assertFalse(boolean cond, String msg) {
        if (cond) throw new AssertionError("Assertion failed (expected false): " + msg);
        passed++;
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(msg + " - expected: " + expected + ", actual: " + actual);
        }
        passed++;
    }

    private record MiniHttpRequest(String method, String path, String cookie, byte[] body) {}

    private record MiniHttpResponse(int status, String extraHeaders, byte[] body, boolean chunked) {
        static MiniHttpResponse plain(int status, String text, String extraHeaders) {
            return new MiniHttpResponse(status, extraHeaders, text.getBytes(StandardCharsets.UTF_8), false);
        }

        static MiniHttpResponse chunked(int status, byte[] body) {
            return new MiniHttpResponse(status, "", body, true);
        }
    }

    private static final class MiniHttpBackend implements AutoCloseable {
        final int port;
        private final ServerSocket serverSocket;
        private volatile boolean running = true;

        MiniHttpBackend(Function<MiniHttpRequest, MiniHttpResponse> handler) throws IOException {
            this.serverSocket = new ServerSocket(0);
            this.port = serverSocket.getLocalPort();
            Thread acceptThread = new Thread(() -> {
                while (running) {
                    try {
                        Socket s = serverSocket.accept();
                        new Thread(() -> serve(s, handler)).start();
                    } catch (IOException e) {
                        break;
                    }
                }
            });
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        private void serve(Socket s, Function<MiniHttpRequest, MiniHttpResponse> handler) {
            try (Socket socket = s) {
                socket.setSoTimeout(5000);
                InputStream in = socket.getInputStream();
                OutputStream out = socket.getOutputStream();

                String reqLine = readLine(in);
                if (reqLine == null || reqLine.isEmpty()) return;
                String[] parts = reqLine.split("\\s+");
                String method = parts[0];
                String target = parts[1];
                String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;

                int contentLength = 0;
                String cookie = "";
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    int c = line.indexOf(':');
                    if (c > 0) {
                        String k = line.substring(0, c).trim().toLowerCase();
                        String v = line.substring(c + 1).trim();
                        if ("content-length".equals(k)) contentLength = Integer.parseInt(v);
                        if ("cookie".equals(k)) cookie = v;
                    }
                }
                byte[] body = in.readNBytes(contentLength);
                MiniHttpResponse resp = handler.apply(new MiniHttpRequest(method, path, cookie, body));

                StringBuilder hdr = new StringBuilder();
                hdr.append("HTTP/1.1 ").append(resp.status).append(" Status\r\n");
                hdr.append("Content-Type: text/plain; charset=UTF-8\r\n");
                if (resp.extraHeaders != null && !resp.extraHeaders.isEmpty()) {
                    hdr.append(resp.extraHeaders);
                }
                if (resp.chunked) {
                    hdr.append("Transfer-Encoding: chunked\r\n");
                    hdr.append("Connection: close\r\n\r\n");
                    out.write(hdr.toString().getBytes(StandardCharsets.ISO_8859_1));
                    int offset = 0;
                    int chunkSize = 16384;
                    while (offset < resp.body.length) {
                        int len = Math.min(chunkSize, resp.body.length - offset);
                        out.write((Integer.toHexString(len) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                        out.write(resp.body, offset, len);
                        out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                        offset += len;
                    }
                    out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                } else {
                    hdr.append("Content-Length: ").append(resp.body.length).append("\r\n");
                    hdr.append("Connection: close\r\n\r\n");
                    out.write(hdr.toString().getBytes(StandardCharsets.ISO_8859_1));
                    out.write(resp.body);
                }
                out.flush();
            } catch (Exception ignored) {
            }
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

        @Override
        public void close() throws IOException {
            running = false;
            serverSocket.close();
        }
    }
}
