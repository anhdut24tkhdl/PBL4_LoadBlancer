package Gateway.api;

import Gateway.ConfigLoader;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Cau hinh bao mat cho Dashboard API (ACL, Bearer Token, CORS, Host check).
 * Bien moi truong luon duoc uu tien hon file config.properties.
 */
public final class DashboardSecurityConfig {

    private final IpAcl ipAcl;
    private final boolean authEnabled;
    private final String adminToken;
    private final Set<String> allowedOrigins;
    private final Set<String> allowedHosts;
    private final Path dashboardHtmlPath;

    public DashboardSecurityConfig(IpAcl ipAcl,
                                   boolean authEnabled,
                                   String adminToken,
                                   Set<String> allowedOrigins,
                                   Set<String> allowedHosts,
                                   Path dashboardHtmlPath) {
        this.ipAcl = ipAcl;
        this.authEnabled = authEnabled;
        this.adminToken = adminToken == null ? "" : adminToken.trim();
        this.allowedOrigins = Collections.unmodifiableSet(new LinkedHashSet<>(allowedOrigins));
        this.allowedHosts = Collections.unmodifiableSet(new LinkedHashSet<>(allowedHosts));
        this.dashboardHtmlPath = dashboardHtmlPath;
    }

    public static DashboardSecurityConfig fromConfig(ConfigLoader config, int dashboardPort) {
        boolean aclEnabled = parseBool(
                envOrConfig(config, "DASHBOARD_ACL_ENABLED", "dashboard.acl.enabled", "true"),
                true);

        String policyStr = envOrConfig(config, "DASHBOARD_ACL_DEFAULT_POLICY", "dashboard.acl.default_policy", "DENY")
                .toUpperCase(Locale.ROOT);
        IpAcl.DefaultPolicy defaultPolicy = "ALLOW".equals(policyStr)
                ? IpAcl.DefaultPolicy.ALLOW
                : IpAcl.DefaultPolicy.DENY;

        List<String> allowList = splitCsv(
                envOrConfig(config, "DASHBOARD_ACL_ALLOW", "dashboard.acl.allow", "127.0.0.1/32,::1/128"));
        List<String> denyList = splitCsv(
                envOrConfig(config, "DASHBOARD_ACL_DENY", "dashboard.acl.deny", ""));
        List<String> trustedProxies = splitCsv(
                envOrConfig(config, "DASHBOARD_ACL_TRUSTED_PROXIES", "dashboard.acl.trusted_proxies", ""));

        IpAcl acl = new IpAcl(aclEnabled, defaultPolicy, allowList, denyList, trustedProxies);

        boolean authEnabled = parseBool(
                envOrConfig(config, "DASHBOARD_AUTH_ENABLED", "dashboard.auth.enabled", "true"),
                true);
        String token = envOrConfig(config, "DASHBOARD_ADMIN_TOKEN", "dashboard.auth.token", "");

        String defaultOrigins = "http://localhost:" + dashboardPort + ",http://127.0.0.1:" + dashboardPort;
        Set<String> origins = new LinkedHashSet<>(splitCsv(
                envOrConfig(config, "DASHBOARD_CORS_ALLOWED_ORIGINS", "dashboard.cors.allowed_origins", defaultOrigins)));

        String defaultHosts = "localhost:" + dashboardPort
                + ",127.0.0.1:" + dashboardPort
                + ",[::1]:" + dashboardPort
                + ",localhost,127.0.0.1,[::1]";
        Set<String> hosts = new LinkedHashSet<>();
        for (String h : splitCsv(envOrConfig(config, "DASHBOARD_ALLOWED_HOSTS", "dashboard.allowed_hosts", defaultHosts))) {
            hosts.add(h.toLowerCase(Locale.ROOT));
        }

        String htmlPathStr = envOrConfig(config, "DASHBOARD_HTML_PATH", "dashboard.html.path", "server-dashboard.html");
        return new DashboardSecurityConfig(acl, authEnabled, token, origins, hosts, Path.of(htmlPathStr));
    }

    public static DashboardSecurityConfig defaultForPort(int dashboardPort) {
        return fromConfig(null, dashboardPort);
    }

    public IpAcl getIpAcl() {
        return ipAcl;
    }

    public boolean isAuthEnabled() {
        return authEnabled;
    }

    public String getAdminToken() {
        return adminToken;
    }

    public Set<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    public Set<String> getAllowedHosts() {
        return allowedHosts;
    }

    public Path getDashboardHtmlPath() {
        return dashboardHtmlPath;
    }

    private static String envOrConfig(ConfigLoader config, String envKey, String propKey, String defaultValue) {
        String envVal = System.getenv(envKey);
        if (envVal != null && !envVal.isBlank()) {
            return envVal.trim();
        }
        if (config != null) {
            String cfgVal = config.getString(propKey, null);
            if (cfgVal != null) {
                return cfgVal.trim();
            }
        }
        return defaultValue;
    }

    private static boolean parseBool(String value, boolean defaultVal) {
        if (value == null || value.isBlank()) {
            return defaultVal;
        }
        if ("true".equalsIgnoreCase(value.trim())) {
            return true;
        }
        if ("false".equalsIgnoreCase(value.trim())) {
            return false;
        }
        return defaultVal;
    }

    private static List<String> splitCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return Collections.emptyList();
        }
        List<String> result = new ArrayList<>();
        for (String part : csv.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                result.add(trimmed);
            }
        }
        return result;
    }
}
