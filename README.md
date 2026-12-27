# PBL4 – Load Balancer (Reverse Proxy HTTPS)

Gateway nhận kết nối HTTPS từ client, chọn một Backend (Tomcat) theo thuật toán cân bằng tải, chuyển tiếp request qua **Connection Pool** rồi trả response về cho client. Hệ thống tự theo dõi tình trạng Backend và có Dashboard để quan sát.

```
Client ──HTTPS──► Gateway (:5000) ──pool──► Backend 1 (Tomcat)
                    │  ▲                ├─► Backend 2 (Tomcat)
                    │  │                └─► Backend 3 (Tomcat)
        Health Monitor │ (TCP + metrics mỗi 1 s)
                    ▼
          Dashboard API (:5005) ◄── server-dashboard.html
```

## 1. Chức năng

| Nhóm | Chức năng |
|---|---|
| Reverse Proxy | Nhận HTTP/1.x qua TLS, phân tích request, chuyển tiếp tới Backend và trả response (hỗ trợ `Content-Length` và `chunked` ở phía response). |
| Cân bằng tải | 6 thuật toán, chọn bằng cấu hình hoặc tham số dòng lệnh (mục 3). |
| Connection Pool | Tái sử dụng kết nối tới từng Backend, giới hạn số kết nối đồng thời (mục 4). |
| Health Monitor | Mỗi 1 s kiểm tra Backend còn sống không và lấy CPU/RAM; Backend DOWN bị loại khỏi vòng chọn. |
| Retry | Request `GET`/`HEAD`/`OPTIONS`/`TRACE` thử lại tối đa 3 lần sang Backend khác khi lỗi/timeout (hỗ trợ cả response lỗi `Content-Length` và `chunked` ≤ 256 KB). `PUT`/`DELETE` và `POST`/`PATCH` có `Idempotency-Key` chỉ retry khi chưa gửi request sang Backend. `Idempotency-Key` được tách theo danh tính (`Authorization`/`Cookie`), không cache `Set-Cookie` và chỉ cache phản hồi `2xx`/`3xx`. |
| Bảo vệ Gateway | Giới hạn header, body (tối đa 6 MB), số luồng xử lý; chặn `/OnlineExam/api/metrics` và `/api/metrics` từ client ngoài (403); quá tải thì đóng kết nối ngay để tránh treo bắt tay TLS. |
| Ghi log | Ghi sự kiện vào `logs/gateway.log` (mục 7). |
| Dashboard | API JSON và trang HTML hiển thị trạng thái từng Backend (mục 8). |

## 2. Yêu cầu và cách chạy

**Yêu cầu:** JDK 21, các Backend Tomcat chạy ứng dụng OnlineExam (hoặc Backend mô phỏng ở mục 9), file keystore PKCS12.

**Biên dịch** (chạy ở thư mục gốc của repo):

```bash
mkdir -p out
javac -d out $(find Gateway Server Client -name "*.java")
```

**Tạo keystore tự ký (dùng cho thử nghiệm):**

```bash
keytool -genkeypair -alias gateway -keyalg RSA -keysize 2048 \
  -storetype PKCS12 -keystore gateway-keystore.p12 -validity 365 \
  -dname "CN=localhost" -ext SAN=dns:localhost,ip:127.0.0.1
```

**Đặt biến môi trường** (bắt buộc, thiếu một trong hai thì Gateway không khởi động):

```bash
# Linux / macOS
export GATEWAY_TLS_KEYSTORE=/đường/dẫn/gateway-keystore.p12
export GATEWAY_TLS_PASSWORD=mật_khẩu_keystore
```

```powershell
# Windows PowerShell
$env:GATEWAY_TLS_KEYSTORE = "C:\duong\dan\gateway-keystore.p12"
$env:GATEWAY_TLS_PASSWORD = "mat_khau_keystore"
```

**Chạy Gateway** (luôn chạy từ thư mục gốc vì `config.properties` được đọc theo đường dẫn tương đối):

```bash
java -cp out Gateway.GatewayServer              # dùng thuật toán trong config.properties
java -cp out Gateway.GatewayServer peak_ewma    # chọn thuật toán bằng tham số
```

Sau đó mở `https://localhost:5010/OnlineExam/` (trình duyệt sẽ cảnh báo chứng chỉ tự ký). Mặc định Gateway và Dashboard API chỉ lắng nghe trên `127.0.0.1` (xem `gateway.host`).

## 3. Cấu hình (`config.properties`)

| Khóa | Mặc định | Ý nghĩa |
|---|---|---|
| `gateway.port` | `5010` | Cổng HTTPS của Gateway |
| `dashboard.port` | `5015` | Cổng Dashboard API |
| `gateway.host` | `127.0.0.1` | Địa chỉ Gateway lắng nghe (đặt `0.0.0.0` khi chạy Docker; có thể ghi đè bằng biến môi trường `GATEWAY_HOST`) |
| `dashboard.host` | `127.0.0.1` | Địa chỉ Dashboard API lắng nghe (biến môi trường `DASHBOARD_HOST`) |
| `loadbalancer.algorithm` | `round_robin` | Thuật toán cân bằng tải |
| `server.count` | `3` | Số Backend |
| `server.N.name` / `host` / `port` | `Server N` / `localhost` / `5000+N` | Thông tin Backend thứ N |
| `server.N.weight` | `1` | Trọng số, chỉ dùng bởi `weighted_least_connection` |
| `backend.metrics.path` | `/OnlineExam/api/metrics?cmd=METRICS` | Đường dẫn API metrics của Backend |

