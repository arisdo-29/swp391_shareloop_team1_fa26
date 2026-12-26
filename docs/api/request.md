# API module request

Quy ước chung: tiền tố `/api/v1`, thời gian ISO-8601 UTC, thành công trả thẳng DTO (không bọc),
lỗi theo định dạng thống nhất bên dưới.

Người sở hữu: BE3 (@dwargon73-sketch).

---

## Vòng đời trạng thái (18 cạnh hợp lệ)

Mọi đổi trạng thái đi qua `RequestStatus.canTransition`; cạnh không có trong bảng trả `409 REQUEST_INVALID_STATE_TRANSITION`.

| Từ | Sang | Khi nào |
|---|---|---|
| `PENDING` | `RESERVED` | Chủ bài chọn người nhận |
| `PENDING` | `REJECTED` | Chủ bài chọn người khác |
| `PENDING` | `CANCELLED` | Người nhận tự huỷ, job hết hạn, khoá tài khoản |
| `RESERVED` | `AWAITING_LOGISTICS` | Có người đề xuất lịch hẹn |
| `RESERVED` | `CANCELLED` | Huỷ giao dịch, job quá 10 ngày chưa chốt lịch, khoá tài khoản |
| `AWAITING_LOGISTICS` | `LOGISTICS_CONFIRMED` | Hai bên chốt lịch |
| `AWAITING_LOGISTICS` | `CANCELLED` | Như `RESERVED` |
| `LOGISTICS_CONFIRMED` | `AWAITING_HANDOVER` | Một bên bấm "Đã giao nhận xong" (Gặp trực tiếp), hoặc chiều Giao hàng đầu tiên được báo Đã gửi |
| `LOGISTICS_CONFIRMED` | `DISPUTED` | Chỉ một đường: bên kia **không đồng ý** đề nghị huỷ (`POST /requests/{id}/cancel-request/reject`) hoặc bấm đã giao nhận xong khi có đề nghị huỷ đang chờ (GN-06, 23/11/2026). Không đường nào khác được đi cạnh này |
| `LOGISTICS_CONFIRMED` | `CANCELLED` | Bên kia đồng ý hoặc im lặng quá hạn trước đề nghị huỷ, `refuse-handover`, Admin huỷ, khoá tài khoản, tự huỷ giao dịch kẹt (GN-12) |
| `AWAITING_HANDOVER` | `COMPLETED` | Gặp trực tiếp: bên còn lại bấm hoàn tất, hoặc job tự hoàn tất sau `auto_confirm_days`. Giao hàng: mọi chiều đã Đã nhận (bên nhận bấm, hoặc job tự ghi nhận chiều đã gửi sau `auto_confirm_days_shipping` ngày kể từ lúc gửi) |
| `AWAITING_HANDOVER` | `DISPUTED` | `POST /requests/{id}/handover-failed` khi bên kia đã bấm hoàn tất hoặc chiều của mình đã Đã gửi (sự cố giao nhận, chờ Admin xác minh), hoặc job mở khi một chiều Giao hàng đã nhận mà chiều kia không được gửi quá hạn |
| `AWAITING_HANDOVER` | `CANCELLED` | Bên kia đồng ý hoặc im lặng quá hạn trước đề nghị huỷ, `POST /requests/{id}/refuse-handover` (từ chối nhận), Admin huỷ, khoá tài khoản |
| `DISPUTED` | `COMPLETED` | Quản trị viên bác khiếu nại gặp trực tiếp và xác nhận `handoverVerified: true`, hoặc giao hàng đã ghi nhận đủ các chiều nhận |
| `DISPUTED` | `CANCELLED` | Admin chấp nhận khiếu nại (`UPHOLD`), hoặc Admin huỷ giao dịch kẹt. Admin chọn cách xử lý từng món: Mở lại, Ẩn hoặc Đã đổi chủ (GN-14, xem `report.md`) |
| `DISPUTED` | `LOGISTICS_CONFIRMED` | Cạnh 16: Admin **bác** khiếu nại sinh ra từ đề nghị huỷ **không tố ai** (`BUSY`, `NO_LONGER_NEEDED`, `OTHER`). Giao dịch tiếp tục, xoá đề nghị huỷ (`Request.resumeAfterRejectedCancel`) |
| `DISPUTED` | `AWAITING_HANDOVER` | Giao dịch tiếp tục khi đã có một bên xác nhận hoặc có chiều hàng đã gửi |
| `AWAITING_HANDOVER` | `LOGISTICS_CONFIRMED` | Sau khi bác khiếu nại gặp trực tiếp, hai bên đồng ý hẹn lại. Xác nhận giao nhận của lịch cũ được xoá |

`COMPLETED`, `REJECTED`, `CANCELLED` là trạng thái cuối. Từ chối nhận không bao giờ đi qua `DISPUTED`: việc trao đồ không
xảy ra nên giao dịch huỷ ngay, Admin chỉ kết luận ai có lỗi qua báo cáo vi phạm (21/11/2026). `DISPUTED` dùng cho
sự cố giao nhận và cho đề nghị huỷ bị bên kia không đồng ý, vì chưa biết việc trao đồ có xảy ra hay không.

### Chuyển đổi hình thức Cho ↔ Trao đổi (CD-01 … CD-07, D-02)

Không đổi hình thức qua API sửa bài đăng. Hình thức chỉ đổi theo hai đường:

1. **Khi chủ bài chọn người nhận** (`POST /requests/{id}/select`, mục 5): bài và yêu cầu tự đổi sang `SWAP` nếu yêu
   cầu được chọn có kèm món, sang `GIVE` nếu không kèm món.
2. **Cho → Trao đổi trong chat** (sau khi đã chọn người): người nhận của giao dịch `GIVE` đang `RESERVED` hoặc
   `AWAITING_LOGISTICS` đề nghị đưa một món của mình vào đổi; chủ bài đồng ý thì trả `POST_FEE` và giao dịch chuyển
   thành `SWAP`. Endpoint nằm ở module chat: `POST /requests/{requestId}/offer-changes` và
   `.../offer-changes/{messageId}/accept|decline`, xem `docs/api/chat.md` mục 4–6. Kết quả giống hệt nhánh Cho →
   Trao đổi của `select`: trừ `POST_FEE` của chủ bài, bài và yêu cầu thành `SWAP`, `offeredItemId` được gán, món đề
   nghị `RESERVED`, các yêu cầu `PENDING` khác dùng cùng món bị `CANCELLED`.

Người gửi yêu cầu được "gửi chéo loại" (CD-01): kèm món khi xin bài `GIVE`, hoặc không kèm món khi xin bài `SWAP`.
`requests.type` là **loại giao dịch**: lúc tạo bằng loại bài, rồi đổi theo hai đường trên. Hình thức hiện tại của bài
xem ở `RequestResponse.itemOfferType`; phí chủ bài phải trả nếu chuyển sang Trao đổi xem ở `conversionFee` (frontend
không tự viết cứng phí).

Cả hai đường chuyển sang Trao đổi dùng `ItemService.nextPostFee` theo hạng và số bài Trao đổi đang hoạt động, loại trừ bài đang chuyển. Nếu sổ cái đã ghi phí đăng cho bài này thì phí chuyển bằng 0. Khi xác nhận, gửi tham số truy vấn `expectedConversionFee` bằng giá đã hiển thị, kể cả 0. Máy chủ tính lại dưới khoá ví. Thiếu giá hoặc giá thay đổi thì trả `409 REQUEST_CONVERSION_FEE_CHANGED` với `details.conversionFee` để người dùng xem và xác nhận lại. Chỉ ghi sổ và trừ Credit khi phí dương.

---

## 1. POST /api/v1/items/{itemId}/requests

Gửi yêu cầu xin đồ hoặc đề nghị trao đổi đồ (F10 bước 1, UC-20, CD-01). Được gửi chéo loại: kèm món tới bài `GIVE`
(đề nghị trao đổi) hoặc không kèm món tới bài `SWAP` (xin cho không). Yêu cầu mới luôn có `type` = loại bài lúc gửi;
hình thức chỉ đổi khi chủ bài chọn người (mục 5) hoặc đồng ý đề nghị trong chat.

- **Xác thực:** Bắt buộc JWT (`Member`).
- **Path variable:** `itemId` (id của bài đăng muốn xin/đổi).
- **Request body:**

```json
{
  "offeredItemId": 12 // Tuỳ chọn cho cả bài GIVE và SWAP (CD-01). Cho phép gửi kèm món đổi khi xin bài GIVE; cho phép để null khi xin bài SWAP. Nếu có, món phải thuộc sở hữu của người gửi, đang APPROVED, is_active và khác itemId.
}
```

- **Thành công:** `201 Created`, trả về `RequestResponse`.

Ví dụ: xin bài `GIVE` có kèm món 12 (gửi chéo loại). `type` vẫn là `GIVE`; `conversionFee` là số Credit chủ bài sẽ trả
nếu chọn yêu cầu này (giao dịch chuyển sang Trao đổi).

```json
{
  "id": 101,
  "itemId": 45,
  "receiverId": 12,
  "offeredItemId": 12,
  "type": "GIVE",
  "status": "PENDING",
  "deliveryMethod": null,
  "meetingPlace": null,
  "meetingTime": null,
  "createdAt": "2026-10-02T14:00:00Z",
  "itemOfferType": "GIVE",
  "conversionFee": 5
}
```

- **Lỗi:**
  - `400 REQUEST_SELF_OFFER_NOT_ALLOWED`: Gửi yêu cầu tới bài của chính mình (YC-01) hoặc chọn chính món đang xin làm món đề nghị (CD-01).
  - `400 REQUEST_LIMIT_EXCEEDED`: Đã có 5 yêu cầu đang ở trạng thái PENDING (YC-03).
  - `403 REQUEST_ADMIN_BLOCKED`: Quản trị viên không được gửi yêu cầu giao dịch (TK-13).
  - `403 REQUEST_REPUTATION_BLOCKED`: Tài khoản có 0 sao uy tín, bị vô hiệu hoá quyền gửi yêu cầu giao dịch (YC-02).
  - `404 REQUEST_ITEM_NOT_FOUND`: Không tìm thấy bài đăng hoặc món đề nghị không tồn tại.
  - `409 REQUEST_ITEM_NOT_AVAILABLE`: Bài đăng hoặc món đề nghị không ở trạng thái sẵn sàng (không phải APPROVED, bị ẩn, hoặc không thuộc sở hữu người gửi).
  - `409 REQUEST_ITEM_CATEGORY_DISABLED`: Danh mục hoặc khu vực của bài đã bị Admin tắt ("Danh mục của bài đang tạm ngưng").
  - `409 REQUEST_ALREADY_EXISTS`: Đã có yêu cầu đang hoạt động cho bài này (YC-03).

---

## 2. GET /api/v1/items/{itemId}/requests

Chủ bài xem danh sách các yêu cầu gửi tới bài đăng của mình (F10 bước 2, YC-06, UC-22).

- **Xác thực:** Bắt buộc JWT (phải là chủ bài đăng).
- **Path variable:** `itemId` (id bài đăng).
- **Thành công:** `200 OK`, mảng `RequestResponse` (sắp xếp theo thời gian tạo mới nhất lên trước). Mỗi phần tử đính kèm thông tin uy tín của người gửi yêu cầu: `receiverTrustStars`, `receiverRank` (đồng thời hỗ trợ alias `trustStars`, `rank`). Không còn tỉ lệ đúng mô tả (21/11/2026).
- **Ví dụ Response:**

