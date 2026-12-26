# Report API Contract

Module `report` tiếp nhận báo cáo lỗi hệ thống, báo cáo vi phạm và khiếu nại giao dịch trên ShareLoop.

## Báo cáo lỗi hệ thống

Người dùng đã đăng nhập gửi và xem báo cáo của mình. Chỉ Admin xem danh sách chung và ghi kết quả xử lý.

| Phương thức và đường dẫn | Nội dung |
| --- | --- |
| `POST /api/v1/me/system-reports` | Gửi `title` (tối đa 150 ký tự) và `description` (tối đa 2.000 ký tự). Cả hai bắt buộc. Trả 201 và hồ sơ ở trạng thái `OPEN`. |
| `GET /api/v1/me/system-reports` | Liệt kê báo cáo hệ thống của chính người gọi. |
| `GET /api/v1/me/system-reports/{reportId}` | Xem nội dung, trạng thái và kết quả của báo cáo do chính mình gửi. |
| `GET /api/v1/admin/system-reports` | Liệt kê báo cáo hệ thống. Có thể lọc `status=OPEN` hoặc `status=RESOLVED`. |
| `GET /api/v1/admin/system-reports/{reportId}` | Xem chi tiết báo cáo và tên người gửi. |
| `POST /api/v1/admin/system-reports/{reportId}/resolve` | Gửi `resolution` bắt buộc, tối đa 2.000 ký tự. Trả 200 và hồ sơ ở trạng thái `RESOLVED`. |

Danh sách nhận `page` từ 0 và `size` từ 1 đến 100, mặc định `page=0&size=20`.
Kết quả gồm `items`, `page`, `totalPages` và `totalElements`, sắp theo `createdAt DESC, id DESC`.
Mỗi hồ sơ có `id`, `title`, `description`, `status`, `createdAt`, `resolution`, `resolvedAt` và `reporterName`.
`resolution` và `resolvedAt` là `null` khi hồ sơ còn chờ xử lý. `reporterName` chỉ có giá trị trong API Admin khi còn tra được tên.

Báo cáo mới tạo thông báo chuông cho Admin với link đến hồ sơ. Khi xử lý, người gửi nhận thông báo chuông dẫn đến kết quả.
Nếu gửi kết quả lần nữa, API trả 409 `SYSTEM_REPORT_ALREADY_RESOLVED`. Hồ sơ không tồn tại, sai loại hoặc thuộc người gửi khác trả 404 `SYSTEM_REPORT_NOT_FOUND` ở các đường dẫn trên.

## Admin đọc khiếu nại (#118)

### GET /api/v1/admin/reports

Yêu cầu Bearer JWT có `ROLE_ADMIN`. Query: `page` mặc định `0`, tối thiểu `0`;
`size` mặc định `20`, trong khoảng `1–100`; `status` và `targetType` không bắt buộc,
nhận đúng enum bên dưới. Hai bộ lọc kết hợp bằng AND. Thứ tự cố định:
`createdAt DESC, id DESC`. Không trả bản ghi đã xoá mềm.

Ví dụ: `GET /api/v1/admin/reports?page=0&size=20&status=OPEN&targetType=REQUEST`.

```json
{
  "items": [{
    "id": 71, "reporterId": 10, "targetType": "REQUEST",
    "itemId": 105, "targetUserId": 42, "requestId": 88,
    "reason": "NOT_AS_DESCRIBED", "description": "Đồ khác mô tả",
    "stage": "BEFORE", "status": "OPEN", "createdAt": "2026-10-20T03:00:00Z",
    "reporterName": "Người gửi", "targetName": "Áo khoác gió nam"
  }],
  "page": 0, "size": 20, "totalElements": 1, "totalPages": 1
}
```

Trang rỗng trả `items: []`; không có bản ghi thì `totalPages: 0`.

`reporterName` là họ tên người gửi. `targetName` là tên đối tượng bị báo cáo để giao diện không hiện id: với hồ sơ `USER` là họ tên người bị báo cáo, với hồ sơ `ITEM` là tiêu đề bài đăng, với hồ sơ `REQUEST` là tiêu đề bài đăng của giao dịch. Cả hai là `null` khi không tra được (tài khoản hoặc bài đã bị xoá, giao dịch không còn). Hai trường này chỉ có trong API của Admin, còn `POST /reports` để `null`.

### GET /api/v1/admin/reports/{reportId}

Yêu cầu Admin; `reportId` là số nguyên dương. Response:

```json
{
  "report": {
    "id": 71, "reporterId": 10, "targetType": "REQUEST",
    "itemId": 105, "targetUserId": 42, "requestId": 88,
    "reason": "NOT_AS_DESCRIBED", "description": "Đồ khác mô tả",
    "stage": "BEFORE", "status": "OPEN", "createdAt": "2026-10-20T03:00:00Z",
    "reporterName": "Người gửi", "targetName": "Áo khoác gió nam"
  },
  "reporter": {"id": 10, "fullName": "Người gửi"},
  "reportedUser": {"id": 42, "fullName": "Người bị báo cáo"},
  "relatedItemId": 105,
  "response": "Nội dung giải trình", "respondedAt": "2026-10-20T04:00:00Z",
  "responseDueAt": "2026-10-23T03:00:00Z",
  "evidence": [{"id": 12, "url": "/api/v1/admin/reports/71/evidence/12", "available": true}],
  "responseEvidence": [{"id": 15, "url": null, "available": false}],
  "resolvedBy": null, "resolution": null, "starsDeducted": 0, "resolvedAt": null,
  "relatedItemTitle": "Áo khoác gió nam", "resolvedByName": null, "responseWindowOpen": false
}
```

`relatedItemTitle` là tiêu đề bài đăng liên quan (`null` khi không có hoặc bài đã bị xoá). `resolvedByName` là họ tên Admin đã kết luận (`null` khi chưa kết luận). `responseWindowOpen` là `true` khi hồ sơ đang `AWAITING_RESPONSE` và chưa quá `responseDueAt` (tính theo giờ server): Admin chưa được kết luận (D-15, BC-10), FE khoá nút Kết luận và hiện hạn giải trình.

Không trả email, số điện thoại hoặc storage key. Tên có thể `null` nếu người dùng không
còn khả dụng; `reportedUser` có thể `null` nếu không xác định được bên bị báo cáo.
Hồ sơ vẫn đọc được khi đối tượng liên quan đã mất. `relatedItemId` lấy thêm từ giao dịch
nếu hồ sơ cũ chưa lưu ID bài. Trường giải trình/kết luận chưa có trả `null`.

Migration `V202610181400__report_dispute_fields_and_configs.sql` trên develop đã có ba cột
`evidence`, `response_evidence`, `response_due_at`. Migration tương thích của #118
`V202610200300__report_evidence_and_response_deadline.sql` dùng `IF NOT EXISTS`, không tạo trùng cột.
Hai cột bằng chứng lưu
JSON array media ID dạng text (ví dụ `[12, 15]`); API luôn trả danh sách object đã chuẩn hoá.
Hồ sơ cũ không có dữ liệu trả mảng rỗng và hạn `null`, không suy đoán thời hạn lịch sử.
Media bị xoá/ẩn hoặc không còn gắn trả `available: false, url: null`. Tệp mất trong storage
có thể chỉ phát hiện khi đọc ảnh; FE hiển thị fallback riêng, vẫn giữ hồ sơ.

### GET /api/v1/admin/reports/{reportId}/evidence/{mediaId}