Tham số dòng lệnh (nếu có) được ưu tiên hơn `loadbalancer.algorithm`. Tên thuật toán không nhận ra sẽ rơi về Round Robin.

### Các thuật toán

| Giá trị | Cách chọn Backend |
|---|---|
| `round_robin` (`rr`) | Lần lượt từng Backend đang UP. |
| `least_connection` (`lc`) | Chọn Backend có ít request đang xử lý nhất; hòa thì xoay vòng. |
| `weighted_least_connection` (`wlc`) | Như trên nhưng so sánh `kết nối / trọng số` (nhân chéo để tránh sai số số thực); hòa thì ưu tiên theo trọng số. |
| `dynamic` | Tính điểm tổng hợp từ CPU, RAM, độ trễ và số kết nối (chuẩn hóa theo ngưỡng tối đa 20 luồng), chọn điểm thấp nhất. Chỉ số chưa có thì dùng giá trị trung tính (RAM/CPU 50 %, độ trễ 250 ms). |
| `adaptive` (`alb`) | Giống `dynamic` nhưng tự chuyển chế độ theo tình trạng hệ thống: `NORMAL`, `HIGH_CPU`, `HIGH_RAM`, `HIGH_CONCURRENCY`, `HIGH_LATENCY`, `CRITICAL`. Mỗi chỉ số có ngưỡng vào và ngưỡng ra khác nhau (hysteresis) để không đổi chế độ liên tục. |
| `peak_ewma` | Điểm = độ trễ đỉnh × (số request đang xử lý + 1). Độ trễ làm mượt bằng EWMA (α = 0,2), độ trễ đỉnh suy giảm theo hàm mũ (hằng số 10 s). Backend mới chưa có số đo được thăm dò bằng một request. Phản hồi 429 hoặc 5xx bị cộng phạt 1000 ms. Điểm bằng nhau thì chọn ngẫu nhiên. |

Ngưỡng của `adaptive` (vào / ra): CPU 75 % / 65 %, RAM 80 % / 70 %, độ trễ 400 ms / 250 ms, số kết nối trung bình mỗi Backend 5 / 3 (phù hợp Gateway 20 luồng). Trạng thái `CRITICAL` khi có từ hai chỉ số trở lên cùng ở mức cảnh báo.

## 4. Connection Pool

Mỗi Backend có một pool riêng (`BackendConnectionPool`), mặc định:

| Thông số | Giá trị |
|---|---|
| Số kết nối tối đa mỗi Backend | 5 |
| Timeout tạo kết nối | 3 s |
| Timeout chờ lấy kết nối khi pool đầy | 5 s |
| Thời gian rảnh tối đa của một kết nối | 10 s |
| Timeout đọc response từ Backend | 10 s |

Hoạt động: lấy kết nối rảnh (nếu còn dùng được) hoặc tạo mới; sau khi trả xong response, kết nối được trả về pool nếu Backend không đóng kết nối (`Connection: close`), ngược lại bị hủy. Lỗi giữa chừng cũng làm kết nối bị hủy để không dùng lại kết nối hỏng.

## 5. Xử lý request và mã lỗi

Gateway tự trả các mã sau khi chưa gửi gì cho client:

| Mã | Khi nào |
|---|---|
| 400 | Request sai cú pháp |
| 403 | Client bên ngoài truy cập đường dẫn nội bộ (`/api/metrics`, `/OnlineExam/api/metrics`) |
| 408 | Client gửi request quá chậm: header quá 10 s, body quá 30 s (tổng thời gian), hoặc quá 15 s cho mỗi lần đọc |
| 413 | Body lớn hơn 6 MB |
| 414 | Request line dài hơn 8192 byte |
| 417 | Có `Expect: 100-continue` (không hỗ trợ) |
| 431 | Header lớn hơn 16 KB |
| 501 | Request body dạng `chunked` (không hỗ trợ) |
| 505 | Phiên bản HTTP không hỗ trợ |
| 502 | Backend lỗi kết nối hoặc trả dữ liệu không hợp lệ |
| 504 | Backend hoặc pool quá thời gian |
| 503 | Không có Backend UP |

Gateway xử lý bằng 20 luồng với hàng đợi 100 request; vượt quá thì đóng kết nối ngay (`GATEWAY_OVERLOADED`) thay vì trả 503 để tránh treo ở bước bắt tay TLS. Khi response đã bắt đầu gửi cho client mà Backend lỗi, Gateway không retry và không ghi thêm response nào khác.

## 6. Health Monitor

Mỗi 1 s, với từng Backend:

1. Thử mở kết nối TCP (timeout 1 s). Không được thì đánh dấu DOWN; kết nối lại được thì đánh dấu UP. Mỗi lần đổi trạng thái, các kết nối rảnh trong pool của Backend đó bị đóng để không dùng lại socket cũ.
2. Nếu UP, gọi `backend.metrics.path` (timeout 1 s), mong đợi một dòng `"<cpu> <ram>"` (ví dụ `35.20 61.50`) hoặc JSON có hai trường `cpu` và `ram`, giá trị từ 0 đến 100.
3. Không lấy được metrics không có nghĩa Backend DOWN: CPU và RAM được đặt `-1` và các thuật toán dùng giá trị trung tính.

Khi Backend DOWN, CPU, RAM, độ trễ về `-1` và độ trễ đỉnh được đặt lại.

## 7. Log

Ghi vào `logs/gateway.N.log` (mỗi file tối đa 5 MB, giữ 5 file xoay vòng) và console. Một số sự kiện thường gặp:

| Sự kiện | Ý nghĩa |
|---|---|
| `GATEWAY_STARTED` | Gateway khởi động |
| `BACKEND_STATE_CHANGED` | Backend chuyển UP/DOWN |
| `BACKEND_IDLE_CLEARED` | Đóng các kết nối rảnh của Backend khi nó đổi trạng thái |
| `HEALTH_CHECK_ERROR` / `ACCEPT_ERROR` / `DISPATCH_ERROR` | Lỗi bất ngờ đã được bắt và ghi lại, hệ thống vẫn chạy tiếp |
| `BACKEND_CONNECTION_CREATED` / `BACKEND_CONNECTION_REUSED` | Pool tạo mới hoặc tái sử dụng kết nối |
| `BACKEND_TIMEOUT` / `BACKEND_ERROR` | Lỗi khi gọi Backend (kèm `attempt` và `retry`) |
| `PARTIAL_RESPONSE` | Backend lỗi sau khi đã gửi một phần response |
| `CLIENT_DISCONNECTED` | Client ngắt giữa chừng |
| `INVALID_HTTP_REQUEST` | Request không hợp lệ (kèm mã trả về) |
| `NO_BACKEND_AVAILABLE` | Không còn Backend UP |
| `GATEWAY_OVERLOADED` | Hàng đợi đầy, từ chối client |

## 8. Dashboard

- **API:** `GET http://localhost:5015/api/servers` trả mảng JSON, mỗi phần tử gồm `name`, `host`, `alive`, `cpu`, `ram`, `latency`, `connections`, `totalRequests`. Giá trị `-1` nghĩa là chưa có số liệu.
- **Giao diện:** mở `server-dashboard.html` bằng trình duyệt, tự cập nhật mỗi 5 s và có nút **Làm mới giao diện**.

## 9. Backend mô phỏng (`Server/`)

Dùng để thử chia tải khi chưa có Tomcat:

```bash
java -cp out Server.BackendServerApp Server-1 5001
java -cp out Server.BackendServerApp Server-2 5002
java -cp out Server.BackendServerApp Server-3 5003
```

Khi dùng Backend này, hãy sửa `server.N.host`/`port` trong `config.properties` cho khớp. Backend mô phỏng hỗ trợ keep-alive, có endpoint metrics (`/OnlineExam/api/metrics?cmd=METRICS`), `/delay?ms=N` để giả lập request chậm và trả header `X-Backend-Name`. Nó chỉ phục vụ GET (method khác trả 405).

## 10. Công cụ kiểm thử (`Client/`)

| Chương trình | Mục đích |
|---|---|
| `Client`, `AlgorithmTest`, `ParallelStressTest`, `PoolStressTest` | Gửi request qua HTTPS (dùng `GatewayTLS`) để kiểm tra phân phối tải và Connection Pool. Cổng đọc từ `-Dgateway.port` (mặc định 5010). Với chứng chỉ tự ký, thêm `-Djavax.net.ssl.trustStore=<file> -Djavax.net.ssl.trustStorePassword=<mật khẩu>`. |

## 11. Giới hạn hiện tại

- Chưa hỗ trợ sticky session: các request liên tiếp của một người dùng có thể đến Backend khác nhau.
- Gateway chuyển `X-Forwarded-For/Proto/Host/Port` cho Backend; Backend (Tomcat) cần cấu hình `RemoteIpValve` nếu muốn dùng IP thật của client.
- Gateway luôn đóng kết nối với client sau mỗi response (`Connection: close`).
- Retry loại trừ các Backend đã thử trong cùng request, nhưng chỉ retry sau khi gửi đối với `GET`/`HEAD`/`OPTIONS`/`TRACE` (không retry `POST`/`PATCH` sau khi đã gửi vì Backend không tự kiểm tra `Idempotency-Key`).
- Chưa hỗ trợ request body `chunked`, `Expect: 100-continue`, WebSocket.
- Mặc định Gateway và Dashboard chỉ chấp nhận kết nối từ chính máy chạy chúng (`127.0.0.1`).
- Khi quá tải (hàng đợi đầy), Gateway đóng kết nối thay vì trả 503 để không bị treo ở bước bắt tay TLS.