```json
[
  {
    "id": 101,
    "itemId": 45,
    "receiverId": 12,
    "receiverName": "Nguyễn Văn A",
    "receiverTrustStars": 5,
    "receiverRank": "BRONZE",
    "trustStars": 5,
    "rank": "BRONZE",
    "offeredItemId": null,
    "type": "GIVE",
    "status": "PENDING",
    "deliveryMethod": null,
    "meetingPlace": null,
    "meetingTime": null,
    "createdAt": "2026-10-02T14:00:00Z"
  }
]
```

- **Lỗi:**
  - `403 REQUEST_FORBIDDEN`: Không phải chủ bài đăng.
  - `404 REQUEST_ITEM_NOT_FOUND`: Bài đăng không tồn tại.

---

## 3. GET /api/v1/me/requests

Xem danh sách tất cả các yêu cầu do chính mình gửi đi (UC-20).

- **Xác thực:** Bắt buộc JWT.
- **Thành công:** `200 OK`, mảng `RequestResponse`.

---

## 4. POST /api/v1/requests/{id}/cancel

Người gửi tự huỷ yêu cầu khi yêu cầu còn ở trạng thái `PENDING` (F10, YC-05, UC-21).

- **Xác thực:** Bắt buộc JWT (phải là người tạo yêu cầu `receiverId`).
- **Path variable:** `id` (id của request).
- **Thành công:** `200 OK`, trả về `RequestResponse` với `status = CANCELLED`.
- **Lỗi:**
  - `403 REQUEST_FORBIDDEN`: Không phải người tạo yêu cầu.
  - `404 REQUEST_NOT_FOUND`: Không tìm thấy yêu cầu.
  - `409 REQUEST_INVALID_STATE_TRANSITION`: Yêu cầu không còn ở trạng thái PENDING để huỷ.

---

## 5. POST /api/v1/requests/{id}/select

Chủ bài đăng chọn đúng một người nhận cho bài đăng (F10 bước 2, YC-07).

- **Xác thực:** Bắt buộc JWT (phải là chủ bài đăng `donorId`).
- **Path variable:** `id` (id của request được chọn).
- **Hành vi nghiệp vụ:**
  - **Chuyển đổi hình thức Cho ↔ Trao đổi (CD-01 … CD-07):**
    - **Cho → Trao đổi (CD-02, CD-06):** Chủ bài Cho (`offer_type = 'GIVE'`) chọn yêu cầu có kèm món (`offeredItemId != null`):
      - Thu phí đăng bài (`POST_FEE`) theo giá đã xác nhận. Thiếu Credit thì trả `402 WALLET_INSUFFICIENT_BALANCE` và giữ nguyên yêu cầu.
      - Bài đăng tự động đổi sang `SWAP` (`offer_type = 'SWAP'`).
      - Yêu cầu được chọn đổi sang `SWAP` (`type = 'SWAP'`).
      - Cả 2 món (`itemId` và `offeredItemId`) đều chuyển sang `RESERVED`.
    - **Trao đổi → Cho (CD-04):** Chủ bài Trao đổi (`offer_type = 'SWAP'`) chọn yêu cầu không kèm món (`offeredItemId == null`):
      - Không hoàn lại phí đăng bài đã nộp trước đó.
      - Bài đăng tự động đổi sang `GIVE` (`offer_type = 'GIVE'`).
      - Yêu cầu được chọn đổi sang `GIVE` (`type = 'GIVE'`).
      - Chỉ 1 món (`itemId`) chuyển sang `RESERVED`.
    - **Giữ nguyên hình thức (CD-03, CD-05):** Cho chọn Cho (giữ `GIVE`, chỉ giữ chỗ 1 món); Trao đổi chọn Trao đổi (giữ `SWAP`, giữ chỗ cả 2 món).
  - Request được chọn chuyển sang trạng thái `RESERVED` (`reservedAt` được ghi nhận).
  - Tất cả các Request khác gửi tới cùng bài đăng đang ở trạng thái `PENDING` sẽ tự động chuyển sang `REJECTED`.
  - Các yêu cầu PENDING khác ở các bài khác đang dùng cùng món đề nghị `offeredItemId` tự động bị `CANCELLED` (YC-04, YC-07).
  - **Kiểm trước khi chọn (22/11/2026):** bài chính đang `PENDING_REVIEW` (vừa sửa, chờ duyệt lại) thì trả
    `409 REQUEST_ITEM_UNDER_REVIEW`. Yêu cầu có món đề nghị thì món đó phải vẫn là của người gửi, `APPROVED` và đang
    hiển thị; nếu không trả `409 REQUEST_OFFERED_ITEM_UNAVAILABLE`. Hai bước kiểm này chạy **trước** bước đổi hình thức
    và trừ phí, nên lỗi không trừ Credit của chủ bài.
  - **CD-04:** chọn yêu cầu không kèm món ở bài Trao đổi thì bài chuyển sang Cho tặng, phí đăng đã trả không được hoàn.
    Giao diện hiện rõ câu "Bài sẽ chuyển sang Cho tặng, phí đăng đã trả không được hoàn." trong hộp xác nhận.
  - Điểm uy tín khi hoàn tất (`COMPLETED`): tự động tính theo `requests.type` sau chuyển đổi (CD-07).
  - Khi giao dịch bị huỷ (người dùng, job hết hạn), các món đã giữ chỗ được nhả về `APPROVED`.
  - Người nhận được chọn nhận thông báo `REQUEST_ACCEPTED`.
  - Các người nhận bị từ chối nhận thông báo `REQUEST_REJECTED`.
- **Thành công:** `200 OK`, trả về `RequestResponse` của yêu cầu được chọn (`status = RESERVED`).
- **Lỗi:**
  - `402 WALLET_INSUFFICIENT_BALANCE`: Chủ bài thiếu Credit để chuyển sang Trao đổi.
  - `409 REQUEST_CONVERSION_FEE_CHANGED`: Thiếu giá xác nhận hoặc giá đã thay đổi.
  - `403 REQUEST_FORBIDDEN`: Không phải chủ bài đăng.
  - `404 REQUEST_NOT_FOUND`: Không tìm thấy yêu cầu.
  - `404 REQUEST_ITEM_NOT_FOUND`: Không tìm thấy bài đăng liên quan.
  - `409 REQUEST_INVALID_STATE_TRANSITION`: Yêu cầu không còn ở trạng thái `PENDING` để chọn.
  - `409 REQUEST_ITEM_UNDER_REVIEW`: Bài đang chờ duyệt lại sau khi sửa, chủ bài chọn người sau khi bài được duyệt.
  - `409 REQUEST_OFFERED_ITEM_UNAVAILABLE`: Món người này đề nghị đổi không còn khả dụng (bị giữ chỗ ở giao dịch khác,
    bị xoá, bị ẩn, đang chờ duyệt lại hoặc hết hạn).
  - `409 ITEM_HIDDEN`: Bài đang tạm ẩn nên chưa giữ chỗ được (do `ItemService.reserve`).
  - `409 ITEM_INVALID_STATUS_TRANSITION`: Món đồ (bài chính hoặc món đề nghị) không còn ở trạng thái `APPROVED` để giữ chỗ.

### Yêu cầu tự huỷ khi món đem đổi không còn dùng được (22/11/2026)

Module item phát `ItemUnavailableEvent(itemId, reason)` khi một bài rời trạng thái "APPROVED và đang hiển thị":
giữ chỗ (`RESERVED`), xoá (`REMOVED`), ẩn kể cả khi khoá tài khoản hoặc 0 sao (`HIDDEN`), chủ bài sửa bài đang APPROVED
(`EDITED`), hết hạn (`EXPIRED`). Nhả giữ chỗ (`release`) và duyệt lại (`markApproved`) không phát event này.
`ItemUnavailableRequestListener` (`@EventListener`, cùng transaction) xử lý:

- Mọi lý do: huỷ các Request `PENDING` có `offered_item_id = itemId`, `cancelReason` là
  `"[Hệ thống] Món bạn đề nghị đổi không còn khả dụng"`. Người gửi và chủ bài đích nhận `REQUEST_CANCELLED`. Request đã
  được chọn (`RESERVED`) không bị lấy ra. Lúc chọn người, `selectReceiver` tự huỷ các yêu cầu dùng chung món đổi trước
  khi giữ chỗ món đó, nên listener không huỷ lại và không ai nhận hai thông báo cho cùng một yêu cầu. Ở đường này
  người gửi và chủ bài đích cũng đều nhận `REQUEST_CANCELLED`, chủ bài đích đọc được câu "Yêu cầu của {tên người gửi}
  cho bài «{tiêu đề}» đã tự huỷ vì món đề nghị đổi đã được chọn ở một giao dịch khác."
- `EDITED`: người có Request `PENDING` tới bài nhận `REQUEST_ITEM_EDITED` "Chủ bài vừa sửa bài, bài đang chờ duyệt lại."
  Yêu cầu không bị huỷ. Sửa lại bài đang `REJECTED` hoặc `PENDING_REVIEW` không gửi thông báo này.

---

## 6. GET /api/v1/requests/{id}

Xem chi tiết thông tin của một yêu cầu giao dịch (F10, UC-26).

- **Xác thực:** Bắt buộc JWT (phải là chủ bài đăng `donorId` hoặc người nhận `receiverId`).
- **Path variable:** `id` (id của request).
- **Thành công:** `200 OK`, trả về `RequestResponse`. Riêng endpoint này kèm `handoverMedia` (ảnh giao nhận, cùng dữ
  liệu với `GET /requests/{id}/media`) để màn Tiến trình giao dịch chỉ cần một lần gọi.
- **Lỗi:**
  - `403 REQUEST_FORBIDDEN`: Không phải thành viên tham gia giao dịch này.
  - `404 REQUEST_NOT_FOUND`: Không tìm thấy yêu cầu.

---

## 6a. POST /api/v1/requests/{id}/offered-item

`POST /api/v1/requests/{id}/offered-item` với body `{ "offeredItemId": 60 }` cho phép người gửi yêu cầu thay món đã đề nghị. Chỉ áp dụng khi yêu cầu đã có món đề nghị và đang `PENDING`, `RESERVED` hoặc `AWAITING_LOGISTICS`. Món mới phải thuộc người gửi, đã duyệt, đang hoạt động và khác bài chính. Nếu yêu cầu đã được chọn, hệ thống giữ chỗ món mới và nhả món cũ trong cùng giao dịch; các yêu cầu đang chờ khác dùng món mới bị huỷ. Nếu lịch đã được đề xuất, xác nhận lịch của cả hai bên được xoá để hai bên xem lại món và xác nhận lại. Chủ bài nhận thông báo `OFFERED_ITEM_CHANGED`. Sau khi chốt lịch, API trả `409 REQUEST_OFFERED_ITEM_CHANGE_LOCKED`; người không phải người gửi nhận `403 REQUEST_FORBIDDEN`.

---

## 7. POST /api/v1/requests/{id}/schedule

Đề xuất hoặc cập nhật lịch hẹn giao nhận (GN-01, GN-02, UC-26).