Chỉ Admin và chỉ media ID gắn trong một trong hai danh sách bằng chứng của đúng hồ sơ.
Trả bytes ảnh với `Content-Type` media gốc và `Cache-Control: no-store`.
FE tải qua HTTP client có Bearer JWT rồi dùng blob URL cho ảnh; không gắn URL riêng tư
thẳng vào `img` vì trình duyệt không tự thêm Authorization. Thu hồi blob URL khi đóng hồ sơ.
Không đổi quyền đọc endpoint public: bằng chứng đã gắn có visibility `PRIVATE`.

Mã lỗi các API đọc:

| HTTP | Code | Trường hợp |
| --- | --- | --- |
| 400 | `VALIDATION_FAILED` | Sai enum/kiểu query, page âm, size ngoài 1–100 hoặc ID không dương |
| 401 | `UNAUTHORIZED` | Chưa đăng nhập/phiên hết hạn |
| 403 | `FORBIDDEN` | Không có quyền Admin |
| 404 | `REPORT_NOT_FOUND` | Hồ sơ không tồn tại hoặc đã xoá mềm |
| 404 | `MEDIA_NOT_FOUND` | Media không thuộc hồ sơ, bị xoá/ẩn hoặc không còn gắn |
| 404 | `MEDIA_FILE_MISSING` | Bản ghi còn nhưng tệp không còn trong storage |
| 500 | `MEDIA_STORAGE_ERROR` | Lỗi đọc storage |

### Ghi bằng chứng và giải trình để tạo hồ sơ thật

`POST /api/v1/reports` nhận thêm `evidenceMediaIds?: number[]` (ID nguyên dương,
không null/trùng, bỏ qua hoặc mảng rỗng được phép). Upload ảnh bằng API media hiện có
trước khi tạo báo cáo. Chỉ media `UPLOADED`, còn hoạt động và thuộc người gửi mới được gắn;
sau khi gắn chuyển `ATTACHED`, `PRIVATE`. Lỗi media rollback cả việc tạo báo cáo.

Khi báo cáo `REQUEST`, cả `POST /reports` và `POST /requests/{requestId}/disputes` dùng
cùng luồng kiểm tra giao dịch `COMPLETED`, người tham gia, cửa sổ khiếu nại và chống gửi lặp.
Hệ thống lưu người bị báo cáo, ID bài và `responseDueAt`, chuyển `AWAITING_RESPONSE`.
Hạn khiếu nại và hạn giải trình tính theo **giờ** (U08): `ConfigKey.COMPLAINT_WINDOW_HOURS` (`complaint_window_hours` = 24)
và `ConfigKey.RESPONSE_WINDOW_HOURS` (`response_window_hours` = 48). Hai số cố định: không hiện ở trang Cấu hình,
`PUT /admin/configs` trả `400 SETTING_CONFIG_NOT_EDITABLE`, chỉ đổi bằng migration. Khoá cũ tính theo ngày và khoá viết hoa
`DISPUTE_*_DAYS` đã bị xoá mềm (V202610291000).
Thông báo `DISPUTE_OPENED` gửi bên bị khiếu nại ghi rõ giờ hết hạn: `... Bạn có 48 giờ, đến HH:mm dd/MM, để giải trình.`
(giờ Việt Nam), hạn tính từ lúc tạo báo cáo và gửi thông báo.
Thông báo `DISPUTE_OPENED` và `ITEM_AUTO_HIDDEN` gọi bằng tên bài (vd `Giao dịch “Nồi cơm điện” bị khiếu nại`), không dùng `#id`.
Ghi chú mặc định khi Admin kết luận mà không nhập ghi chú: `Bác bỏ báo cáo về “<tên bài>”`,
`Chấp thuận báo cáo về “<tên bài>”, xử phạt trừ 1 sao uy tín` (báo cáo người dùng không có bài thì bỏ phần “về …”).
Cả hai luồng dùng Clock được inject. Báo cáo `ITEM` lưu thêm ID chủ bài để giữ danh tính đối tượng.

`POST /api/v1/reports/{reportId}/response` yêu cầu Bearer JWT của bên bị báo cáo:

```json
{"response": "Nội dung giải trình", "evidenceMediaIds": [15]}
```

`response` bắt buộc, không toàn khoảng trắng, tối đa 2000 ký tự (khoảng 300–400 chữ, đủ để kể lại sự việc, mốc thời gian và giải thích ảnh bằng chứng, nhưng vẫn đủ ngắn để Admin đọc nhanh); `evidenceMediaIds`
giống quy tắc bên gửi. Thành công `204 No Content`, lưu nội dung đã trim, ảnh và
`respondedAt`, chuyển hồ sơ về `OPEN`. Khoá dòng cùng cơ chế kết luận, không nhận
giải trình lần hai, sau hạn, hoặc khi hồ sơ không còn `AWAITING_RESPONSE`.
Endpoint `POST /disputes/{disputeId}/response` hiện có vẫn nhận `{note, evidenceMediaIds}`,
trả `200` và giữ các mã lỗi `DISPUTE_*` riêng. Cả hai endpoint đều gắn bằng chứng riêng tư
qua cùng gateway và chuyển `AWAITING_RESPONSE` về `OPEN` sau khi giải trình, đúng mục 3.9 (Sơ đồ trạng thái) của SRS Final Report 09/11.

### Report tự mở khi giao nhận không thành công

Không có endpoint mới. Khi một bên gọi `POST /api/v1/requests/{id}/handover-failed` lúc bên kia **đã** bấm hoàn tất,
module request chuyển Request sang `DISPUTED` rồi phát event `HandoverIssueReportedEvent`. Listener trong module report
(`@EventListener`, chạy **cùng transaction** với bước chuyển `DISPUTED`, lỗi thì cả hai rollback) gọi
`ReportService.openHandoverIssueReport(reporterId, requestId, note, evidenceMediaIds)`. Khi bên kia chưa bấm hoàn tất thì
giao dịch bị huỷ, không mở report nào. Endpoint cũ `POST /requests/{id}/handover-issue` đã bị xoá (21/11/2026).

- Tạo đúng 1 report: `targetType = REQUEST`, `reason = NO_SHOW`, `stage = AFTER`, `status = AWAITING_RESPONSE`,
  `description` là lý do người báo nhập, `evidence` lấy từ `evidenceMediaIds` qua `ReportEvidenceService.attach`,
  `targetUserId` là bên còn lại, `responseDueAt` theo `response_window_hours` (48 giờ). Không thêm bảng hay cột.
- Chống trùng: người báo đã có report `REQUEST` cho giao dịch này thì bỏ qua, không lỗi.
- Gửi thông báo `DISPUTE_OPENED` cho bên còn lại, dẫn tới `/me/disputes/{reportId}` để giải trình.
- Chủ bài, người nhận và Admin xử lý như khiếu nại thường (`POST /disputes/{disputeId}/response`, `.../conclude`).

### Sự cố do hết khung gửi của Trao đổi qua giao hàng

Khi hết khung gửi và chỉ một bên xác nhận, hệ thống huỷ giao dịch và mở một hồ sơ `REQUEST` với lý do `NO_SHOW` trong cùng transaction. Hồ sơ liên kết món và tài khoản của bên chưa xác nhận, có 48 giờ để giải trình qua API hiện có. Chi tiết hồ sơ của quản trị viên có `exchangeShippingTimeout: true` để nhận biết hồ sơ do hệ thống tự tạo.

Kết luận giữ nguyên trạng thái `CANCELLED` của giao dịch. Bác khiếu nại thì đặt lịch mở lại bài của người bị báo sau 24 giờ và không trừ sao. Chấp nhận thì bài tiếp tục ẩn, áp dụng mức phạt uy tín hiện có. Nhánh này không cần `itemOutcomes` và bỏ qua cờ `deliberateFalseReport`. Bài của bên đã gửi chỉ mở lại sau khi chủ món xác nhận đã nhận lại và bài đủ điều kiện hiển thị.

