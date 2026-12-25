package tests;

import Gateway.api.DashboardApiServer;
import Gateway.api.DashboardSecurityConfig;
import Gateway.api.IpAcl;
import Gateway.model.BackendServer;
import Gateway.model.ServerMetrics;
import Gateway.registry.ServerRegistry;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/**
 * Bo kiem thu bao mat cho IpAcl va DashboardApiServer.
 */
public class DashboardSecurityTest {

    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        testIpAclUnit();
        testDashboardApiSecurity();
        System.out.println("[PASS] All " + passed + " Dashboard security assertions passed.");
    }

    private static void testIpAclUnit() throws Exception {
        IpAcl acl = new IpAcl(
                true,
                IpAcl.DefaultPolicy.DENY,
                List.of("127.0.0.1/32", "::1/128", "192.168.1.0/24", "172.30.240.1/32"),
                List.of("192.168.1.50"),
                List.of("10.0.0.10/32")
        );

        // 1. Allowlist IPv4 & IPv6 & IPv4-mapped IPv6
        IpAcl.AclDecision d1 = acl.evaluate(InetAddress.getByName("127.0.0.1"), null);
        assertTrue(d1.isAllowed(), "127.0.0.1 should be allowed");

        IpAcl.AclDecision d2 = acl.evaluate(InetAddress.getByName("::1"), null);
        assertTrue(d2.isAllowed(), "::1 should be allowed");

        IpAcl.AclDecision d3 = acl.evaluate(InetAddress.getByAddress(
                new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, 127, 0, 0, 1}), null);
        assertTrue(d3.isAllowed(), "::ffff:127.0.0.1 normalized to 127.0.0.1 should be allowed");

        // 2. CIDR allow vs Denylist precedence
        IpAcl.AclDecision d4 = acl.evaluate(InetAddress.getByName("192.168.1.10"), null);
        assertTrue(d4.isAllowed(), "192.168.1.10 in /24 should be allowed");

        IpAcl.AclDecision d5 = acl.evaluate(InetAddress.getByName("192.168.1.50"), null);
        assertFalse(d5.isAllowed(), "192.168.1.50 in denylist must be denied even within allow CIDR");
        assertEquals("DENYLIST_MATCH", d5.getReason(), "Denylist reason");

        // 3. Default Deny + Docker container IP (172.30.240.130) must be denied while 172.30.240.1 allowed
        IpAcl.AclDecision d6 = acl.evaluate(InetAddress.getByName("172.30.240.1"), null);
        assertTrue(d6.isAllowed(), "Docker host bridge 172.30.240.1 should be allowed");

        IpAcl.AclDecision d7 = acl.evaluate(InetAddress.getByName("172.30.240.130"), null);
        assertFalse(d7.isAllowed(), "Backend container 172.30.240.130 must be denied by default policy");

        // 4. Anti-spoofing X-Forwarded-For from untrusted peer
        IpAcl.AclDecision d8 = acl.evaluate(InetAddress.getByName("203.0.113.99"), "127.0.0.1");
        assertFalse(d8.isAllowed(), "Untrusted peer spoofing X-Forwarded-For: 127.0.0.1 must be denied");
        assertTrue(d8.isForwardedHeaderIgnored(), "Forwarded header from untrusted peer must be marked ignored");

        // 5. Trusted proxy X-Forwarded-For
        IpAcl.AclDecision d9 = acl.evaluate(InetAddress.getByName("10.0.0.10"), "192.168.1.25");
        assertTrue(d9.isAllowed(), "Trusted proxy forwarding allowlisted IP should be allowed");

        IpAcl.AclDecision d10 = acl.evaluate(InetAddress.getByName("10.0.0.10"), "192.168.1.50");
        assertFalse(d10.isAllowed(), "Trusted proxy forwarding denylisted IP should be denied");
    }

    private static void testDashboardApiSecurity() throws Exception {
        ServerRegistry registry = new ServerRegistry();
        BackendServer srv = new BackendServer("Server 1", "app-a", 8080, 1);
        srv.setAlive(true);
        srv.getMetrics().setCpuUsage(15.5);
        srv.getMetrics().setRamUsage(42.0);
        srv.getMetrics().setLatency(12.3);
        registry.addServer(srv);

        int port = findFreePort();
        String origin = "http://localhost:" + port;
        String token = "super-secret-admin-token-123";

        DashboardSecurityConfig config = new DashboardSecurityConfig(
                new IpAcl(true, IpAcl.DefaultPolicy.DENY, List.of("127.0.0.1/32", "::1/128"), List.of(), List.of()),
                true,
                token,
                Set.of(origin),
                Set.of("localhost:" + port, "127.0.0.1:" + port),
                Path.of("server-dashboard.html")
        );

        DashboardApiServer api = new DashboardApiServer(registry, "127.0.0.1", port, config);
        api.start();
        try {
            // Note: java.net.http.HttpClient does not allow setting restricted Host/Origin manually unless jdk.httpclient.allowRestrictedHeaders is set,
            // so we also set that property or test Origin/Host via raw Socket where needed.
            HttpClient client = HttpClient.newHttpClient();

            // 1. Valid Admin request with Bearer token
            HttpRequest okReq = HttpRequest.newBuilder()
                    .uri(URI.create(origin + "/api/servers"))
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .build();
            HttpResponse<String> okRes = client.send(okReq, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, okRes.statusCode(), "Valid token should return 200");
            assertTrue(okRes.body().contains("\"name\":\"Server 1\""), "Body must contain Server 1 metrics");
            assertTrue(okRes.body().contains("\"cpu\":15.5"), "Body must contain CPU metric");

            // 2. Dashboard HTML served cleanly on /
            HttpRequest htmlReq = HttpRequest.newBuilder()
                    .uri(URI.create(origin + "/"))
                    .GET()
                    .build();
            HttpResponse<String> htmlRes = client.send(htmlReq, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, htmlRes.statusCode(), "GET / should return 200");
            assertFalse(htmlRes.body().contains(token), "HTML must never contain admin token");

            // 3. Missing token -> 401
            HttpRequest noAuthReq = HttpRequest.newBuilder()
                    .uri(URI.create(origin + "/api/servers"))
                    .GET()
                    .build();
            HttpResponse<String> noAuthRes = client.send(noAuthReq, HttpResponse.BodyHandlers.ofString());
            assertEquals(401, noAuthRes.statusCode(), "Missing token must return 401");

            // 4. Wrong token -> 401
            HttpRequest badAuthReq = HttpRequest.newBuilder()
                    .uri(URI.create(origin + "/api/servers"))
                    .header("Authorization", "Bearer wrong-token")
                    .GET()
                    .build();
            HttpResponse<String> badAuthRes = client.send(badAuthReq, HttpResponse.BodyHandlers.ofString());
            assertEquals(401, badAuthRes.statusCode(), "Wrong token must return 401");

            // 5. Token in URL query -> 400
            HttpRequest urlTokenReq = HttpRequest.newBuilder()
                    .uri(URI.create(origin + "/api/servers?token=" + token))
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .build();
            HttpResponse<String> urlTokenRes = client.send(urlTokenReq, HttpResponse.BodyHandlers.ofString());
            assertEquals(400, urlTokenRes.statusCode(), "Token in URL must be rejected with 400");

            // 6. Invalid HTTP method POST -> 405
            HttpRequest postReq = HttpRequest.newBuilder()
                    .uri(URI.create(origin + "/api/servers"))
                    .header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            HttpResponse<String> postRes = client.send(postReq, HttpResponse.BodyHandlers.ofString());
            assertEquals(405, postRes.statusCode(), "POST /api/servers must return 405");

            // 7. Unknown path -> 404 JSON (no stack trace)
            HttpRequest notFoundReq = HttpRequest.newBuilder()
                    .uri(URI.create(origin + "/api/servers/extra"))
                    .header("Authorization", "Bearer " + token)
                    .GET()
                    .build();
            HttpResponse<String> notFoundRes = client.send(notFoundReq, HttpResponse.BodyHandlers.ofString());
            assertEquals(404, notFoundRes.statusCode(), "Subpath /api/servers/extra must return 404");

            // 8. Raw HTTP checks for Origin CORS (valid vs invalid), OPTIONS preflight, and Host header
            String badOriginRaw = sendRawHttp("127.0.0.1", port,
                    "GET /api/servers HTTP/1.1\r\n"
                    + "Host: localhost:" + port + "\r\n"
                    + "Origin: https://evil.example\r\n"
                    + "Authorization: Bearer " + token + "\r\n"
                    + "Connection: close\r\n\r\n");
            assertTrue(badOriginRaw.startsWith("HTTP/1.1 403"), "Disallowed Origin must return 403");
            assertFalse(badOriginRaw.toLowerCase().contains("access-control-allow-origin"), "Disallowed Origin must not receive ACAO header");

            String goodOriginGetRaw = sendRawHttp("127.0.0.1", port,
                    "GET /api/servers HTTP/1.1\r\n"
                    + "Host: localhost:" + port + "\r\n"
                    + "Origin: " + origin + "\r\n"
                    + "Authorization: Bearer " + token + "\r\n"
                    + "Connection: close\r\n\r\n");
            assertTrue(goodOriginGetRaw.startsWith("HTTP/1.1 200"), "Allowed Origin GET must return 200");
            assertTrue(goodOriginGetRaw.toLowerCase().contains("access-control-allow-origin: " + origin), "Allowed Origin GET must echo exact Origin");

            String preflightRaw = sendRawHttp("127.0.0.1", port,
                    "OPTIONS /api/servers HTTP/1.1\r\n"
                    + "Host: localhost:" + port + "\r\n"
                    + "Origin: " + origin + "\r\n"
                    + "Access-Control-Request-Method: GET\r\n"
                    + "Connection: close\r\n\r\n");
            assertTrue(preflightRaw.startsWith("HTTP/1.1 204"), "Valid OPTIONS preflight must return 204");
            assertTrue(preflightRaw.toLowerCase().contains("access-control-allow-origin: " + origin), "Valid Origin must be echoed");

            String badHostRaw = sendRawHttp("127.0.0.1", port,
                    "GET /api/servers HTTP/1.1\r\n"
                    + "Host: attacker.com\r\n"
                    + "Authorization: Bearer " + token + "\r\n"
                    + "Connection: close\r\n\r\n");
            assertTrue(badHostRaw.startsWith("HTTP/1.1 403"), "Disallowed Host header must return 403");
        } finally {
            api.stop();
        }

        // 9. Test ACL Deny on DashboardApiServer when 127.0.0.1 is not allowlisted + XFF spoof attempt
        int denyPort = findFreePort();
        DashboardSecurityConfig denyConfig = new DashboardSecurityConfig(
                new IpAcl(true, IpAcl.DefaultPolicy.DENY, List.of("10.99.99.1/32"), List.of(), List.of()),
                true,
                token,
                Set.of("http://localhost:" + denyPort),
                Set.of("localhost:" + denyPort),
                Path.of("server-dashboard.html")
        );
        DashboardApiServer denyApi = new DashboardApiServer(registry, "127.0.0.1", denyPort, denyConfig);
        denyApi.start();
        try {
            String deniedRaw = sendRawHttp("127.0.0.1", denyPort,
                    "GET /api/servers HTTP/1.1\r\n"
                    + "Host: localhost:" + denyPort + "\r\n"
                    + "X-Forwarded-For: 10.99.99.1\r\n"
                    + "Authorization: Bearer " + token + "\r\n"
                    + "Connection: close\r\n\r\n");
            assertTrue(deniedRaw.startsWith("HTTP/1.1 403"), "Non-allowlisted client spoofing XFF must receive 403");
        } finally {
            denyApi.stop();
        }

        // 10. Auth enabled but missing server token -> 503 fail-closed
        int noTokenPort = findFreePort();
        DashboardSecurityConfig noTokenConfig = new DashboardSecurityConfig(
                new IpAcl(true, IpAcl.DefaultPolicy.DENY, List.of("127.0.0.1/32"), List.of(), List.of()),
                true,
                "",
                Set.of("http://localhost:" + noTokenPort),
                Set.of("localhost:" + noTokenPort),
                Path.of("server-dashboard.html")
        );
        DashboardApiServer noTokenApi = new DashboardApiServer(registry, "127.0.0.1", noTokenPort, noTokenConfig);
        noTokenApi.start();
        try {
            String noTokenRes = sendRawHttp("127.0.0.1", noTokenPort,
                    "GET /api/servers HTTP/1.1\r\n"
                    + "Host: localhost:" + noTokenPort + "\r\n"
                    + "Authorization: Bearer anything\r\n"
                    + "Connection: close\r\n\r\n");
            assertTrue(noTokenRes.startsWith("HTTP/1.1 503"), "Auth enabled without configured token must fail-closed with 503");
        } finally {
            noTokenApi.stop();
        }
    }

    private static String sendRawHttp(String host, int port, String payload) throws IOException {
        try (var socket = new java.net.Socket(host, port)) {
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(payload.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("Assertion failed (expected true): " + msg);
        }
        passed++;
    }

    private static void assertFalse(boolean cond, String msg) {
        if (cond) {
            throw new AssertionError("Assertion failed (expected false): " + msg);
        }
        passed++;
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(msg + " - expected: " + expected + ", actual: " + actual);
        }
        passed++;
    }
}