- **Xác thực:** Bắt buộc JWT (chủ bài đăng hoặc người nhận).
- **Path variable:** `id` (id của request).
- **Request body:**

```json
{
  "deliveryMethod": "IN_PERSON", // "IN_PERSON" hoặc "SHIPPING"
  "meetingPlace": "Cổng trường ĐH FPT",
  "meetingTime": "2026-10-20T10:00:00Z",
  "agreeToWaiver": true, // Bắt buộc cho cả IN_PERSON và SHIPPING
  "scheduleRevision": 0
}
```

- **Hành vi nghiệp vụ:**
  - Gửi `scheduleRevision` của lịch đang xem. Chỉ đề xuất đầu tiên ở `RESERVED` với phiên bản 0 được phép bỏ trống trường này. Mỗi lần lưu thành công tăng phiên bản.
  - Request nếu đang `RESERVED` sẽ tự động chuyển sang `AWAITING_LOGISTICS`.
  - Nếu Request đã ở `LOGISTICS_CONFIRMED` trở lên thì bị khoá không cho sửa lịch (GN-03).
  - Thời gian hẹn phải ở tương lai.
  - Bên đề xuất được ghi nhận đồng ý và cam kết cho lịch mới. Hệ thống xoá thời điểm đồng ý và cam kết của bên còn lại.
  - Gửi thông báo `SCHEDULE_UPDATED` cho bên còn lại.
  - Thêm một thẻ `SCHEDULE_SET` vào khung chat của giao dịch trong cùng lần lưu lịch.
- **Thành công:** `200 OK`, trả về `RequestResponse`.
- **Lỗi:**
  - `400 REQUEST_SCHEDULE_PAST_TIME`: Thời gian hẹn ở quá khứ.
  - `400 REQUEST_WAIVER_REQUIRED`: Thiếu cam kết trách nhiệm giao nhận.
  - `403 REQUEST_FORBIDDEN`: Không phải thành viên tham gia giao dịch.
  - `404 REQUEST_NOT_FOUND`: Không tìm thấy yêu cầu.
  - `409 REQUEST_SCHEDULE_LOCKED`: Lịch hẹn đã chốt, không thể chỉnh sửa.
  - `409 REQUEST_SCHEDULE_CHANGED`: Phiên bản cũ hoặc thiếu phiên bản khi đã có thay đổi. Tải lại lịch để xem trước khi gửi lại.

---

## 8. POST /api/v1/requests/{id}/confirm-logistics

Máy chủ chỉ ghi nhận xác nhận khi thời điểm hẹn hoặc gửi dự kiến còn ở tương lai (`400 REQUEST_SCHEDULE_PAST_TIME`) và giao dịch còn thời gian chốt lịch (`409 REQUEST_SCHEDULE_WINDOW_EXPIRED`). Hạn chốt tính từ lúc chọn người nhận theo `chat_open_days`.

Xác nhận lịch hẹn giao nhận và cam kết trách nhiệm (GN-02, GN-03, UC-26).

- **Xác thực:** Bắt buộc JWT (chủ bài đăng hoặc người nhận).
- **Path variable:** `id` (id của request).
- **Request body:**

```json
{
  "agreeToWaiver": true,
  "scheduleRevision": 2
}
```

- **Hành vi nghiệp vụ:**
  - Ghi nhận bên gọi đã đồng ý lịch hẹn.
  - Gửi lại `scheduleRevision` đọc từ `RequestResponse` của lịch đang xem. Máy chủ tăng phiên bản khi có đề xuất lịch mới, thay đổi địa chỉ nhận hoặc thay đổi món đem đổi.
  - Cả `IN_PERSON` và `SHIPPING` đều yêu cầu cam kết trách nhiệm (GN-02). Bên chưa có thời điểm cam kết cho lịch đang lưu phải gửi `agreeToWaiver: true`.
  - Khi cả hai bên đều đã đồng ý lịch và cam kết trách nhiệm, Request tự động chuyển sang `LOGISTICS_CONFIRMED` và ghi nhận `contactRevealedAt`.
  - Gửi thông báo `LOGISTICS_CONFIRMED` cho đối phương.
- **Thành công:** `200 OK`, trả về `RequestResponse`.
- **Lỗi:**
  - `400 REQUEST_SCHEDULE_NOT_SET`: Chưa có lịch hẹn để xác nhận.
  - `400 REQUEST_WAIVER_REQUIRED`: Thiếu cam kết trách nhiệm giao nhận.
  - `403 REQUEST_FORBIDDEN`: Không phải thành viên tham gia giao dịch.
  - `404 REQUEST_NOT_FOUND`: Không tìm thấy yêu cầu.
  - `409 REQUEST_INVALID_STATE_TRANSITION`: Trạng thái yêu cầu không phải AWAITING_LOGISTICS.
  - `409 REQUEST_SCHEDULE_CHANGED`: Thiếu phiên bản hoặc lịch đã đổi. Tải lại chi tiết và yêu cầu người dùng xem lịch mới.

---

## 9. GET /api/v1/requests/{id}/contact

Lấy thông tin liên lạc (họ tên, email, số điện thoại) của đối tác khi giao dịch đã chốt lịch hẹn (GN-04, UC-26, UC-62).

- **Xác thực:** Bắt buộc JWT (chủ bài đăng hoặc người nhận).
- **Path variable:** `id` (id của request).
- **Hành vi nghiệp vụ:**
  - Chỉ thành viên trong giao dịch mới có quyền xem thông tin của đối phương.
  - Chỉ trả về khi Request đã chốt lịch hẹn (tức `contactRevealedAt != null`, từ `LOGISTICS_CONFIRMED` trở lên).
  - Lấy thông tin qua `UserService.findContact(partnerId)`.
  - Một khi đã chốt lịch và trao thông tin, thông tin này không bị ẩn lại (GN-04).
- **Thành công:** `200 OK`, trả về `RequestContactResponse`:

```json
{
  "userId": 10,
  "fullName": "Nguyễn Văn B",
  "email": "nguyenvanb@example.com",
  "phone": "0912345678"
}
```

- **Lỗi:**
  - `403 REQUEST_FORBIDDEN`: Không phải thành viên tham gia giao dịch này.
  - `404 REQUEST_NOT_FOUND`: Không tìm thấy yêu cầu.
  - `409 REQUEST_CONTACT_NOT_REVEALED`: Chưa chốt lịch hẹn (chưa đạt `LOGISTICS_CONFIRMED`).

---

## 10. POST /api/v1/requests/{id}/confirm-handover

Nút "Đã giao nhận xong" (Gặp trực tiếp) hoặc "Tôi đã nhận được hàng" (Giao hàng) (GN-06, GN-08, GN-12, UC-27). Không còn câu hỏi "đúng mô tả?" (21/11/2026).

- **Xác thực:** Bắt buộc JWT (chủ bài đăng `donorId` hoặc người nhận `receiverId`).
- **Path variable:** `id` (id của request).
- **Request body (tuỳ chọn):**

```json
{
  "mediaIds": [1, 2] // Tuỳ chọn: danh sách ID ảnh/video minh chứng khi giao nhận (GN-10)
}
```

- **Hành vi nghiệp vụ:**
  - Chỉ áp dụng khi Request đang ở trạng thái `LOGISTICS_CONFIRMED` hoặc `AWAITING_HANDOVER`.
  - Gặp trực tiếp chỉ được xác nhận từ giờ hẹn. Trước giờ hẹn, trả `409 REQUEST_BEFORE_MEETING_TIME` và chưa ghi nhận giao nhận.
  - Nếu có truyền `mediaIds`: gọi `MediaService.attach(mediaIds, currentUserId)` và lưu vào `request_media_mappings` với stage `HANDOVER` (GN-10).
  - Bên cho bấm: ghi `donorHandoverAt`. Bên nhận bấm: ghi `receiverHandoverAt`. Hàm này không bao giờ chuyển sang `DISPUTED`.
  - Giao hàng (`SHIPPING`, 23/11/2026): nút này luôn là của **bên nhận** từng chiều, bấm sau khi chiều đó Đã gửi (`409 REQUEST_LEG_NOT_SHIPPED` nếu chưa). Người gửi báo đã gửi bằng `POST /shipment` (mục 18). Người nhận món chính ghi `receiverHandoverAt`, chủ bài nhận món đổi ghi `donorHandoverAt`.
  - Có đề nghị huỷ đang chờ mà bên được hỏi bấm nút này thì coi như không đồng ý: giao dịch sang `DISPUTED` (mục 16). Người đề nghị không bấm được (`409 REQUEST_CANCEL_REQUEST_PENDING`).
  - Một bên xác nhận: Request chuyển sang trạng thái `AWAITING_HANDOVER` (GN-08).
  - Bên kia im lặng quá hạn và giao dịch không có report thì job tự hoàn tất (GN-09): Gặp trực tiếp sau `auto_confirm_days` (3 ngày) kể từ lúc một bên bấm. Giao hàng tính **từng chiều**: chiều đã gửi mà bên nhận im lặng `auto_confirm_days_shipping` (7 ngày) kể từ lúc gửi thì tự ghi nhận Đã nhận. `delivery_method` rỗng được tính như Gặp trực tiếp.
  - Cả hai bên đều đã xác nhận:
    - Request chuyển sang trạng thái `COMPLETED` và ghi nhận `completedAt`.
    - Bài đăng chuyển sang trạng thái `TRADED` qua `ItemService.markTraded(itemId)` (nếu là SWAP thì cả 2 bài đều chuyển sang TRADED).
    - Gửi sự kiện tới `ReputationService.onCompleted(requestId)` để xử lý uy tín.
    - Gửi thông báo `TRANSACTION_COMPLETED` cho cả hai bên, kèm hạn khiếu nại 24 giờ.
- **Thành công:** `200 OK`, trả về `RequestResponse`.
- **Lỗi:**
  - `403 REQUEST_FORBIDDEN`: Không phải thành viên tham gia giao dịch.
  - `404 REQUEST_NOT_FOUND`: Không tìm thấy yêu cầu.
  - `409 REQUEST_INVALID_STATE_TRANSITION`: Yêu cầu chưa chốt lịch hoặc đã hoàn thành.
  - `409 REQUEST_HANDOVER_ALREADY_CONFIRMED`: Bên gọi đã xác nhận giao nhận trước đó rồi.

---

## 11. POST /api/v1/requests/{id}/media

Đính kèm ảnh hoặc video minh chứng vào yêu cầu giao dịch (GN-10, UC-28).

- **Xác thực:** Bắt buộc JWT (chủ bài đăng `donorId` hoặc người nhận `receiverId`).
- **Path variable:** `id` (id của request).
- **Request body:**

```json
{
  "mediaIds": [1, 2],
  "stage": "HANDOVER" // Tuỳ chọn: 'HANDOVER' hoặc 'DISPUTE' (mặc định 'HANDOVER')
}
```

- **Hành vi nghiệp vụ:**
  - Chỉ thành viên trong giao dịch mới có quyền đính kèm minh chứng.
  - Request phải ở giai đoạn giao nhận trở đi (`LOGISTICS_CONFIRMED`, `AWAITING_HANDOVER`, `COMPLETED`, hoặc `DISPUTED`).
  - Gọi `MediaService.attach(mediaIds, currentUserId)` để chuyển trạng thái media sang `ATTACHED`.
  - Lưu vào bảng `request_media_mappings`.
