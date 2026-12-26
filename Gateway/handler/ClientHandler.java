package Gateway.handler;

import Gateway.forwarding.RequestForwarder;
import Gateway.loadbalancer.LoadBalancer;
import Gateway.model.BackendServer;
import Gateway.protocol.Request;
import Gateway.retry.IdempotencyStore;
import Gateway.retry.RetryPolicy;
import Gateway.utils.AppLogger;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.logging.Level;

public class ClientHandler implements Runnable {

    private final Socket clientSocket;
    private final LoadBalancer loadBalancer;
    private final RequestForwarder forwarder;
    private final RetryPolicy retryPolicy;
    private final IdempotencyStore idempotencyStore;

    public ClientHandler(
            Socket clientSocket,
            LoadBalancer loadBalancer,
            RequestForwarder forwarder,
            RetryPolicy retryPolicy,
            IdempotencyStore idempotencyStore) {

        this.clientSocket = clientSocket;
        this.loadBalancer = loadBalancer;
        this.forwarder = forwarder;
        this.retryPolicy = retryPolicy;
        this.idempotencyStore = idempotencyStore;
    }

    @Override
    public void run() {
        try (Socket client = clientSocket) {
            client.setSoTimeout(15000);
            OutputStream clientOut = client.getOutputStream();

            Request request;
            try {
                request = Request.readRequest(client);
            } catch (Request.HttpRequestException e) {
                AppLogger.LOGGER.warning(
                        "event=INVALID_HTTP_REQUEST"
                                + " status=" + e.getStatusCode()
                                + " reason=" + e.getMessage()
                );
                sendErrorResponse(clientOut, e.getStatusCode(), false);
                return;
            } catch (SocketTimeoutException e) {
                sendErrorResponse(clientOut, 408, false);
                return;
            }

            String method = request.getMethod();
            boolean isHead = "HEAD".equalsIgnoreCase(method);

            // 1. Kiểm tra Idempotency-Key (nếu client có gửi)
            String rawKey = request.getHeader("Idempotency-Key");
            String idempotencyKey = null;
            byte[] payloadHash = null;

            if (rawKey != null) {
                if (!retryPolicy.isValidIdempotencyKey(rawKey)) {
                    sendErrorResponse(clientOut, 400, isHead);
                    return;
                }
                idempotencyKey = rawKey.trim();
                payloadHash = IdempotencyStore.hashPayload(
                        method, request.getPath(), request.getQuery(), request.getBody()
                );

                IdempotencyStore.BeginResult begin =
                        idempotencyStore.begin(idempotencyKey, payloadHash);

                if (begin.status == IdempotencyStore.Status.HIT) {
                    AppLogger.LOGGER.info("event=IDEMPOTENCY_HIT key=" + idempotencyKey);
                    writeRawResponse(clientOut, begin.clientHeaders, begin.body);
                    return;
                }
                if (begin.status == IdempotencyStore.Status.IN_PROGRESS) {
                    AppLogger.LOGGER.warning("event=IDEMPOTENCY_CONFLICT key=" + idempotencyKey);
                    sendErrorResponse(clientOut, 409, isHead);
                    return;
                }
                if (begin.status == IdempotencyStore.Status.PAYLOAD_MISMATCH) {
                    AppLogger.LOGGER.warning("event=IDEMPOTENCY_PAYLOAD_MISMATCH key=" + idempotencyKey);
                    sendErrorResponse(clientOut, 422, isHead);
                    return;
                }
            }

            boolean hasValidKey = (idempotencyKey != null);
            boolean canRetryAfterSend = retryPolicy.isSafeOrIdempotent(method, hasValidKey);
            boolean canRetryBeforeSend = retryPolicy.canRetryBeforeSend(method, hasValidKey);
            int maxAttempts = (canRetryAfterSend || canRetryBeforeSend)
                    ? RetryPolicy.MAX_ATTEMPTS
                    : 1;

            boolean completed = false;
            boolean responseStarted = false;
            boolean clientWriteFailed = false;
            int failureStatus = 503;
            RequestForwarder.RetryableStatusException lastStatusError = null;
            Set<String> triedBackends = new HashSet<>();

            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                BackendServer backend = selectBackend(triedBackends);
                if (backend == null) {
                    AppLogger.LOGGER.warning("event=NO_BACKEND_AVAILABLE attempt=" + attempt);
                    break;
                }
                triedBackends.add(backend.getHost() + ":" + backend.getPort());

                boolean mayRetryStatus = canRetryAfterSend && attempt < maxAttempts;
                long backoffMs = -1;

                try {
                    RequestForwarder.ForwardResult result = forwarder.forward(
                            backend,
                            request,
                            clientOut,
                            mayRetryStatus,
                            hasValidKey
                    );

                    if (hasValidKey) {
                        if (result.statusCode < 500 && result.statusCode != 429 && result.body != null) {
                            idempotencyStore.complete(
                                    idempotencyKey, payloadHash, result.clientHeaders, result.body
                            );
                        } else {
                            idempotencyStore.release(idempotencyKey, payloadHash);
                        }
                    }

                    completed = true;
                    break;

                } catch (RequestForwarder.ResponseStartedException e) {
                    // Đã gửi một phần response cho client -> TUYỆT ĐỐI không retry
                    responseStarted = true;
                    AppLogger.LOGGER.log(
                            Level.WARNING,
                            "event=PARTIAL_RESPONSE backend=" + backend.getName()
                                    + " method=" + method + " attempt=" + attempt + " retry=false",
                            e
                    );
                    break;

                } catch (RequestForwarder.ClientWriteException e) {
                    clientWriteFailed = true;
                    AppLogger.LOGGER.info(
                            "event=CLIENT_DISCONNECTED backend=" + backend.getName()
                    );
                    break;

                } catch (RequestForwarder.RetryableStatusException e) {
                    lastStatusError = e;
                    failureStatus = e.statusCode;
                    boolean willRetry = mayRetryStatus
                            && retryPolicy.canRetryForStatus(method, hasValidKey, e.statusCode)
                            && retryPolicy.tryConsumeRetryBudget();

                    AppLogger.LOGGER.warning(
                            "event=BACKEND_RETRYABLE_STATUS backend=" + backend.getName()
                                    + " method=" + method
                                    + " status=" + e.statusCode
                                    + " attempt=" + attempt
                                    + " retry=" + willRetry
                                    + " reason=HTTP_" + e.statusCode
                    );

                    if (!willRetry) {
                        break;
                    }
                    backoffMs = retryPolicy.computeBackoffMs(attempt, e.retryAfter);

                } catch (RequestForwarder.RequestNotSentException e) {
                    // Chưa gửi dữ liệu sang Backend -> an toàn retry cho cả PUT/DELETE
                    failureStatus = 502;
                    boolean willRetry = canRetryBeforeSend
                            && attempt < maxAttempts
                            && retryPolicy.tryConsumeRetryBudget();

                    AppLogger.LOGGER.log(
                            Level.WARNING,
                            "event=BACKEND_CONNECT_ERROR backend=" + backend.getName()
                                    + " method=" + method
                                    + " attempt=" + attempt
                                    + " retry=" + willRetry
                                    + " reason=CONNECT_FAILED",
                            e
                    );

                    if (!willRetry) {
                        break;
                    }
                    backoffMs = retryPolicy.computeBackoffMs(attempt, null);

                } catch (SocketTimeoutException e) {
                    // Read Timeout sau khi đã gửi request -> chỉ retry khi safe/idempotent
                    failureStatus = 504;
                    boolean willRetry = canRetryAfterSend
                            && attempt < maxAttempts
                            && retryPolicy.tryConsumeRetryBudget();

                    AppLogger.LOGGER.log(
                            Level.WARNING,
                            "event=BACKEND_TIMEOUT backend=" + backend.getName()
                                    + " method=" + method
                                    + " attempt=" + attempt
                                    + " retry=" + willRetry
                                    + " reason=READ_TIMEOUT",
                            e
                    );

                    if (!willRetry) {
                        break;
                    }
                    backoffMs = retryPolicy.computeBackoffMs(attempt, null);

                } catch (IOException e) {
                    // Lỗi I/O sau khi đã gửi request -> chỉ retry khi safe/idempotent
                    failureStatus = 502;
                    boolean willRetry = canRetryAfterSend
                            && attempt < maxAttempts
                            && retryPolicy.tryConsumeRetryBudget();

                    AppLogger.LOGGER.log(
                            Level.WARNING,
                            "event=BACKEND_ERROR backend=" + backend.getName()
                                    + " method=" + method
                                    + " attempt=" + attempt
                                    + " retry=" + willRetry
                                    + " reason=IO_ERROR_AFTER_SEND",
                            e
                    );

                    if (!willRetry) {
                        break;
                    }
                    backoffMs = retryPolicy.computeBackoffMs(attempt, null);

                } finally {
                    backend.decreaseConnections();
                }

                if (backoffMs > 0) {
                    AppLogger.LOGGER.info(
                            "event=RETRY_BACKOFF method=" + method
                                    + " attempt=" + attempt
                                    + " sleep_ms=" + backoffMs
                    );
                    if (!sleepQuietly(backoffMs)) {
                        break;
                    }
                }
            }

            if (!completed && hasValidKey) {
                idempotencyStore.release(idempotencyKey, payloadHash);
            }

            if (!completed && !responseStarted && !clientWriteFailed) {
                if (lastStatusError != null) {
                    // Giữ nguyên HTTP status code & headers gốc của Backend (429/500/502/503/504)
                    writeRawResponse(clientOut, lastStatusError.clientHeaders, lastStatusError.body);
                } else {
                    sendErrorResponse(clientOut, failureStatus, isHead);
                }
            }
        } catch (Exception e) {
            AppLogger.LOGGER.log(Level.WARNING, "event=CLIENT_HANDLER_ERROR", e);
        }
    }

    // Ưu tiên chọn Backend chưa từng thử ở lượt trước
    private BackendServer selectBackend(Set<String> tried) {
        BackendServer candidate = null;
        for (int i = 0; i < 5; i++) {
            BackendServer picked = loadBalancer.selectServer();
            if (picked == null) {
                return null;
            }
            candidate = picked;
            if (!tried.contains(picked.getHost() + ":" + picked.getPort())) {
                break;
            }
        }
        candidate.increaseConnections();
        return candidate;
    }

    private boolean sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void writeRawResponse(OutputStream out, byte[] headers, byte[] body) {
        try {
            out.write(headers);
            if (body != null && body.length > 0) {
                out.write(body);
            }
            out.flush();
        } catch (IOException e) {
            AppLogger.LOGGER.fine("event=RAW_RESPONSE_WRITE_FAILED reason=" + e.getMessage());
        }
    }

    private void sendErrorResponse(OutputStream out, int statusCode, boolean headRequest) {
        String statusText;
        switch (statusCode) {
            case 400: statusText = "Bad Request"; break;
            case 408: statusText = "Request Timeout"; break;
            case 409: statusText = "Conflict"; break;
            case 413: statusText = "Content Too Large"; break;
            case 414: statusText = "URI Too Long"; break;
            case 417: statusText = "Expectation Failed"; break;
            case 422: statusText = "Unprocessable Content"; break;
            case 431: statusText = "Request Header Fields Too Large"; break;
            case 501: statusText = "Not Implemented"; break;
            case 505: statusText = "HTTP Version Not Supported"; break;
            case 502: statusText = "Bad Gateway"; break;
            case 504: statusText = "Gateway Timeout"; break;
            default:
                statusCode = 503;
                statusText = "Service Unavailable";
                break;
        }

        try {
            byte[] body = statusText.getBytes(StandardCharsets.UTF_8);
            String headers =
                    "HTTP/1.1 " + statusCode + " " + statusText + "\r\n"
                            + "Content-Type: text/plain; charset=UTF-8\r\n"
                            + "Content-Length: " + body.length + "\r\n"
                            + "Connection: close\r\n"
                            + "\r\n";

            out.write(headers.getBytes(StandardCharsets.US_ASCII));
            if (!headRequest) {
                out.write(body);
            }
            out.flush();
        } catch (IOException e) {
            AppLogger.LOGGER.fine("event=ERROR_RESPONSE_WRITE_FAILED reason=" + e.getMessage());
        }
    }
}