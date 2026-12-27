package Gateway.retry;

import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class RetryPolicy {
    public static final int MAX_ATTEMPTS = 3;
    private static final long BASE_BACKOFF_MS = 100L;
    private static final long MAX_BACKOFF_MS = 3000L;
    private static final long MAX_JITTER_MS = 100L;

    // Retry Budget: tối đa 60 lần retry mỗi phút trên toàn Gateway
    private static final int MAX_RETRIES_PER_MINUTE = 60;
    private static final long BUDGET_WINDOW_MS = 60_000L;

    private final AtomicLong windowStartMs = new AtomicLong(System.currentTimeMillis());
    private final AtomicInteger retryCountInWindow = new AtomicInteger(0);

    /**
     * Kiểm tra Idempotency-Key hợp lệ: dài 1..128 ký tự, không có khoảng trắng/ký tự điều khiển.
     */
    public boolean isValidIdempotencyKey(String key) {
        if (key == null) return false;
        String trimmed = key.trim();
        if (trimmed.isEmpty() || trimmed.length() > 128) return false;
        return trimmed.matches("[A-Za-z0-9._:-]+");
    }

    /**
     * Method an toàn/idempotent để retry ngay cả sau khi đã gửi request sang Backend.
     * POST và PATCH không bao giờ retry sau khi đã gửi vì Backend không tự kiểm tra Idempotency-Key.
     */
    public boolean isSafeOrIdempotent(String method, boolean hasValidKey) {
        String m = method.toUpperCase(Locale.ROOT);
        return "GET".equals(m)
                || "HEAD".equals(m)
                || "OPTIONS".equals(m)
                || "TRACE".equals(m);
    }

    /**
     * Có được phép retry khi gặp lỗi TRƯỚC khi gửi request (lỗi kết nối / pool) không?
     */
    public boolean canRetryBeforeSend(String method, boolean hasValidKey) {
        String m = method.toUpperCase(Locale.ROOT);
        if (isSafeOrIdempotent(m, hasValidKey)) {
            return true;
        }
        // PUT/DELETE hoặc POST/PATCH có Idempotency-Key có thể retry khi CHƯA chạm tới Backend
        return "PUT".equals(m)
                || "DELETE".equals(m)
                || (hasValidKey && ("POST".equals(m) || "PATCH".equals(m)));
    }

    /**
     * Có được phép retry với HTTP status code trả về từ Backend không?
     */
    public boolean isRetryableStatus(int statusCode) {
        return statusCode == 429
                || statusCode == 500
                || statusCode == 502
                || statusCode == 503
                || statusCode == 504;
    }

    public boolean canRetryForStatus(String method, boolean hasValidKey, int statusCode) {
        if (!isRetryableStatus(statusCode)) {
            return false;
        }
        // 429, 502, 503: chỉ retry khi safe/idempotent hoặc PUT/DELETE?
        // Để an toàn dữ liệu: giữ nguyên tắc chỉ retry 500/504/429/502/503 khi đảm bảo idempotent
        // (hoặc PUT/DELETE riêng cho 502/503/429 nếu bạn chắc Backend chưa xử lý).
        return isSafeOrIdempotent(method, hasValidKey);
    }

    /**
     * Giới hạn tổng số lần retry trong 1 phút để tránh làm Backend quá tải thêm (Retry Storm).
     */
    public boolean tryConsumeRetryBudget() {
        long now = System.currentTimeMillis();
        long start = windowStartMs.get();
        if (now - start >= BUDGET_WINDOW_MS) {
            if (windowStartMs.compareAndSet(start, now)) {
                retryCountInWindow.set(0);
            }
        }
        return retryCountInWindow.incrementAndGet() <= MAX_RETRIES_PER_MINUTE;
    }

    /**
     * Tính thời gian chờ trước lần retry tiếp theo (ưu tiên Retry-After, nếu không thì Exponential Backoff + Jitter).
     * attempt là số lần vừa thất bại (1, 2, ...).
     */
    public long computeBackoffMs(int attempt, String retryAfterHeader) {
        long retryAfterMs = parseRetryAfterMs(retryAfterHeader);
        if (retryAfterMs > 0) {
            return Math.min(retryAfterMs, MAX_BACKOFF_MS);
        }
        long expDelay = BASE_BACKOFF_MS * (1L << Math.max(0, attempt - 1));
        long capped = Math.min(expDelay, MAX_BACKOFF_MS);
        long jitter = ThreadLocalRandom.current().nextLong(0, MAX_JITTER_MS + 1);
        return Math.min(capped + jitter, MAX_BACKOFF_MS);
    }

    // Parse Retry-After dạng số giây (ví dụ "Retry-After: 2" -> 2000 ms)
    private long parseRetryAfterMs(String headerValue) {
        if (headerValue == null || headerValue.trim().isEmpty()) {
            return -1;
        }
        try {
            long seconds = Long.parseLong(headerValue.trim());
            return seconds > 0 ? seconds * 1000L : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}