- **Thành công:** `200 OK`, trả về danh sách `RequestMediaResponse`.
- **Lỗi:**
  - `400 REQUEST_MEDIA_REQUIRED`: Danh sách `mediaIds` rỗng.
  - `400 REQUEST_MEDIA_STAGE_INVALID`: Giai đoạn không hợp lệ (chỉ chấp nhận `HANDOVER` hoặc `DISPUTE`).
  - `403 REQUEST_FORBIDDEN`: Người gọi không phải thành viên tham gia giao dịch.
  - `404 REQUEST_NOT_FOUND`: Không tìm thấy yêu cầu.
  - `409 REQUEST_INVALID_STATE_TRANSITION`: Yêu cầu chưa đến giai đoạn giao nhận (chưa đạt `LOGISTICS_CONFIRMED`).

---

## 12. GET /api/v1/requests/{id}/media

Lấy danh sách ảnh hoặc video minh chứng của yêu cầu giao dịch (GN-10).

- **Xác thực:** Bắt buộc JWT (chỉ chủ bài đăng hoặc người nhận).
- **Path variable:** `id` (id của request).
- **Hành vi nghiệp vụ:**
  - **Chỉ hai bên tham gia giao dịch** mới có quyền xem minh chứng (GN-10). Người dùng khác bị chặn `403 Forbidden`.
  - Trả về danh sách minh chứng đã đính kèm theo thứ tự thời gian tạo tăng dần.
- **Thành công:** `200 OK`, trả về danh sách `RequestMediaResponse`:

```json
[
  {
    "mediaId": 1,
    "url": "/api/v1/media/1",
    "stage": "HANDOVER",
    "uploadedBy": 10,
    "createdAt": "2026-10-18T10:00:00Z"
  }
]
```

- **Lỗi:**
  - `403 REQUEST_FORBIDDEN`: Người gọi không phải thành viên tham gia giao dịch (GN-10).
  - `404 REQUEST_NOT_FOUND`: Không tìm thấy yêu cầu.

---

## 13. POST /api/v1/requests/{id}/cancel-transaction

Chủ bài hoặc người nhận huỷ giao dịch sau khi chủ bài đã chọn người nhận và trước khi chốt lịch.

- **Xác thực:** Bắt buộc JWT (phải là chủ bài `donorId` hoặc người nhận `receiverId` của giao dịch).
- **Path variable:** `id` (id của request).
- **Body:** `CancelTransactionRequest` (`reason` bắt buộc, 5 đến 500 ký tự).
- **Trạng thái được huỷ:** `RESERVED`, `AWAITING_LOGISTICS`. Từ `LOGISTICS_CONFIRMED` trở đi hai bên dùng
  `POST /requests/{id}/handover-failed` (mục 14) để không có hai nút trùng ý (21/11/2026).
  `PENDING` huỷ qua `POST /requests/{id}/cancel` (mục 4). Các trạng thái khác trả `409`.
- **Hành vi nghiệp vụ:**
  - Request chuyển sang `CANCELLED`. `cancelReason` lưu `"[Chủ bài] "` hoặc `"[Người nhận] "` cộng lý do đã cắt khoảng trắng
    hai đầu (tối đa 600 ký tự). Không có cột riêng cho người huỷ.
  - Bài chính và món mang đổi (nếu `SWAP`) được nhả về `APPROVED`, bài mở lại cho người khác. Không tính lại phí đăng
    vì bài không qua duyệt lần nữa.
  - Bên còn lại nhận thông báo `TRANSACTION_CANCELLED` kèm lý do.
  - Ghi activity log `REQUEST_CANCEL` (`targetType = REQUEST`, `reason` là `cancelReason`).
  - Bài chính mở lại nên những người có Request `REJECTED` ở bài đó nhận thông báo `REQUESTED_ITEM_REOPENED`
    "Món bạn từng yêu cầu đã mở lại" (mỗi người một lần, trừ người nhận của giao dịch vừa huỷ). Khác `ITEM_REOPENED`
    của module report (báo chủ bài khi bài được hiện lại sau báo cáo). Cùng hành vi ở nhánh huỷ của
    `handover-failed` (mục 14), Admin huỷ giao dịch và job tự huỷ giao dịch quá hạn chốt lịch (22/11/2026).
- **Thành công:** `200 OK`, trả về `RequestResponse` với `status = CANCELLED`.
- **Lỗi:**
  - `400 VALIDATION_FAILED`: `reason` trống hoặc ngoài 5 đến 500 ký tự.
  - `403 REQUEST_FORBIDDEN`: Không phải chủ bài hoặc người nhận.
  - `404 REQUEST_NOT_FOUND`: Không tìm thấy yêu cầu.
  - `409 REQUEST_INVALID_STATE_TRANSITION`: Trạng thái hiện tại không cho huỷ.

---

## 14. POST /api/v1/requests/{id}/handover-failed

Nút "Giao nhận không thành công" (GN-06, GN-07, GN-12). Luật 23/11/2026 thay luật 21/11: bên kia chưa bấm hoàn tất thì **không huỷ ngay**, mà tạo đề nghị huỷ chờ bên kia phản hồi.

- **Xác thực:** Bắt buộc JWT (chủ bài hoặc người nhận của giao dịch).
- **Path variable:** `id` (id của request).
- **Body:** `HandoverFailedRequest` (`code` mã lý do tuỳ chọn, `reason` từ 5 đến 500 ký tự, bắt buộc khi `code` bỏ trống hoặc là `OTHER`, `evidenceMediaIds` tuỳ chọn).
- **Điều kiện:** Request đang `LOGISTICS_CONFIRMED` hoặc `AWAITING_HANDOVER`, người gọi **chưa** bấm hoàn tất, và đã **từ giờ hẹn** (Giao hàng: theo chiều, xem mục 18). Trước giờ hẹn trả `409 REQUEST_BEFORE_MEETING_TIME`, dùng `cancel-request` (mục 16).
- **Hành vi nghiệp vụ:** backend tự chọn nhánh theo việc bên kia đã bấm hoàn tất hay chưa.
  - Bên kia **chưa** bấm: tạo đề nghị huỷ (mục 16). Giao dịch giữ nguyên trạng thái, bên kia nhận `CANCEL_REQUESTED` và có `cancel_request_response_hours` giờ để Đồng ý hoặc Không đồng ý. Đồng ý hoặc im lặng thì `CANCELLED` không phạt ai. Không đồng ý thì `DISPUTED`.
  - Bên kia **đã** bấm (Giao hàng: chiều của người báo đã Đã gửi hoặc chiều kia đã nhận): `DISPUTED` ngay, mở khiếu nại `NO_SHOW` qua module report trong cùng transaction (xem `report.md`). Bên kia nhận `DISPUTE_OPENED` và có 48 giờ giải trình. Job tự hoàn tất chỉ xử lý `AWAITING_HANDOVER` nên bỏ qua giao dịch `DISPUTED`.
- **Khi bên kia không đồng ý đề nghị huỷ** (`POST /cancel-request/reject`), khiếu nại mở ra phụ thuộc mã lý do của người đề nghị, và bên từ chối **không bao giờ bị trừ sao chỉ vì từ chối**:
  - `COUNTERPART_NO_SHOW`, `COUNTERPART_NOT_SHIPPED`, `CANNOT_CONTACT` (tố bên kia): khiếu nại lý do `NO_SHOW`, người đề nghị là người khiếu nại. Admin chấp thuận thì trừ 1 sao bên bị tố. Khi bác, kết quả giao nhận phụ thuộc `handoverVerified` với gặp trực tiếp và số chiều đã nhận với giao hàng.
  - `BUSY`, `NO_LONGER_NEEDED`, `OTHER` (không tố ai): khiếu nại lý do chung `OTHER`. Admin chấp thuận thì huỷ giao dịch, mặc định **không trừ sao ai**, hoặc chọn rõ một bên bị trừ qua `penalizedUserId` (`report.md`). Admin bác thì giao dịch **tiếp tục** (`DISPUTED` về `LOGISTICS_CONFIRMED` hoặc `AWAITING_HANDOVER`), xoá đề nghị huỷ, hai bên nhận `TRANSACTION_RESUMED`.
- **Thành công:** `200 OK`, trả về `RequestResponse` (`status` giữ nguyên khi tạo đề nghị, hoặc `DISPUTED`).
- **Lỗi:**
  - `400 VALIDATION_FAILED`: `reason` ngoài 5 đến 500 ký tự.
  - `400 REQUEST_CANCEL_REASON_INVALID`: mã lý do không dùng được ở thời điểm này.
  - `403 REQUEST_FORBIDDEN`: Không phải chủ bài hoặc người nhận.
  - `404 REQUEST_NOT_FOUND`: Không tìm thấy yêu cầu.
  - `409 REQUEST_BEFORE_MEETING_TIME`: Chưa tới giờ hẹn.
  - `409 REQUEST_SEND_DEADLINE_NOT_PASSED`: Giao hàng, chiều chưa gửi và chưa quá hạn gửi.
  - `409 REQUEST_CANCEL_REQUEST_PENDING`: Đã có đề nghị huỷ đang chờ.
  - `409 REQUEST_INVALID_STATE_TRANSITION`: Sai trạng thái hoặc người gọi đã bấm hoàn tất.

---

## 15. POST /api/v1/requests/{id}/refuse-handover

Nút "Từ chối giao nhận" của bên nhận món đồ (GN-07, BC-09). Từ 21/11/2026 đây là **huỷ giao dịch kèm báo cáo vi phạm**,
không phải khiếu nại: việc trao đồ không xảy ra nên giao dịch luôn kết thúc ở `CANCELLED`, không bao giờ `COMPLETED`,
không đánh dấu bài đã trao, không cộng điểm tích luỹ hoàn tất cho ai. Từ 23/11/2026 chỉ dùng được **từ giờ hẹn** (Giao hàng:
sau khi chiều đó Đã gửi), trước đó trả `409 REQUEST_BEFORE_MEETING_TIME`. Từ chối nhận không cần bên kia xác nhận.

- **Xác thực:** Bắt buộc JWT. Cho tặng: chỉ người nhận `receiverId`. Trao đổi (giao dịch có `offeredItemId`): cả hai bên,
  vì mỗi bên đều nhận một món.
- **Path variable:** `id` (id của request).
- **Body:** `RefuseHandoverRequest` (`reason` là mô tả bắt buộc 5 đến 1000 ký tự, `evidenceMediaIds` tuỳ chọn). Lý do báo
  cáo luôn là `NOT_AS_DESCRIBED`.
