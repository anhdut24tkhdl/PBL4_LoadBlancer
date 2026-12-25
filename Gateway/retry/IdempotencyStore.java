package Gateway.retry;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Kho lưu trữ Idempotency-Key dùng chung cho mọi Backend (vì mọi request đều qua Gateway).
 * Trong hệ thống production có nhiều Gateway, có thể thay ConcurrentHashMap bằng Redis/Database.
 */
public class IdempotencyStore {
    private static final long DEFAULT_TTL_MS = 5 * 60 * 1000L; // 5 phút
    private static final int MAX_CACHED_BODY_BYTES = 2 * 1024 * 1024; // 2 MB
    private static final long CLEANUP_INTERVAL_MS = 60_000L;

    private final ConcurrentHashMap<String, Entry> entries = new ConcurrentHashMap<>();
    private final long ttlMs;
    private final AtomicLong lastCleanupMs = new AtomicLong(System.currentTimeMillis());

    public IdempotencyStore() {
        this(DEFAULT_TTL_MS);
    }

    public IdempotencyStore(long ttlMs) {
        this.ttlMs = ttlMs;
    }

    /**
     * Băm (SHA-256) method + path + query + body để phát hiện dùng lại Key với nội dung khác nhau.
     */
    public static byte[] hashPayload(String method, String path, String query, byte[] body) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(method.toUpperCase().getBytes(StandardCharsets.UTF_8));
            md.update((byte) '\n');
            md.update(path.getBytes(StandardCharsets.UTF_8));
            md.update((byte) '\n');
            if (query != null) {
                md.update(query.getBytes(StandardCharsets.UTF_8));
            }
            md.update((byte) '\n');
            if (body != null) {
                md.update(body);
            }
            return md.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /**
     * Đăng ký xử lý một Idempotency-Key (atomic theo từng key nhờ ConcurrentHashMap.compute).
     */
    public BeginResult begin(String key, byte[] payloadHash) {
        long now = System.currentTimeMillis();
        cleanupExpiredIfNeeded(now);

        BeginResult[] result = new BeginResult[1];
        entries.compute(key, (k, existing) -> {
            if (existing == null || existing.isExpired(now)) {
                result[0] = BeginResult.started();
                return Entry.inProgress(payloadHash, now + ttlMs);
            }
            if (!Arrays.equals(existing.payloadHash, payloadHash)) {
                result[0] = BeginResult.payloadMismatch();
                return existing;
            }
            if (existing.inProgress) {
                result[0] = BeginResult.inProgress();
                return existing;
            }
            result[0] = BeginResult.hit(existing.clientHeaders, existing.body);
            return existing;
        });
        return result[0];
    }

    /**
     * Lưu kết quả response sau khi Backend xử lý hoàn chỉnh.
     */
    public void complete(String key, byte[] payloadHash, byte[] clientHeaders, byte[] body) {
        if (clientHeaders == null || body == null || body.length > MAX_CACHED_BODY_BYTES) {
            release(key, payloadHash);
            return;
        }
        long expiresAt = System.currentTimeMillis() + ttlMs;
        entries.computeIfPresent(key, (k, existing) -> {
            if (existing.inProgress && Arrays.equals(existing.payloadHash, payloadHash)) {
                return Entry.completed(payloadHash, expiresAt, clientHeaders, body);
            }
            return existing;
        });
    }

    /**
     * Hủy trạng thái IN_PROGRESS khi request lỗi tạm thời (5xx/429/mất kết nối) để client gửi lại được.
     */
    public void release(String key, byte[] payloadHash) {
        entries.computeIfPresent(key, (k, existing) ->
                (existing.inProgress && Arrays.equals(existing.payloadHash, payloadHash))
                        ? null
                        : existing
        );
    }

    private void cleanupExpiredIfNeeded(long now) {
        long last = lastCleanupMs.get();
        if (entries.size() > 1000 || now - last >= CLEANUP_INTERVAL_MS) {
            if (lastCleanupMs.compareAndSet(last, now)) {
                entries.entrySet().removeIf(e -> e.getValue().isExpired(now));
            }
        }
    }

    public enum Status {
        STARTED,
        HIT,
        IN_PROGRESS,
        PAYLOAD_MISMATCH
    }

    public static class BeginResult {
        public final Status status;
        public final byte[] clientHeaders;
        public final byte[] body;

        private BeginResult(Status status, byte[] clientHeaders, byte[] body) {
            this.status = status;
            this.clientHeaders = clientHeaders;
            this.body = body;
        }

        static BeginResult started() {
            return new BeginResult(Status.STARTED, null, null);
        }

        static BeginResult hit(byte[] clientHeaders, byte[] body) {
            return new BeginResult(Status.HIT, clientHeaders, body);
        }

        static BeginResult inProgress() {
            return new BeginResult(Status.IN_PROGRESS, null, null);
        }

        static BeginResult payloadMismatch() {
            return new BeginResult(Status.PAYLOAD_MISMATCH, null, null);
        }
    }

    private static class Entry {
        final byte[] payloadHash;
        final long expiresAtMs;
        final boolean inProgress;
        final byte[] clientHeaders;
        final byte[] body;

        private Entry(byte[] payloadHash, long expiresAtMs, boolean inProgress,
                      byte[] clientHeaders, byte[] body) {
            this.payloadHash = payloadHash;
            this.expiresAtMs = expiresAtMs;
            this.inProgress = inProgress;
            this.clientHeaders = clientHeaders;
            this.body = body;
        }

        static Entry inProgress(byte[] payloadHash, long expiresAtMs) {
            return new Entry(payloadHash, expiresAtMs, true, null, null);
        }

        static Entry completed(byte[] payloadHash, long expiresAtMs,
                               byte[] clientHeaders, byte[] body) {
            return new Entry(payloadHash, expiresAtMs, false, clientHeaders, body);
        }

        boolean isExpired(long now) {
            return now >= expiresAtMs;
        }
    }
}