### Báo cáo vi phạm tự mở khi một bên bấm "Từ chối giao nhận" (GN-07, BC-09)

Từ 21/11/2026 từ chối nhận là **báo cáo vi phạm, không phải khiếu nại**. Khiếu nại (`targetType = REQUEST`) chỉ có sau
khi giao dịch `COMPLETED` (24 giờ, bên kia giải trình 48 giờ) và cho sự cố giao nhận. Không có endpoint mới.

Khi một bên gọi `POST /api/v1/requests/{id}/refuse-handover`, module request huỷ giao dịch ngay, tạm ẩn món bị từ chối,
mở lại món của người từ chối rồi phát `NotAsDescribedReportedEvent(requestId, reporterId, refusedItemId, reportedUserId,
reason, evidenceMediaIds)`. Listener trong module report (`@EventListener`, chạy **cùng transaction**) gọi
`ReportService.openRefusalReport(...)`:

- Tạo đúng 1 **báo cáo bài**: `targetType = ITEM`, `itemId` = món bị từ chối, `targetUserId` = chủ món đó,
  `requestId` = giao dịch, `reason = NOT_AS_DESCRIBED`, `stage = AFTER`, `status = OPEN`, `responseDueAt = null`,
  `description` là mô tả bên từ chối nhập, `evidence` lấy từ `evidenceMediaIds`. Không thêm bảng hay cột.
- Chống trùng: người báo đã có báo cáo `ITEM` gắn giao dịch này thì bỏ qua, không lỗi.
- Không gửi thông báo ở module report: module request đã báo cả hai bên. Không ghi tin hệ thống "đang có khiếu nại" vào chat.
- Không tính vào ngưỡng tự ẩn `report_hide_threshold` (món đã được ẩn trực tiếp). `keepsItemHidden(itemId)` trả `true`
  khi món còn báo cáo từ chối nhận đang chờ, để mở khoá tài khoản không làm món hiện lại trước khi Admin kết luận.
- **Giải trình không bắt buộc, không có hạn, không chặn Admin kết luận.** Bên bị báo cáo gửi qua
  `POST /api/v1/disputes/{id}/response` (trang Tiến trình, khung chat) hoặc `POST /api/v1/reports/{id}/response` (trang
  `/me/reports/{id}`), được một lần, tới khi Admin kết luận. Báo cáo này có trong danh sách `GET /api/v1/reports/against-me`
  và trong danh sách báo cáo đã gửi của người từ chối (mục Hoạt động, nhóm báo cáo).
- Admin kết luận như báo cáo bài thường (mục 4), giao dịch **không đổi** (vẫn `CANCELLED`, không cộng điểm tích luỹ):
  - `UPHOLD`: trừ 1 sao uy tín của chủ món bị từ chối, món giữ ẩn.
  - `DISMISS` mở lại món theo BC-04. Người báo giữ nguyên sao trừ khi Admin xác nhận báo cáo sai có chủ ý qua `deliberateFalseReport`. Khi đó hệ thống trừ 1 sao và ghi `starsDeducted = 1`.
- `RequestService` đọc báo cáo này qua `findRefusalReportsForRequests(requestIds, viewerId)` để trả `refusalReport` trong
  `RequestResponse` (xem `request.md`), tách khỏi `disputes`.

Lỗi ghi bổ sung: `400 VALIDATION_FAILED`; `403 REPORT_NOT_PARTICIPANT` (giải trình qua `/reports`)
hoặc `DISPUTE_NOT_A_PARTY` (tạo báo cáo `REQUEST`);
`409 REPORT_RESPONSE_NOT_ALLOWED`/`DISPUTE_REQUEST_NOT_COMPLETED`;
`422 DISPUTE_WINDOW_EXPIRED`; `404 REPORT_NOT_FOUND`/`REPORT_TARGET_NOT_FOUND`;
media: `403 MEDIA_NOT_OWNER`, `404 MEDIA_NOT_FOUND`,
`409 MEDIA_NOT_UPLOADED`, `422 MEDIA_INVALID_FILE` (ID trùng).

Admin vẫn dùng `POST .../conclude` với `{decision: "UPHOLD" | "DISMISS", note}`;
ghi chú không bắt buộc, tối đa 500 ký tự. Chỉ kết luận được khi bên bị báo cáo đã giải trình hoặc đã hết hạn
giải trình (D-15, BC-10, xem mục 4); khi `responseWindowOpen = true` FE khoá nút và hiện `Hạn giải trình: hh:mm dd/MM`.
FE xác nhận trước khi gửi, khoá nút khi gửi, tải lại list theo bộ lọc hiện tại và chi tiết
sau thành công; nếu `409 REPORT_ALREADY_CONCLUDED`, báo hồ sơ đã được xử lý và tải lại; nếu
`409 REPORT_RESPONSE_WINDOW_OPEN`, báo còn hạn giải trình và tải lại.
Các request đọc bị huỷ/bỏ qua khi chuyển hồ sơ hoặc bộ lọc.

---

## 1. POST /api/v1/reports

Báo cáo một bài đăng hoặc một người dùng vi phạm quy tắc cộng đồng.