- **Điều kiện:** Request đang `LOGISTICS_CONFIRMED` hoặc `AWAITING_HANDOVER`, người gọi **chưa** bấm hoàn tất, đã từ giờ hẹn.
- **Hành vi nghiệp vụ** (cùng một transaction):
  - Request sang `CANCELLED` ngay, `cancelReason` = tiền tố người huỷ + `Từ chối nhận vì món không đúng mô tả. ` + mô tả.
  - Món bị từ chối tạm ẩn ngay (`is_active = false`, cơ chế ẩn bài hiện có): người nhận từ chối thì ẩn bài chính, chủ bài
    từ chối ở Trao đổi thì ẩn món đổi. Món còn lại (của người từ chối) mở lại về `APPROVED` như khi huỷ giao dịch.
  - Phát `NotAsDescribedReportedEvent(requestId, reporterId, refusedItemId, reportedUserId, reason, evidenceMediaIds)`.
    Module report mở **báo cáo bài** (`targetType = ITEM`, `itemId` = món bị từ chối, `targetUserId` = chủ món đó,
    `requestId` = giao dịch, `reason = NOT_AS_DESCRIBED`, `status = OPEN`, không có hạn giải trình). Xem `report.md`.
  - Cả hai bên nhận `TRANSACTION_CANCELLED`: người từ chối biết báo cáo đã gửi, bên bị báo cáo biết món đang tạm ẩn và có
    thể gửi giải trình (không bắt buộc).
  - Admin kết luận báo cáo ở trang Khiếu nại, giao dịch vẫn `CANCELLED` trong mọi trường hợp (xem `report.md` mục 5).
- **Thành công:** `200 OK`, trả về `RequestResponse` với `status = CANCELLED` và `refusalReport` của người gọi.
- **Lỗi:**
  - `400 VALIDATION_FAILED`: `reason` trống hoặc ngoài 5 đến 1000 ký tự.
  - `403 REQUEST_FORBIDDEN`: Không phải chủ bài hoặc người nhận.
  - `403 REQUEST_REFUSE_NOT_ALLOWED`: Chủ bài ở giao dịch Cho tặng.
  - `404 REQUEST_NOT_FOUND`: Không tìm thấy yêu cầu.
  - `409 REQUEST_BEFORE_MEETING_TIME`: Chưa tới giờ hẹn.
  - `409 REQUEST_INVALID_STATE_TRANSITION`: Sai trạng thái hoặc người gọi đã bấm hoàn tất.

---

## DTO Models

### RequestMediaResponse

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `mediaId` | number | ID tệp media |
| `url` | string | Đường dẫn xem tệp (`/api/v1/media/{id}`) |
| `stage` | string | Giai đoạn đính kèm (`HANDOVER` hoặc `DISPUTE`) |
| `uploadedBy` | number | ID người tải lên |
| `createdAt` | string | Thời điểm đính kèm ISO-8601 UTC |

### RequestDisputeSummary

Backend tính sẵn theo người đang gọi API, frontend không tự so giờ.

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `id` | number | Mã khiếu nại, dùng cho `POST /api/v1/disputes/{id}/response` |
| `reason` | string | Mã lý do (`NOT_AS_DESCRIBED`, `NO_SHOW`...) |
| `openedByMe` | boolean | Người xem là bên khiếu nại |
| `status` | string | `OPEN`, `AWAITING_RESPONSE`, `RESOLVED`, `DISMISSED` |
| `responseDueAt` | string? | Hạn giải trình ISO-8601 UTC |
| `respondedAt` | string? | Thời điểm bên bị khiếu nại đã giải trình |
| `canRespond` | boolean | `true` khi người xem là bên bị khiếu nại, chưa giải trình, khiếu nại chưa kết luận và còn trong hạn |

### RequestResponse

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `id` | number | Id của yêu cầu |
| `itemId` | number | Id bài đăng được xin / đề nghị đổi |
| `receiverId` | number | Id người gửi yêu cầu |
| `offeredItemId` | number? | Id bài đăng đề nghị đem đổi (SWAP) |
| `offeredItemReferencePrice` | number? | Giá tham khảo hiện tại, bằng đồng, của món đem đổi. Rỗng nếu không kèm món hoặc món chưa có giá |
| `offeredItemAreaId` | number? | Khu vực công khai của bài đăng được đem đổi. Rỗng nếu không kèm món hoặc không tra được bài |
| `type` | string | Loại **giao dịch**, `GIVE` hoặc `SWAP`. Lúc tạo bằng loại bài; đổi khi chủ bài chọn người hoặc đồng ý đề nghị đổi món trong chat |
| `itemOfferType` | string? | Hình thức **hiện tại** của bài chính, `GIVE` hoặc `SWAP`. Khác `type` khi người xin gửi chéo loại (CD-01) và chưa được chọn. `null` khi không tra được bài |
| `conversionFee` | number? | Phí chuyển sang Trao đổi theo ngưỡng của chủ bài. Bằng 0 nếu bài đã trả phí đăng, đang là `SWAP` hoặc mức phí bằng 0. `null` khi thiếu thông tin bài |
| `status` | string | Trạng thái (`PENDING`, `RESERVED`, `AWAITING_LOGISTICS`, `LOGISTICS_CONFIRMED`, `AWAITING_HANDOVER`, `COMPLETED`, ...) |
| `deliveryMethod` | string? | `IN_PERSON` hoặc `SHIPPING` |
| `meetingPlace` | string? | Địa điểm hẹn giao nhận |
| `meetingTime` | string? | Thời gian hẹn ISO-8601 UTC |
| `donorScheduleOkAt` | string? | Thời điểm chủ bài xác nhận lịch hẹn ISO-8601 UTC |
| `receiverScheduleOkAt` | string? | Thời điểm người nhận xác nhận lịch hẹn ISO-8601 UTC |
| `donorWaiverAt` | string? | Thời điểm chủ bài xác nhận cam kết trách nhiệm ISO-8601 UTC |
| `receiverWaiverAt` | string? | Thời điểm người nhận xác nhận cam kết trách nhiệm ISO-8601 UTC |
| `contactRevealedAt` | string? | Thời điểm mở thông tin liên lạc ISO-8601 UTC |
| `donorHandoverAt` | string? | Thời điểm người giao xác nhận đã giao ISO-8601 UTC |
| `receiverHandoverAt` | string? | Thời điểm người nhận xác nhận đã nhận ISO-8601 UTC |
| `completedAt` | string? | Thời điểm hoàn tất giao dịch ISO-8601 UTC |
| `complaintDeadline` | string? | Hạn khiếu nại = `completedAt` + `complaint_window_hours` (24 giờ, U08); `null` khi chưa hoàn tất. Thông báo `TRANSACTION_COMPLETED` gửi hai bên ghi `Bạn có 24 giờ, đến HH:mm dd/MM, để khiếu nại nếu có vấn đề.` |
| `cancelReason` | string? | Lý do huỷ, có tiền tố người huỷ `[Chủ bài] `, `[Người nhận] ` hoặc `[Hệ thống] `. Có khi `status = CANCELLED` |
| `createdAt` | string | Thời điểm tạo ISO-8601 UTC |
| `receiverName` | string? | Họ tên người gửi yêu cầu (có trong danh sách theo bài, danh sách của tôi và chi tiết). Có thể `null`. Không kèm email/số điện thoại (GN-04) |
| `itemTitle` | string? | Tiêu đề bài đăng được yêu cầu, có ở mọi API trả `RequestResponse` (kể cả khi bài đã `RESERVED` trở lên, lúc `GET /items/{id}` không còn cho người xin xem). `null` khi bài đã bị xoá |
| `itemImage` | string? | Ảnh đầu tiên của bài đăng, dạng `/api/v1/media/{id}`. `null` khi bài không có ảnh |
| `donorId` | number? | Id chủ bài đăng |
| `donorName` | string? | Họ tên chủ bài đăng. `null` khi tài khoản đã bị xoá. Không kèm email/số điện thoại (GN-04) |
| `offeredItemTitle` | string? | Tiêu đề món người xin đề nghị đổi (chỉ yêu cầu `SWAP`) |
| `receiverTrustStars` | number? | Số sao uy tín của người gửi yêu cầu (TrustStars: 1-5). Alias: `trustStars` (YC-06) |
| `receiverRank` | string? | Hạng uy tín của người gửi yêu cầu (`BRONZE`, `SILVER`, `GOLD`, `DIAMOND`). Alias: `rank` (YC-06) |
| `lastMessageAt` | string? | Thời điểm tin nhắn mới nhất trong hội thoại của giao dịch ISO-8601 UTC (U03). `null` khi chưa có tin nhắn nào |
| `disputeResponseDueAt` | string? | Hạn giải trình của khiếu nại đang mở thuộc giao dịch ISO-8601 UTC (U5-BE, D-04, GN-07). Chỉ có giá trị khi `status = DISPUTED`, các trạng thái khác luôn là `null`. FE dùng để hiển thị thời hạn giải trình |
| `disputes` | RequestDisputeSummary[]? | Khiếu nại sau hoàn tất và sự cố giao nhận của giao dịch nhìn từ phía người xem, cũ trước. Nếu giao dịch tiếp tục sau khi một hồ sơ được kết luận, sự cố mới có hồ sơ riêng. Không chứa báo cáo từ chối nhận. Có ở `GET /requests/{id}`, `GET /items/{itemId}/requests`, `GET /me/requests` và kết quả của `refuse-handover`, `handover-failed`. Nơi khác là `null`. Xem bảng `RequestDisputeSummary` |
| `refusalReport` | RequestDisputeSummary? | Báo cáo vi phạm khi một bên từ chối nhận (GN-07), nhìn từ phía người xem. Cùng dạng `RequestDisputeSummary`, `responseDueAt` luôn `null`, `canRespond = true` khi người xem là bên bị báo cáo, chưa giải trình và báo cáo chưa kết luận. Có ở cùng các nơi như `disputes`; `null` khi giao dịch không bị từ chối nhận |
| `donorAvatarUrl` | string? | Ảnh đại diện chủ bài, dạng `/api/v1/media/{id}`; `null` khi chưa có ảnh. Có ở mọi API trả `RequestResponse` |
| `receiverAvatarUrl` | string? | Ảnh đại diện người nhận, cùng quy ước với `donorAvatarUrl` |
| `disputeExpired` | boolean | `true` khi giao dịch đã hoàn tất và thời điểm hiện tại đã qua `complaintDeadline` (hết hạn khiếu nại); `false` trong mọi trường hợp khác, kể cả khi chưa hoàn tất. Backend tính từ `complaint_window_hours`, FE không tự so giờ |
| `handoverMedia` | array? | Ảnh giao nhận và ảnh khiếu nại (`RequestMediaResponse`: `mediaId`, `url`, `stage` = `HANDOVER`/`DISPUTE`, `uploadedBy`, `createdAt`), cũ trước. **Chỉ có ở `GET /requests/{id}`**; các danh sách và phản hồi thao tác trả `null` (xem riêng qua `GET /requests/{id}/media`) |

Các trường đã có từ trước và dùng cho màn Tiến trình giao dịch: `meetingTime`, `meetingPlace` (lịch giao nhận),
`completedAt` (thời điểm hoàn tất), `complaintDeadline` (hạn khiếu nại).

### ScheduleRequest

| Trường | Kiểu | Bắt buộc | Ràng buộc |
|---|---|---|---|
| `deliveryMethod` | string | Có | `IN_PERSON` hoặc `SHIPPING` |
| `meetingPlace` | string | Có | Tối đa 255 ký tự; quá giới hạn trả "Địa điểm tối đa 255 ký tự." |
| `meetingTime` | string | Có | Thời gian hẹn ISO-8601 UTC ở tương lai |
| `agreeToWaiver` | boolean | Có | Phải là `true` cho cả `IN_PERSON` và `SHIPPING` |

