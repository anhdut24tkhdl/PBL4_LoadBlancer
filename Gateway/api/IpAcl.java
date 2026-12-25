package Gateway.api;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Access Control List (ACL) cho Dashboard API.
 * Ho tro IPv4, IPv6, CIDR, Denylist/Allowlist, Default Deny va chong gia mao X-Forwarded-For.
 */
public final class IpAcl {

    public enum DefaultPolicy {
        ALLOW,
        DENY
    }

    public static final class AclDecision {
        private final boolean allowed;
        private final String reason;
        private final String remoteIp;
        private final String effectiveIp;
        private final boolean forwardedHeaderIgnored;

        public AclDecision(boolean allowed, String reason, String remoteIp,
                           String effectiveIp, boolean forwardedHeaderIgnored) {
            this.allowed = allowed;
            this.reason = reason;
            this.remoteIp = remoteIp;
            this.effectiveIp = effectiveIp;
            this.forwardedHeaderIgnored = forwardedHeaderIgnored;
        }

        public boolean isAllowed() {
            return allowed;
        }

        public String getReason() {
            return reason;
        }

        public String getRemoteIp() {
            return remoteIp;
        }

        public String getEffectiveIp() {
            return effectiveIp;
        }

        public boolean isForwardedHeaderIgnored() {
            return forwardedHeaderIgnored;
        }
    }

    static final class CidrRule {
        private final byte[] networkBytes;
        private final int prefixLength;
        private final String raw;

        private CidrRule(byte[] networkBytes, int prefixLength, String raw) {
            this.networkBytes = networkBytes;
            this.prefixLength = prefixLength;
            this.raw = raw;
        }

        static CidrRule parse(String spec) {
            if (spec == null || spec.isBlank()) {
                throw new IllegalArgumentException("CIDR spec must not be blank");
            }
            String trimmed = spec.trim();
            String ipPart = trimmed;
            Integer explicitPrefix = null;

            int slashIdx = trimmed.indexOf('/');
            if (slashIdx >= 0) {
                ipPart = trimmed.substring(0, slashIdx).trim();
                String prefixPart = trimmed.substring(slashIdx + 1).trim();
                try {
                    explicitPrefix = Integer.parseInt(prefixPart);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Invalid CIDR prefix in rule: " + trimmed, e);
                }
            }

            byte[] parsed = parseLiteralIpBytes(ipPart);
            if (parsed == null) {
                throw new IllegalArgumentException("Invalid IP literal in ACL rule: " + trimmed);
            }

            int maxPrefix = parsed.length * 8;
            int prefix = explicitPrefix != null ? explicitPrefix : maxPrefix;
            if (prefix < 0 || prefix > maxPrefix) {
                throw new IllegalArgumentException("CIDR prefix out of range in rule: " + trimmed);
            }

            byte[] masked = applyMask(parsed, prefix);
            return new CidrRule(masked, prefix, trimmed);
        }

        boolean matches(byte[] targetBytes) {
            if (targetBytes == null || targetBytes.length != networkBytes.length) {
                return false;
            }
            int fullBytes = prefixLength / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (targetBytes[i] != networkBytes[i]) {
                    return false;
                }
            }
            int remBits = prefixLength % 8;
            if (remBits == 0) {
                return true;
            }
            int mask = (0xFF << (8 - remBits)) & 0xFF;
            return (targetBytes[fullBytes] & mask) == (networkBytes[fullBytes] & mask);
        }