- **Xác thực:** Bắt buộc Bearer Token (JWT). ID người báo cáo được trích xuất từ phiên đăng nhập hiện tại (`@CurrentUserId`).
- **Quy tắc nghiệp vụ:**
  - Không thể tự báo cáo chính mình hoặc bài đăng của chính mình (`400 REPORT_CANNOT_REPORT_SELF`).
  - Mỗi người dùng chỉ được báo cáo một bài đăng tối đa 1 lần (`409 REPORT_ALREADY_REPORTED`).
  - Cùng một chủ bài B: Người dùng A báo cáo tối đa `report_max_items_per_owner` bài (mặc định 3) của B trong `report_window_days` ngày (mặc định 30); vượt quá sẽ bị chặn với mã lỗi `409 REPORT_OWNER_LIMIT_REACHED` và thông báo `"Bạn đã báo cáo {N} bài của người này trong {M} ngày qua. Vui lòng thử lại sau."` (BC-01).
  - Báo cáo người dùng B: Cho phép báo cáo lại sau `report_window_days` ngày (mặc định 30 ngày) thay vì chặn vĩnh viễn (nếu đã báo cáo trong vòng 30 ngày gần nhất thì báo `409 REPORT_ALREADY_REPORTED`) (BC-01).
  - Đối tượng báo cáo phải tồn tại trong hệ thống (`404 REPORT_TARGET_NOT_FOUND`).
  - Cơ chế tự động bảo vệ (BC-02, Issue #151): Khi một bài đăng có đủ `report_hide_threshold` báo cáo (mặc định **3**, Admin sửa được qua cấu hình) **đang chờ xử lý**, hệ thống tự ẩn bài (`itemService.hide(itemId)`).
    - Chỉ đếm báo cáo `targetType = ITEM` ở trạng thái `OPEN` hoặc `AWAITING_RESPONSE`; báo cáo đã `DISMISSED` hoặc `RESOLVED` không tính.
    - Ẩn bài nghĩa là `is_active = false`, **giữ nguyên `status`**. Hàng chờ xử lý là trang khiếu nại của Admin (`GET /api/v1/admin/reports`), nơi các báo cáo `OPEN` đã nằm sẵn.
    - Đúng lúc bài vừa chạm ngưỡng, mọi Admin nhận một thông báo `type = ITEM_AUTO_HIDDEN`, `link = /admin/complaints`. Chủ bài cũng nhận một thông báo `type = ITEM_AUTO_HIDDEN`, nội dung `Bài «{tên bài}» đang tạm ẩn do có nhiều báo cáo. Admin sẽ xem xét và báo kết quả.`, `link = /activities` (U04). Báo cáo sau đó vào bài đã ẩn không gửi lại thông báo.

- **Request Body:**

```json
{
  "targetType": "ITEM",
  "itemId": 105,
  "reason": "PROHIBITED_ITEM",
  "description": "Sản phẩm có dấu hiệu là hàng cấm lưu hành theo quy định pháp luật."
}
```

*Hoặc báo cáo người dùng:*

```json
{
  "targetType": "USER",
  "targetUserId": 23,
  "reason": "HARASSMENT",
  "description": "Người dùng liên tục nhắn tin xúc phạm sau khi hẹn nhận đồ."
}
```

- **Thành công:** `201 Created`, trả về `ReportResponse`.

```json
{
  "id": 1,
  "reporterId": 42,
  "targetType": "ITEM",
  "itemId": 105,
  "targetUserId": null,
  "requestId": null,
  "reason": "PROHIBITED_ITEM",
  "description": "Sản phẩm có dấu hiệu là hàng cấm lưu hành theo quy định pháp luật.",
  "stage": "BEFORE",
  "status": "OPEN",
  "createdAt": "2026-10-18T10:00:00Z"
}
```

- **Mã lỗi:**
  - `400 BAD_REQUEST`:
    - `REPORT_TARGET_REQUIRED`: Chưa cung cấp đối tượng cần báo cáo.
    - `REPORT_CANNOT_REPORT_SELF`: Tự báo cáo chính mình hoặc bài của mình.
    - `VALIDATION_FAILED`: `targetType` hoặc `reason` không hợp lệ; `description` vượt quá 1000 ký tự.
  - `401 UNAUTHORIZED`: Chưa đăng nhập.
  - `404 NOT_FOUND`:
    - `REPORT_TARGET_NOT_FOUND`: Bài đăng hoặc người dùng không tồn tại.
  - `409 CONFLICT`:
    - `REPORT_ALREADY_REPORTED`: Đã báo cáo đối tượng này trước đó.

---

## 2. POST /api/v1/requests/{requestId}/disputes

Một trong hai bên tham gia giao dịch (người cho hoặc người nhận) gửi khiếu nại sau khi giao dịch đã hoàn tất (BC-07, Issue #112).

- **Xác thực:** Bắt buộc Bearer Token (JWT). ID người khiếu nại được trích xuất từ phiên đăng nhập hiện tại (`@CurrentUserId`).
- **Quy tắc nghiệp vụ:**
  - Yêu cầu giao dịch phải tồn tại trong hệ thống (`404 REPORT_TARGET_NOT_FOUND`).
  - Người khiếu nại bắt buộc phải là một bên trong giao dịch (`donorId` hoặc `receiverId`); người ngoài không có quyền khiếu nại (`403 DISPUTE_NOT_A_PARTY`).
  - Giao dịch bắt buộc phải ở trạng thái đã hoàn thành `COMPLETED` (`409 DISPUTE_REQUEST_NOT_COMPLETED`).
  - Cửa sổ khiếu nại: Khiếu nại phải được gửi trong vòng 24 giờ (1 ngày) kể từ thời điểm giao dịch hoàn thành (`completedAt`). Quá 24 giờ sẽ bị từ chối (`422 DISPUTE_WINDOW_EXPIRED`). Số giờ lấy từ `complaint_window_hours` (24, cố định).
  - Mỗi người chỉ được khiếu nại giao dịch này một lần (`409 REPORT_ALREADY_REPORTED`).
  - Người khiếu nại có thể đính kèm danh sách ID media làm bằng chứng. Các media file phải tồn tại và thuộc quyền sở hữu của người gửi (`403 MEDIA_NOT_OWNER`, `404 MEDIA_NOT_FOUND`).
  - Sau khi mở khiếu nại thành công, hệ thống mở cửa sổ 48 giờ (2 ngày) cho bên bị khiếu nại gửi giải trình (`responseDueAt = now + 48 hours`), lấy từ `response_window_hours` (48, cố định). Trạng thái bản ghi là `AWAITING_RESPONSE`.
  - Hệ thống gửi thông báo trong ứng dụng cho bên bị khiếu nại (`notificationService.notify`).

- **Request Body:**

```json
{
  "reason": "NOT_AS_DESCRIBED",
  "note": "Áo bị rách ở phần nách áo, không giống như ảnh mô tả",
  "evidenceMediaIds": [12, 15]
}
```

- **Thành công:** `201 Created`, trả về `DisputeResponse`.

```json
{
  "id": 1,
  "responseDueAt": "2026-10-21T13:30:00Z"
}
```

- **Mã lỗi:**
  - `400 BAD_REQUEST`:
    - `VALIDATION_FAILED`: `reason` trống hoặc không hợp lệ; `note` vượt quá 500 ký tự.
    - `MEDIA_INVALID_FILE`: ID media không hợp lệ hoặc bị trùng.
  - `401 UNAUTHORIZED`: Chưa đăng nhập.
  - `403 FORBIDDEN`:
    - `DISPUTE_NOT_A_PARTY`: Người dùng không phải là người cho hoặc người nhận của giao dịch này.
    - `MEDIA_NOT_OWNER`: Media đính kèm không thuộc quyền sở hữu của người gửi.
  - `404 NOT_FOUND`:
    - `REPORT_TARGET_NOT_FOUND`: Không tìm thấy giao dịch.
    - `MEDIA_NOT_FOUND`: Media file không tồn tại.
  - `409 CONFLICT`:
    - `DISPUTE_REQUEST_NOT_COMPLETED`: Giao dịch chưa chuyển sang trạng thái COMPLETED.
    - `REPORT_ALREADY_REPORTED`: Người dùng đã khiếu nại giao dịch này trước đó.
  - `422 UNPROCESSABLE_ENTITY`:
    - `DISPUTE_WINDOW_EXPIRED`: Đã quá 24 giờ kể từ lúc giao dịch hoàn tất.

---

### Khiếu nại theo vai và dòng tin hệ thống trong chat (D-04, 21/11/2026)

- `ReportService.findDisputesForRequest(requestId, viewerId)` và `findDisputesForRequests(requestIds, viewerId)` trả
  `RequestDisputeSummary` cho module request gắn vào `RequestResponse.disputes` (xem `request.md`). `canRespond` dùng đúng
  điều kiện của `POST /disputes/{disputeId}/response`: là bên bị khiếu nại, chưa giải trình, chưa kết luận, còn hạn.
- Mỗi lần mở khiếu nại giao dịch (khiếu nại sau hoàn tất, giao nhận không thành công khi bên kia đã bấm hoàn tất; báo cáo từ chối nhận không phát) report phát
  `DisputeOpenedEvent(requestId, responseHours)`. Module chat nghe sau khi commit và thêm một tin `SYSTEM`: "Giao dịch
  đang có khiếu nại. Bên bị khiếu nại có 48 giờ để giải trình, sau đó Admin kết luận." Lỗi ghi tin không làm hỏng khiếu nại.
- Giải trình không phụ thuộc trạng thái giao dịch: `DISPUTED` hay `COMPLETED` đều giải trình được (D2). Luật 48 giờ,
  một lần, tối đa 2000 ký tự giữ nguyên.

## 3. POST /api/v1/disputes/{disputeId}/response

Bên bị khiếu nại gửi văn bản giải trình kèm bằng chứng đối chất (BC-08, Issue #112).

- **Xác thực:** Bắt buộc Bearer Token (JWT). ID người giải trình được trích xuất từ phiên đăng nhập hiện tại (`@CurrentUserId`).
- **Quy tắc nghiệp vụ:**
  - Bản ghi khiếu nại phải tồn tại trong hệ thống (`404 DISPUTE_NOT_FOUND`).
  - Chỉ bên bị khiếu nại (`respondent`) mới có quyền gửi giải trình (`403 DISPUTE_NOT_RESPONDENT`).
  - Khiếu nại chưa bị đóng hoặc đã được Admin kết luận (`409 DISPUTE_ALREADY_CONCLUDED`).
  - Bên bị khiếu nại chỉ được gửi giải trình đúng 1 lần (`409 DISPUTE_ALREADY_RESPONDED`).
  - Giải trình phải được gửi trong vòng 48 giờ (2 ngày) kể từ lúc khiếu nại được mở (`now <= responseDueAt`). Quá 48 giờ sẽ bị từ chối (`422 DISPUTE_RESPONSE_WINDOW_EXPIRED`).
  - Có thể đính kèm danh sách ID media làm bằng chứng. Các media file phải tồn tại và thuộc quyền sở hữu của người giải trình.
  - Nội dung giải trình tối đa 2000 ký tự (khoảng 300–400 chữ, đủ để kể lại sự việc, mốc thời gian và giải thích ảnh bằng chứng, nhưng vẫn đủ ngắn để Admin đọc nhanh).

- **Request Body:**

```json
{
  "note": "Áo đã được kiểm tra cẩn thận trước khi giao, không có bất kỳ vết rách nào.",
  "evidenceMediaIds": [18]
}
```

- **Thành công:** `200 OK` (không có body trả về).

- **Mã lỗi:**
  - `400 BAD_REQUEST`:
    - `VALIDATION_FAILED`: `note` trống hoặc vượt quá 2000 ký tự.
  - `401 UNAUTHORIZED`: Chưa đăng nhập.
  - `403 FORBIDDEN`:
    - `DISPUTE_NOT_RESPONDENT`: Người gọi không phải là bên bị khiếu nại.
    - `MEDIA_NOT_OWNER`: Media không thuộc quyền sở hữu của người gửi.
  - `404 NOT_FOUND`:
    - `DISPUTE_NOT_FOUND`: Không tìm thấy bản ghi khiếu nại.
  - `409 CONFLICT`:
    - `DISPUTE_ALREADY_CONCLUDED`: Khiếu nại này đã được Admin kết luận, không thể giải trình thêm.
    - `DISPUTE_ALREADY_RESPONDED`: Bạn đã gửi giải trình cho khiếu nại này rồi.
  - `422 UNPROCESSABLE_ENTITY`:
    - `DISPUTE_RESPONSE_WINDOW_EXPIRED`: Đã quá thời hạn 3 ngày để gửi giải trình.

---

## 4. POST /api/v1/admin/reports/{reportId}/conclude

Admin đưa ra kết luận xử lý đối với báo cáo hoặc khiếu nại vi phạm (BC-11, BC-12, BC-06, UT-02, Issue #113).

- **Xác thực:** Bắt buộc Bearer Token (JWT) có quyền `ROLE_ADMIN`. ID của Admin được trích xuất từ phiên đăng nhập (`@CurrentUserId`).
- **Quy tắc nghiệp vụ:**
  - Báo cáo phải tồn tại trong hệ thống (`404 REPORT_NOT_FOUND`).
  - Báo cáo chưa được kết luận trước đó; nếu đã ở trạng thái `RESOLVED` hoặc `DISMISSED` thì từ chối xử lý (`409 REPORT_ALREADY_CONCLUDED`).
  - **Chỉ kết luận khi đã giải trình hoặc hết hạn (D-15, BC-10):** hồ sơ đang `AWAITING_RESPONSE` và `now <= responseDueAt` thì từ chối (`409 REPORT_RESPONSE_WINDOW_OPEN`, `details.responseDueAt` là hạn giải trình dạng ISO-8601). Bên bị báo cáo giải trình xong thì hồ sơ về `OPEN` và kết luận được ngay; quá hạn mà chưa giải trình thì cũng kết luận được.
  - **Giao dịch đang `DISPUTED`** (khiếu nại `REQUEST` sự cố giao nhận mở từ `POST /requests/{id}/handover-failed`): kết luận xong thì giao dịch được đưa ra khỏi `DISPUTED`. `UPHOLD` -> giao dịch `CANCELLED` (`cancelReason` có tiền tố `[Hệ thống]`), nhả cả hai món về `APPROVED`. `DISMISS` -> xử lý theo kết quả xác minh giao nhận ở mục kết luận từng món. Cả hai bên nhận thông báo kết quả. Báo cáo từ chối nhận là báo cáo bài, giao dịch đã `CANCELLED` từ trước nên không đi qua đây. Khiếu nại mở sau khi giao dịch đã `COMPLETED` (`POST /requests/{requestId}/disputes`) không đổi trạng thái giao dịch, chỉ áp dụng trừ sao như trước.
  - **Khi kết luận DISMISS (Bác bỏ / Không có cơ sở):**
    - Trạng thái báo cáo chuyển thành `DISMISSED`.
    - Không trừ sao uy tín, không ẩn bài đăng.
    - Ghi nhận nhật ký hành động Admin (`activity_logs` loại `REPORT_DISMISSED`).
    - **Báo cáo bài (D-07, BC-04):** bài đang tạm ẩn được mở lại (`is_active = true`) khi đủ cả bốn điều kiện: không còn báo cáo nào khác của bài đang `OPEN`/`AWAITING_RESPONSE`, bài chưa từng có báo cáo `RESOLVED`, chủ bài không bị khoá hay cấm, chủ bài còn sao (`trust_stars > 0`). Chủ bài nhận thông báo `ITEM_REOPENED` (link `/activities`). Bài đã xoá hoặc đang hiển thị thì bỏ qua.
  - **Khi kết luận UPHOLD (Chấp thuận / Khiếu nại có cơ sở):**
    - Trạng thái báo cáo chuyển thành `RESOLVED`.
    - Xác định người vi phạm (`violatorId`):
      - Đối tượng là `ITEM`: Chủ bài đăng (`donorId`).
      - Đối tượng là `USER`: Người dùng bị báo cáo (`targetUserId`).
      - Đối tượng là `REQUEST`: Bên bị khiếu nại trong giao dịch.
    - Trừ 1 sao uy tín của người vi phạm qua `ReputationService.deductStar(violatorId, 1, note)` (UT-02).
    - Nếu lý do vi phạm thuộc nhóm nghiêm trọng cấu hình qua `report_serious_reasons` (`ConfigKey.REPORT_SERIOUS_REASONS`, Admin sửa ở trang Cấu hình; mặc định `PROHIBITED_ITEM`, `COUNTERFEIT`; khoá chữ hoa trùng đã xoá mềm ở L13):
      - Hệ thống tự động ẩn toàn bộ các bài đăng đang hoạt động khác của người vi phạm để rà soát (`itemService.hideAllOfUser(violatorId)`, BC-06).
    - Nếu đối tượng báo cáo là bài đăng cụ thể (`ITEM`), tự động ẩn bài đăng đó (`itemService.hide(itemId)`). Bài chỉ hiện lại khi chủ bài sửa (`PUT /items/{id}`) và Admin duyệt lại, xem `item.md` mục `PUT /api/v1/items/{id}` (22/11/2026).
    - **Báo cáo bài (D-07, BC-05):** các báo cáo khác của cùng bài đang `OPEN`/`AWAITING_RESPONSE` đóng theo: `RESOLVED`, `starsDeducted = 0`, `resolution = "Đóng theo kết luận báo cáo #<id>"`. Chủ bài chỉ bị trừ 1 sao cho lần chấp thuận này.
    - Ghi nhận nhật ký hành động Admin (`activity_logs` loại `REPORT_UPHELD`; có `closedReportIds` khi đóng theo báo cáo khác).
  - Cập nhật thông tin Admin kết luận (`resolved_by`), ghi chú kết luận (`resolution`) và thời điểm kết luận (`resolved_at`).

- **Request Body:**

```json
{
  "decision": "UPHOLD",
  "note": "Xác minh sản phẩm là hàng cấm lưu hành theo quy chế cộng đồng, áp dụng chế tài trừ 1 sao và rà soát các bài đăng khác."
}
```

*Hoặc bác bỏ:*

```json
{
  "decision": "DISMISS",
  "note": "Bằng chứng người báo cáo cung cấp không đủ cơ sở xác định vi phạm."
}
```

- **Thành công:** `200 OK`, trả về `ReportConclusionResponse`.

```json
{
  "id": 1,
  "targetType": "ITEM",
  "itemId": 105,
  "targetUserId": null,
  "requestId": null,
  "reason": "PROHIBITED_ITEM",
  "status": "RESOLVED",
  "resolvedBy": 2,
  "resolution": "Xác minh sản phẩm là hàng cấm lưu hành theo quy chế cộng đồng, áp dụng chế tài trừ 1 sao và rà soát các bài đăng khác.",
  "starsDeducted": 1,
  "resolvedAt": "2026-10-18T13:00:00Z"
}
```

- **Mã lỗi:**
  - `400 BAD_REQUEST`:
    - `VALIDATION_FAILED`: `decision` bị thiếu hoặc không thuộc `UPHOLD`/`DISMISS`; `note` vượt quá 500 ký tự.
  - `401 UNAUTHORIZED`: Chưa đăng nhập.
  - `403 FORBIDDEN`: Người dùng không có vai trò `ROLE_ADMIN`.
  - `404 NOT_FOUND`:
    - `REPORT_NOT_FOUND`: Báo cáo vi phạm với `reportId` tương ứng không tồn tại.
  - `409 CONFLICT`:
    - `REPORT_ALREADY_CONCLUDED`: Báo cáo vi phạm đã được kết luận xử lý trước đó.
    - `REPORT_RESPONSE_WINDOW_OPEN`: Bên bị báo cáo vẫn đang trong hạn giải trình, chưa thể kết luận; `details.responseDueAt` là hạn.

---

## 5. POST /api/v1/admin/reports/{reportId}/request-response

Admin yêu cầu bên bị báo cáo giải trình (D-07, BC-03).

- **Xác thực:** Bearer Token có quyền `ROLE_ADMIN`.
- **Request Body:** không có.
- **Quy tắc nghiệp vụ:**
  - Chỉ áp dụng cho báo cáo bài (`ITEM`) hoặc người dùng (`USER`) đang `OPEN` và chưa có giải trình. Khiếu nại giao dịch (`REQUEST`) đã tự `AWAITING_RESPONSE` lúc mở nên không dùng endpoint này.
  - Chuyển sang `AWAITING_RESPONSE`, `responseDueAt = now + response_window_hours` (48 giờ).
  - **Báo cáo bài nhiều báo cáo:** mọi báo cáo `OPEN` chưa giải trình của cùng bài chuyển cùng lúc với **một hạn chung**. Nếu bài đã có báo cáo đang chờ giải trình còn hạn thì dùng lại hạn đó, không kéo dài. Chủ bài nhận **một** thông báo (nội dung có câu "Bạn chỉ cần giải trình một lần cho cả bài.").
  - Chủ bài giải trình một lần qua `POST /api/v1/reports/{reportId}/response` thì mọi báo cáo cùng bài đang chờ giải trình (còn hạn) nhận chung nội dung và ảnh giải trình, cùng trở về `OPEN`.
  - Chủ bài (báo cáo `ITEM`) hoặc người bị báo cáo (`USER`) nhận thông báo `REPORT_RESPONSE_REQUESTED`, nội dung có hạn dạng `Bạn có 48 giờ, đến 14:30 31/10, để giải trình.`, link `/me/reports/{reportId}` (trang gửi giải trình, gọi `POST /api/v1/reports/{reportId}/response`).
  - Ghi nhật ký `REPORT_RESPONSE_REQUESTED` (`data`: `reportId`, `reportIds` (các báo cáo vừa chuyển), `targetType`, `responseDueAt`, `itemId` nếu có).
  - Sau đó Admin chỉ kết luận được khi đã có giải trình hoặc đã hết hạn (D-15, mục 4).
- **Thành công:** `204 No Content`.
- **Mã lỗi:** `401`; `403`; `404 REPORT_NOT_FOUND`; `409 REPORT_ALREADY_CONCLUDED` (đã kết luận); `409 REPORT_RESPONSE_REQUEST_NOT_ALLOWED` (là khiếu nại giao dịch, không còn `OPEN` hoặc đã có giải trình).

FE (`/admin/complaints`): nút "Yêu cầu giải trình" hiện khi hồ sơ `OPEN`, không phải `REQUEST` và chưa có giải trình; gửi xong tải lại hồ sơ.

---

## 6. GET /api/v1/reports/mine

Member xem các báo cáo bài đăng, người dùng và khiếu nại giao dịch mình đã gửi (BC-01, BC-07).

- **Xác thực:** Bắt buộc Bearer Token (JWT).
- **Thành công:** `200 OK`, mảng `MyReportSummary`, mới nhất lên trước. Không phân trang.
- **Lỗi:** `401 UNAUTHORIZED`.

## 7. GET /api/v1/reports/against-me

Member xem các hồ sơ nhắm vào mình **đã có hạn giải trình**: báo cáo bài/người dùng mà Admin đã yêu cầu giải trình (mục 5) và mọi khiếu nại giao dịch. Báo cáo còn `OPEN` chưa có hạn không trả về, trừ báo cáo từ chối nhận (GN-07): báo cáo này không có hạn nhưng vẫn trả về và `responseWindowOpen = true` tới khi bên bị báo cáo giải trình hoặc Admin kết luận (21/11/2026).

- **Xác thực:** Bắt buộc Bearer Token (JWT).
- **Quy tắc:** bên bị phản ánh là `target_user_id` (chủ bài với báo cáo `ITEM`, đối tác với khiếu nại `REQUEST`).
- **Thành công:** `200 OK`, mảng `MyReportSummary`, mới nhất lên trước. Không phân trang.
- **Lỗi:** `401 UNAUTHORIZED`.

FE (`/activities?tab=complaints`): nút giải trình dẫn tới `/me/disputes/{id}` với `REQUEST`, `/me/reports/{id}` với loại khác; chỉ bật khi `responseWindowOpen`.

```json
[
  {
    "id": 81,
    "targetType": "REQUEST",
    "itemId": null,
    "requestId": 7,
    "reason": "NO_SHOW",
    "status": "AWAITING_RESPONSE",
    "targetName": "Giáo trình Toán rời rạc",
    "createdAt": "2026-11-06T03:00:00Z",
    "responseDueAt": "2026-11-09T03:00:00Z",
    "respondedAt": null,
    "responseWindowOpen": true,
    "resolution": null,
    "resolvedAt": null
  }
]
```

## 8. GET /api/v1/reports/{reportId}/respondent-view

Bên bị phản ánh xem chi tiết hồ sơ trên trang giải trình (`/me/reports/{id}`, `/me/disputes/{id}`).

- **Xác thực:** Bắt buộc Bearer Token (JWT).
- **Quyền:** người gọi là `target_user_id` của hồ sơ **và** hồ sơ đã có `responseDueAt`. Sai một trong hai thì trả `404 REPORT_NOT_FOUND` (không phân biệt, để người ngoài không dò được hồ sơ).
- **Thành công:** `200 OK`, `RespondentReportDetail`.
- **Lỗi:** `401`; `404 REPORT_NOT_FOUND`.

## 9. GET /api/v1/reports/{reportId}/evidence/{mediaId}

Bên bị phản ánh xem một ảnh của hồ sơ (ảnh của bên báo cáo hoặc ảnh giải trình của mình).

- **Quyền:** như mục 8. Ảnh không thuộc hồ sơ trả `404 MEDIA_NOT_FOUND`.
- **Thành công:** `200 OK`, nội dung ảnh, `Cache-Control: no-store`.

### RespondentReportDetail

Không có id hay tên người gửi báo cáo. `evidence[].url` và `responseEvidence[].url` trỏ tới mục 9 (`null` khi ảnh không còn).

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `id`, `targetType`, `itemId`, `requestId`, `reason`, `status`, `targetName`, `createdAt` | | Như `MyReportSummary` |
| `description` | string | Nội dung bên báo cáo viết |
| `responseDueAt` | string | Hạn giải trình |
| `responseWindowOpen` | boolean | Còn nhận giải trình |
| `evidence` | `Evidence[]` | Ảnh của bên báo cáo (`id`, `url`, `available`) |
| `response`, `respondedAt` | string? | Giải trình tôi đã gửi |
| `responseEvidence` | `Evidence[]` | Ảnh tôi gửi kèm giải trình |
| `resolution`, `resolvedAt` | string? | Kết luận của Admin |

### MyReportSummary

Không có `reporterId` và `description` để bên bị phản ánh không biết ai đã báo cáo.

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `id` | number | ID hồ sơ |
| `targetType` | string | `ITEM`, `USER`, `REQUEST` |
| `itemId` | number? | Bài bị báo cáo (chỉ `ITEM`) |
| `requestId` | number? | Giao dịch bị khiếu nại (chỉ `REQUEST`) |
| `reason` | string | Lý do (`ReportReason`) |
| `status` | string | `OPEN`, `AWAITING_RESPONSE`, `RESOLVED`, `DISMISSED` |
| `targetName` | string? | Tiêu đề bài (`ITEM`/`REQUEST`) hoặc họ tên người bị báo cáo (`USER`); null khi đã bị xoá |
| `createdAt` | string | Thời điểm gửi |
| `responseDueAt` | string? | Hạn giải trình |
| `respondedAt` | string? | Thời điểm đã giải trình |
| `responseWindowOpen` | boolean | Còn chờ giải trình, chưa giải trình và chưa tới hạn |
| `resolution` | string? | Ghi chú kết luận của Admin |
| `resolvedAt` | string? | Thời điểm kết luận |

---

## DTO & Enums

### ReportDecision
- `UPHOLD`: Chấp thuận khiếu nại (báo cáo có cơ sở, áp dụng chế tài).
- `DISMISS`: Bác bỏ khiếu nại (báo cáo không có cơ sở, đóng khiếu nại).

### TargetType
- `ITEM`: Báo cáo bài đăng cho tặng / trao đổi đồ.
- `USER`: Báo cáo tài khoản người dùng vi phạm.
- `REQUEST`: Báo cáo yêu cầu nhận đồ (khiếu nại tranh chấp giao dịch).

### ReportReason
- `NOT_AS_DESCRIBED`: Đồ không đúng mô tả.
- `NO_SHOW`: Không đến điểm hẹn nhận / trao đổi đồ.
- `COUNTERFEIT`: Hàng giả, hàng nhái.
- `PROHIBITED_ITEM`: Hàng thuộc danh mục cấm cho tặng.
- `HARASSMENT`: Quấy rối, đe dọa, xúc phạm.
- `OTHER`: Lý do khác.

### ReportStage
- `BEFORE`: Tranh chấp hoặc phát hiện vi phạm trước khi hoàn tất giao dịch.
- `AFTER`: Phát hiện vi phạm sau khi hoàn tất giao dịch (khiếu nại giao dịch đã COMPLETED).

### ReportStatus
- `OPEN`: Mới tạo, đang chờ xử lý.
- `AWAITING_RESPONSE`: Chờ bên bị khiếu nại gửi giải trình (cửa sổ 3 ngày).
- `RESOLVED`: Đã giải quyết xong (chấp thuận khiếu nại).
- `DISMISSED`: Bác bỏ báo cáo / khiếu nại.

## Bài bị báo cáo đang có giao dịch mở (F1)

- Chấp thuận báo cáo bài có lý do thuộc `report_serious_reasons` (mặc định hàng cấm, hàng giả) mà bài đang có giao dịch mở (từ `RESERVED` tới `DISPUTED`, bài là bài chính hoặc món mang đổi): giao dịch bị huỷ qua đường huỷ của Admin với lý do "Món đồ vi phạm quy định nên giao dịch bị huỷ", không cộng điểm cho ai, hai bên nhận thông báo `TRANSACTION_CANCELLED`, món đổi của bên kia được nhả như huỷ thường.
- Lý do khác, hoặc bài tự ẩn do đủ `report_hide_threshold` báo cáo: giao dịch tiếp tục, hai bên nhận thông báo `TRANSACTION_ITEM_UNDER_REVIEW` ("Bài đang bị xem xét vi phạm", với tự ẩn chỉ gửi một lần lúc chạm ngưỡng). `GET /requests/{id}` trả `flags` chứa `ITEM_UNDER_REVIEW` khi bài của giao dịch đang bị ẩn để trang Tiến trình giao dịch hiện cảnh báo.
- `GET /admin/reports/{id}` thêm `openTransactionPartnerName` (tên bên còn lại của giao dịch đang mở, null nếu không có) và `seriousReason` để hộp kết luận báo trước hệ quả.

## Báo cáo của tài khoản mới không tính vào ngưỡng tự ẩn (F2)

Chỉ báo cáo của người đủ tin cậy mới được tính vào `report_hide_threshold`. Đủ tin cậy khi tuổi tài khoản từ `report_trusted_min_account_days` ngày (mặc định 7) hoặc đã có ít nhất `report_trusted_min_completed` giao dịch hoàn tất (mặc định 1). Báo cáo của tài khoản mới vẫn được lưu và vào hàng chờ Admin như thường. `ReportResponse.newReporterAccount` (chỉ có trong API của Admin) là `true` khi người gửi chưa đủ tin cậy, màn Admin hiện nhãn "Tài khoản mới".

## Khiếu nại thắng sau khi giao dịch hoàn tất thì thu hồi điểm (F3)

Chấp thuận khiếu nại của giao dịch đã `COMPLETED`: trừ lại đúng số điểm nhật ký `POINTS` đã ghi cho người vi phạm (bên bị khiếu nại, hoặc người Admin chọn khi có) từ giao dịch đó, không để điểm âm, tính lại hạng, ghi nhật ký `POINTS_REVOKED` ("Thu hồi điểm") và báo người đó (`POINTS_REVOKED`). Người khiếu nại giữ điểm. Kết luận gọi lại không trừ hai lần.

## Thông báo kết quả báo cáo (F6)

Admin kết luận báo cáo bài hoặc người dùng thì người báo nhận thông báo `REPORT_CONCLUDED` ("Báo cáo của bạn đã có kết quả", kèm kết quả và ghi chú của Admin, không lộ thông tin cá nhân người bị báo). Kết luận bác bỏ thì người bị báo cũng nhận `REPORT_CONCLUDED` ("Báo cáo về bài hoặc tài khoản của bạn đã được xem xét và không có vi phạm."). Link dẫn tới `/activities?tab=complaints`. Khiếu nại giao dịch giữ cách báo riêng của giao dịch nên không gửi thêm.

## Phạt báo sai và kiểm lý do theo loại (F7)

- `POST /admin/reports/{id}/conclude` nhận thêm `deliberateFalseReport` (boolean, mặc định `false`). Khi bác bỏ, kể cả báo cáo từ chối giao nhận, chọn cờ này sẽ trừ 1 sao người báo (`TRUST_STARS_DEDUCTED`) và ghi nhật ký `STARS`. Báo cáo quá hạn gửi hàng trao đổi bỏ qua cờ này.
- `POST /reports` kiểm lý do theo loại đối tượng, sai trả `400 REPORT_REASON_NOT_ALLOWED` ("Lý do không phù hợp với loại báo cáo"). Bài (`ITEM`): `NOT_AS_DESCRIBED`, `COUNTERFEIT`, `PROHIBITED_ITEM`, `OTHER`. Người dùng (`USER`): `NO_SHOW`, `WRONG_CONTACT_INFO`, `HARASSMENT`, `OTHER`. Giao dịch (`REQUEST`): `NOT_AS_DESCRIBED`, `COUNTERFEIT`, `NO_SHOW`, `WRONG_CONTACT_INFO`, `HARASSMENT`, `OTHER`. Bảng này nằm ở `ReportReason.allowedFor` và khớp `reportReasonsByTarget` ở frontend.
- `WRONG_CONTACT_INFO` với người dùng chỉ báo được khi hai người từng có giao dịch đã chốt lịch (`contact_revealed_at` khác null), nếu không trả `400 REPORT_CONTACT_REASON_NOT_ALLOWED`.

## Kết luận khiếu nại theo từng món của giao dịch (GN-14)

Khi bác khiếu nại sự cố gặp trực tiếp đang `DISPUTED` với lý do `NO_SHOW`, gửi thêm `handoverVerified` (boolean). Thiếu lựa chọn trả `400 REQUEST_HANDOVER_VERIFICATION_REQUIRED` và giữ nguyên hồ sơ.

- `true` khi đã xác minh giao nhận. Giao dịch hoàn tất, các món chuyển sang `TRADED` và hệ thống cộng điểm.
- `false` khi chưa xác minh được. Giao dịch tiếp tục, giữ chỗ các món, xoá đề nghị huỷ đang tranh chấp và giữ xác nhận đã có. Hai bên có thể xác nhận giao nhận, đề nghị hẹn lại hoặc huỷ. Trường hợp đã qua giờ hẹn cũ, hệ thống chờ xác nhận trực tiếp.
- `deliberateFalseReport` vẫn quyết định việc trừ sao người báo. Đề nghị huỷ không tố ai, giao hàng và khiếu nại sau hoàn tất giữ quy trình riêng.

Khi Admin chấp thuận (`UPHOLD`) khiếu nại sự cố giao nhận mà giao dịch đang `DISPUTED`, giao dịch bị huỷ và `POST /admin/reports/{id}/conclude` nhận thêm `itemOutcomes`: danh sách `{itemId, choice}`, bắt buộc có đủ mọi món của giao dịch (món chính và món đổi nếu có), mỗi món đúng một lựa chọn.

| `choice` | Nhãn | Kết quả |
|---|---|---|
| `REOPEN` | Mở lại | Bài về `APPROVED` và hiển thị lại. Dùng `ItemService.releaseIfReservedAfterCancel`, thời gian giữ chỗ được trả lại theo `reserved_display_refund_max_days`. |
| `HIDE` | Ẩn | Bài về `APPROVED` rồi bị Admin ẩn (`items.hidden_by_admin = true`). Các đường tự động (báo cáo bị bác bỏ, duyệt lại, mở khoá tài khoản) không hiện lại được, chỉ nút hiện lại của Admin xoá cờ. |
| `TRANSFERRED` | Đã đổi chủ | Như `HIDE`, nhật ký `ADMIN_ITEM_HIDDEN` ghi lý do "Món đã được trao trong một giao dịch bị huỷ", nên `hiddenReason` của bài hiện lý do này. Hai bên được báo "Món <tên> đã nằm ở chỗ <tên người giữ>. Hai bên liên hệ để hoàn trả nếu cần." Hệ thống không tự hoàn trả, không giữ đồ hay tiền. |

- Khi chọn `TRANSFERRED` cho món gửi hàng đã được báo gửi nhưng chưa ghi nhận đã nhận, thông báo kết luận ghi rõ chưa xác định ai đang giữ. Admin có thể ghi kết quả xác minh vị trí kiện hàng trong ghi chú kết luận.
- Luật giống nhau cho chủ bài và người nhận. Giá trị mặc định ở giao diện: món của bên vi phạm là `HIDE`, món của bên không vi phạm là `REOPEN`. Bản cũ chỉ ẩn khi chủ bài vi phạm đã bị bỏ.
- Thiếu món, thừa món lạ, trùng món hoặc thiếu `choice` trả `400 REQUEST_ITEM_OUTCOMES_REQUIRED` ("Cần chọn cách xử lý cho từng món của giao dịch trước khi chấp thuận khiếu nại.") và không đổi gì.
- Bác bỏ (`DISMISS`) không cần `itemOutcomes`. Nếu Giao hàng còn chiều chưa nhận, giao dịch tiếp tục ở `AWAITING_HANDOVER` khi đã có chiều gửi hoặc `LOGISTICS_CONFIRMED` khi chưa gửi. Giữ các mốc đã gửi và đã nhận, cùng trạng thái giữ chỗ của món. Chỉ hoàn tất giao dịch Giao hàng khi mọi chiều cần thiết đã được ghi nhận đã nhận. Giao dịch không còn `DISPUTED` (khiếu nại mở sau khi hoàn tất) thì bỏ qua `itemOutcomes`.
- Mỗi món ghi một dòng nhật ký: `ADMIN_ITEM_HIDDEN` cho `HIDE` và `TRANSFERRED`, `REQUEST_CANCEL` cho `REOPEN`.

### Khiếu nại từ đề nghị huỷ bị bên kia không đồng ý (GN-06)

Bên không đồng ý một đề nghị huỷ **không bao giờ bị trừ sao chỉ vì từ chối**. Lý do khiếu nại phụ thuộc mã lý do của người đề nghị:

| Mã lý do đề nghị | Lý do khiếu nại | Admin chấp thuận (`UPHOLD`) | Admin bác (`DISMISS`) |
|---|---|---|---|
| `COUNTERPART_NO_SHOW`, `COUNTERPART_NOT_SHIPPED`, `CANNOT_CONTACT` | `NO_SHOW` | Huỷ giao dịch, trừ 1 sao bên bị tố (bên không đồng ý) | Gặp trực tiếp dùng `handoverVerified`. Giao hàng tiếp tục nếu còn chiều chưa nhận |
| `BUSY`, `NO_LONGER_NEEDED`, `OTHER` | `OTHER` | Huỷ giao dịch, **không trừ sao ai**, hoặc trừ 1 sao đúng bên Admin chọn qua `penalizedUserId` | Giao dịch **tiếp tục** (`DISPUTED` về `LOGISTICS_CONFIRMED` hoặc `AWAITING_HANDOVER`), xoá đề nghị huỷ, báo `TRANSACTION_RESUMED` |

- `POST /admin/reports/{id}/conclude` có thêm `penalizedUserId` (số, tuỳ chọn). Chỉ có tác dụng khi chấp thuận khiếu nại không tố ai. Phải là chủ bài hoặc người nhận của giao dịch, nếu không trả `400 REPORT_PENALIZED_USER_INVALID` và không đổi gì. Bỏ trống thì không trừ sao ai (`starsDeducted = 0`). Với khiếu nại có tố bên kia thì bỏ qua trường này.
- Mặc định ở giao diện cho khiếu nại không tố ai: ô "Bên bị trừ 1 sao" là "Không trừ sao ai", cả hai món là `REOPEN`.
- Giao hàng: món đang ở chỗ nào lấy theo từng chiều (chiều đã nhận thì món ở chỗ người nhận chiều đó và mặc định `TRANSFERRED`), Admin vẫn đổi được.