### CancelTransactionRequest

| Trường | Kiểu | Bắt buộc | Ràng buộc |
|---|---|---|---|
| `reason` | string | Có | 5 đến 500 ký tự (sau khi cắt khoảng trắng hai đầu nên dùng `maxLength = 500` ở client) |

### HandoverFailedRequest

| Trường | Kiểu | Bắt buộc | Ràng buộc |
|---|---|---|---|
| `reason` | string | Có | 5 đến 500 ký tự |
| `evidenceMediaIds` | number[] | Không | Id ảnh/video minh chứng đã tải lên |

### RefuseHandoverRequest

| Trường | Kiểu | Bắt buộc | Ràng buộc |
|---|---|---|---|
| `reason` | string | Có | 5 đến 1000 ký tự |
| `evidenceMediaIds` | number[] | Không | Id ảnh/video minh chứng đã tải lên |

### ConfirmLogisticsRequest

| Trường | Kiểu | Bắt buộc | Ràng buộc |
|---|---|---|---|
| `agreeToWaiver` | boolean | Có điều kiện | Phải là `true` nếu chưa cam kết cho lịch đang lưu |

### HandoverConfirmRequest

| Trường | Kiểu | Bắt buộc | Ràng buộc |
|---|---|---|---|
| `mediaIds` | number[] | Không | Danh sách ID ảnh/video minh chứng khi giao nhận (GN-10) |

### AttachMediaRequest

| Trường | Kiểu | Bắt buộc | Ràng buộc |
|---|---|---|---|
| `mediaIds` | number[] | Có | Danh sách ID tệp media đã tải lên (không được rỗng) |
| `stage` | string | Không | Giai đoạn ('HANDOVER' hoặc 'DISPUTE', mặc định 'HANDOVER') |

### RequestContactResponse

| Trường | Kiểu | Ý nghĩa |
|---|---|---|
| `userId` | number | Id người dùng đối tác |
| `fullName` | string | Họ tên hiển thị của đối tác |
| `email` | string | Email liên lạc của đối tác |
| `phone` | string | Số điện thoại của đối tác |

---

## Mã lỗi

| code | HTTP | Khi nào |
|---|---|---|
| `REQUEST_NOT_FOUND` | 404 | Không tìm thấy yêu cầu |
| `REQUEST_ITEM_NOT_FOUND` | 404 | Không tìm thấy bài đăng liên quan |
| `REQUEST_SELF_OFFER_NOT_ALLOWED` | 400 | Tự gửi yêu cầu cho bài của chính mình (YC-01), hoặc chọn chính bài đang xin làm món đề nghị (CD-01) |
| `REQUEST_LIMIT_EXCEEDED` | 400 | Vượt quá 5 yêu cầu đang chờ xử lý (YC-03) |
| `REQUEST_SWAP_OFFERED_ITEM_REQUIRED` | 400 | Thiếu món đề nghị khi gửi yêu cầu đổi đồ (BD-02) |
| `REQUEST_SCHEDULE_PAST_TIME` | 400 | Thời gian hẹn ở trong quá khứ |
| `REQUEST_WAIVER_REQUIRED` | 400 | Thiếu cam kết trách nhiệm giao nhận (GN-02) |
| `REQUEST_SCHEDULE_NOT_SET` | 400 | Chưa có thông tin lịch hẹn để xác nhận |
| `REQUEST_MEDIA_REQUIRED` | 400 | Danh sách ảnh/video minh chứng không được rỗng (GN-10) |
| `REQUEST_MEDIA_STAGE_INVALID` | 400 | Giai đoạn đính kèm minh chứng không hợp lệ |
| `REQUEST_ITEM_NOT_AVAILABLE` | 409 | Bài đăng không ở trạng thái sẵn sàng (chưa duyệt, đã trao đổi...) |
| `REQUEST_ITEM_CATEGORY_DISABLED` | 409 | Danh mục hoặc khu vực của bài đã bị tắt, bài không nhận yêu cầu mới |
| `REQUEST_ALREADY_EXISTS` | 409 | Đã có một yêu cầu đang hoạt động cho bài này (YC-03) |
| `REQUEST_SCHEDULE_LOCKED` | 409 | Lịch hẹn đã chốt và bị khoá (GN-03) |
| `REQUEST_CONTACT_NOT_REVEALED` | 409 | Chưa chốt lịch hẹn để xem thông tin liên lạc (GN-04) |
| `REQUEST_HANDOVER_ALREADY_CONFIRMED` | 409 | Bạn đã xác nhận giao nhận cho yêu cầu này rồi |
| `REQUEST_INVALID_STATE_TRANSITION` | 409 | Chuyển đổi trạng thái không hợp lệ theo sơ đồ |
| `REQUEST_OFFERED_ITEM_UNAVAILABLE` | 409 | Chọn người khi món đề nghị đổi không còn là của người gửi, không `APPROVED` hoặc đang ẩn |
| `REQUEST_ITEM_UNDER_REVIEW` | 409 | Chọn người khi bài đang chờ duyệt lại sau khi sửa |
| `REQUEST_MESSAGES_NOT_VIEWABLE` | 409 | Admin xem tin nhắn của giao dịch chưa có báo cáo hay khiếu nại (`GET /admin/requests/{id}/messages`, xem `admin.md`) |
| `REQUEST_OFFER_CHANGE_NOT_ALLOWED` | 409 | Đề nghị hoặc đồng ý đổi món trong chat khi giao dịch không còn là `GIVE` hoặc không ở `RESERVED` / `AWAITING_LOGISTICS` (xem `docs/api/chat.md`) |
| `REQUEST_FORBIDDEN` | 403 | Không có quyền thao tác trên yêu cầu này (hoặc người ngoài xem minh chứng) |
| `REQUEST_REFUSE_NOT_ALLOWED` | 403 | Chủ bài ở giao dịch Cho tặng bấm "Từ chối giao nhận" (GN-07) |


## Dành cho module khác: RequestQueryService

Không phải endpoint HTTP. Module khác đọc dữ kiện về Request qua `com.shareloop.request.service.RequestQueryService`
(read-only), không inject `RequestRepository`.

| Hàm | Người gọi | Ý nghĩa |
|-----|-----------|---------|
| `boolean hasReservedOrHigherRequest(long itemId)` | item | Bài đã có Request từ `RESERVED` trở lên |
| `boolean hasRequestedItem(long itemId, long userId)` | item (xem chi tiết bài) | Người dùng từng gửi Request tới bài, ở bất kỳ trạng thái nào |
| `boolean hasActiveDelivery(long userId)` | user | Người dùng đang có giao dịch `LOGISTICS_CONFIRMED` hoặc `AWAITING_HANDOVER` (TK-11) |
| `long countCompletedByUser(long userId)` | user (hồ sơ công khai) | Số Request `COMPLETED` người dùng tham gia, tính cả vai người nhận và chủ bài |
| `Map<Long, Instant> findCompletedAtByItemIds(Collection<Long> itemIds)` | item (bài `TRADED`) | `completed_at` theo id bài; bài là bài chính (`item_id`) hoặc món đề nghị (`offered_item_id`) đều tính. Bài chưa có Request `COMPLETED` không có trong map |

## Huỷ yêu cầu tới bài không còn chọn được (C1)

Khi bài hết hạn, bị ẩn (Admin ẩn, đủ ngưỡng báo cáo, kết luận báo cáo, khoá tài khoản chủ bài) hoặc bản sửa bị từ chối, mọi yêu cầu `PENDING` tới bài tự huỷ ngay. `cancel_reason` ghi đúng nguyên nhân ("Bài đã hết thời gian hiển thị", "Bài đang tạm ẩn", "Bài đã bị quản trị viên ẩn", "Chủ bài đang bị khoá tài khoản", "Bài đang được chủ bài chỉnh sửa và chưa được duyệt") và người xin nhận một thông báo `REQUEST_CANCELLED`.

- `RequestResponse.flags` (danh sách chuỗi, chỉ điền ở danh sách yêu cầu của một bài cho chủ bài, chỉ với yêu cầu `PENDING`): `OFFERED_ITEM_BUSY` khi món người xin mang đổi đang nằm trong giao dịch khác.
- `409 REQUEST_OFFERED_ITEM_IN_OTHER_TRANSACTION` ở `POST /requests/{id}/select` khi món mang đổi đang nằm trong một giao dịch khác.

## Bấm cùng lúc (C3)

- Khi chọn người nhận, server khoá dòng bài được xin rồi tới món mang đổi (bài chính trước, món đổi sau) trước khi kiểm tra và ghi. Hai chủ bài chọn cùng lúc hai yêu cầu dùng chung một món đổi thì chỉ một bên thành công, bên còn lại nhận `409 REQUEST_OFFERED_ITEM_IN_OTHER_TRANSACTION`.
- Database có unique index có điều kiện `ux_requests_active_offered_item` trên `requests(offered_item_id)` cho các giao dịch từ `RESERVED` tới `DISPUTED`.
- Mọi vi phạm ràng buộc duy nhất lọt tới tầng API trả `409 CONFLICT` với câu "Thao tác vừa được thực hiện ở nơi khác. Vui lòng tải lại trang." và log lỗi gốc ở mức WARN.

## Giới hạn giao dịch đang chạy của người nhận (C4)

Khoá cấu hình `max_active_transactions` (mặc định 5) đếm giao dịch của người đó ở vai người nhận với trạng thái `RESERVED`, `AWAITING_LOGISTICS`, `LOGISTICS_CONFIRMED`, `AWAITING_HANDOVER`.

- `POST /items/{id}/requests`: đủ ngưỡng thì `409 REQUEST_TOO_MANY_ACTIVE_TRANSACTIONS` ("Bạn đang có N giao dịch chưa xong. Hoàn tất bớt rồi gửi thêm yêu cầu").
- `POST /requests/{id}/select`: người nhận đủ ngưỡng thì `409 REQUEST_RECEIVER_TOO_BUSY` ("Người này đang có quá nhiều giao dịch chưa xong").
- `RequestResponse.flags` của yêu cầu `PENDING` có thêm `RECEIVER_TOO_BUSY` để chủ bài biết trước khi bấm chọn.

## Chống gửi rồi huỷ liên tục (C5)

- Người nhận tự huỷ yêu cầu đang chờ (`POST /requests/{id}/cancel`) thì phải chờ `request_resend_cooldown_hours` giờ (mặc định 24) mới gửi lại cho đúng bài đó. Gửi sớm hơn trả `409 REQUEST_RESEND_COOLDOWN` ("Bạn vừa huỷ yêu cầu cho bài này. Có thể gửi lại sau HH:mm dd/MM"), kèm `details.canResendAt`. Chỉ lần tự huỷ của người nhận mới tính, huỷ do hệ thống (bài hết hạn, bị ẩn, khoá tài khoản) thì không.
- Yêu cầu tự huỷ trong vòng `request_quiet_cancel_minutes` phút (mặc định 5) sau khi gửi thì không gửi `REQUEST_CANCELLED` cho chủ bài, và thông báo `NEW_REQUEST` của yêu cầu đó được đánh dấu đã đọc (không xoá). Lần huỷ này vẫn tính thời gian chờ gửi lại.

## Độ dài lý do huỷ (E2)