        @Override
        public String toString() {
            return raw;
        }
    }

    private final boolean enabled;
    private final DefaultPolicy defaultPolicy;
    private final List<CidrRule> allowRules;
    private final List<CidrRule> denyRules;
    private final List<CidrRule> trustedProxies;

    public IpAcl(boolean enabled,
                 DefaultPolicy defaultPolicy,
                 List<String> allowSpecs,
                 List<String> denySpecs,
                 List<String> trustedProxySpecs) {
        this.enabled = enabled;
        this.defaultPolicy = defaultPolicy == null ? DefaultPolicy.DENY : defaultPolicy;
        this.allowRules = parseRuleList(allowSpecs);
        this.denyRules = parseRuleList(denySpecs);
        this.trustedProxies = parseRuleList(trustedProxySpecs);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public DefaultPolicy getDefaultPolicy() {
        return defaultPolicy;
    }

    public AclDecision evaluate(InetAddress remoteAddress, String xForwardedForHeader) {
        if (remoteAddress == null) {
            return new AclDecision(false, "MISSING_REMOTE_ADDRESS", "unknown", "unknown", false);
        }

        byte[] remoteBytes = normalizeIpBytes(remoteAddress.getAddress());
        String remoteIp = formatNormalizedIp(remoteAddress, remoteBytes);

        boolean hasForwardedHeader = xForwardedForHeader != null && !xForwardedForHeader.isBlank();
        byte[] effectiveBytes = remoteBytes;
        String effectiveIp = remoteIp;
        boolean forwardedIgnored = false;

        if (hasForwardedHeader) {
            if (matchesAny(remoteBytes, trustedProxies)) {
                String extracted = extractClientIpFromTrustedProxy(xForwardedForHeader);
                byte[] parsedExtracted = parseLiteralIpBytes(extracted);
                if (parsedExtracted != null) {
                    effectiveBytes = parsedExtracted;
                    effectiveIp = extracted;
                } else {
                    return new AclDecision(false, "INVALID_FORWARDED_FOR", remoteIp, extracted == null ? "invalid" : extracted, false);
                }
            } else {
                // Khong tin tuong X-Forwarded-For tu client khong nam trong trusted_proxies
                forwardedIgnored = true;
            }
        }

        if (!enabled) {
            return new AclDecision(true, "ACL_DISABLED", remoteIp, effectiveIp, forwardedIgnored);
        }

        if (matchesAny(effectiveBytes, denyRules)) {
            return new AclDecision(false, "DENYLIST_MATCH", remoteIp, effectiveIp, forwardedIgnored);
        }

        if (matchesAny(effectiveBytes, allowRules)) {
            return new AclDecision(true, "ALLOWLIST_MATCH", remoteIp, effectiveIp, forwardedIgnored);
        }

        if (defaultPolicy == DefaultPolicy.ALLOW) {
            return new AclDecision(true, "DEFAULT_ALLOW", remoteIp, effectiveIp, forwardedIgnored);
        }
        return new AclDecision(false, "DEFAULT_DENY", remoteIp, effectiveIp, forwardedIgnored);
    }

    private String extractClientIpFromTrustedProxy(String headerValue) {
        String[] parts = headerValue.split(",");
        // Duyet tu phai sang trai: bo qua cac trusted proxy, lay hop dau tien khong phai trusted proxy
        for (int i = parts.length - 1; i >= 0; i--) {
            String candidate = parts[i].trim();
            if (candidate.isEmpty()) {
                continue;
            }
            byte[] bytes = parseLiteralIpBytes(candidate);
            if (bytes == null) {
                return null;
            }
            if (!matchesAny(bytes, trustedProxies)) {
                return candidate;
            }
        }
        // Neu tat ca hop deu la trusted proxy, lay phan tu dau tien hop le
        for (String part : parts) {
            String candidate = part.trim();
            if (!candidate.isEmpty()) {
                return candidate;
            }
        }
        return null;
    }

    private static List<CidrRule> parseRuleList(List<String> specs) {
        if (specs == null || specs.isEmpty()) {
            return Collections.emptyList();
        }
        List<CidrRule> rules = new ArrayList<>();
        for (String spec : specs) {
            if (spec != null && !spec.isBlank()) {
                rules.add(CidrRule.parse(spec));
            }
        }
        return Collections.unmodifiableList(rules);
    }

    private static boolean matchesAny(byte[] ipBytes, List<CidrRule> rules) {
        for (CidrRule rule : rules) {
            if (rule.matches(ipBytes)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] applyMask(byte[] ipBytes, int prefixLength) {
        byte[] out = Arrays.copyOf(ipBytes, ipBytes.length);
        int fullBytes = prefixLength / 8;
        int remBits = prefixLength % 8;
        if (fullBytes < out.length) {
            if (remBits > 0) {
                int mask = (0xFF << (8 - remBits)) & 0xFF;
                out[fullBytes] = (byte) (out[fullBytes] & mask);
                Arrays.fill(out, fullBytes + 1, out.length, (byte) 0);
            } else {
                Arrays.fill(out, fullBytes, out.length, (byte) 0);
            }
        }
        return out;
    }

    static byte[] normalizeIpBytes(byte[] rawBytes) {
        if (rawBytes == null) {
            return null;
        }
        if (rawBytes.length == 16 && isIpv4MappedIpv6(rawBytes)) {
            return Arrays.copyOfRange(rawBytes, 12, 16);
        }
        return rawBytes;
    }

    private static boolean isIpv4MappedIpv6(byte[] addr) {
        for (int i = 0; i < 10; i++) {
            if (addr[i] != 0) {
                return false;
            }
        }
        return addr[10] == (byte) 0xFF && addr[11] == (byte) 0xFF;
    }

    private static String formatNormalizedIp(InetAddress address, byte[] normalizedBytes) {
        try {
            if (normalizedBytes != null) {
                return InetAddress.getByAddress(normalizedBytes).getHostAddress();
            }
        } catch (UnknownHostException ignored) {
        }
        String hostAddr = address.getHostAddress();
        int zoneIdx = hostAddr.indexOf('%');
        return zoneIdx >= 0 ? hostAddr.substring(0, zoneIdx) : hostAddr;
    }

    /**
     * Phan tich IP literal (IPv4/IPv6) ma khong thuc hien truy van DNS.
     */
    static byte[] parseLiteralIpBytes(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String trimmed = text.trim();
        int zoneIdx = trimmed.indexOf('%');
        if (zoneIdx >= 0) {
            trimmed = trimmed.substring(0, zoneIdx);
        }
        if (!isIpLiteralSyntax(trimmed)) {
            return null;
        }
        try {
            InetAddress addr = InetAddress.getByName(trimmed);
            return normalizeIpBytes(addr.getAddress());
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static boolean isIpLiteralSyntax(String s) {
        if (s.isEmpty()) {
            return false;
        }
        if (s.indexOf(':') >= 0) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                boolean hex = (c >= '0' && c <= '9')
                        || (c >= 'a' && c <= 'f')
                        || (c >= 'A' && c <= 'F');
                if (!hex && c != ':' && c != '.') {
                    return false;
                }
            }
            return true;
        }
        String[] octets = s.split("\\.", -1);
        if (octets.length != 4) {
            return false;
        }
        for (String octet : octets) {
            if (octet.isEmpty() || octet.length() > 3) {
                return false;
            }
            for (int i = 0; i < octet.length(); i++) {
                if (!Character.isDigit(octet.charAt(i))) {
                    return false;
                }
            }
            int val = Integer.parseInt(octet);
            if (val < 0 || val > 255) {
                return false;
            }
        }
        return true;
    }
}
