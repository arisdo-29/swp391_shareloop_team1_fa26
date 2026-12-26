package com.shareloop.request.service;

import com.shareloop.item.dto.ItemSummary;
import com.shareloop.item.service.ItemQueryService;
import com.shareloop.item.service.ItemService;
import com.shareloop.notification.service.NotificationService;
import com.shareloop.report.service.ReportService;
import com.shareloop.reputation.service.ReputationService;
import com.shareloop.request.entity.Request;
import com.shareloop.request.entity.RequestStatus;
import com.shareloop.request.event.RequestNegotiationEndedEvent;
import com.shareloop.request.repository.RequestRepository;
import com.shareloop.setting.ConfigKey;
import com.shareloop.setting.service.ConfigService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Service xử lý các tác vụ nền tự động theo vòng đời Request (Milestone R4, Issue #109):
 * <ul>
 *   <li>Huỷ tự động các yêu cầu PENDING quá hạn (YC-05, TD-02).</li>
 *   <li>Huỷ tự động các yêu cầu RESERVED/AWAITING_LOGISTICS quá hạn chưa chốt lịch và đóng chat (GN-05, TD-02, CH-01).</li>
 *   <li>Tự động hoàn tất (COMPLETED) khi một bên đã xác nhận giao nhận mà bên kia im lặng quá hạn (GN-09).</li>
 * </ul>
 */
@Service
public class RequestJobService {

    private static final Logger log = LoggerFactory.getLogger(RequestJobService.class);

    // Xử lý theo lô nhỏ tối đa 100 bản ghi / lượt (Mục Q, tương tự ItemExpiryService).
    private static final int BATCH_SIZE = 100;

    private final RequestRepository requestRepository;
    private final ItemService itemService;
    private final NotificationService notificationService;
    private final ConfigService configService;
    private final ReputationService reputationService;
    private final ItemQueryService itemQueryService;
    private final JdbcClient jdbcClient;
    private final TransactionTemplate transactionTemplate;
    private final ReportService reportService;
    private final ApplicationEventPublisher eventPublisher;
    private final ItemReopenedNotifier itemReopenedNotifier;

    // Dạng 9 tham số (chưa có ApplicationEventPublisher, ItemReopenedNotifier) để test đang gọi vẫn compile.
    public RequestJobService(
            RequestRepository requestRepository,
            ItemService itemService,
            NotificationService notificationService,
            ConfigService configService,
            ReputationService reputationService,
            ItemQueryService itemQueryService,
            JdbcClient jdbcClient,
            TransactionTemplate transactionTemplate,
            ReportService reportService) {
        this(
                requestRepository,
                itemService,
                notificationService,
                configService,
                reputationService,
                itemQueryService,
                jdbcClient,
                transactionTemplate,
                reportService,
                null,
                null);
    }

    @Autowired
    public RequestJobService(
            RequestRepository requestRepository,
            ItemService itemService,
            NotificationService notificationService,
            ConfigService configService,
            @Autowired(required = false) ReputationService reputationService,
            @Autowired(required = false) ItemQueryService itemQueryService,
            @Autowired(required = false) JdbcClient jdbcClient,
            TransactionTemplate transactionTemplate,
            @Autowired(required = false) ReportService reportService,
            @Autowired(required = false) ApplicationEventPublisher eventPublisher,
            @Autowired(required = false) ItemReopenedNotifier itemReopenedNotifier) {
        this.requestRepository = requestRepository;
        this.itemService = itemService;
        this.notificationService = notificationService;
        this.configService = configService;
        this.reputationService = reputationService;
        this.itemQueryService = itemQueryService;
        this.jdbcClient = jdbcClient;
        this.transactionTemplate = transactionTemplate;
        this.reportService = reportService;
        this.eventPublisher = eventPublisher;
        this.itemReopenedNotifier = itemReopenedNotifier;
    }

    /**
     * Tự động huỷ các yêu cầu PENDING quá hạn do chủ bài chưa chọn (YC-05, TD-02).
     *
     * @param now thời điểm hiện tại
     * @return số lượng yêu cầu đã huỷ
     */
    public int expirePendingRequests(Instant now) {
        int pendingDays = configService.getInt(ConfigKey.REQUEST_PENDING_DAYS);
        Instant cutoff = now.minus(pendingDays, ChronoUnit.DAYS);

        int count = 0;
        long lastSeenId = 0;
        Pageable pageable = PageRequest.of(0, BATCH_SIZE);
        List<Request> batch =
                requestRepository.findByStatusAndCreatedAtBefore(RequestStatus.PENDING, cutoff, lastSeenId, pageable);
        while (!batch.isEmpty()) {
            for (Request request : batch) {
                if (processInOwnTransaction(() -> expirePendingInTransaction(request.getId(), cutoff))) {
                    count++;
                }
            }
            lastSeenId = batch.get(batch.size() - 1).getId();
            batch = requestRepository.findByStatusAndCreatedAtBefore(
                    RequestStatus.PENDING, cutoff, lastSeenId, pageable);
        }
        return count;
    }

    /**
     * Tự động huỷ các yêu cầu RESERVED hoặc AWAITING_LOGISTICS quá chat_open_days ngày chưa chốt lịch (GN-05, TD-02, CH-01).
     * Đóng khung chat (do Request sang CANCELLED) và nhả bài đăng về APPROVED qua ItemService.release.
     *
     * @param now thời điểm hiện tại
     * @return số lượng yêu cầu đã huỷ
     */
    public int expireSilentReservedRequests(Instant now) {
        int chatDays = configService.getInt(ConfigKey.CHAT_OPEN_DAYS);
        Instant cutoff = now.minus(chatDays, ChronoUnit.DAYS);

        int count = 0;
        long lastSeenId = 0;
        Pageable pageable = PageRequest.of(0, BATCH_SIZE);
        List<Request> batch = requestRepository.findSilentReservedRequests(cutoff, lastSeenId, pageable);
        while (!batch.isEmpty()) {
            for (Request request : batch) {
                if (processInOwnTransaction(() -> expireSilentReservedInTransaction(request.getId(), cutoff))) {
                    count++;
                }
            }
            lastSeenId = batch.get(batch.size() - 1).getId();
            batch = requestRepository.findSilentReservedRequests(cutoff, lastSeenId, pageable);
        }
        return count;
    }

    /**
     * Tự động xác nhận hoàn tất giao dịch (COMPLETED) khi một bên đã xác nhận mà bên kia im lặng quá hạn (GN-09).
     * Gặp trực tiếp dùng auto_confirm_days (3 ngày), Giao hàng dùng auto_confirm_days_shipping (7 ngày) vì người gửi
     * bấm hoàn tất ngay lúc gửi hàng, còn hàng cần thời gian vận chuyển.
     *
     * @param now thời điểm hiện tại
     * @return số lượng yêu cầu đã tự động hoàn tất
     */
    public int autoConfirmHandoverRequests(Instant now) {
        // Chỉ Gặp trực tiếp: Giao hàng tự hoàn tất theo từng chiều ở RequestDeadlineJobService (GN-12)
        int inPersonDays = configService.getInt(ConfigKey.AUTO_CONFIRM_DAYS);
        Instant inPersonCutoff = now.minus(inPersonDays, ChronoUnit.DAYS);

        int count = 0;
        long lastSeenId = 0;
        Pageable pageable = PageRequest.of(0, BATCH_SIZE);
        List<Request> batch = requestRepository.findOverdueHandoverRequests(inPersonCutoff, lastSeenId, pageable);
        while (!batch.isEmpty()) {
            for (Request request : batch) {
                if (processInOwnTransaction(
                        () -> autoConfirmInTransaction(request.getId(), inPersonCutoff, inPersonDays, now))) {
                    count++;
                }
            }
            lastSeenId = batch.get(batch.size() - 1).getId();
            batch = requestRepository.findOverdueHandoverRequests(inPersonCutoff, lastSeenId, pageable);
        }
        return count;
    }

    private boolean expirePendingInTransaction(long requestId, Instant cutoff) {
        Request request = requestRepository.findById(requestId).orElse(null);
        if (request == null) {
            return false;
        }

        if (request.getStatus() != RequestStatus.PENDING
                || !request.getCreatedAt().isBefore(cutoff)) {
            return false;
        }

        request.cancel(Request.CANCEL_BY_SYSTEM + "Hết hạn do chủ bài chưa chọn");
        requestRepository.save(request);
        int pendingDays = configService.getInt(ConfigKey.REQUEST_PENDING_DAYS);

        notificationService.notify(
                request.getReceiverId(),
                "REQUEST_EXPIRED",
                "Yêu cầu hết hạn",
                "Yêu cầu giao dịch của bạn đã tự động hết hạn do chủ bài không phản hồi trong " + pendingDays
                        + " ngày.",
                "/items/" + request.getItemId());

        return true;
    }

    private boolean expireSilentReservedInTransaction(long requestId, Instant cutoff) {
        Request request = requestRepository.findByIdForUpdate(requestId).orElse(null);
        if (request == null) {
            return false;
        }

        boolean validStatus = request.getStatus() == RequestStatus.RESERVED
                || request.getStatus() == RequestStatus.AWAITING_LOGISTICS;
        if (!validStatus
                || request.getReservedAt() == null
                || !request.getReservedAt().isBefore(cutoff)) {
            return false;
        }

        int chatDays = configService.getInt(ConfigKey.CHAT_OPEN_DAYS);
        request.cancel(Request.CANCEL_BY_SYSTEM + "Huỷ tự động do quá hạn " + chatDays + " ngày không chốt lịch");
        requestRepository.save(request);

        // Module chat tự huỷ đề nghị đổi món còn PENDING, chạy trong cùng transaction của lần huỷ này.
        if (eventPublisher != null) {
            eventPublisher.publishEvent(new RequestNegotiationEndedEvent(request.getId()));
        }

        // Nhả giữ chỗ bài đăng về APPROVED (GN-05, TD-02)
        itemService.releaseAfterCancel(request.getItemId(), request.getReservedAt());
        if (request.getOfferedItemId() != null) {
            itemService.releaseIfReservedAfterCancel(request.getOfferedItemId(), request.getReservedAt());
        }
        // Bài mở lại: báo những người từng bị từ chối ở bài này (cùng hàm với các đường huỷ ở RequestService).
        if (itemReopenedNotifier != null) {
            itemReopenedNotifier.notifyRejectedRequesters(request.getItemId(), request.getReceiverId());
        }

        Long donorId = findDonorId(request.getItemId());
        if (donorId != null) {
            notificationService.notify(
                    donorId,
                    "REQUEST_CANCELLED",
                    "Giao dịch bị huỷ tự động",
                    "Giao dịch đã tự động huỷ do quá " + chatDays + " ngày không chốt lịch hẹn. Bài đăng đã mở lại.",
                    "/items/" + request.getItemId());
        }
        notificationService.notify(
                request.getReceiverId(),
                "REQUEST_CANCELLED",
                "Giao dịch bị huỷ tự động",
                "Giao dịch đã tự động huỷ do quá " + chatDays + " ngày không chốt lịch hẹn.",
                "/items/" + request.getItemId());

        return true;
    }

    private boolean autoConfirmInTransaction(long requestId, Instant cutoff, int autoConfirmDays, Instant now) {
        // Danh sách ứng viên có thể đã cũ. Đọc lại dưới khoá trong transaction xử lý riêng của giao dịch.
        Request request = requestRepository.findByIdForUpdate(requestId).orElse(null);
        if (request == null) {
            return false;
        }

        // Giao hàng tự hoàn tất theo từng chiều ở RequestDeadlineJobService (GN-12), việc này chỉ cho Gặp trực tiếp
        if (request.getStatus() != RequestStatus.AWAITING_HANDOVER
                || request.isShipping()
                || request.isResumedAfterMeeting()
                || request.hasPendingCancelRequest()
                || request.hasPendingReschedule()) {
            return false;
        }

        boolean donorOverdue = request.getDonorHandoverAt() != null
                && request.getReceiverHandoverAt() == null
                && request.getDonorHandoverAt().isBefore(cutoff);
        boolean receiverOverdue = request.getReceiverHandoverAt() != null
                && request.getDonorHandoverAt() == null
                && request.getReceiverHandoverAt().isBefore(cutoff);

        if (!donorOverdue && !receiverOverdue) {
            return false;
        }

        // Chỉ tự hoàn tất khi giao dịch không có report (GN-09)
        if (reportService != null && reportService.hasReportForRequest(request.getId())) {
            return false;
        }

        request.autoConfirm(now);
        requestRepository.save(request);

        // Chuyển bài đăng sang TRADED (GN-09, #94)
        itemService.markTraded(request.getItemId());
        if ("SWAP".equalsIgnoreCase(request.getType()) && request.getOfferedItemId() != null) {
            itemService.markTraded(request.getOfferedItemId());
        }

        // Cộng điểm tích luỹ nếu có module Reputation (BC-12, UT-02, UT-05)
        if (reputationService != null) {
            reputationService.onCompleted(request.getId());
        }

        // Hai câu khác nhau (GN-13): bên đã bấm biết vì sao hoàn tất, bên im lặng biết mình còn quyền khiếu nại tới lúc
        // nào
        int complaintHours = configService.getInt(ConfigKey.COMPLAINT_WINDOW_HOURS);
        Instant completedAt = request.getCompletedAt() != null ? request.getCompletedAt() : now;
        Instant complaintDeadline = ComplaintWindow.deadline(completedAt, complaintHours);
        Long donorId = findDonorId(request.getItemId());
        boolean receiverSilent = request.getDonorHandoverAt() != null;
        Long silentUserId = receiverSilent ? Long.valueOf(request.getReceiverId()) : donorId;
        Long confirmedUserId = receiverSilent ? donorId : Long.valueOf(request.getReceiverId());
        String link = "/requests/" + request.getId();
        if (silentUserId != null) {
            notificationService.notify(
                    silentUserId,
                    "TRANSACTION_COMPLETED",
                    "Giao dịch đã tự động hoàn tất",
                    "Giao dịch đã tự hoàn tất vì bạn không phản hồi trong " + autoConfirmDays
                            + " ngày. Bạn có thể khiếu nại tới " + VietnamTime.format(complaintDeadline) + ".",
                    link);
        }
        if (confirmedUserId != null) {
            notificationService.notify(
                    confirmedUserId,
                    "TRANSACTION_COMPLETED",
                    "Giao dịch đã hoàn tất",
                    "Giao dịch đã hoàn tất vì " + findUserName(silentUserId) + " không phản hồi trong "
                            + autoConfirmDays + " ngày. "
                            + ComplaintWindow.sentence(complaintHours, complaintDeadline),
                    link);
        }

        return true;
    }

    private boolean processInOwnTransaction(TransactionSupplier action) {
        try {
            Boolean result = transactionTemplate.execute(status -> action.execute());
            return Boolean.TRUE.equals(result);
        } catch (RuntimeException exception) {
            log.warn(
                    "Request background processing failed in individual transaction, skipping: {}",
                    exception.getMessage(),
                    exception);
            return false;
        }
    }

    // Tên người dùng cho câu thông báo; không tra được thì nói "Đối phương".
    private String findUserName(Long userId) {
        if (jdbcClient == null || userId == null) {
            return "Đối phương";
        }
        return jdbcClient
                .sql("SELECT full_name FROM users WHERE id = :id")
                .param("id", userId)
                .query(String.class)
                .optional()
                .orElse("Đối phương");
    }

    private Long findDonorId(long itemId) {
        if (itemQueryService != null) {
            try {
                ItemSummary summary = itemQueryService.getSummary(itemId);
                if (summary != null) {
                    return summary.donorId();
                }
            } catch (Exception ignored) {
            }
        }
        if (jdbcClient != null) {
            return jdbcClient
                    .sql("SELECT donor_id FROM items WHERE id = :id AND is_deleted = false")
                    .param("id", itemId)
                    .query(Long.class)
                    .optional()
                    .orElse(null);
        }
        return null;
    }

    @FunctionalInterface
    private interface TransactionSupplier {
        boolean execute();
    }
}