Cột `requests.cancel_reason` dài 600 ký tự (đủ cho lý do 500 ký tự của huỷ giao dịch, huỷ của Admin và sự cố giao nhận cộng tiền tố người huỷ). Lý do "Từ chối giao nhận" vẫn cho nhập tới 1000 ký tự: toàn văn lưu ở báo cáo (cột `reports.description`), còn `cancel_reason` chỉ lưu bản rút gọn ở ranh giới từ kèm "…". Việc rút gọn nằm ở `Request.cancel`, nên mọi đường ghi lý do huỷ đều được bảo vệ.

## Giảm số lượt gọi API (G2)

- `GET /api/v1/me/received-requests?status=A,B` (cần đăng nhập): mọi yêu cầu gửi tới các bài của người gọi trong một lần, mới nhất trước, cùng dạng `RequestResponse` như `GET /items/{id}/requests` (tên và uy tín người xin tra một lần cho mỗi người). `status` tuỳ chọn, nhiều giá trị cách nhau bằng dấu phẩy hoặc lặp tham số, bỏ trống là mọi trạng thái. Trang Tin nhắn dùng endpoint này thay cho gọi từng bài.
- `GET /admin/requests`: các bộ lọc `status`, `type`, `deliveryMethod`, `from`, `to` và việc sắp xếp, chia trang chạy trong SQL, chỉ dựng dòng cho trang hiện tại. Riêng `q` (khớp tên bài, tên người) và `stuck` (khoá tài khoản, giờ hẹn) vẫn lọc trong bộ nhớ vì dữ liệu nằm ở module khác. Contract và kết quả không đổi.


---

# Đợt 3 (23/11/2026): huỷ có xác nhận, dời lịch, nhắc hạn, giao hàng hai chiều

Các mục 16 đến 21 mô tả chi tiết luật đã ghi ở mục 10, 14, 15 và bảng vòng đời phía trên. Không thêm giá trị vào `RequestStatus`, mọi thứ lưu bằng cột trong `requests`.

## 16. Đề nghị huỷ có xác nhận (GN-06)

Cột: `cancel_requested_by`, `cancel_requested_at`, `cancel_request_code`, `cancel_request_reason` (tối đa 500 ký tự). Mã lý do (`CancelRequestCode`, nhãn tiếng Việt do backend giữ):

| Mã | Nhãn | Dùng khi |
|---|---|---|
| `BUSY` | Tôi bận đột xuất | Trước giờ hẹn |
| `NO_LONGER_NEEDED` | Tôi không còn nhu cầu | Trước giờ hẹn |
| `OTHER` | Lý do khác | Cả hai, bắt buộc có chữ từ 5 ký tự |
| `COUNTERPART_NO_SHOW` | Bên kia không đến điểm hẹn | Từ giờ hẹn, Gặp trực tiếp |
| `COUNTERPART_NOT_SHIPPED` | Bên kia chưa gửi hàng | Giao hàng quá hạn gửi |
| `CANNOT_CONTACT` | Không liên hệ được với bên kia | Từ giờ hẹn |

- `POST /api/v1/requests/{id}/cancel-request` body `{code, reason?}`: đề nghị huỷ **trước giờ hẹn** (Giao hàng: khi chưa chiều nào Đã gửi). Giao dịch chưa huỷ, bên kia được báo "<Tên> đề nghị huỷ giao dịch vì <lý do>. Bạn có đồng ý không? Hạn phản hồi <giờ>". Từ giờ hẹn trả `409 REQUEST_INVALID_STATE_TRANSITION`, mã lý do không hợp lệ trả `400 REQUEST_CANCEL_REASON_INVALID`, đã có đề nghị trả `409 REQUEST_CANCEL_REQUEST_PENDING`.
- `POST /requests/{id}/handover-failed` body `{code?, reason?, evidenceMediaIds?}` **đổi nghĩa**: trước giờ hẹn trả `409 REQUEST_BEFORE_MEETING_TIME`. Bên kia chưa bấm hoàn tất thì tạo đề nghị huỷ như trên (Giao hàng xem mục 18). Bên kia đã bấm hoàn tất thì giữ nhánh cũ: `DISPUTED` ngay và mở khiếu nại sự cố giao nhận. `reason` bắt buộc từ 5 ký tự khi `code` bỏ trống hoặc là `OTHER`.
- `POST /requests/{id}/cancel-request/accept`: bên kia đồng ý, giao dịch `CANCELLED`, không phạt ai, nhả bài chính và món đổi (`ItemService.releaseAfterCancel`), báo hai bên.
- `POST /requests/{id}/cancel-request/reject` body `{explanation, evidenceMediaIds?}`: không đồng ý, giải trình 5 đến 500 ký tự bắt buộc, ảnh không bắt buộc. Giao dịch sang `DISPUTED` và mở khiếu nại gồm lý do của hai bên (người đề nghị là người khiếu nại). Lý do khiếu nại là `NO_SHOW` khi đề nghị tố bên kia (`COUNTERPART_NO_SHOW`, `COUNTERPART_NOT_SHIPPED`, `CANNOT_CONTACT`), là `OTHER` khi không tố ai (`BUSY`, `NO_LONGER_NEEDED`, `OTHER`). Bên từ chối không bao giờ bị trừ sao chỉ vì từ chối, xem mục 14.
- `DELETE /requests/{id}/cancel-request`: người đề nghị rút lại trước khi bên kia phản hồi.
- Im lặng quá `cancel_request_response_hours` giờ (mặc định 24): job huỷ như "Đồng ý". Riêng lý do `COUNTERPART_NO_SHOW` hoặc `COUNTERPART_NOT_SHIPPED` thì sau khi huỷ tự mở báo cáo không đến hẹn nhắm vào bên im lặng cho Admin xem, không tự trừ sao.
- Bên kia bấm đã giao nhận xong khi có đề nghị huỷ đang chờ thì coi như không đồng ý (`DISPUTED`). Người đề nghị không bấm hoàn tất được khi còn đề nghị. Không có đồng thời đề nghị huỷ và đề nghị dời lịch (`409 REQUEST_RESCHEDULE_PENDING` hoặc `REQUEST_CANCEL_REQUEST_PENDING`).
- `GET /api/v1/admin/anomalies` có thêm `repeatedCancelers`, `cancelWindowDays`, `cancelThreshold`: người đề nghị huỷ từ `cancel_after_contact_alert_count` lần (mặc định 3) trong `cancel_after_contact_window_days` ngày (mặc định 30) sau khi đã thấy liên hệ và giao dịch đã huỷ vì đề nghị đó. Chỉ để Admin xem, không tự phạt.

## 17. Giới hạn giờ hẹn và dời lịch (GN-11)

- Giờ hẹn (Giao hàng: ngày gửi hàng dự kiến) xa nhất `meeting_max_days_ahead` ngày (mặc định 7) tính từ lúc đề xuất, kiểm ở `POST /schedule` và `POST /reschedule`. Vượt thì `400 REQUEST_SCHEDULE_TOO_FAR` với câu "Chỉ hẹn trong vòng <N> ngày tới".
- `POST /api/v1/requests/{id}/reschedule` body `{meetingTime, meetingPlace?}`: đề xuất giờ mới sau khi đã chốt. `POST .../reschedule/accept` và `POST .../reschedule/reject`: bên kia trả lời. Đồng ý thì đổi lịch, liên hệ vẫn mở, hai bên không cam kết lại, `reschedule_count` tăng. Từ chối hoặc hết hạn thì giữ lịch cũ. Hết hạn ở thời điểm sớm hơn giữa giờ hẹn cũ và lúc đề xuất cộng `cancel_request_response_hours` (Giao hàng chỉ tính theo hạn phản hồi).
- Tối đa `reschedule_max_count` lần (mặc định 2), chỉ tính lần được đồng ý, vượt thì `409 REQUEST_RESCHEDULE_LIMIT_REACHED`. Không dời được khi đã qua giờ hẹn, đã có bên bấm hoàn tất hoặc có chiều Đã gửi (`409 REQUEST_RESCHEDULE_NOT_ALLOWED`).
- Khi đồng ý dời lịch, máy chủ kiểm tra cả hạn phản hồi lẫn thời điểm mới. Nếu một trong hai mốc đã đến hoặc đã qua, trả `409 REQUEST_RESCHEDULE_EXPIRED` và giữ lịch cũ.
- Cột: `reschedule_proposed_by`, `reschedule_proposed_at`, `reschedule_meeting_time`, `reschedule_meeting_place`, `reschedule_count`.
- **Giao dịch kẹt (GN-12)**: Gặp trực tiếp qua giờ hẹn 24 giờ mà chưa ai bấm gì thì nhắc cả hai một lần (`HANDOVER_STALE_REMINDER`), qua `confirmed_stale_cancel_days` ngày (mặc định 3) thì tự huỷ, không phạt, nhả bài, báo hai bên. Giao hàng tính từ hạn gửi, xem mục 18.

Khi giao dịch gặp trực tiếp tiếp tục sau khi bác khiếu nại và giờ hẹn cũ đã qua, `resumedAfterMeeting` là `true`. Hai bên có thể đề nghị huỷ hoặc dời lịch theo số lần còn lại. Hạn trả lời đề nghị dời lịch tính từ lúc đề xuất theo `cancel_request_response_hours`. Khi chốt giờ mới, trường này trở về `false`.

## 18. Giao hàng hai chiều (GN-12)

Chiều 1: món chính, chủ bài gửi cho người nhận. Chiều 2: món đổi, người nhận gửi cho chủ bài, chỉ có ở Trao đổi. Cho tặng qua Giao hàng chỉ có chiều 1. Mỗi chiều có ba bước Chờ gửi, Đã gửi, Đã nhận. Ý nghĩa cột cũ khi Giao hàng: `receiver_handover_at` là người nhận đã nhận món chính (chiều 1), `donor_handover_at` là chủ bài đã nhận món đổi (chiều 2).

- Cột mới: `receiver_address`, `donor_address` (tối đa 255 ký tự), `donor_shipped_at`, `receiver_shipped_at`. Hai cột mã vận đơn cũ vẫn có trong cơ sở dữ liệu để giữ lịch sử. Migration chép `meeting_place` sang `receiver_address` cho giao dịch Giao hàng cũ, không tự suy ngày gửi.
- `POST /requests/{id}/schedule`: `meetingPlace` chỉ bắt buộc khi `IN_PERSON`, thêm `shippingAddress` (địa chỉ nhận hàng của chính người gọi). `POST /confirm-logistics` thêm `shippingAddress`. Cho tặng chỉ cần địa chỉ người nhận, Trao đổi cần cả hai, thiếu thì `400 REQUEST_SHIPPING_ADDRESS_REQUIRED`. Đổi địa chỉ của mình trước khi chốt thì xác nhận của bên kia bị xoá. Với Giao hàng, `meetingTime` là "Ngày gửi hàng dự kiến" và `meetingPlace` không dùng.
- **Địa chỉ chỉ hiện cho bên kia sau khi chốt lịch** (giống thông tin liên hệ), địa chỉ của chính mình luôn hiện. `receiverAddressProvided` và `donorAddressProvided` luôn cho biết đã nhập hay chưa, kể cả khi nội dung bị ẩn. Admin thấy đủ.
- `POST /api/v1/requests/{id}/shipment` body `{mediaIds}`: bên gửi báo đã gửi và đính kèm ảnh biên nhận. Cả hai hình thức đều cần ít nhất một ảnh biên nhận hợp lệ do người gửi tải lên. Ảnh riêng tư được xem qua `GET /requests/{id}/media/{mediaId}`. Lần gửi đầu chuyển `LOGISTICS_CONFIRMED` sang `AWAITING_HANDOVER`. Đã gửi rồi thì `409 REQUEST_LEG_ALREADY_SHIPPED`, không có chiều để gửi thì `409 REQUEST_LEG_NOT_APPLICABLE`. Nếu bên nhận đang có đề nghị huỷ "chưa gửi hàng" cho đúng chiều này thì đề nghị tự rút. API bỏ qua trường `trackingCode` nếu ứng dụng cũ vẫn gửi lên.
- `POST /requests/{id}/confirm-handover` khi Giao hàng nghĩa là "Tôi đã nhận được hàng" cho chiều mình nhận, chỉ sau khi chiều đó Đã gửi (`409 REQUEST_LEG_NOT_SHIPPED`). Hoàn tất khi mọi chiều cần có đều Đã nhận.
- `handover-failed` với Cho tặng qua giao hàng, tính theo chiều người báo nhận: chiều Đã gửi, hoặc chiều kia đã Đã nhận, thì `DISPUTED` ngay (nội dung ghi món đồ của chiều giao hàng, bên kia có `response_window_hours` giờ giải trình). Chiều chưa gửi và chưa quá hạn gửi thì `409 REQUEST_SEND_DEADLINE_NOT_PASSED` ("Bên kia chưa gửi hàng, hạn gửi đến <ngày>"). Chiều chưa gửi và quá hạn gửi thì tạo đề nghị huỷ `COUNTERPART_NOT_SHIPPED`. Câu huỷ ghi rõ "Món <tên> đã được gửi, hai bên liên hệ để hoàn trả" khi chiều kia đã gửi.
- `refuse-handover` dùng được cho bên nhận của mỗi chiều sau khi chiều đó Đã gửi. Với Trao đổi, bài của món người từ chối đã gửi cũng được giữ ẩn đến khi chủ món xác nhận nhận lại. Món họ chưa gửi vẫn được mở lại.
- Với Cho tặng qua giao hàng và lịch cũ đang chuyển tiếp, hạn gửi = ngày gửi dự kiến cộng `shipping_send_deadline_days` (mặc định 3), trả ở `sendDeadlineAt`.
- Với Cho tặng qua giao hàng, tác vụ tự ghi nhận đã nhận sau `auto_confirm_days_shipping` ngày kể từ lúc nộp biên nhận. Chưa gửi và quá hạn gửi cộng `confirmed_stale_cancel_days` ngày thì tự huỷ.

- Giao dịch cho tặng đã gửi nhưng thiếu biên nhận trả `giftReceiptRequired: true` và chưa có hạn tự nhận. Chủ bài bổ sung ảnh qua `POST /api/v1/requests/{id}/shipment/receipt` với `{mediaIds}`. Giờ gửi cũ được giữ lại. Người nhận vẫn có thể xác nhận đã nhận hàng. Chỉ chủ bài của giao dịch đang chờ nhận và thiếu biên nhận được bổ sung.
- Thiếu ảnh trả `400 REQUEST_SHIPMENT_RECEIPT_REQUIRED`. Ảnh người khác tải lên, đã được dùng hoặc không hợp lệ bị từ chối theo mã lỗi của module media.

### Trao đổi qua giao hàng

- Gọi `schedule`, `confirm-logistics`, `reschedule` hoặc `reschedule/accept` để đề xuất hay chốt lịch. Máy chủ kiểm tra mọi ngày theo múi giờ Việt Nam, mặc định 08:30–12:00 hoặc 13:30–17:00, cách hiện tại ít nhất 60 phút. Khi chốt lịch, áp dụng lại quy tắc theo loại hiện tại của giao dịch. Sai khung giờ trả `400 REQUEST_EXCHANGE_SHIPPING_HOURS`, sát giờ trả `400 REQUEST_EXCHANGE_SHIPPING_TOO_SOON`.
- `POST /requests/{id}/shipment` yêu cầu `mediaIds` chứa ít nhất một ảnh biên nhận hợp lệ. Thiếu ảnh trả `400 REQUEST_SHIPMENT_RECEIPT_REQUIRED`. Sau khi chốt lịch, chỉ chấp nhận từ `exchangeShippingWindowStart` đến trước `sendDeadlineAt` (giờ hẹn). Ngoài khung trả `409 REQUEST_EXCHANGE_SHIPPING_WINDOW_CLOSED`. Ảnh riêng tư xem qua chi tiết giao dịch và API ảnh hiện có.
- Tác vụ chạy mỗi 5 phút, nhắc khi mở khung và xử lý lúc đến hạn. Cả hai đã gửi tiếp tục giao nhận. Cả hai chưa gửi thì huỷ và mở lại hai bài. Chỉ một bên gửi thì huỷ giao dịch, giữ ẩn hai bài và mở hồ sơ sự cố cho bên còn lại. Bài của bên đã gửi vẫn ẩn cho đến khi chủ món xác nhận nhận lại. Xem [cách xử lý hồ sơ](report.md#sự-cố-do-hết-khung-gửi-của-trao-đổi-qua-giao-hàng).
- Khi giao dịch đang diễn ra và có lượt gửi, `handover-failed` mở tranh chấp. Tác vụ xử lý quá giờ chỉ chạy với giao dịch đang chờ gửi hoặc chờ giao nhận.
- Chỉ tự hoàn tất khi đã gửi cả hai chiều, có đúng một lượt xác nhận nhận hàng và không có báo cáo. Tính 7 ngày mặc định từ mốc muộn nhất của hai lượt gửi và lượt nhận đầu tiên.
- Migration dùng khung mới cho lịch cũ đang diễn ra, còn ít nhất 1 tiếng chuẩn bị và nằm trong giờ hợp lệ. Lịch cũ còn lại giữ xác nhận đã có, tiếp tục nộp ảnh và xác nhận theo hạn gửi cũ cho đến khi có lịch mới hợp lệ. Không mở khiếu nại hồi tố chỉ vì thiếu xác nhận trong khung chưa áp dụng.

### Xác nhận hoàn trả sau khi huỷ giao dịch giao hàng

- `POST /api/v1/requests/{id}/confirm-return` không cần nội dung. Chủ món xác nhận đã nhận lại món mình gửi. Máy chủ xác định chiều gửi theo người gọi và kiểm tra giao dịch đã huỷ, món đã gửi và bài đang được giữ ẩn cho đúng giao dịch.
- Trả `RequestResponse` với `awaitingShipmentReturn: false` khi mở lại thành công. Trả `409 REQUEST_RETURN_NOT_AVAILABLE` nếu sai chiều, đã xử lý, bài còn bị giữ vì báo cáo hoặc không đủ điều kiện. Người ngoài giao dịch nhận `403 REQUEST_FORBIDDEN`.
- `awaitingShipmentReturn` cho biết bài của người xem đang chờ xác nhận hoàn trả. Mốc tự mở chỉ áp dụng cho món chưa gửi sau khi quản trị viên bác khiếu nại hết khung gửi. Món đã đổi chủ vẫn ẩn.

## 19. Các trường mới của RequestResponse (JSON phẳng)

Bốn nhóm gộp bằng `@JsonUnwrapped`, tên trường nằm cùng cấp với trường cũ (trường cũ không đổi):

- Đề nghị huỷ đang chờ: `cancelRequestedBy`, `cancelRequestedAt`, `cancelRequestCode`, `cancelRequestLabel`, `cancelRequestReason`.
- Dời lịch: `rescheduleProposedBy`, `rescheduleProposedAt`, `rescheduleMeetingTime`, `rescheduleMeetingPlace`, `rescheduleCount`.
- Giao hàng: `receiverAddress`, `donorAddress`, `receiverAddressProvided`, `donorAddressProvided`, `donorShippedAt`, `receiverShippedAt`, `exchangeShippingWindowStart`, `exchangeShippingUnsentLeg` (chiều chưa xác nhận lúc hệ thống huỷ), `donorItemReopenAt`, `receiverItemReopenAt`.
- Mốc hạn do backend tính (GN-13): `autoCancelAt`, `autoConfirmAt`, `cancelRequestExpiresAt`, `rescheduleExpiresAt`, `sendDeadlineAt` (chỉ Giao hàng), `leg1AutoReceiveAt`, `leg2AutoReceiveAt`. Giữ `complaintDeadline`. FE không tự cộng ngày.
- Với Cho tặng qua giao hàng, tác vụ tạm dừng khi giao dịch có khiếu nại `OPEN` hoặc `AWAITING_RESPONSE`. Sau khi giao dịch tiếp tục, hạn tự ghi nhận đã nhận tính từ mốc muộn hơn giữa lúc nộp biên nhận và lúc giao dịch tiếp tục.

`GET /api/v1/admin/requests/{id}` thêm `cancelRequest` (`state`: `PENDING`, `ACCEPTED`, `REJECTED`), `reschedule`, `shippingLegs` (mỗi chiều có địa chỉ, ngày gửi, ngày nhận, bước), `deadlines` (cùng bảy mốc ở trên) và `autoConfirmed`. Dòng thời gian thêm các mốc đề nghị huỷ, dời lịch, gửi và nhận. `GET /api/v1/admin/requests` thêm `labels` ("Đang chờ phản hồi đề nghị huỷ", "Chờ gửi hàng", "Một bên đã nhận", "Quá hạn gửi hàng") và hai bộ lọc `pendingCancel`, `sendOverdue`.

## 20. Mã lỗi mới

`REQUEST_BEFORE_MEETING_TIME`, `REQUEST_CANCEL_REQUEST_PENDING`, `REQUEST_CANCEL_REQUEST_NOT_FOUND`, `REQUEST_CANCEL_REASON_INVALID`, `REQUEST_SCHEDULE_TOO_FAR`, `REQUEST_RESCHEDULE_LIMIT_REACHED`, `REQUEST_RESCHEDULE_NOT_ALLOWED`, `REQUEST_RESCHEDULE_PENDING`, `REQUEST_RESCHEDULE_NOT_FOUND`, `REQUEST_SHIPPING_ADDRESS_REQUIRED`, `REQUEST_LEG_NOT_SHIPPED`, `REQUEST_LEG_ALREADY_SHIPPED`, `REQUEST_LEG_NOT_APPLICABLE`, `REQUEST_SEND_DEADLINE_NOT_PASSED`, `REQUEST_NOT_SHIPPING`, `REQUEST_ITEM_OUTCOMES_REQUIRED` (xem `docs/api/report.md`). Module report thêm `REPORT_PENALIZED_USER_INVALID`.

## 21. Khoá dòng

Các thao tác mới và các hàm đổi trạng thái sau khi chốt lịch (đề nghị huỷ, dời lịch, gửi hàng, `confirm-handover`, `handover-failed`, các việc nền) đọc giao dịch bằng `RequestRepository.findByIdForUpdate` (khoá `PESSIMISTIC_WRITE`) để hai bên bấm cùng lúc không đè nhau: đúng một thao tác thắng, thao tác còn lại nhận 409.
