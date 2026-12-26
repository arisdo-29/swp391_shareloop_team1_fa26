package com.shareloop.request.service;

import com.shareloop.audit.ActivityType;
import com.shareloop.audit.service.ActivityLogService;
import com.shareloop.common.exception.BusinessException;
import com.shareloop.item.ItemErrorCode;
import com.shareloop.item.dto.ItemCardDto;
import com.shareloop.item.dto.ItemSummary;
import com.shareloop.item.entity.OfferType;
import com.shareloop.item.event.ItemUnavailableEvent;
import com.shareloop.item.service.ItemQueryService;
import com.shareloop.item.service.ItemQueryService.OfferedItemDetails;
import com.shareloop.item.service.ItemService;
import com.shareloop.media.MediaErrorCode;
import com.shareloop.media.service.MediaService;
import com.shareloop.notification.service.NotificationService;
import com.shareloop.report.dto.RequestDisputeSummary;
import com.shareloop.report.service.ReportService;
import com.shareloop.reputation.dto.ReputationSummary;
import com.shareloop.reputation.entity.Rank;
import com.shareloop.reputation.service.ReputationService;
import com.shareloop.request.RequestErrorCode;
import com.shareloop.request.dto.CancelRequestRequest;
import com.shareloop.request.dto.CancelTransactionRequest;
import com.shareloop.request.dto.ConfirmLogisticsRequest;
import com.shareloop.request.dto.CreateRequest;
import com.shareloop.request.dto.HandoverConfirmRequest;
import com.shareloop.request.dto.HandoverFailedRequest;
import com.shareloop.request.dto.ItemDisputeOutcome;
import com.shareloop.request.dto.OpenItemTransaction;
import com.shareloop.request.dto.RefuseHandoverRequest;
import com.shareloop.request.dto.RejectCancelRequest;
import com.shareloop.request.dto.RequestChatContext;
import com.shareloop.request.dto.RequestContactResponse;
import com.shareloop.request.dto.RequestItemInfo;
import com.shareloop.request.dto.RequestMediaResponse;
import com.shareloop.request.dto.RequestResponse;
import com.shareloop.request.dto.RescheduleRequest;
import com.shareloop.request.dto.ScheduleRequest;
import com.shareloop.request.dto.ShipmentRequest;
import com.shareloop.request.dto.ShippingInfo;
import com.shareloop.request.entity.CancelRequestCode;
import com.shareloop.request.entity.Request;
import com.shareloop.request.entity.RequestMediaMapping;
import com.shareloop.request.entity.RequestStatus;
import com.shareloop.request.event.CancelRequestRejectedEvent;
import com.shareloop.request.event.HandoverIssueReportedEvent;
import com.shareloop.request.event.NotAsDescribedReportedEvent;
import com.shareloop.request.event.RequestNegotiationEndedEvent;
import com.shareloop.request.event.ScheduleSavedEvent;
import com.shareloop.request.event.SilentCancelRequestReportedEvent;
import com.shareloop.request.mapper.RequestMapper;
import com.shareloop.request.repository.RequestMediaRepository;
import com.shareloop.request.repository.RequestRepository;
import com.shareloop.setting.ConfigKey;
import com.shareloop.setting.service.ConfigService;
import com.shareloop.user.dto.ContactInfo;
import com.shareloop.user.service.UserService;
import com.shareloop.wallet.entity.CreditTxType;
import com.shareloop.wallet.service.CreditService;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Service quản lý yêu cầu giao dịch (Request) và state machine.
 */
@Service
public class RequestService {

    // Giao dịch đang mở của một bài: từ lúc được chọn tới trước khi kết thúc, kể cả đang tranh chấp (F1).
    private static final Set<RequestStatus> OPEN_TRANSACTION_STATUSES = Set.of(
            RequestStatus.RESERVED,
            RequestStatus.AWAITING_LOGISTICS,
            RequestStatus.LOGISTICS_CONFIRMED,
            RequestStatus.AWAITING_HANDOVER,
            RequestStatus.DISPUTED);

    // Giao dịch đang chạy của người nhận, tính vào giới hạn max_active_transactions (C4).
    private static final Set<RequestStatus> RUNNING_STATUSES = Set.of(
            RequestStatus.RESERVED,
            RequestStatus.AWAITING_LOGISTICS,
            RequestStatus.LOGISTICS_CONFIRMED,
            RequestStatus.AWAITING_HANDOVER);

    // Lý do ghi khi người nhận tự huỷ yêu cầu đang chờ; dùng để nhận ra lần tự huỷ khi tính thời gian chờ gửi lại (C5).
    private static final String SELF_CANCEL_REASON = Request.CANCEL_BY_RECEIVER + "Người gửi tự huỷ yêu cầu";

    private static final DateTimeFormatter RESEND_TIME_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm dd/MM").withZone(ZoneId.of("Asia/Ho_Chi_Minh"));

    private static final Set<RequestStatus> ACTIVE_STATUSES = Set.of(
            RequestStatus.PENDING,
            RequestStatus.RESERVED,
            RequestStatus.AWAITING_LOGISTICS,
            RequestStatus.LOGISTICS_CONFIRMED,
            RequestStatus.AWAITING_HANDOVER,
            RequestStatus.DISPUTED);

    // Hai bên chỉ được tự huỷ bằng cancel-transaction khi chưa chốt lịch; từ LOGISTICS_CONFIRMED trở đi dùng
    // "giao nhận không thành công" (handover-failed) để không có hai nút trùng ý.
    private static final Set<RequestStatus> PARTY_CANCEL_STATUSES =
            Set.of(RequestStatus.RESERVED, RequestStatus.AWAITING_LOGISTICS);

    // Các trạng thái mà Admin được huỷ giao dịch đã chọn người
    private static final Set<RequestStatus> CANCELLABLE_TRANSACTION_STATUSES = Set.of(
            RequestStatus.RESERVED,
            RequestStatus.AWAITING_LOGISTICS,
            RequestStatus.LOGISTICS_CONFIRMED,
            RequestStatus.AWAITING_HANDOVER);

    // Giao dịch đang mở bị huỷ khi khoá tài khoản (DISPUTED để Admin phân xử nên không nằm trong danh sách)
    private static final Set<RequestStatus> LOCK_CANCEL_STATUSES = Set.of(
            RequestStatus.PENDING,
            RequestStatus.RESERVED,
            RequestStatus.AWAITING_LOGISTICS,
            RequestStatus.LOGISTICS_CONFIRMED,
            RequestStatus.AWAITING_HANDOVER);
    private static final String LOCKED_ACCOUNT_REASON = "Tài khoản bị khoá";

    private final RequestRepository requestRepository;
    private final NotificationService notificationService;
    private final ConfigService configService;
    private final ItemService itemService;
    private final ItemQueryService itemQueryService;
    private final UserService userService;
    private final ReputationService reputationService;
    private final JdbcClient jdbcClient;
    private final MediaService mediaService;
    private final RequestMediaRepository requestMediaRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final ActivityLogService activityLogService;
    private final ReportService reportService;
    private final CreditService creditService;
    private final ItemReopenedNotifier itemReopenedNotifier;
    private final RequestDeadlineCalculator deadlineCalculator;

    @Autowired
    public RequestService(
            RequestRepository requestRepository,
            NotificationService notificationService,
            ConfigService configService,
            ItemService itemService,
            @Autowired(required = false) ItemQueryService itemQueryService,
            UserService userService,
            @Autowired(required = false) ReputationService reputationService,
            @Autowired(required = false) JdbcClient jdbcClient,
            @Autowired(required = false) MediaService mediaService,
            @Autowired(required = false) RequestMediaRepository requestMediaRepository,
            @Autowired(required = false) ApplicationEventPublisher eventPublisher,
            @Autowired(required = false) ActivityLogService activityLogService,
            @Autowired(required = false) @Lazy ReportService reportService,
            @Autowired(required = false) CreditService creditService,
            @Autowired(required = false) ItemReopenedNotifier itemReopenedNotifier) {
        this.requestRepository = requestRepository;
        this.notificationService = notificationService;
        this.configService = configService;
        this.itemService = itemService;
        this.itemQueryService = itemQueryService;
        this.userService = userService;
        this.reputationService = reputationService;
        this.jdbcClient = jdbcClient;
        this.mediaService = mediaService;
        this.requestMediaRepository = requestMediaRepository;
        this.eventPublisher = eventPublisher;
        this.activityLogService = activityLogService;
        this.reportService = reportService;
        this.creditService = creditService;
        this.itemReopenedNotifier = itemReopenedNotifier;
        this.deadlineCalculator = new RequestDeadlineCalculator(configService);
    }

    public RequestService(
            RequestRepository requestRepository,
            NotificationService notificationService,
            ConfigService configService,
            ItemService itemService,
            ItemQueryService itemQueryService,
            UserService userService,
            ReputationService reputationService,
            JdbcClient jdbcClient,
            MediaService mediaService,
            RequestMediaRepository requestMediaRepository,
            ApplicationEventPublisher eventPublisher,
            ActivityLogService activityLogService) {
        this(
                requestRepository,
                notificationService,
                configService,
                itemService,
                itemQueryService,
                userService,
                reputationService,
                jdbcClient,
                mediaService,
                requestMediaRepository,
                eventPublisher,
                activityLogService,
                null,
                null,
                null);
    }

    public RequestService(
            RequestRepository requestRepository,
            NotificationService notificationService,
            ConfigService configService,
            ItemService itemService,
            @Autowired(required = false) ItemQueryService itemQueryService,
            UserService userService,
            @Autowired(required = false) ReputationService reputationService,
            @Autowired(required = false) JdbcClient jdbcClient) {
        this(
                requestRepository,
                notificationService,
                configService,
                itemService,
                itemQueryService,
                userService,
                reputationService,
                jdbcClient,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    public RequestService(
            RequestRepository requestRepository,
            NotificationService notificationService,
            ConfigService configService,
            ItemService itemService,
            UserService userService,
            JdbcClient jdbcClient) {
        this(
                requestRepository,
                notificationService,
                configService,
                itemService,
                null,
                userService,
                null,
                jdbcClient,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    /**
     * Gửi yêu cầu xin đồ hoặc đổi đồ tới một bài đăng (F10 bước 1, UC-20).
     */
    @Transactional
    public RequestResponse createRequest(long itemId, long receiverId, CreateRequest requestDto) {
        // Admin không tham gia giao dịch (TK-13)
        if (userService != null && userService.isAdmin(receiverId)) {
            throw new BusinessException(RequestErrorCode.REQUEST_ADMIN_BLOCKED);
        }

        // 0. Vô hiệu quyền gửi yêu cầu khi TrustStars về 0 (YC-02, UT-04, KC-05) hoặc tài khoản bị khoá
        if (reputationService != null && !reputationService.canRequest(receiverId)) {
            throw new BusinessException(RequestErrorCode.REQUEST_REPUTATION_BLOCKED);
        }
        if (userService != null && userService.isLocked(receiverId)) {
            throw new BusinessException(RequestErrorCode.REQUEST_REPUTATION_BLOCKED);
        }

        // 1. Kiểm tra giới hạn số request PENDING cùng lúc (YC-03, đọc từ ConfigService)
        int maxPending = configService.getInt(ConfigKey.MAX_PENDING_REQUESTS);
        long pendingCount = requestRepository.countByReceiverIdAndStatus(receiverId, RequestStatus.PENDING);
        if (pendingCount >= maxPending) {
            throw new BusinessException(
                    RequestErrorCode.REQUEST_LIMIT_EXCEEDED,
                    "Bạn đã đạt giới hạn tối đa " + maxPending + " yêu cầu đang chờ xử lý.",
                    null,
                    null);
        }

        // 1a. Vừa tự huỷ yêu cầu cho đúng bài này thì phải chờ đủ giờ mới gửi lại (C5)
        requireResendCooldownPassed(itemId, receiverId);

        // 1b. Người nhận đang có quá nhiều giao dịch chưa xong thì chưa gửi thêm (C4)
        long runningCount = countRunningTransactions(receiverId);
        if (runningCount >= configService.getInt(ConfigKey.MAX_ACTIVE_TRANSACTIONS)) {
            throw new BusinessException(
                    RequestErrorCode.REQUEST_TOO_MANY_ACTIVE_TRANSACTIONS,
                    "Bạn đang có " + runningCount + " giao dịch chưa xong. Hoàn tất bớt rồi gửi thêm yêu cầu.",
                    null,
                    Map.of("activeTransactions", runningCount));
        }

        // 2. Kiểm tra không gửi trùng yêu cầu đang hoạt động cho cùng bài (YC-03)
        if (requestRepository.existsByItemIdAndReceiverIdAndStatusIn(itemId, receiverId, ACTIVE_STATUSES)) {
            throw new BusinessException(RequestErrorCode.REQUEST_ALREADY_EXISTS);
        }

        // 3. Đọc thông tin bài đăng từ database
        ItemSnapshot targetItem = findItemSnapshot(itemId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));

        // Không gửi cho bài của chính mình (YC-01)
        if (targetItem.donorId() == receiverId) {
            throw new BusinessException(RequestErrorCode.REQUEST_SELF_OFFER_NOT_ALLOWED);
        }

        // Bài phải ở trạng thái APPROVED và đang hoạt động (không bị ẩn)
        if (!"APPROVED".equals(targetItem.status()) || !targetItem.isActive()) {
            throw new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_AVAILABLE);
        }

        // Danh mục hoặc khu vực của bài bị Admin tắt: bài đã ẩn khỏi Tìm đồ nên không nhận yêu cầu mới (B3).
        if (itemQueryService != null && itemQueryService.hasDisabledCatalog(itemId)) {
            throw new BusinessException(RequestErrorCode.REQUEST_ITEM_CATEGORY_DISABLED);
        }

        // Không gửi yêu cầu tới bài của người dùng đang bị khoá tài khoản
        if (userService != null && userService.isLocked(targetItem.donorId())) {
            throw new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_AVAILABLE);
        }

        Long offeredItemId = requestDto != null ? requestDto.offeredItemId() : null;

        // CD-01: Cho phép gửi kèm món đổi khi xin bài Cho (đề nghị trao đổi),
        // và cho phép không kèm món đổi khi xin bài Trao đổi (xin cho không).
        if (offeredItemId != null) {
            requireValidOfferedItem(offeredItemId, receiverId, itemId);
        }

        // 4. Lưu Request mới ở trạng thái PENDING
        Request request = new Request(itemId, receiverId, offeredItemId, targetItem.offerType());
        Request saved = requestRepository.save(request);

        // 5. Gửi thông báo cho chủ bài đăng
        notificationService.notify(
                targetItem.donorId(),
                "NEW_REQUEST",
                "Có yêu cầu mới",
                "Một thành viên đã gửi yêu cầu tới bài đăng của bạn.",
                "/requests/" + saved.getId());

        return toResponse(saved, receiverId);
    }

    /**
     * Chủ bài đăng xem danh sách các yêu cầu gửi tới bài của mình (F10 bước 2, UC-22).
     */
    @Transactional(readOnly = true)
    public List<RequestResponse> listByItem(long itemId, long currentUserId) {
        ItemSnapshot item = findItemSnapshot(itemId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));

        if (item.donorId() != currentUserId) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }

        List<Request> requests = requestRepository.findByItemIdOrderByCreatedAtDesc(itemId);
        return buildOwnerView(requests, currentUserId);
    }

    /**
     * Mọi yêu cầu tới các bài của người gọi trong một lần (G2), có lọc theo trạng thái, mới nhất trước. Thay cho việc gọi
     * {@link #listByItem} từng bài ở trang Tin nhắn.
     *
     * @param statuses chỉ lấy các trạng thái này; null hoặc rỗng là lấy mọi trạng thái
     */
    @Transactional(readOnly = true)
    public List<RequestResponse> listReceivedRequests(long currentUserId, Set<RequestStatus> statuses) {
        List<Long> ownItemIds = itemQueryService.findItemIdsByDonor(currentUserId);
        if (ownItemIds.isEmpty()) {
            return List.of();
        }
        Set<RequestStatus> wanted = statuses == null || statuses.isEmpty() ? Set.of(RequestStatus.values()) : statuses;
        List<Request> requests = new ArrayList<>(requestRepository.findByItemIdInAndStatusIn(ownItemIds, wanted));
        requests.sort(java.util.Comparator.comparing(
                Request::getCreatedAt, java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())));
        return buildOwnerView(requests, currentUserId);
    }

    // Dựng danh sách yêu cầu nhìn từ chủ bài. Tên và uy tín người xin tra một lần cho mỗi người (G2), thẻ bài tra một
    // lần cho mỗi bài.
    private List<RequestResponse> buildOwnerView(List<Request> requests, long currentUserId) {
        Map<Long, ItemCardDto> itemCards = new HashMap<>();
        // Một người xin gửi nhiều yêu cầu thì chỉ tra tên và uy tín một lần
        Map<Long, String> receiverNames = new HashMap<>();
        Map<Long, ReputationSummary> receiverReputations = new HashMap<>();
        List<Long> requestIds = requests.stream().map(Request::getId).toList();
        Map<Long, Instant> lastMessageMap = findLastMessageAtMap(requestIds);
        Map<Long, List<RequestDisputeSummary>> disputesMap = findDisputesMap(requestIds, currentUserId);
        Map<Long, RequestDisputeSummary> refusalMap = findRefusalMap(requestIds, currentUserId);
        List<Long> disputedRequestIds = requests.stream()
                .filter(r -> r.getStatus() == RequestStatus.DISPUTED)
                .map(Request::getId)
                .filter(java.util.Objects::nonNull)
                .toList();
        Map<Long, Instant> disputeDueMap = findDisputeResponseDueAtMap(disputedRequestIds);
        int complaintHours = complaintWindowHours();
        return requests.stream()
                .map(request -> {
                    String receiverName = receiverNames.computeIfAbsent(request.getReceiverId(), this::findUserName);
                    if (!receiverReputations.containsKey(request.getReceiverId())) {
                        receiverReputations.put(
                                request.getReceiverId(), findReceiverReputation(request.getReceiverId()));
                    }
                    ReputationSummary rep = receiverReputations.get(request.getReceiverId());
                    Integer trustStars = rep != null ? rep.trustStars() : 5;
                    String rank = rep != null && rep.rank() != null ? rep.rank().name() : Rank.BRONZE.name();
                    Instant complaintDeadline = ComplaintWindow.deadline(request.getCompletedAt(), complaintHours);
                    Instant lastMessageAt = request.getId() != null ? lastMessageMap.get(request.getId()) : null;
                    Instant disputeResponseDueAt =
                            (request.getStatus() == RequestStatus.DISPUTED && request.getId() != null)
                                    ? disputeDueMap.get(request.getId())
                                    : null;
                    RequestResponse response = RequestMapper.toResponse(
                            request,
                            receiverName,
                            trustStars,
                            rank,
                            findItemInfo(request, itemCards),
                            complaintDeadline,
                            lastMessageAt,
                            disputeResponseDueAt);
                    return addExtraInfo(request, response, null, currentUserId)
                            .withReports(disputesOf(disputesMap, request), refusalOf(refusalMap, request))
                            .withFlags(flagsOf(request));
                })
                .toList();
    }

    /**
     * Người dùng xem danh sách tất cả các yêu cầu do chính mình gửi đi (UC-20).
     */
    @Transactional(readOnly = true)
    public List<RequestResponse> listMyRequests(long currentUserId) {
        Map<Long, ItemCardDto> itemCards = new HashMap<>();
        List<Request> requests = requestRepository.findByReceiverIdOrderByCreatedAtDesc(currentUserId);
        List<Long> requestIds = requests.stream()
                .map(Request::getId)
                .filter(java.util.Objects::nonNull)
                .toList();
        Map<Long, Instant> lastMessageMap = findLastMessageAtMap(requestIds);
        Map<Long, List<RequestDisputeSummary>> disputesMap = findDisputesMap(requestIds, currentUserId);
        Map<Long, RequestDisputeSummary> refusalMap = findRefusalMap(requestIds, currentUserId);
        List<Long> disputedRequestIds = requests.stream()
                .filter(r -> r.getStatus() == RequestStatus.DISPUTED)
                .map(Request::getId)
                .filter(java.util.Objects::nonNull)
                .toList();
        Map<Long, Instant> disputeDueMap = findDisputeResponseDueAtMap(disputedRequestIds);
        int complaintHours = complaintWindowHours();
        return requests.stream()
                .map(request -> {
                    Instant complaintDeadline = ComplaintWindow.deadline(request.getCompletedAt(), complaintHours);
                    Instant lastMessageAt = request.getId() != null ? lastMessageMap.get(request.getId()) : null;
                    Instant disputeResponseDueAt =
                            (request.getStatus() == RequestStatus.DISPUTED && request.getId() != null)
                                    ? disputeDueMap.get(request.getId())
                                    : null;
                    RequestResponse response = RequestMapper.toResponse(
                            request,
                            findUserName(request.getReceiverId()),
                            null,
                            null,
                            findItemInfo(request, itemCards),
                            complaintDeadline,
                            lastMessageAt,
                            disputeResponseDueAt);
                    return addExtraInfo(request, response, null, currentUserId)
                            .withReports(disputesOf(disputesMap, request), refusalOf(refusalMap, request))
                            .withFlags(flagsOf(request));
                })
                .toList();
    }

    /**
     * Người gửi tự huỷ yêu cầu khi còn ở trạng thái PENDING (F10, YC-05, UC-21).
     */
    @Transactional
    public RequestResponse cancelRequest(long requestId, long currentUserId) {
        Request request = requestRepository
                .findById(requestId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_NOT_FOUND));

        if (!request.getReceiverId().equals(currentUserId)) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }

        if (request.getStatus() != RequestStatus.PENDING) {
            throw new BusinessException(RequestErrorCode.REQUEST_INVALID_STATE_TRANSITION);
        }

        // Huỷ ngay sau khi gửi (còn trong request_quiet_cancel_minutes): chủ bài không cần biết (C5)
        boolean quietCancel = isQuietCancel(request);
        request.cancel(SELF_CANCEL_REASON);
        Request saved = requestRepository.save(request);

        ItemSnapshot item = findItemSnapshot(saved.getItemId()).orElse(null);
        if (quietCancel && item != null) {
            // Không xoá thông báo "Có yêu cầu mới", chỉ đánh dấu đã đọc để chủ bài không thấy số chưa đọc vô nghĩa.
            notificationService.markAsReadByTypeAndLink(item.donorId(), "NEW_REQUEST", "/requests/" + saved.getId());
        } else if (item != null) {
            // Thông báo cho chủ bài đăng biết yêu cầu đã bị huỷ
            notificationService.notify(
                    item.donorId(),
                    "REQUEST_CANCELLED",
                    "Yêu cầu đã bị huỷ",
                    "Người gửi đã tự huỷ yêu cầu với bài đăng của bạn.",
                    "/items/" + saved.getItemId());
        }

        return toResponse(saved, currentUserId);
    }

    /**
     * Chủ bài đăng chọn đúng một người nhận (YC-07).
     *
     * <p>Các yêu cầu PENDING khác tự động REJECTED; bài đăng chuyển sang RESERVED qua ItemService.reserve.
     *
     * @param requestId id của yêu cầu được chọn
     * @param currentUserId id của người đang thao tác (phải là chủ bài đăng)
     * @return RequestResponse của yêu cầu sau khi được chọn
     */
    @Transactional
    public RequestResponse selectReceiver(long requestId, long currentUserId, Integer expectedConversionFee) {
        Request selectedRequest = requestRepository
                .findById(requestId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_NOT_FOUND));

        // Cùng thứ tự với luồng đăng bài: khoá ví trước khi đếm bài và khoá món.
        if (selectedRequest.getOfferedItemId() != null && "GIVE".equals(selectedRequest.getType())) {
            creditService.lockWalletRow(currentUserId);
        }
        // Khoá bài và món đổi trước mọi kiểm tra và ghi (C3): thao tác cùng lúc chạy lần lượt, luồng sau thấy dữ liệu
        // mới.
        itemService.lockForSelection(selectedRequest.getItemId(), selectedRequest.getOfferedItemId());

        ItemSnapshot item = findItemSnapshot(selectedRequest.getItemId())
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));

        if (item.donorId() != currentUserId) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }

        if (userService != null && userService.isLocked(currentUserId)) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }

        if (!item.isActive()) {
            throw new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_AVAILABLE);
        }

        if (userService != null && userService.isLocked(selectedRequest.getReceiverId())) {
            throw new BusinessException(RequestErrorCode.REQUEST_INVALID_STATE_TRANSITION);
        }

        if (selectedRequest.getStatus() != RequestStatus.PENDING) {
            throw new BusinessException(RequestErrorCode.REQUEST_INVALID_STATE_TRANSITION);
        }

        // Người nhận đang có quá nhiều giao dịch chưa xong: báo chủ bài để chọn người khác (C4).
        if (isReceiverTooBusy(selectedRequest.getReceiverId())) {
            throw new BusinessException(RequestErrorCode.REQUEST_RECEIVER_TOO_BUSY);
        }

        // Bài vừa sửa đang chờ duyệt lại: chưa chọn được người, báo rõ thay vì lỗi giữ chỗ chung chung.
        if ("PENDING_REVIEW".equals(item.status())) {
            throw new BusinessException(RequestErrorCode.REQUEST_ITEM_UNDER_REVIEW);
        }

        // Kiểm món đem đổi trước khi đổi hình thức và trừ phí, để món hỏng thì không trừ Credit của chủ bài.
        if (selectedRequest.getOfferedItemId() != null) {
            requireOfferedItemAvailable(selectedRequest.getOfferedItemId(), selectedRequest.getReceiverId());
        }

        // Chuyển đổi loại Cho ↔ Trao đổi khi chọn người nhận (CD-02, CD-04, CD-06)
        boolean isGiveToSwap = "GIVE".equals(item.offerType()) && selectedRequest.getOfferedItemId() != null;
        boolean isSwapToGive = "SWAP".equals(item.offerType()) && selectedRequest.getOfferedItemId() == null;

        if (isGiveToSwap) {
            convertGiveToSwap(selectedRequest, currentUserId, expectedConversionFee);
        } else if (isSwapToGive) {
            // CD-04: Chuyển sang GIVE, không hoàn lại phí đăng bài đã nộp trước đó.
            itemService.convertOfferType(selectedRequest.getItemId(), OfferType.GIVE);
            selectedRequest.convertType("GIVE");
        }

        // 1. Chuyển request được chọn sang RESERVED (qua canTransition)
        selectedRequest.select(Instant.now());
        Request saved = requestRepository.save(selectedRequest);

        // 2. Các yêu cầu PENDING khác cho cùng bài đăng tự động REJECTED
        List<Request> otherPendingRequests =
                requestRepository.findByItemIdAndStatus(selectedRequest.getItemId(), RequestStatus.PENDING);
        for (Request other : otherPendingRequests) {
            if (!other.getId().equals(selectedRequest.getId())) {
                other.reject();
                requestRepository.save(other);
                notificationService.notify(
                        other.getReceiverId(),
                        "REQUEST_REJECTED",
                        "Yêu cầu không được chọn",
                        "Chủ bài đã chọn người nhận khác cho món đồ này.",
                        "/requests/" + other.getId());
            }
        }

        // 2b. Huỷ các yêu cầu PENDING khác ở bài khác đang dùng cùng món đề nghị (YC-07, YC-04)
        cancelOtherPendingUsingOfferedItem(selectedRequest);

        // 3. Giữ chỗ bài đăng qua ItemService.reserve. Món mang đổi cũng bị giữ trong cùng transaction: nếu nó không
        // còn APPROVED thì reserve ném lỗi và cả lần chọn người nhận được hoàn tác.
        itemService.reserve(selectedRequest.getItemId());
        if (selectedRequest.getOfferedItemId() != null) {
            itemService.reserve(selectedRequest.getOfferedItemId());
        }

        // 4. Bắn thông báo cho người nhận được chọn
        notificationService.notify(
                selectedRequest.getReceiverId(),
                "REQUEST_ACCEPTED",
                "Yêu cầu được chấp nhận",
                "Chủ bài đã chọn bạn để trao tặng/trao đổi món đồ.",
                "/requests/" + selectedRequest.getId());

        return toResponse(saved, currentUserId);
    }

    /** Người gửi yêu cầu thay món đem đổi trước khi hai bên chốt lịch. */
    @Transactional
    public RequestResponse changeOfferedItem(long requestId, long currentUserId, long offeredItemId) {
        Request request = loadRequestForUpdate(requestId);
        if (request.getReceiverId() != currentUserId) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }
        if (request.getOfferedItemId() == null
                || (request.getStatus() != RequestStatus.PENDING
                        && request.getStatus() != RequestStatus.RESERVED
                        && request.getStatus() != RequestStatus.AWAITING_LOGISTICS)) {
            throw new BusinessException(RequestErrorCode.REQUEST_OFFERED_ITEM_CHANGE_LOCKED);
        }
        if (request.getOfferedItemId() == offeredItemId) {
            return toResponse(request, currentUserId);
        }
        requireValidOfferedItem(offeredItemId, currentUserId, request.getItemId());
        if (request.getStatus() != RequestStatus.PENDING) {
            itemService.reserve(offeredItemId);
            itemService.releaseIfReserved(request.getOfferedItemId());
        }
        request.changeOfferedItem(offeredItemId);
        Request saved = requestRepository.save(request);
        if (request.getStatus() != RequestStatus.PENDING) {
            cancelOtherPendingUsingOfferedItem(saved);
        }
        ItemSnapshot item = findItemSnapshot(request.getItemId())
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));
        // Chủ bài chọn người một phần vì món đem đổi, nên khi món đổi sau lúc đã chọn phải nói rõ quyền huỷ (HG-01).
        String body = request.getStatus() == RequestStatus.PENDING
                ? "Người gửi yêu cầu đã chọn món khác để trao đổi. Xem lại món mới trước khi chọn người."
                : "Người nhận đã thay món đem đổi. Lịch hẹn cần hai bên xác nhận lại. Nếu không đồng ý với món mới,"
                        + " bạn có thể huỷ giao dịch trước khi chốt lịch mà không bị trừ sao.";
        notificationService.notify(
                item.donorId(), "OFFERED_ITEM_CHANGED", "Món đề nghị đã thay đổi", body, "/requests/" + saved.getId());
        return toResponse(saved, currentUserId);
    }

    /**
     * Chủ bài đồng ý đề nghị đưa món của người nhận vào đổi trong chat: giao dịch Cho chuyển thành Trao đổi (CD-02,
     * CD-06). Dùng cùng báo giá với selectReceiver. Thu phí, đổi hình thức và giữ chỗ món trong một transaction.
     * Trạng thái đề nghị và tin nhắn hệ thống do module chat ghi.
     *
     * @throws BusinessException REQUEST_FORBIDDEN nếu không phải chủ bài, REQUEST_OFFER_CHANGE_NOT_ALLOWED nếu giao
     *     dịch không còn là Cho hoặc đã qua giai đoạn chốt lịch, REQUEST_ITEM_NOT_AVAILABLE nếu món đề nghị không còn
     *     hợp lệ, WALLET_INSUFFICIENT_BALANCE nếu chủ bài thiếu Credit
     */
    @Transactional
    public RequestResponse acceptOfferedItemInChat(
            long requestId, long donorId, long offeredItemId, Integer expectedConversionFee) {
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = findItemSnapshot(request.getItemId())
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));
        if (item.donorId() != donorId) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }

        // Kiểm lại lúc đồng ý vì từ lúc gửi đề nghị tới giờ giao dịch hoặc món đề nghị có thể đã đổi.
        requireOfferChangeAllowed(request);
        requireValidOfferedItem(offeredItemId, request.getReceiverId(), request.getItemId());

        creditService.lockWalletRow(donorId);
        itemService.lockForSelection(request.getItemId(), offeredItemId);
        convertGiveToSwap(request, donorId, expectedConversionFee);
        request.attachOfferedItem(offeredItemId);
        Request saved = requestRepository.save(request);

        // Món đã giữ ở giao dịch khác thì reserve ném lỗi và cả transaction hoàn tác, kể cả phí vừa trừ.
        itemService.reserve(offeredItemId);
        cancelOtherPendingUsingOfferedItem(saved);

        notificationService.notify(
                saved.getReceiverId(),
                "OFFER_CHANGE_ACCEPTED",
                "Chủ bài đã đồng ý trao đổi",
                "Giao dịch của bạn đã chuyển sang Trao đổi với món bạn đề nghị.",
                "/requests/" + saved.getId());

        return toResponse(saved, donorId);
    }

    /**
     * Kiểm giao dịch và món trước khi người nhận gửi đề nghị đưa món vào đổi trong chat: giao dịch phải là Cho, đang
     * RESERVED hoặc AWAITING_LOGISTICS, và món đề nghị hợp lệ như CD-01. Quyền người gửi do module chat kiểm.
     *
     * @throws BusinessException REQUEST_OFFER_CHANGE_NOT_ALLOWED, REQUEST_ITEM_NOT_FOUND, REQUEST_ITEM_NOT_AVAILABLE
     *     hoặc REQUEST_SELF_OFFER_NOT_ALLOWED
     */
    @Transactional(readOnly = true)
    public void validateOfferChangeProposal(long requestId, long offeredItemId) {
        Request request = requestRepository
                .findById(requestId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_NOT_FOUND));
        requireOfferChangeAllowed(request);
        requireValidOfferedItem(offeredItemId, request.getReceiverId(), request.getItemId());
    }

    // Chỉ giao dịch Cho đang ở RESERVED hoặc AWAITING_LOGISTICS mới chuyển được: sau khi chốt lịch thì hai bên đã thống
    // nhất món giao nhận, đổi nữa sẽ lệch với lịch hẹn.
    private void requireOfferChangeAllowed(Request request) {
        boolean isGive = "GIVE".equals(request.getType());
        boolean isNegotiating = request.getStatus() == RequestStatus.RESERVED
                || request.getStatus() == RequestStatus.AWAITING_LOGISTICS;
        if (!isGive || !isNegotiating) {
            throw new BusinessException(RequestErrorCode.REQUEST_OFFER_CHANGE_NOT_ALLOWED);
        }
    }

    // Món đề nghị đổi phải khác bài chính, là của chính người nhận, đang APPROVED và đang hoạt động (YC-04,
    // CD-01). Bài đã xoá mềm thì findItemSnapshot không thấy nên ném REQUEST_ITEM_NOT_FOUND.
    // Dùng chung cho createRequest và đề nghị trong chat để hai nơi không lệch điều kiện.
    void requireValidOfferedItem(long offeredItemId, long receiverId, long itemId) {
        if (offeredItemId == itemId) {
            throw new BusinessException(RequestErrorCode.REQUEST_SELF_OFFER_NOT_ALLOWED);
        }
        ItemSnapshot offeredItem = findItemSnapshot(offeredItemId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));
        if (offeredItem.donorId() != receiverId
                || !"APPROVED".equals(offeredItem.status())
                || !offeredItem.isActive()) {
            throw new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_AVAILABLE);
        }
    }

    // Lúc chọn người, món đem đổi phải vẫn là của người gửi, APPROVED và đang hiển thị. Khác requireValidOfferedItem ở
    // mã lỗi: chủ bài cần biết lỗi nằm ở món của người kia chứ không phải bài của mình.
    // Cờ cảnh báo trên thẻ yêu cầu của chủ bài, để biết trước khi bấm chọn (C1). Chỉ yêu cầu đang chờ mới có cờ.
    private List<String> flagsOf(Request request) {
        List<String> flags = new ArrayList<>();
        if (request.getStatus() != RequestStatus.PENDING) {
            return flags;
        }
        if (request.getOfferedItemId() != null) {
            boolean offeredItemBusy = findItemSnapshot(request.getOfferedItemId())
                    .map(offered -> "RESERVED".equals(offered.status()))
                    .orElse(false);
            if (offeredItemBusy) {
                flags.add("OFFERED_ITEM_BUSY");
            }
        }
        if (isReceiverTooBusy(request.getReceiverId())) {
            flags.add("RECEIVER_TOO_BUSY");
        }
        return flags;
    }

    // Tự huỷ trong vòng request_quiet_cancel_minutes sau khi gửi thì coi như gửi nhầm (C5).
    private boolean isQuietCancel(Request request) {
        if (request.getCreatedAt() == null) {
            return false;
        }
        long quietMinutes = configService.getInt(ConfigKey.REQUEST_QUIET_CANCEL_MINUTES);
        return Instant.now().isBefore(request.getCreatedAt().plus(quietMinutes, ChronoUnit.MINUTES));
    }

    // Chỉ lần tự huỷ của người nhận mới bắt chờ. Huỷ do hệ thống (bài hết hạn, bị ẩn, khoá tài khoản) có lý do khác nên
    // không khớp và không tính thời gian chờ (C5).
    private void requireResendCooldownPassed(long itemId, long receiverId) {
        Optional<Request> lastSelfCancel =
                requestRepository.findFirstByItemIdAndReceiverIdAndStatusAndCancelReasonOrderByUpdatedAtDesc(
                        itemId, receiverId, RequestStatus.CANCELLED, SELF_CANCEL_REASON);
        if (lastSelfCancel.isEmpty() || lastSelfCancel.get().getUpdatedAt() == null) {
            return;
        }
        long cooldownHours = configService.getInt(ConfigKey.REQUEST_RESEND_COOLDOWN_HOURS);
        Instant canResendAt = lastSelfCancel.get().getUpdatedAt().plus(cooldownHours, ChronoUnit.HOURS);
        if (Instant.now().isBefore(canResendAt)) {
            throw new BusinessException(
                    RequestErrorCode.REQUEST_RESEND_COOLDOWN,
                    "Bạn vừa huỷ yêu cầu cho bài này. Có thể gửi lại sau " + RESEND_TIME_FORMAT.format(canResendAt)
                            + ".",
                    null,
                    Map.of("canResendAt", canResendAt.toString()));
        }
    }

    /**
     * Giao dịch đang mở của một bài, dù bài là bài chính hay món mang đổi (F1). Module report dùng khi bài bị báo cáo vi phạm.
     */
    @Transactional(readOnly = true)
    public Optional<OpenItemTransaction> findOpenTransactionOfItem(long itemId) {
        List<Request> asMainItem =
                requestRepository.findByItemIdInAndStatusIn(List.of(itemId), OPEN_TRANSACTION_STATUSES);
        if (!asMainItem.isEmpty()) {
            Request request = asMainItem.get(0);
            return Optional.of(new OpenItemTransaction(request.getId(), request.getReceiverId()));
        }
        List<Request> asOfferedItem =
                requestRepository.findByOfferedItemIdAndStatusIn(itemId, OPEN_TRANSACTION_STATUSES);
        if (asOfferedItem.isEmpty()) {
            return Optional.empty();
        }
        Request request = asOfferedItem.get(0);
        Long mainDonorId =
                findItemSnapshot(request.getItemId()).map(ItemSnapshot::donorId).orElse(null);
        return Optional.of(new OpenItemTransaction(request.getId(), mainDonorId));
    }

    /**
     * Báo hai bên bài trong giao dịch đang bị xem xét vi phạm nhưng giao dịch vẫn tiếp tục (F1). Dùng khi bài tự ẩn do đủ
     * báo cáo hoặc báo cáo được chấp thuận với lý do không thuộc nhóm nghiêm trọng.
     */
    @Transactional
    public void notifyItemUnderReview(long requestId) {
        Request request = requestRepository.findById(requestId).orElse(null);
        if (request == null || !OPEN_TRANSACTION_STATUSES.contains(request.getStatus())) {
            return;
        }
        String link = "/requests/" + request.getId();
        String message =
                "Món đồ trong giao dịch của bạn đang bị xem xét vi phạm. Giao dịch vẫn tiếp tục, bạn nên cẩn thận khi bàn giao.";
        notificationService.notify(
                request.getReceiverId(), "TRANSACTION_ITEM_UNDER_REVIEW", "Bài đang bị xem xét vi phạm", message, link);
        findItemSnapshot(request.getItemId())
                .ifPresent(item -> notificationService.notify(
                        item.donorId(), "TRANSACTION_ITEM_UNDER_REVIEW", "Bài đang bị xem xét vi phạm", message, link));
    }

    // Bài trong giao dịch đang mở bị ẩn (báo cáo vi phạm): trang Tiến trình hiện cảnh báo (F1).
    private List<String> detailFlagsOf(Request request, long itemId) {
        boolean open = OPEN_TRANSACTION_STATUSES.contains(request.getStatus());
        boolean itemHidden =
                findItemSnapshot(itemId).map(item -> !item.isActive()).orElse(false);
        return open && itemHidden ? List.of("ITEM_UNDER_REVIEW") : List.of();
    }

    /** Số giao dịch hoàn tất của một người, ở vai chủ bài hoặc người nhận (F2: độ tin cậy của người báo cáo). */
    @Transactional(readOnly = true)
    public long countCompletedTransactions(long userId) {
        if (jdbcClient == null) {
            return 0;
        }
        return jdbcClient
                .sql(
                        "SELECT count(*) FROM requests r JOIN items i ON i.id = r.item_id"
                                + " WHERE r.status = 'COMPLETED' AND r.is_deleted = false AND (r.receiver_id = :userId OR i.donor_id = :userId)")
                .param("userId", userId)
                .query(Long.class)
                .single();
    }

    private long countRunningTransactions(long receiverId) {
        return requestRepository.countByReceiverIdAndStatusIn(receiverId, RUNNING_STATUSES);
    }

    private boolean isReceiverTooBusy(long receiverId) {
        return countRunningTransactions(receiverId) >= configService.getInt(ConfigKey.MAX_ACTIVE_TRANSACTIONS);
    }

    private void requireOfferedItemAvailable(long offeredItemId, long receiverId) {
        ItemSnapshot offeredItem = findItemSnapshot(offeredItemId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_OFFERED_ITEM_UNAVAILABLE));
        // Món đang nằm trong giao dịch khác thì báo đúng nguyên nhân để chủ bài biết phải chờ hoặc chọn người khác
        // (C1).
        if (offeredItem.donorId() == receiverId && "RESERVED".equals(offeredItem.status())) {
            throw new BusinessException(RequestErrorCode.REQUEST_OFFERED_ITEM_IN_OTHER_TRANSACTION);
        }
        boolean available = offeredItem.donorId() == receiverId
                && "APPROVED".equals(offeredItem.status())
                && offeredItem.isActive();
        if (!available) {
            throw new BusinessException(RequestErrorCode.REQUEST_OFFERED_ITEM_UNAVAILABLE);
        }
    }

    // Cả hai đường chuyển sang Trao đổi đều tính lại phí dưới khoá ví trước khi đổi bài.
    private void convertGiveToSwap(Request request, long donorId, Integer expectedConversionFee) {
        long itemId = request.getItemId();
        int postFee = swapConversionFee(donorId, itemId);
        if (!java.util.Objects.equals(expectedConversionFee, postFee)) {
            throw new BusinessException(
                    RequestErrorCode.REQUEST_CONVERSION_FEE_CHANGED, null, null, Map.of("conversionFee", postFee));
        }
        if (postFee > 0) {
            creditService.spend(donorId, postFee, CreditTxType.POST_FEE, itemId);
        }
        itemService.convertOfferType(itemId, OfferType.SWAP);
        request.convertType("SWAP");
    }

    private int swapConversionFee(long donorId, long itemId) {
        // Sổ cái ghi cả phí đăng ban đầu và phí chuyển hình thức của các phiên bản trước.
        if (creditService != null
                && creditService.getPostFeePaidByItem(List.of(itemId)).getOrDefault(itemId, 0L) > 0) {
            return 0;
        }
        return itemService.nextPostFee(donorId, OfferType.SWAP, itemId);
    }
    // Báo cho module chat tự huỷ đề nghị đổi món còn PENDING khi giao dịch đã chốt lịch hoặc bị huỷ. Gọi cả khi giao
    // dịch đã qua giai đoạn thương lượng từ trước cũng không sao: lúc đó không còn đề nghị PENDING nào để huỷ.
    // eventPublisher null hoặc id null chỉ gặp ở unit test dựng service rút gọn hoặc entity chưa lưu.
    private void publishNegotiationEnded(Request request) {
        if (eventPublisher != null && request.getId() != null) {
            eventPublisher.publishEvent(new RequestNegotiationEndedEvent(request.getId()));
        }
    }

    // Món đem đổi đã được giữ cho giao dịch này nên các yêu cầu PENDING khác dùng cùng món phải huỷ (YC-07, YC-04).
    private void cancelOtherPendingUsingOfferedItem(Request request) {
        if (request.getOfferedItemId() == null) {
            return;
        }
        List<Request> otherSwapRequests =
                requestRepository.findByOfferedItemIdAndStatus(request.getOfferedItemId(), RequestStatus.PENDING);
        for (Request otherSwap : otherSwapRequests) {
            if (otherSwap.getId().equals(request.getId())) {
                continue;
            }
            otherSwap.cancel(
                    Request.CANCEL_BY_SYSTEM + "Món đồ bạn đề nghị đã được đem trao đổi trong một giao dịch khác.");
            requestRepository.save(otherSwap);
            notificationService.notify(
                    otherSwap.getReceiverId(),
                    "REQUEST_CANCELLED",
                    "Yêu cầu trao đổi bị huỷ",
                    "Món đồ bạn đề nghị đã được chọn trong một giao dịch khác.",
                    "/requests/" + otherSwap.getId());
            notifyTargetDonorOfferedItemTaken(otherSwap);
        }
    }

    // Chủ bài đích cũng cần biết yêu cầu tới bài mình đã biến mất, giống đường huỷ qua ItemUnavailableEvent.
    // Không tra được tên người gửi hoặc tiêu đề bài thì dùng chữ chung để thông báo vẫn đọc được.
    private void notifyTargetDonorOfferedItemTaken(Request otherSwap) {
        Optional<ItemSnapshot> targetItem = findItemSnapshot(otherSwap.getItemId());
        if (targetItem.isEmpty()) {
            return;
        }
        String senderName = findUserName(otherSwap.getReceiverId());
        String itemTitle = findItemTitle(otherSwap.getItemId());
        String senderText = senderName != null ? senderName : "một người dùng";
        String itemText = itemTitle != null ? "bài «" + itemTitle + "»" : "bài của bạn";
        String message = "Yêu cầu của " + senderText + " cho " + itemText
                + " đã tự huỷ vì món đề nghị đổi đã được chọn ở một giao dịch khác.";
        notificationService.notify(
                targetItem.get().donorId(),
                "REQUEST_CANCELLED",
                "Một yêu cầu đã tự huỷ",
                message,
                "/requests/" + otherSwap.getId());
    }

    /**
     * Chủ bài hoặc người nhận huỷ giao dịch sau khi đã chọn người, khi còn ở RESERVED hoặc AWAITING_LOGISTICS. Bài
     * chính và món mang đổi được nhả về APPROVED để mở lại cho người khác; phí đăng không bị tính lại vì bài không qua
     * duyệt lần nữa. Từ LOGISTICS_CONFIRMED trở đi hai bên dùng {@link #handoverFailed} thay cho hàm này.
     *
     * @param requestId id của giao dịch
     * @param currentUserId id người huỷ (phải là chủ bài hoặc người nhận)
     * @param requestDto lý do huỷ, 5 đến 500 ký tự
     * @return RequestResponse sau khi huỷ
     * @throws BusinessException REQUEST_NOT_FOUND, REQUEST_FORBIDDEN khi không phải một trong hai bên,
     *     REQUEST_INVALID_STATE_TRANSITION khi trạng thái không cho huỷ
     */
    @Transactional
    public RequestResponse cancelTransaction(long requestId, long currentUserId, CancelTransactionRequest requestDto) {
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = loadItemSnapshot(request);
        boolean isDonor = requireParty(request, item, currentUserId);
        // DISPUTED vẫn có cạnh sang CANCELLED nhưng chỉ Admin phân xử mới được đi, nên chặn riêng ở đây
        if (!PARTY_CANCEL_STATUSES.contains(request.getStatus())) {
            throw new BusinessException(RequestErrorCode.REQUEST_INVALID_STATE_TRANSITION);
        }

        Request saved = cancelByParty(
                request, item, currentUserId, isDonor, requestDto.reason().trim());
        return toResponse(saved, currentUserId);
    }

    /**
     * Một bên báo giao nhận không thành công khi giao dịch đã chốt lịch (GN-06, GN-07).
     *
     * <p>Bên kia chưa bấm hoàn tất: giao dịch chưa huỷ, chỉ tạo đề nghị huỷ để bên kia đồng ý, không đồng ý hoặc im
     * lặng (xem {@link #acceptCancelRequest}). Trước giờ hẹn thì không dùng được, hai bên dùng "Đề nghị huỷ". Bên kia
     * đã bấm hoàn tất: giao dịch sang DISPUTED và mở khiếu nại NO_SHOW qua event cho module report; giao dịch DISPUTED
     * không bị job tự hoàn tất vì job chỉ xử lý AWAITING_HANDOVER.
     *
     * @throws BusinessException REQUEST_NOT_FOUND, REQUEST_FORBIDDEN khi không phải một trong hai bên,
     *     REQUEST_INVALID_STATE_TRANSITION khi sai trạng thái hoặc người báo đã bấm hoàn tất,
     *     REQUEST_BEFORE_MEETING_TIME khi chưa tới giờ hẹn, REQUEST_CANCEL_REASON_INVALID khi mã lý do không hợp lệ
     */
    @Transactional
    public RequestResponse handoverFailed(long requestId, long currentUserId, HandoverFailedRequest requestDto) {
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = loadItemSnapshot(request);
        boolean isDonor = requireParty(request, item, currentUserId);
        if (!request.isHandoverOpen() || (request.hasConfirmedHandover(isDonor) && !request.isExchangeShipping())) {
            throw new BusinessException(RequestErrorCode.REQUEST_INVALID_STATE_TRANSITION);
        }

        if (request.isShipping()) {
            return handoverFailedForShipping(request, item, currentUserId, isDonor, requestDto);
        }

        CancelRequestCode code = requestDto.code() != null ? requestDto.code() : CancelRequestCode.OTHER;
        String typedReason =
                requestDto.reason() == null ? "" : requestDto.reason().trim();
        if (!request.hasOtherPartyConfirmedHandover(isDonor)) {
            return toResponse(
                    startCancelRequestAfterMeeting(
                            request, item, currentUserId, isDonor, code, typedReason, requestDto.evidenceMediaIds()),
                    currentUserId);
        }

        // Bên kia đã bấm hoàn tất: giữ nhánh cũ, khiếu nại ngay. Không mã lý do thì nội dung là đúng chữ người nhập.
        String reason =
                requestDto.code() == null ? requireTypedReason(typedReason) : describeFailure(code, typedReason);
        request.openHandoverIssue(isDonor);
        Request saved = requestRepository.save(request);
        // Listener của module report chạy ngay trong transaction này để report và DISPUTED cùng thành công hoặc cùng
        // rollback.
        eventPublisher.publishEvent(
                new HandoverIssueReportedEvent(requestId, currentUserId, reason, requestDto.evidenceMediaIds(), null));
        return withReports(toResponse(saved, currentUserId), requestId, currentUserId);
    }

    /**
     * Giao nhận không thành công khi Giao hàng (GN-12), tính theo chiều mà người báo là bên nhận. Chiều đã gửi, hoặc
     * chiều kia đã nhận: khiếu nại ngay. Chiều chưa gửi và chưa quá hạn gửi: chưa cho báo. Chiều chưa gửi và đã quá hạn:
     * tạo đề nghị huỷ "bên kia chưa gửi hàng" để bên gửi đồng ý, phản đối bằng cách bấm đã gửi, hoặc im lặng.
     */
    private RequestResponse handoverFailedForShipping(
            Request request, ItemSnapshot item, long userId, boolean isDonor, HandoverFailedRequest requestDto) {
        int incomingLeg = request.incomingLegOf(isDonor);
        if (incomingLeg == 0) {
            throw new BusinessException(RequestErrorCode.REQUEST_LEG_NOT_APPLICABLE);
        }
        String typedReason =
                requestDto.reason() == null ? "" : requestDto.reason().trim();
        int otherLeg = incomingLeg == 1 ? 2 : 1;
        boolean otherLegReceived = request.requiredLegs() == 2 && request.isLegReceived(otherLeg);

        if (request.isLegShipped(incomingLeg)
                || otherLegReceived
                || (request.isExchangeShipping() && request.isAnyLegShipped())) {
            String note = describeLeg(request, incomingLeg)
                    + (typedReason.isEmpty() ? "" : ". " + typedReason)
                    + (request.isLegShipped(incomingLeg) ? "" : ". Chiều còn lại đã được nhận.");
            request.openShippingIssue();
            Request saved = requestRepository.save(request);
            // Listener của module report chạy ngay trong transaction này để khiếu nại và DISPUTED cùng thành công
            eventPublisher.publishEvent(new HandoverIssueReportedEvent(
                    saved.getId(), userId, note, requestDto.evidenceMediaIds(), itemOfLeg(saved, incomingLeg)));
            return withReports(toResponse(saved, userId), saved.getId(), userId);
        }

        Instant now = Instant.now();
        Instant sendDeadline = deadlineCalculator.sendDeadlineAt(request);
        if (sendDeadline != null && now.isBefore(sendDeadline)) {
            throw new BusinessException(
                    RequestErrorCode.REQUEST_SEND_DEADLINE_NOT_PASSED,
                    "Bên kia chưa gửi hàng, hạn gửi đến " + VietnamTime.format(sendDeadline));
        }
        Request saved = createCancelRequest(
                request,
                item,
                userId,
                isDonor,
                CancelRequestCode.COUNTERPART_NOT_SHIPPED,
                typedReason.isEmpty() ? null : typedReason,
                now);
        attachHandoverEvidence(saved, userId, requestDto.evidenceMediaIds());
        return toResponse(saved, userId);
    }

    // Mô tả món đồ của chiều giao hàng trong nội dung khiếu nại (GN-12).
    private String describeLeg(Request request, int leg) {
        Long itemId = itemOfLeg(request, leg);
        String title = itemId == null ? null : findItemTitle(itemId);
        return "Chiều giao hàng món " + (title == null ? (leg == 1 ? "chính" : "đổi") : title);
    }

    private Long itemOfLeg(Request request, int leg) {
        return leg == 1 ? request.getItemId() : request.getOfferedItemId();
    }

    // Câu báo hai bên khi giao dịch Giao hàng huỷ mà đã có chiều được gửi: món nằm ở chỗ người nhận (GN-12).
    private String shippedItemsNotice(Request request) {
        if (!request.isShipping()) {
            return "";
        }
        StringBuilder notice = new StringBuilder();
        for (int leg = 1; leg <= request.requiredLegs(); leg++) {
            if (request.isLegShipped(leg)) {
                Long itemId = leg == 1 ? request.getItemId() : request.getOfferedItemId();
                String title = itemId == null ? null : findItemTitle(itemId);
                notice.append(" Món ")
                        .append(title == null ? "đã gửi" : title)
                        .append(" đã được gửi, hai bên liên hệ để hoàn trả.")
                        .append(" Bài vẫn ẩn đến khi chủ món xác nhận nhận lại.");
            }
        }
        return notice.toString();
    }

    /**
     * Người gửi báo đã gửi hàng cho chiều của mình và có thể kèm ảnh biên nhận (GN-12). Lần gửi đầu chuyển giao dịch
     * sang AWAITING_HANDOVER. Nếu bên nhận đang có đề nghị huỷ "chưa gửi hàng" cho đúng chiều này thì đề nghị tự rút.
     *
     * @throws BusinessException REQUEST_NOT_SHIPPING, REQUEST_LEG_NOT_APPLICABLE, REQUEST_LEG_ALREADY_SHIPPED,
     *     REQUEST_CANCEL_REQUEST_PENDING khi đang có đề nghị huỷ khác chờ
     */
    @Transactional
    public RequestResponse markShipped(long requestId, long currentUserId, ShipmentRequest requestDto) {
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = loadItemSnapshot(request);
        boolean isDonor = requireParty(request, item, currentUserId);
        if (!request.isShipping()) {
            throw new BusinessException(RequestErrorCode.REQUEST_NOT_SHIPPING);
        }
        boolean hadPendingCancel = request.hasPendingCancelRequest();
        Long cancelRequester = request.getCancelRequestedBy();

        Instant now = Instant.now();
        Instant windowStart = request.getExchangeShippingWindowStart();
        if (windowStart != null && (now.isBefore(windowStart) || !now.isBefore(request.getMeetingTime()))) {
            throw new BusinessException(RequestErrorCode.REQUEST_EXCHANGE_SHIPPING_WINDOW_CLOSED);
        }
        if (request.outgoingLegOf(isDonor) == 0) {
            throw new BusinessException(RequestErrorCode.REQUEST_LEG_NOT_APPLICABLE);
        }
        List<Long> receiptIds = requireReceiptIds(requestDto);
        request.markShipped(isDonor, now);
        attachShipmentReceipt(request, currentUserId, receiptIds, now);
        Request saved = requestRepository.save(request);

        String link = "/requests/" + saved.getId();
        long receiverOfLeg = isDonor ? saved.getReceiverId() : item.donorId();
        notificationService.notify(
                receiverOfLeg,
                "SHIPMENT_SENT",
                "Người gửi báo đã gửi hàng",
                saved.isExchangeShipping()
                        ? nameOrDefault(currentUserId)
                                + " đã gửi hàng. Bạn có thể xem ảnh biên nhận trong chi tiết giao dịch nhé."
                        : "Người gửi báo đã gửi hàng. Khi nhận được hàng, hãy bấm Tôi đã nhận được hàng."
                                + " Nếu bạn không phản hồi, hệ thống sẽ tự"
                                + " ghi nhận bạn đã nhận lúc "
                                + VietnamTime.format(deadlineCalculator.legAutoReceiveAt(saved, isDonor ? 1 : 2))
                                + ".",
                link);
        if (hadPendingCancel && !saved.hasPendingCancelRequest() && cancelRequester != null) {
            notificationService.notify(
                    cancelRequester,
                    "CANCEL_REQUEST_WITHDRAWN",
                    "Đề nghị huỷ đã được rút",
                    nameOrDefault(currentUserId)
                            + " đã báo gửi hàng nên đề nghị huỷ của bạn tự rút. Giao dịch tiếp tục.",
                    link);
        }
        return toResponse(saved, currentUserId);
    }

    /**
     * Bên nhận món đồ từ chối nhận vì món không đúng mô tả (GN-07, BC-09). Việc trao đồ không xảy ra nên giao dịch huỷ
     * ngay: món bị từ chối tạm ẩn, món của người từ chối mở lại, và module report mở báo cáo vi phạm nhắm vào chủ món
     * bị từ chối để Admin xem xét. Cho tặng chỉ người nhận được từ chối; Trao đổi cả hai bên đều nhận một món nên cả
     * hai được từ chối.
     *
     * @throws BusinessException REQUEST_NOT_FOUND, REQUEST_FORBIDDEN khi không phải một trong hai bên,
     *     REQUEST_REFUSE_NOT_ALLOWED khi chủ bài ở giao dịch Cho tặng, REQUEST_INVALID_STATE_TRANSITION khi sai trạng
     *     thái hoặc người từ chối đã bấm hoàn tất
     */
    @Transactional
    public RequestResponse refuseHandover(long requestId, long currentUserId, RefuseHandoverRequest requestDto) {
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = loadItemSnapshot(request);
        boolean isDonor = requireParty(request, item, currentUserId);
        boolean isSwap = request.getOfferedItemId() != null;
        if (isDonor && !isSwap) {
            throw new BusinessException(RequestErrorCode.REQUEST_REFUSE_NOT_ALLOWED);
        }
        if (request.isShipping()) {
            // GN-12: từ chối được sau khi chiều mình nhận đã Đã gửi
            if (!request.isLegShipped(request.incomingLegOf(isDonor))) {
                throw new BusinessException(RequestErrorCode.REQUEST_LEG_NOT_SHIPPED);
            }
        } else if (request.isBeforeMeetingTime(Instant.now())) {
            // GN-07: chưa tới giờ hẹn thì chưa ai nhận món nào để mà từ chối
            throw new BusinessException(RequestErrorCode.REQUEST_BEFORE_MEETING_TIME);
        }

        String reason = requestDto.reason().trim();
        request.refuseHandover(isDonor, reason);
        Request saved = requestRepository.save(request);
        publishNegotiationEnded(saved);

        // Người nhận từ chối thì món bị từ chối là bài chính; chủ bài từ chối (chỉ ở Trao đổi) thì là món đổi
        long refusedItemId = isDonor ? saved.getOfferedItemId() : saved.getItemId();
        long reportedUserId = isDonor ? saved.getReceiverId() : item.donorId();
        boolean ownShipmentHeld = saved.isShipping() && isSwap && saved.isLegShipped(saved.outgoingLegOf(isDonor));
        releaseReservedItems(saved);
        if (!saved.isShipping()) {
            itemService.hide(refusedItemId);
        }

        // Listener của module report chạy ngay trong transaction này để báo cáo và việc huỷ cùng thành công hoặc cùng
        // rollback.
        eventPublisher.publishEvent(new NotAsDescribedReportedEvent(
                requestId, currentUserId, refusedItemId, reportedUserId, reason, requestDto.evidenceMediaIds()));
        notifyRefusal(saved, currentUserId, reportedUserId, ownShipmentHeld);
        if (activityLogService != null) {
            activityLogService.log(
                    ActivityType.REQUEST_CANCEL.name(),
                    currentUserId,
                    "REQUEST",
                    saved.getId(),
                    (String) null,
                    saved.getCancelReason());
        }
        return withReports(toResponse(saved, currentUserId), requestId, currentUserId);
    }

    // Báo cả hai bên khi giao dịch huỷ vì từ chối nhận; bên bị báo cáo biết món đang tạm ẩn và có thể giải trình.
    private void notifyRefusal(Request request, long refuserId, long reportedUserId, boolean ownShipmentHeld) {
        String link = "/requests/" + request.getId();
        String ownItemNotice = " Bài của bạn được mở lại.";
        if (ownShipmentHeld) {
            ownItemNotice = " Bài của món bạn đã gửi vẫn ẩn. Hãy xác nhận khi nhận lại món.";
        } else if (request.isShipping() && request.getOfferedItemId() == null) {
            ownItemNotice = "";
        }
        notificationService.notify(
                refuserId,
                "TRANSACTION_CANCELLED",
                "Đã từ chối nhận",
                "Bạn đã từ chối nhận và gửi báo cáo. Giao dịch đã huỷ." + ownItemNotice + " Admin đang xem xét.",
                link);
        notificationService.notify(
                reportedUserId,
                "TRANSACTION_CANCELLED",
                "Đối phương từ chối nhận món đồ",
                "Đối phương đã từ chối nhận vì món không đúng mô tả. Giao dịch đã huỷ, món của bạn đang tạm ẩn chờ"
                        + " Admin xem xét. Bạn có thể gửi giải trình ở trang Tiến trình giao dịch.",
                link);
    }

    // ===== Đề nghị huỷ có xác nhận của bên kia (GN-06) =====

    /**
     * Một bên đề nghị huỷ giao dịch đã chốt lịch khi chưa tới giờ hẹn (GN-06). Giao dịch chưa huỷ: bên kia được báo và
     * có cancel_request_response_hours giờ để đồng ý, không đồng ý hoặc im lặng.
     *
     * @throws BusinessException REQUEST_INVALID_STATE_TRANSITION khi đã
     *     tới giờ hẹn hoặc sai trạng thái, REQUEST_CANCEL_REQUEST_PENDING khi đã có đề nghị, REQUEST_CANCEL_REASON_INVALID
     *     khi mã lý do không dùng được trước giờ hẹn hoặc thiếu chữ cho "Lý do khác"
     */
    @Transactional
    public RequestResponse requestCancel(long requestId, long currentUserId, CancelRequestRequest requestDto) {
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = loadItemSnapshot(request);
        boolean isDonor = requireParty(request, item, currentUserId);
        Instant now = Instant.now();
        // Từ giờ hẹn trở đi (Giao hàng: từ khi có chiều Đã gửi) hai bên dùng "Giao nhận không thành công"
        if (!request.isBeforeHandoverStart(now) && !request.isResumedAfterMeeting()) {
            throw new BusinessException(RequestErrorCode.REQUEST_INVALID_STATE_TRANSITION);
        }
        if (!requestDto.code().isAllowedBeforeMeeting()) {
            throw new BusinessException(RequestErrorCode.REQUEST_CANCEL_REASON_INVALID);
        }
        String reason = cleanCancelReason(requestDto.code(), requestDto.reason());
        return toResponse(
                createCancelRequest(request, item, currentUserId, isDonor, requestDto.code(), reason, now),
                currentUserId);
    }

    // "Giao nhận không thành công" khi bên kia chưa bấm hoàn tất: chưa huỷ, chỉ tạo đề nghị (GN-06).
    private Request startCancelRequestAfterMeeting(
            Request request,
            ItemSnapshot item,
            long userId,
            boolean isDonor,
            CancelRequestCode code,
            String typedReason,
            List<Long> evidenceMediaIds) {
        Instant now = Instant.now();
        if (request.isBeforeMeetingTime(now)) {
            throw new BusinessException(RequestErrorCode.REQUEST_BEFORE_MEETING_TIME);
        }
        boolean shipping = "SHIPPING".equals(request.getDeliveryMethod());
        if (!code.isAllowedAfterMeeting(shipping)) {
            throw new BusinessException(RequestErrorCode.REQUEST_CANCEL_REASON_INVALID);
        }
        String reason = cleanCancelReason(code, typedReason);
        Request saved = createCancelRequest(request, item, userId, isDonor, code, reason, now);
        attachHandoverEvidence(saved, userId, evidenceMediaIds);
        return saved;
    }

    private Request createCancelRequest(
            Request request,
            ItemSnapshot item,
            long userId,
            boolean isDonor,
            CancelRequestCode code,
            String reason,
            Instant now) {
        request.requestCancel(userId, isDonor, code, reason, now);
        Request saved = requestRepository.save(request);

        int responseHours = configService.getInt(ConfigKey.CANCEL_REQUEST_RESPONSE_HOURS);
        Instant dueAt = now.plus(responseHours, ChronoUnit.HOURS);
        long otherUserId = isDonor ? saved.getReceiverId() : item.donorId();
        notificationService.notify(
                otherUserId,
                "CANCEL_REQUESTED",
                "Đề nghị huỷ giao dịch",
                nameOrDefault(userId) + " đề nghị huỷ giao dịch vì " + code.phraseForOtherParty(reason)
                        + ". Bạn có đồng ý không? Hạn phản hồi " + VietnamTime.format(dueAt) + ".",
                "/requests/" + saved.getId());
        return saved;
    }

    // Lý do "Lý do khác" bắt buộc có chữ từ 5 ký tự; các mã còn lại chữ là phần ghi thêm, có thể bỏ trống.
    private String cleanCancelReason(CancelRequestCode code, String reason) {
        String text = reason == null ? "" : reason.trim();
        if (code == CancelRequestCode.OTHER && text.length() < 5) {
            throw new BusinessException(RequestErrorCode.REQUEST_CANCEL_REASON_INVALID);
        }
        return text.isEmpty() ? null : text;
    }

    private String requireTypedReason(String typedReason) {
        if (typedReason.length() < 5) {
            throw new BusinessException(RequestErrorCode.REQUEST_CANCEL_REASON_INVALID);
        }
        return typedReason;
    }

    // Nội dung khiếu nại khi có mã lý do: nhãn của mã, kèm chữ người dùng nhập nếu có.
    private String describeFailure(CancelRequestCode code, String typedReason) {
        if (code == CancelRequestCode.OTHER) {
            return requireTypedReason(typedReason);
        }
        return typedReason.isEmpty() ? code.label() : code.label() + ". " + typedReason;
    }

    private String nameOrDefault(long userId) {
        String name = findUserName(userId);
        return name == null || name.isBlank() ? "Đối phương" : name;
    }

    /**
     * Người đề nghị rút lại đề nghị huỷ trước khi bên kia phản hồi (GN-06).
     *
     * @throws BusinessException REQUEST_CANCEL_REQUEST_NOT_FOUND khi không có đề nghị đang chờ, REQUEST_FORBIDDEN khi
     *     không phải người đề nghị
     */
    @Transactional
    public RequestResponse withdrawCancelRequest(long requestId, long currentUserId) {
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = loadItemSnapshot(request);
        boolean isDonor = requireParty(request, item, currentUserId);
        request.withdrawCancelRequest(currentUserId);
        Request saved = requestRepository.save(request);

        long otherUserId = isDonor ? saved.getReceiverId() : item.donorId();
        notificationService.notify(
                otherUserId,
                "CANCEL_REQUEST_WITHDRAWN",
                "Đề nghị huỷ đã được rút lại",
                nameOrDefault(currentUserId) + " đã rút lại đề nghị huỷ. Giao dịch tiếp tục như thường.",
                "/requests/" + saved.getId());
        return toResponse(saved, currentUserId);
    }

    /**
     * Bên kia đồng ý đề nghị huỷ (GN-06): giao dịch huỷ, không phạt ai, bài chính và món đổi được nhả, báo hai bên.
     *
     * @throws BusinessException REQUEST_CANCEL_REQUEST_NOT_FOUND khi không có đề nghị đang chờ, REQUEST_FORBIDDEN khi
     *     người gọi chính là người đề nghị
     */
    @Transactional
    public RequestResponse acceptCancelRequest(long requestId, long currentUserId) {
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = loadItemSnapshot(request);
        boolean isDonor = requireParty(request, item, currentUserId);
        request.acceptCancelRequest(currentUserId, isDonor);

        Request saved = finishCancelByAgreement(request, currentUserId);
        String link = "/requests/" + saved.getId();
        notificationService.notify(
                saved.getCancelRequestedBy(),
                "TRANSACTION_CANCELLED",
                "Giao dịch đã được huỷ",
                nameOrDefault(currentUserId)
                        + " đã đồng ý huỷ giao dịch. Bài đăng được mở lại và không bên nào bị trừ sao."
                        + shippedItemsNotice(saved),
                link);
        notificationService.notify(
                currentUserId,
                "TRANSACTION_CANCELLED",
                "Giao dịch đã được huỷ",
                "Bạn đã đồng ý huỷ giao dịch. Bài đăng được mở lại và không bên nào bị trừ sao."
                        + shippedItemsNotice(saved),
                link);
        return toResponse(saved, currentUserId);
    }

    // Phần chung của huỷ theo đề nghị: lưu, nhả bài chính và món đổi (releaseReservedItems trả lại thời gian hiển thị),
    // báo bài mở lại, ghi nhật ký.
    private Request finishCancelByAgreement(Request request, Long actorUserId) {
        Request saved = requestRepository.save(request);
        publishNegotiationEnded(saved);
        releaseReservedItems(saved);
        notifyItemReopened(saved);
        // Hệ thống tự huỷ (actorUserId null) thì không có người để ghi nhật ký
        if (activityLogService != null && actorUserId != null) {
            activityLogService.log(
                    ActivityType.REQUEST_CANCEL.name(),
                    actorUserId,
                    "REQUEST",
                    saved.getId(),
                    (String) null,
                    saved.getCancelReason());
        }
        return saved;
    }

    /**
     * Bên kia không đồng ý đề nghị huỷ (GN-06): giao dịch sang DISPUTED và mở khiếu nại sự cố giao nhận gồm lý do của
     * hai bên. Giải trình là bắt buộc, ảnh không bắt buộc.
     *
     * @throws BusinessException REQUEST_CANCEL_REQUEST_NOT_FOUND khi không có đề nghị đang chờ, REQUEST_FORBIDDEN khi
     *     người gọi chính là người đề nghị
     */
    @Transactional
    public RequestResponse rejectCancelRequest(long requestId, long currentUserId, RejectCancelRequest requestDto) {
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = loadItemSnapshot(request);
        requireParty(request, item, currentUserId);
        Request saved = disputeCancelRequest(
                request, currentUserId, requestDto.explanation().trim(), requestDto.evidenceMediaIds());
        return withReports(toResponse(saved, currentUserId), requestId, currentUserId);
    }

    // Chuyển DISPUTED và báo module report mở khiếu nại. Dùng cho "Không đồng ý" và cho việc bên kia bấm hoàn tất khi
    // có đề nghị huỷ đang chờ (GN-06).
    private Request disputeCancelRequest(
            Request request, long rejecterId, String explanation, List<Long> evidenceMediaIds) {
        long requesterId = request.getCancelRequestedBy() == null ? 0 : request.getCancelRequestedBy();
        String summary = request.cancelRequestSummary();
        request.rejectCancelRequest(rejecterId);
        attachMediaInternal(request.getId(), rejecterId, evidenceMediaIds, "DISPUTE");
        Request saved = requestRepository.save(request);

        String note = nameOrDefault(requesterId) + " đề nghị huỷ giao dịch. " + summary
                + ". Bên kia không đồng ý và giải trình: " + explanation;
        // Listener của module report chạy ngay trong transaction này để khiếu nại và DISPUTED cùng thành công hoặc
        // cùng rollback.
        eventPublisher.publishEvent(
                new CancelRequestRejectedEvent(saved.getId(), requesterId, note, saved.isCancelRequestAccusation()));
        notificationService.notify(
                requesterId,
                "CANCEL_REQUEST_REJECTED",
                "Đề nghị huỷ không được đồng ý",
                nameOrDefault(rejecterId) + " không đồng ý huỷ giao dịch và đã giải trình. Giao dịch chuyển sang sự cố"
                        + " giao nhận, chờ Admin xem xét.",
                "/requests/" + saved.getId());
        return saved;
    }

    /**
     * Việc nền: đề nghị huỷ quá cancel_request_response_hours giờ mà bên kia im lặng thì huỷ như "Đồng ý" (GN-06).
     * Lý do "bên kia không đến điểm hẹn" hoặc "chưa gửi hàng" thì mở thêm báo cáo không đến hẹn nhắm vào bên im lặng để
     * Admin xem. Không tự trừ sao.
     *
     * @return true nếu đã huỷ, false nếu đề nghị đã được xử lý hoặc chưa tới hạn
     */
    @Transactional
    public boolean expireCancelRequest(long requestId, Instant now) {
        Request request = requestRepository.findByIdForUpdate(requestId).orElse(null);
        int responseHours = configService.getInt(ConfigKey.CANCEL_REQUEST_RESPONSE_HOURS);
        if (request == null
                || !request.hasPendingCancelRequest()
                || request.getCancelRequestedAt()
                        .plus(responseHours, ChronoUnit.HOURS)
                        .isAfter(now)) {
            return false;
        }

        long requesterId = request.getCancelRequestedBy();
        CancelRequestCode code = request.getCancelRequestCode();
        String note = request.cancelRequestSummary();
        request.expireCancelRequest("Bên kia không phản hồi đề nghị huỷ trong " + responseHours + " giờ.");
        Request saved = finishCancelByAgreement(request, requesterId);

        long silentUserId = findOtherPartyId(saved, requesterId);
        String link = "/requests/" + saved.getId();
        notificationService.notify(
                requesterId,
                "TRANSACTION_CANCELLED",
                "Giao dịch đã được huỷ",
                "Giao dịch đã huỷ vì bên kia không phản hồi đề nghị huỷ trong " + responseHours
                        + " giờ. Bài đăng được mở lại và không bên nào bị trừ sao."
                        + shippedItemsNotice(saved),
                link);
        notificationService.notify(
                silentUserId,
                "TRANSACTION_CANCELLED",
                "Giao dịch đã được huỷ",
                "Giao dịch đã huỷ vì bạn không phản hồi đề nghị huỷ trong " + responseHours
                        + " giờ. Bài đăng được mở lại và không bên nào bị trừ sao."
                        + shippedItemsNotice(saved),
                link);

        if (code == CancelRequestCode.COUNTERPART_NO_SHOW || code == CancelRequestCode.COUNTERPART_NOT_SHIPPED) {
            String issue = code == CancelRequestCode.COUNTERPART_NO_SHOW ? "không đến điểm hẹn" : "không gửi hàng";
            eventPublisher.publishEvent(
                    new SilentCancelRequestReportedEvent(saved.getId(), requesterId, silentUserId, issue, note));
        }
        return true;
    }

    // ===== Giới hạn giờ hẹn, dời lịch và giao dịch kẹt (GN-11, GN-12) =====

    // GN-11: giờ hẹn xa nhất meeting_max_days_ahead ngày tính từ lúc đề xuất. Với Giao hàng là ngày gửi hàng dự kiến.
    private void requireMeetingTimeNotTooFar(Instant meetingTime, Instant now) {
        int maxDays = configService.getInt(ConfigKey.MEETING_MAX_DAYS_AHEAD);
        if (meetingTime.isAfter(now.plus(maxDays, ChronoUnit.DAYS))) {
            throw new BusinessException(
                    RequestErrorCode.REQUEST_SCHEDULE_TOO_FAR, "Chỉ hẹn trong vòng " + maxDays + " ngày tới");
        }
    }

    /**
     * Một bên đề nghị dời lịch sau khi chốt (GN-11). Lịch cũ giữ nguyên, bên kia được báo và có thời gian phản hồi tới
     * sớm hơn giữa giờ hẹn cũ và cancel_request_response_hours giờ.
     *
     * @throws BusinessException REQUEST_SCHEDULE_PAST_TIME, REQUEST_SCHEDULE_TOO_FAR, REQUEST_RESCHEDULE_NOT_ALLOWED,
     *     REQUEST_RESCHEDULE_LIMIT_REACHED, REQUEST_RESCHEDULE_PENDING, REQUEST_CANCEL_REQUEST_PENDING
     */
    @Transactional
    public RequestResponse proposeReschedule(long requestId, long currentUserId, RescheduleRequest requestDto) {
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = loadItemSnapshot(request);
        boolean isDonor = requireParty(request, item, currentUserId);
        Instant now = Instant.now();
        if (requestDto.meetingTime().isBefore(now)) {
            throw new BusinessException(RequestErrorCode.REQUEST_SCHEDULE_PAST_TIME);
        }
        requireMeetingTimeNotTooFar(requestDto.meetingTime(), now);
        if (request.isExchangeShipping()) {
            deadlineCalculator.exchangeShippingWindowStart(requestDto.meetingTime(), now);
        }

        String newPlace =
                requestDto.meetingPlace() == null || requestDto.meetingPlace().isBlank()
                        ? null
                        : requestDto.meetingPlace().trim();
        int maxCount = configService.getInt(ConfigKey.RESCHEDULE_MAX_COUNT);
        request.proposeReschedule(currentUserId, requestDto.meetingTime(), newPlace, now, maxCount);
        Request saved = requestRepository.save(request);

        Instant dueAt = deadlineCalculator.of(saved).rescheduleExpiresAt();
        long otherUserId = isDonor ? saved.getReceiverId() : item.donorId();
        notificationService.notify(
                otherUserId,
                "RESCHEDULE_PROPOSED",
                "Đề nghị dời lịch",
                nameOrDefault(currentUserId) + " đề nghị dời lịch sang " + VietnamTime.format(requestDto.meetingTime())
                        + (newPlace == null ? "" : " tại " + newPlace) + ". Bạn có đồng ý không? Hạn phản hồi "
                        + VietnamTime.format(dueAt) + ".",
                "/requests/" + saved.getId());
        return toResponse(saved, currentUserId);
    }

    /** Bên kia đồng ý dời lịch (GN-11): đổi lịch, liên hệ vẫn mở, tăng bộ đếm số lần dời. */
    @Transactional
    public RequestResponse acceptReschedule(long requestId, long currentUserId) {
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = loadItemSnapshot(request);
        requireParty(request, item, currentUserId);
        long proposerId = request.getRescheduleProposedBy() == null ? 0 : request.getRescheduleProposedBy();
        Instant windowStart = null;
        if (request.hasPendingReschedule() && proposerId != currentUserId) {
            Instant now = Instant.now();
            Instant dueAt = deadlineCalculator.rescheduleExpiresAt(request);
            if (!dueAt.isAfter(now) || !request.getRescheduleMeetingTime().isAfter(now)) {
                throw new BusinessException(RequestErrorCode.REQUEST_RESCHEDULE_EXPIRED);
            }
            if (request.isExchangeShipping()) {
                windowStart = deadlineCalculator.exchangeShippingWindowStart(request.getRescheduleMeetingTime(), now);
            }
        }
        request.acceptReschedule(currentUserId);
        if (windowStart != null) {
            request.setExchangeShippingWindowStart(windowStart);
        }
        Request saved = requestRepository.save(request);

        notificationService.notify(
                proposerId,
                "RESCHEDULE_ACCEPTED",
                "Đã đồng ý dời lịch",
                nameOrDefault(currentUserId) + " đã đồng ý dời lịch. Giờ hẹn mới là "
                        + VietnamTime.format(saved.getMeetingTime())
                        + (saved.getMeetingPlace() == null ? "" : " tại " + saved.getMeetingPlace()) + ".",
                "/requests/" + saved.getId());
        return toResponse(saved, currentUserId);
    }

    /** Bên kia từ chối dời lịch (GN-11): giữ lịch cũ, báo người đề nghị. */
    @Transactional
    public RequestResponse rejectReschedule(long requestId, long currentUserId) {
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = loadItemSnapshot(request);
        requireParty(request, item, currentUserId);
        long proposerId = request.getRescheduleProposedBy() == null ? 0 : request.getRescheduleProposedBy();
        request.rejectReschedule(currentUserId);
        Request saved = requestRepository.save(request);

        notificationService.notify(
                proposerId,
                "RESCHEDULE_REJECTED",
                "Không đồng ý dời lịch",
                nameOrDefault(currentUserId) + " không đồng ý dời lịch. Lịch cũ được giữ là "
                        + VietnamTime.format(saved.getMeetingTime()) + ".",
                "/requests/" + saved.getId());
        return toResponse(saved, currentUserId);
    }

    /**
     * Việc nền: đề nghị dời lịch hết hạn thì giữ lịch cũ và báo người đề nghị (GN-11).
     *
     * @return true nếu đã xử lý, false nếu đề nghị đã được trả lời hoặc chưa tới hạn
     */
    @Transactional
    public boolean expireReschedule(long requestId, Instant now) {
        Request request = requestRepository.findByIdForUpdate(requestId).orElse(null);
        if (request == null || !request.hasPendingReschedule()) {
            return false;
        }
        Instant dueAt = deadlineCalculator.of(request).rescheduleExpiresAt();
        if (dueAt.isAfter(now)) {
            return false;
        }
        long proposerId = request.getRescheduleProposedBy();
        request.expireReschedule();
        requestRepository.save(request);
        notificationService.notify(
                proposerId,
                "RESCHEDULE_EXPIRED",
                "Đề nghị dời lịch đã hết hạn",
                "Bên kia chưa trả lời kịp nên đề nghị dời lịch hết hạn. Lịch cũ được giữ là "
                        + VietnamTime.format(request.getMeetingTime()) + ".",
                "/requests/" + request.getId());
        if (proposerId == request.getReceiverId()) {
            findItemSnapshot(request.getItemId())
                    .ifPresent(item -> notificationService.publishRealtimeUpdate(item.donorId(), "REQUEST", requestId));
        } else {
            notificationService.publishRealtimeUpdate(request.getReceiverId(), "REQUEST", requestId);
        }
        return true;
    }

    /**
     * Việc nền: giao dịch Gặp trực tiếp đã chốt lịch mà qua giờ hẹn confirmed_stale_cancel_days ngày vẫn chưa bên nào
     * bấm gì thì tự huỷ, không phạt ai, nhả bài, báo hai bên (GN-12).
     *
     * @return true nếu đã huỷ
     */
    @Transactional
    public boolean cancelStaleConfirmed(long requestId, Instant now) {
        Request request = requestRepository.findByIdForUpdate(requestId).orElse(null);
        int staleDays = configService.getInt(ConfigKey.CONFIRMED_STALE_CANCEL_DAYS);
        if (request == null
                || request.getStatus() != RequestStatus.LOGISTICS_CONFIRMED
                || request.getMeetingTime() == null
                || request.hasPendingCancelRequest()
                || request.hasPendingReschedule()
                || request.getExchangeShippingWindowStart() != null
                || staleThreshold(request, staleDays).isAfter(now)) {
            return false;
        }

        String since =
                request.isShipping() ? "hạn gửi hàng mà chưa chiều nào được gửi" : "giờ hẹn mà chưa bên nào xác nhận";
        request.cancelAsStale("Quá " + staleDays + " ngày kể từ " + since + ".");
        Request saved = finishCancelByAgreement(request, null);

        String message = "Giao dịch đã tự huỷ vì quá " + staleDays + " ngày kể từ " + since
                + ". Bài đăng được mở lại và không bên nào bị trừ sao.";
        String link = "/requests/" + saved.getId();
        notificationService.notify(
                saved.getReceiverId(), "TRANSACTION_CANCELLED", "Giao dịch đã tự huỷ", message, link);
        notificationService.notify(
                loadItemSnapshot(saved).donorId(), "TRANSACTION_CANCELLED", "Giao dịch đã tự huỷ", message, link);
        return true;
    }

    // GN-12: mốc tự huỷ giao dịch kẹt. Gặp trực tiếp tính từ giờ hẹn, Giao hàng tính từ hạn gửi.
    private Instant staleThreshold(Request request, int staleDays) {
        return deadlineCalculator.staleBase(request).plus(staleDays, ChronoUnit.DAYS);
    }

    // ===== Nhắc hạn (GN-13) =====

    // Số giờ trước hạn thì nhắc bên được hỏi (deadline_reminder_hours_before_response).
    private Instant reminderTime(Instant deadline) {
        int hours = configService.getInt(ConfigKey.DEADLINE_REMINDER_HOURS_BEFORE_RESPONSE);
        return deadline.minus(hours, ChronoUnit.HOURS);
    }

    /**
     * Việc nền: nhắc lần hai khi còn 24 giờ nữa hệ thống tự hoàn tất vì bên kia im lặng (GN-13). Gặp trực tiếp nhắc bên
     * chưa bấm, Giao hàng nhắc bên nhận của từng chiều. Mỗi nhắc chỉ gửi một lần.
     *
     * @return true nếu đã gửi ít nhất một nhắc
     */
    @Transactional
    public boolean remindAutoConfirm(long requestId, Instant now) {
        Request request = requestRepository.findById(requestId).orElse(null);
        if (request == null || request.getStatus() != RequestStatus.AWAITING_HANDOVER) {
            return false;
        }
        if (request.isExchangeShipping() && reportService != null && reportService.hasReportForRequest(requestId)) {
            return false;
        }
        ItemSnapshot item = loadItemSnapshot(request);
        String link = "/requests/" + request.getId();
        boolean sent = false;
        if (request.isShipping()) {
            for (int leg = 1; leg <= request.requiredLegs(); leg++) {
                Instant autoAt = deadlineCalculator.legAutoReceiveAt(request, leg);
                Instant shippedAt = leg == 1 ? request.getDonorShippedAt() : request.getReceiverShippedAt();
                if (autoAt != null && !autoAt.minus(1, ChronoUnit.DAYS).isAfter(now)) {
                    sent |= remindOnce(
                            receiverOfLeg(request, item, leg),
                            "HANDOVER_AUTO_CONFIRM_REMINDER",
                            link,
                            shippedAt,
                            "Hàng đã được gửi cho bạn. Nếu bạn không phản hồi, hệ thống sẽ tự ghi nhận bạn đã nhận lúc "
                                    + VietnamTime.format(autoAt) + ".");
                }
            }
            return sent;
        }
        Instant autoAt = deadlineCalculator.autoConfirmAt(request);
        if (autoAt == null || autoAt.minus(1, ChronoUnit.DAYS).isAfter(now)) {
            return false;
        }
        boolean donorConfirmed = request.getDonorHandoverAt() != null;
        long silentUserId = donorConfirmed ? request.getReceiverId() : item.donorId();
        Instant confirmedAt = donorConfirmed ? request.getDonorHandoverAt() : request.getReceiverHandoverAt();
        return remindOnce(
                silentUserId,
                "HANDOVER_AUTO_CONFIRM_REMINDER",
                link,
                confirmedAt,
                "Bên kia đã bấm hoàn tất giao nhận. Nếu bạn không phản hồi, hệ thống sẽ tự ghi nhận hoàn tất lúc "
                        + VietnamTime.format(autoAt) + ".");
    }

    /**
     * Việc nền: nhắc cả hai bên khi còn 24 giờ nữa giao dịch chưa chốt lịch bị tự huỷ (GN-13).
     *
     * @return true nếu đã gửi nhắc
     */
    @Transactional
    public boolean remindScheduleAutoCancel(long requestId, Instant now) {
        Request request = requestRepository.findById(requestId).orElse(null);
        if (request == null) {
            return false;
        }
        Instant cancelAt = deadlineCalculator.autoCancelAt(request);
        boolean notConfirmedYet = request.getStatus() == RequestStatus.RESERVED
                || request.getStatus() == RequestStatus.AWAITING_LOGISTICS;
        if (!notConfirmedYet
                || cancelAt == null
                || request.getReservedAt() == null
                || cancelAt.minus(1, ChronoUnit.DAYS).isAfter(now)
                || !cancelAt.isAfter(now)) {
            return false;
        }
        String message = "Giao dịch sẽ tự huỷ lúc " + VietnamTime.format(cancelAt)
                + " nếu hai bên chưa chốt lịch. Hãy chốt lịch giao nhận sớm.";
        String link = "/requests/" + request.getId();
        boolean sent = remindOnce(
                request.getReceiverId(), "SCHEDULE_AUTO_CANCEL_REMINDER", link, request.getReservedAt(), message);
        sent |= remindOnce(
                loadItemSnapshot(request).donorId(),
                "SCHEDULE_AUTO_CANCEL_REMINDER",
                link,
                request.getReservedAt(),
                message);
        return sent;
    }

    /**
     * Việc nền: nhắc bên được hỏi một lần khi còn deadline_reminder_hours_before_response giờ nữa hết hạn phản hồi đề
     * nghị huỷ (GN-13). Im lặng thì giao dịch tự huỷ.
     */
    @Transactional
    public boolean remindCancelRequest(long requestId, Instant now) {
        Request request = requestRepository.findById(requestId).orElse(null);
        if (request == null || !request.hasPendingCancelRequest()) {
            return false;
        }
        Instant expiresAt = deadlineCalculator.cancelRequestExpiresAt(request);
        if (reminderTime(expiresAt).isAfter(now) || !expiresAt.isAfter(now)) {
            return false;
        }
        long requesterId = request.getCancelRequestedBy();
        return remindOnce(
                findOtherPartyId(request, requesterId),
                "CANCEL_REQUEST_REMINDER",
                "/requests/" + request.getId(),
                request.getCancelRequestedAt(),
                nameOrDefault(requesterId) + " đang chờ bạn trả lời đề nghị huỷ giao dịch. Hạn phản hồi là "
                        + VietnamTime.format(expiresAt) + ", im lặng thì giao dịch tự huỷ.");
    }

    /** Việc nền: nhắc bên được hỏi một lần khi sắp hết hạn phản hồi đề nghị dời lịch (GN-13). */
    @Transactional
    public boolean remindReschedule(long requestId, Instant now) {
        Request request = requestRepository.findById(requestId).orElse(null);
        if (request == null || !request.hasPendingReschedule()) {
            return false;
        }
        Instant expiresAt = deadlineCalculator.rescheduleExpiresAt(request);
        if (reminderTime(expiresAt).isAfter(now) || !expiresAt.isAfter(now)) {
            return false;
        }
        long proposerId = request.getRescheduleProposedBy();
        return remindOnce(
                findOtherPartyId(request, proposerId),
                "RESCHEDULE_REMINDER",
                "/requests/" + request.getId(),
                request.getRescheduleProposedAt(),
                nameOrDefault(proposerId) + " đang chờ bạn trả lời đề nghị dời lịch. Hạn phản hồi là "
                        + VietnamTime.format(expiresAt) + ", hết hạn thì giữ lịch cũ.");
    }

    /** Việc nền: nhắc cả hai bên khi còn 24 giờ nữa tới giờ hẹn (GN-13), mỗi bên một lần. */
    @Transactional
    public boolean remindMeeting(long requestId, Instant now) {
        Request request = requestRepository.findById(requestId).orElse(null);
        if (request == null
                || request.getStatus() != RequestStatus.LOGISTICS_CONFIRMED
                || request.isShipping()
                || request.getMeetingTime() == null
                || request.getMeetingTime().minus(1, ChronoUnit.DAYS).isAfter(now)
                || !request.getMeetingTime().isAfter(now)) {
            return false;
        }
        Instant since = request.getMeetingTime().minus(1, ChronoUnit.DAYS);
        String message = "Còn khoảng 24 giờ nữa tới giờ hẹn lúc " + VietnamTime.format(request.getMeetingTime())
                + (request.getMeetingPlace() == null ? "" : " tại " + request.getMeetingPlace()) + ".";
        String link = "/requests/" + request.getId();
        boolean sent = remindOnce(request.getReceiverId(), "MEETING_REMINDER", link, since, message);
        sent |= remindOnce(loadItemSnapshot(request).donorId(), "MEETING_REMINDER", link, since, message);
        return sent;
    }

    /**
     * Việc nền: tự ghi nhận Đã nhận cho từng chiều Giao hàng đã gửi mà bên nhận im lặng quá auto_confirm_days_shipping
     * ngày kể từ lúc gửi (GN-09, GN-12). Chiều chưa gửi không bao giờ tự hoàn tất. Mọi chiều Đã nhận thì giao dịch hoàn
     * tất với cờ autoConfirmed. Giao dịch có khiếu nại đang mở thì tạm dừng. Nếu đã tiếp tục thì cho bên nhận thời gian
     * phản hồi từ mốc tiếp tục hoặc mốc báo gửi, tuỳ mốc nào đến sau.
     *
     * @return true nếu có ít nhất một chiều được tự ghi nhận
     */
    @Transactional
    public boolean autoReceiveShippingLegs(long requestId, Instant now) {
        Request request = requestRepository.findByIdForUpdate(requestId).orElse(null);
        if (request == null || !request.isShipping() || request.getStatus() != RequestStatus.AWAITING_HANDOVER) {
            return false;
        }
        if (reportService != null
                && (request.isExchangeShipping()
                        ? reportService.hasReportForRequest(requestId)
                        : reportService.hasPendingDisputeForRequest(requestId))) {
            return false;
        }
        int days = configService.getInt(ConfigKey.AUTO_CONFIRM_DAYS_SHIPPING);
        ItemSnapshot item = loadItemSnapshot(request);
        List<Integer> receivedLegs = new ArrayList<>();
        for (int leg = 1; leg <= request.requiredLegs(); leg++) {
            Instant dueAt = deadlineCalculator.legAutoReceiveAt(request, leg);
            if (dueAt != null && (dueAt.isBefore(now) || (request.isExchangeShipping() && dueAt.equals(now)))) {
                request.autoReceive(leg, now);
                receivedLegs.add(leg);
            }
        }
        if (receivedLegs.isEmpty()) {
            return false;
        }

        Request saved = requestRepository.save(request);
        if (saved.getStatus() == RequestStatus.COMPLETED) {
            completeShippingAutomatically(saved, item, receivedLegs, days);
        } else {
            notifyLegAutoReceived(saved, item, receivedLegs, days);
        }
        return true;
    }

    // Bên nhận của chiều: chiều 1 là người nhận, chiều 2 là chủ bài.
    private long receiverOfLeg(Request request, ItemSnapshot item, int leg) {
        return leg == 1 ? request.getReceiverId() : item.donorId();
    }

    private void notifyLegAutoReceived(Request request, ItemSnapshot item, List<Integer> legs, int days) {
        String link = "/requests/" + request.getId();
        for (int leg : legs) {
            long silent = receiverOfLeg(request, item, leg);
            long sender = leg == 1 ? item.donorId() : request.getReceiverId();
            Long itemId = leg == 1 ? request.getItemId() : request.getOfferedItemId();
            String title = itemId == null ? "đã gửi" : findItemTitle(itemId);
            notificationService.notify(
                    silent,
                    "HANDOVER_CONFIRMED",
                    "Hệ thống đã ghi nhận bạn nhận hàng",
                    "Món " + title + " được ghi nhận là đã nhận vì bạn không phản hồi trong " + days + " ngày.",
                    link);
            notificationService.notify(
                    sender,
                    "HANDOVER_CONFIRMED",
                    "Món đã được ghi nhận là đã nhận",
                    "Món " + title + " được ghi nhận là đã nhận vì " + nameOrDefault(silent) + " không phản hồi trong "
                            + days + " ngày.",
                    link);
        }
    }

    // Hoàn tất tự động: bên im lặng và bên đã bấm nhận hai câu khác nhau (GN-09).
    private void completeShippingAutomatically(Request saved, ItemSnapshot item, List<Integer> legs, int days) {
        itemService.markTraded(saved.getItemId());
        if (saved.getOfferedItemId() != null) {
            itemService.markTraded(saved.getOfferedItemId());
        }
        if (reputationService != null) {
            reputationService.onCompleted(saved.getId());
        }
        int complaintHours = complaintWindowHours();
        Instant complaintDeadline = ComplaintWindow.deadline(saved.getCompletedAt(), complaintHours);
        String link = "/requests/" + saved.getId();
        java.util.Set<Long> silentUsers = new java.util.LinkedHashSet<>();
        for (int leg : legs) {
            silentUsers.add(receiverOfLeg(saved, item, leg));
        }
        for (long userId : java.util.List.of(item.donorId(), saved.getReceiverId())) {
            if (silentUsers.contains(userId)) {
                notificationService.notify(
                        userId,
                        "TRANSACTION_COMPLETED",
                        "Giao dịch đã tự hoàn tất",
                        "Giao dịch đã tự hoàn tất vì bạn không phản hồi trong " + days + " ngày. Bạn có thể khiếu nại"
                                + " tới " + VietnamTime.format(complaintDeadline) + ".",
                        link);
            } else {
                long silent = silentUsers.iterator().next();
                notificationService.notify(
                        userId,
                        "TRANSACTION_COMPLETED",
                        "Giao dịch đã hoàn tất",
                        "Giao dịch đã hoàn tất vì " + nameOrDefault(silent) + " không phản hồi trong " + days
                                + " ngày. " + ComplaintWindow.sentence(complaintHours, complaintDeadline),
                        link);
            }
        }
    }

    /**
     * Việc nền: nhắc hạn gửi hàng cho từng chiều chưa gửi (GN-12). Mỗi chiều nhắc một lần khi tới ngày gửi dự kiến (báo
     * bên gửi) và một lần khi quá hạn gửi (báo bên gửi và báo bên nhận về quyền báo chưa nhận được hàng). Không gửi lặp.
     *
     * @return true nếu đã gửi ít nhất một thông báo
     */
    @Transactional
    public boolean remindShipping(long requestId, Instant now) {
        Request request = requestRepository.findById(requestId).orElse(null);
        if (request == null
                || !request.isShipping()
                || request.getExchangeShippingWindowStart() != null
                || !request.isHandoverOpen()
                || request.getMeetingTime() == null
                || request.getMeetingTime().isAfter(now)) {
            return false;
        }
        ItemSnapshot item = loadItemSnapshot(request);
        Instant sendDeadline = deadlineCalculator.sendDeadlineAt(request);
        String link = "/requests/" + request.getId();
        boolean sent = false;
        for (int leg = 1; leg <= request.requiredLegs(); leg++) {
            if (request.isLegShipped(leg)) {
                continue;
            }
            long sender = leg == 1 ? item.donorId() : request.getReceiverId();
            long receiver = receiverOfLeg(request, item, leg);
            Instant since = request.getMeetingTime();
            sent |= remindOnce(
                    sender,
                    "SHIP_DATE_REMINDER",
                    link,
                    since,
                    "Đã tới ngày gửi hàng dự kiến. Hãy gửi hàng và bấm Tôi đã gửi hàng trước "
                            + VietnamTime.format(sendDeadline) + ".");
            if (!sendDeadline.isAfter(now)) {
                sent |= remindOnce(
                        sender,
                        "SHIP_OVERDUE_REMINDER",
                        link,
                        since,
                        "Đã quá hạn gửi hàng. Bên nhận có thể báo chưa nhận được hàng và đề nghị huỷ giao dịch.");
                sent |= remindOnce(
                        receiver,
                        "SHIP_OVERDUE_NOTICE",
                        link,
                        since,
                        "Bên kia đã quá hạn gửi hàng. Bạn có thể bấm Giao nhận không thành công để đề nghị huỷ giao dịch.");
            }
        }
        return sent;
    }

    @Transactional
    public boolean processExchangeShippingWindow(long requestId, Instant now) {
        Request request = requestRepository.findByIdForUpdate(requestId).orElse(null);
        if (request == null
                || !request.isExchangeShipping()
                || !request.isHandoverOpen()
                || request.getExchangeShippingWindowStart() == null
                || now.isBefore(request.getExchangeShippingWindowStart())
                || (request.isLegShipped(1) && request.isLegShipped(2))) {
            return false;
        }

        ItemSnapshot item = loadItemSnapshot(request);
        String link = "/requests/" + requestId;
        if (now.isBefore(request.getMeetingTime())) {
            String reminder = "Đến giờ gửi hàng rồi. Bạn ghé bưu cục và xác nhận trước "
                    + VietnamTime.format(request.getMeetingTime()) + " nhé.";
            boolean donorNotified = remindOnce(
                    item.donorId(), "EXCHANGE_SHIPPING_OPEN", link, request.getExchangeShippingWindowStart(), reminder);
            boolean receiverNotified = remindOnce(
                    request.getReceiverId(),
                    "EXCHANGE_SHIPPING_OPEN",
                    link,
                    request.getExchangeShippingWindowStart(),
                    reminder);
            return donorNotified || receiverNotified;
        }

        if (!request.isAnyLegShipped()) {
            request.cancelExchangeShippingWindow("Cả hai bên chưa xác nhận gửi hàng đúng giờ.");
            requestRepository.save(request);
            releaseReservedItems(request);
            publishNegotiationEnded(request);
            notifyItemReopened(request);
            notifyBothParties(
                    request,
                    "TRANSACTION_CANCELLED",
                    "Giao dịch đã được huỷ vì chưa bên nào gửi hàng. Bài của bạn đã mở lại. "
                            + "Lần sau bạn có thể thử gặp trực tiếp cho thoải mái hơn nhé.");
            return true;
        }

        int unsentLeg = request.isLegShipped(1) ? 2 : 1;
        long sender = unsentLeg == 1 ? request.getReceiverId() : item.donorId();
        long respondent = unsentLeg == 1 ? item.donorId() : request.getReceiverId();
        request.cancelExchangeShippingWindow("Chỉ một bên xác nhận gửi hàng đúng giờ.");
        request.recordExchangeShippingTimeout(unsentLeg);
        requestRepository.save(request);
        itemService.holdForExchangeShipping(request.getItemId(), requestId);
        itemService.holdForExchangeShipping(request.getOfferedItemId(), requestId);
        publishNegotiationEnded(request);
        eventPublisher.publishEvent(new HandoverIssueReportedEvent(
                requestId,
                sender,
                "Hệ thống ghi nhận chỉ một bên xác nhận gửi hàng trong khung giờ đã chốt.",
                null,
                itemOfLeg(request, unsentLeg),
                true));
        notificationService.publishRealtimeUpdate(respondent, "REQUEST", requestId);
        notificationService.notify(
                sender,
                "TRANSACTION_CANCELLED",
                "Giao dịch đã huỷ và cần thu hồi hàng",
                "Rất tiếc, " + nameOrDefault(respondent)
                        + " chưa xác nhận gửi hàng đúng giờ. Bạn liên hệ hãng vận chuyển để thu hồi sớm nhé."
                        + " Bài sẽ giữ ẩn. Khi nhận lại món, bạn hãy xác nhận trong chi tiết giao dịch.",
                link);
        return true;
    }

    @Transactional
    public boolean reopenExchangeShippingItems(long requestId, Instant now) {
        Request request = requestRepository.findByIdForUpdate(requestId).orElse(null);
        if (request == null || request.getExchangeShippingUnsentLeg() == null) {
            return false;
        }
        boolean processed = false;
        for (int leg = 1; leg <= request.requiredLegs(); leg++) {
            Instant reopenAt = request.exchangeItemReopenAt(leg);
            if (reopenAt == null || reopenAt.isAfter(now)) {
                continue;
            }
            request.scheduleExchangeItemReopen(leg, null);
            // Lịch cũ có thể còn mốc mở lại của món đã gửi. Chỉ xử lý chiều chưa gửi.
            if (request.isLegShipped(leg) || request.getExchangeShippingUnsentLeg() != leg) {
                processed = true;
                continue;
            }
            boolean reopened = itemService.releaseExchangeShippingHold(
                    itemOfLeg(request, leg), requestId, request.getReservedAt(), false);
            if (reopened) {
                if (leg == 1) {
                    notifyItemReopened(request);
                }
                long owner = leg == 1 ? loadItemSnapshot(request).donorId() : request.getReceiverId();
                notificationService.notify(
                        owner,
                        "ITEM_REOPENED",
                        "Bài trao đổi đã mở lại",
                        "Bài của món bạn chưa gửi đã mở lại.",
                        "/requests/" + requestId);
            }
            processed = true;
        }
        return processed;
    }

    @Transactional
    public void resolveExchangeShippingTimeoutReport(long requestId, boolean upheld) {
        Request request = loadRequestForUpdate(requestId);
        int leg = request.getExchangeShippingUnsentLeg();
        if (upheld) {
            itemService.releaseExchangeShippingHold(itemOfLeg(request, leg), requestId, request.getReservedAt(), true);
            notifyBothParties(
                    request,
                    "REPORT_CONCLUDED",
                    "Quản trị viên đã xác nhận sự cố giao nhận. Giao dịch vẫn ở trạng thái đã huỷ.");
            return;
        }
        Instant reopenAt = deadlineCalculator.exchangeShippingReopenAt(Instant.now());
        request.scheduleExchangeItemReopen(leg, reopenAt);
        long owner = leg == 1 ? loadItemSnapshot(request).donorId() : request.getReceiverId();
        notificationService.notify(
                owner,
                "EXCHANGE_SHIPPING_ITEM_REOPEN_SCHEDULED",
                "Bài sẽ được mở lại",
                "Quản trị viên đã bác khiếu nại. Bài của bạn sẽ tự mở lại lúc " + VietnamTime.format(reopenAt) + ".",
                "/requests/" + requestId);
        notificationService.publishRealtimeUpdate(findOtherPartyId(request, owner), "REQUEST", requestId);
    }

    /**
     * Việc nền: nhắc cả hai bên một lần khi đã qua giờ hẹn 24 giờ mà chưa bên nào bấm gì (GN-12). Không gửi lặp: kiểm
     * thông báo cùng loại đã gửi kể từ giờ hẹn.
     *
     * @return true nếu đã gửi nhắc cho ít nhất một bên
     */
    @Transactional
    public boolean remindStaleConfirmed(long requestId, Instant now) {
        Request request = requestRepository.findById(requestId).orElse(null);
        if (request == null
                || request.getStatus() != RequestStatus.LOGISTICS_CONFIRMED
                || request.getMeetingTime() == null
                || request.hasPendingCancelRequest()
                || sinceMeetingOrResume(request).plus(1, ChronoUnit.DAYS).isAfter(now)) {
            return false;
        }

        int staleDays = configService.getInt(ConfigKey.CONFIRMED_STALE_CANCEL_DAYS);
        Instant cancelAt = staleThreshold(request, staleDays);
        String message = "Đã qua giờ hẹn mà chưa bên nào xác nhận. Hãy bấm Đã giao nhận xong hoặc Giao nhận không thành"
                + " công. Giao dịch sẽ tự huỷ lúc " + VietnamTime.format(cancelAt) + " nếu vẫn chưa ai xác nhận.";
        String link = "/requests/" + request.getId();
        boolean sent = remindOnce(request.getReceiverId(), "HANDOVER_STALE_REMINDER", link, request, message);
        long donorId = loadItemSnapshot(request).donorId();
        sent |= remindOnce(donorId, "HANDOVER_STALE_REMINDER", link, request, message);
        return sent;
    }

    // Gửi nhắc nếu chưa có thông báo cùng loại kể từ giờ hẹn (không gửi lặp mỗi lần job chạy).
    private boolean remindOnce(long userId, String type, String link, Request request, String message) {
        return remindOnce(userId, type, link, sinceMeetingOrResume(request), message);
    }

    // Nhắc giao dịch kẹt đếm từ giờ hẹn, hoặc từ lúc quay lại sau khi Admin bác đề nghị huỷ nếu muộn hơn.
    private Instant sinceMeetingOrResume(Request request) {
        Instant resumedAt = request.getResumedAt();
        return resumedAt != null && resumedAt.isAfter(request.getMeetingTime()) ? resumedAt : request.getMeetingTime();
    }

    private boolean remindOnce(long userId, String type, String link, Instant since, String message) {
        if (notificationService.hasNotificationSince(userId, type, link, since)) {
            return false;
        }
        notificationService.notify(userId, type, "Nhắc giao nhận", message, link);
        return true;
    }

    // Bên còn lại của giao dịch so với một người đã biết (chủ bài hoặc người nhận).
    private long findOtherPartyId(Request request, long userId) {
        if (request.getReceiverId() == userId) {
            return loadItemSnapshot(request).donorId();
        }
        return request.getReceiverId();
    }

    // Khoá dòng giao dịch: dùng cho các thao tác đổi trạng thái sau khi chốt lịch để hai bên bấm cùng lúc không đè
    // nhau.
    private Request loadRequestForUpdate(long requestId) {
        return requestRepository
                .findByIdForUpdate(requestId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_NOT_FOUND));
    }

    private Request loadRequest(long requestId) {
        return requestRepository
                .findById(requestId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_NOT_FOUND));
    }

    private ItemSnapshot loadItemSnapshot(Request request) {
        return findItemSnapshot(request.getItemId())
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));
    }

    /** Kiểm người thao tác là một trong hai bên; trả về true nếu là chủ bài, false nếu là người nhận. */
    private boolean requireParty(Request request, ItemSnapshot item, long currentUserId) {
        boolean isDonor = item.donorId() == currentUserId;
        boolean isReceiver = request.getReceiverId() == currentUserId;
        if (!isDonor && !isReceiver) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }
        return isDonor;
    }

    @Transactional
    public RequestResponse addGiftReceipt(long requestId, long currentUserId, ShipmentRequest requestDto) {
        Request request = loadRequestForUpdate(requestId);
        if (!requireParty(request, loadItemSnapshot(request), currentUserId)) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }
        if (!request.needsGiftReceipt()) {
            throw new BusinessException(RequestErrorCode.REQUEST_INVALID_STATE_TRANSITION);
        }
        attachShipmentReceipt(request, currentUserId, requireReceiptIds(requestDto), Instant.now());
        requestRepository.save(request);
        notificationService.notify(
                request.getReceiverId(),
                "SHIPMENT_SENT",
                "Đã bổ sung ảnh biên nhận",
                "Người gửi đã bổ sung ảnh biên nhận. Bạn có thể xem ảnh và hạn xác nhận trong chi tiết giao dịch.",
                "/requests/" + requestId);
        return getDetail(requestId, currentUserId);
    }

    private List<Long> requireReceiptIds(ShipmentRequest input) {
        if (input == null
                || input.mediaIds() == null
                || input.mediaIds().isEmpty()
                || input.mediaIds().stream().anyMatch(java.util.Objects::isNull)) {
            throw new BusinessException(RequestErrorCode.REQUEST_SHIPMENT_RECEIPT_REQUIRED);
        }
        return input.mediaIds();
    }

    private void attachShipmentReceipt(Request request, long senderId, List<Long> mediaIds, Instant now) {
        mediaService.attachPrivateImages(mediaIds, senderId);
        saveMediaMappings(request.getId(), senderId, mediaIds, "HANDOVER");
        if (!request.isExchangeShipping()) {
            request.recordGiftReceipt(now);
        }
    }

    private void attachHandoverEvidence(Request request, long currentUserId, List<Long> mediaIds) {
        if (mediaIds != null && !mediaIds.isEmpty()) {
            attachMediaInternal(request.getId(), currentUserId, mediaIds, "HANDOVER");
        }
    }

    /** Huỷ giao dịch do một bên, nhả bài về APPROVED, báo bên kia và ghi nhật ký. Dùng chung cho hai đường huỷ. */
    private Request cancelByParty(
            Request request, ItemSnapshot item, long currentUserId, boolean isDonor, String reason) {
        String prefix = isDonor ? Request.CANCEL_BY_DONOR : Request.CANCEL_BY_RECEIVER;
        request.cancel(prefix + reason);
        Request saved = requestRepository.save(request);
        publishNegotiationEnded(saved);

        releaseReservedItems(saved);
        notifyItemReopened(saved);

        long otherUserId = isDonor ? saved.getReceiverId() : item.donorId();
        notificationService.notify(
                otherUserId,
                "TRANSACTION_CANCELLED",
                "Giao dịch đã bị huỷ",
                "Đối phương đã huỷ giao dịch. Lý do: " + reason,
                "/requests/" + saved.getId());

        if (activityLogService != null) {
            activityLogService.log(
                    ActivityType.REQUEST_CANCEL.name(),
                    currentUserId,
                    "REQUEST",
                    saved.getId(),
                    (String) null,
                    prefix + reason);
        }
        return saved;
    }

    /**
     * Đưa giao dịch DISPUTED ra khỏi trạng thái tranh chấp khi Admin kết luận khiếu nại sự cố giao nhận (GN-07). Giao
     * dịch không ở DISPUTED (ví dụ khiếu nại mở sau khi đã COMPLETED) thì bỏ qua, không làm gì. Từ chối nhận không đi qua
     * đây vì giao dịch đã huỷ ngay.
     *
     * <p>Chấp nhận: CANCELLED, bắt buộc có cách xử lý cho từng món (Mở lại, Ẩn, Đã đổi chủ) áp cùng một luật cho chủ bài
     * và người nhận (GN-14). Bác bỏ: COMPLETED như một lần hoàn tất bình thường (các món sang TRADED, cộng điểm tích
     * luỹ), không cần chọn. Với Giao hàng còn chiều chưa nhận, bác bỏ chỉ cho giao dịch tiếp tục. Cả hai bên đều
     * được thông báo kết quả.
     *
     * @param requestId giao dịch của khiếu nại
     * @param upheld true nếu Admin chấp nhận khiếu nại, false nếu bác bỏ
     * @param adminId Admin kết luận, để ghi nhật ký từng món
     * @param itemOutcomes cách xử lý từng món khi chấp nhận, phải đủ mọi món của giao dịch
     * @return true nếu giao dịch đã được xử lý
     * @throws BusinessException REQUEST_ITEM_OUTCOMES_REQUIRED khi chấp nhận mà thiếu, thừa hoặc trùng lựa chọn của món
     */
    @Transactional
    public boolean resolveDisputedRequest(
            long requestId,
            boolean upheld,
            Long adminId,
            List<ItemDisputeOutcome> itemOutcomes,
            Boolean handoverVerified) {
        Request request = requestRepository.findByIdForUpdate(requestId).orElse(null);
        if (request == null || request.getStatus() != RequestStatus.DISPUTED) {
            return false;
        }

        String message;
        if (upheld) {
            message = cancelUpheldDispute(request, adminId, itemOutcomes);
        } else if (request.isShipping() && !request.isAllLegsReceived()) {
            request.resumeAfterRejectedShippingDispute(Instant.now());
            requestRepository.save(request);
            notifyBothParties(
                    request,
                    "TRANSACTION_RESUMED",
                    "Admin đã bác khiếu nại. Giao dịch tiếp tục vì vẫn còn chiều giao hàng chưa được ghi nhận đã nhận.");
            return true;
        } else if (isCancelDisputeWithoutAccusation(request)) {
            // Đề nghị huỷ không tố ai mà Admin bác: giao dịch tiếp tục, không coi là đã giao nhận xong (GN-06)
            request.resumeAfterRejectedCancel(Instant.now());
            requestRepository.save(request);
            notifyBothParties(
                    request,
                    "TRANSACTION_RESUMED",
                    "Admin đã xem xét đề nghị huỷ và không chấp thuận. Giao dịch tiếp tục theo lịch đã chốt.");
            return true;
        } else if (!request.isShipping() && handoverVerified == null) {
            throw new BusinessException(RequestErrorCode.REQUEST_HANDOVER_VERIFICATION_REQUIRED);
        } else if (!request.isShipping() && Boolean.FALSE.equals(handoverVerified)) {
            request.resumeAfterUnverifiedHandover(Instant.now());
            requestRepository.save(request);
            notifyBothParties(
                    request,
                    "TRANSACTION_RESUMED",
                    "Quản trị viên chưa xác minh được việc giao nhận. Hai bên có thể xác nhận giao nhận,"
                            + " đề nghị hẹn lại hoặc đề nghị huỷ giao dịch.");
            return true;
        } else {
            request.completeAfterDispute(Instant.now());
            requestRepository.save(request);
            itemService.markTraded(request.getItemId());
            if (request.getOfferedItemId() != null) {
                itemService.markTraded(request.getOfferedItemId());
            }
            if (reputationService != null) {
                reputationService.onCompleted(request.getId());
            }
            message =
                    "Admin đã xác minh sự cố giao nhận: việc giao nhận đã diễn ra, giao dịch được công nhận hoàn tất.";
        }

        notifyBothParties(request, upheld ? "TRANSACTION_CANCELLED" : "TRANSACTION_COMPLETED", message);
        return true;
    }

    /**
     * Giao dịch đang tranh chấp vì bên kia không đồng ý một đề nghị huỷ không tố ai (bận, hết nhu cầu, khác). Module
     * report dùng để không tự trừ sao bên không đồng ý và để Admin có đường bác cho giao dịch tiếp tục.
     */
    @Transactional(readOnly = true)
    public boolean isCancelDisputeWithoutAccusation(long requestId) {
        Request request = requestRepository.findById(requestId).orElse(null);
        return request != null && isCancelDisputeWithoutAccusation(request);
    }

    private boolean isCancelDisputeWithoutAccusation(Request request) {
        return request.getStatus() == RequestStatus.DISPUTED
                && request.getCancelRequestedBy() != null
                && !request.isCancelRequestAccusation();
    }

    /**
     * Huỷ giao dịch khi Admin chấp nhận khiếu nại sự cố giao nhận và xử lý từng món theo lựa chọn của Admin (GN-14).
     * Mở lại: bài về APPROVED. Ẩn: bài về APPROVED rồi bị Admin ẩn. Đã đổi chủ: như Ẩn nhưng ghi lý do món đã được trao
     * trong một giao dịch bị huỷ. Không tự hoàn trả, không giữ đồ hay tiền.
     *
     * @return câu thông báo kết quả gửi cho hai bên
     */
    private String cancelUpheldDispute(Request request, Long adminId, List<ItemDisputeOutcome> itemOutcomes) {
        Map<Long, ItemDisputeOutcome.Choice> choices = requireOutcomeForEveryItem(request, itemOutcomes);
        request.cancel(Request.CANCEL_BY_SYSTEM + "Admin xác minh sự cố giao nhận, giao dịch bị huỷ");
        requestRepository.save(request);

        StringBuilder message = new StringBuilder("Admin đã xác minh sự cố giao nhận: giao dịch bị huỷ.");
        ItemSnapshot snapshot = loadItemSnapshot(request);
        Long mainHolder = recordedItemHolder(request, 1, snapshot.donorId(), request.getReceiverId());
        message.append(
                applyItemOutcome(request, request.getItemId(), choices.get(request.getItemId()), adminId, mainHolder));
        if (request.getOfferedItemId() != null) {
            Long offeredHolder = recordedItemHolder(request, 2, request.getReceiverId(), snapshot.donorId());
            message.append(applyItemOutcome(
                    request,
                    request.getOfferedItemId(),
                    choices.get(request.getOfferedItemId()),
                    adminId,
                    offeredHolder));
        }
        return message.toString();
    }

    private Long recordedItemHolder(Request request, int leg, long senderId, long receiverId) {
        if (!request.isShipping() || request.isLegReceived(leg)) {
            return receiverId;
        }
        return request.isLegShipped(leg) ? null : senderId;
    }

    // Bắt buộc đủ mọi món của giao dịch, mỗi món đúng một lựa chọn, không món lạ (GN-14).
    private Map<Long, ItemDisputeOutcome.Choice> requireOutcomeForEveryItem(
            Request request, List<ItemDisputeOutcome> itemOutcomes) {
        Set<Long> expected = new java.util.LinkedHashSet<>();
        expected.add(request.getItemId());
        if (request.getOfferedItemId() != null) {
            expected.add(request.getOfferedItemId());
        }
        Map<Long, ItemDisputeOutcome.Choice> choices = new HashMap<>();
        if (itemOutcomes != null) {
            for (ItemDisputeOutcome outcome : itemOutcomes) {
                boolean unknownItem =
                        outcome == null || outcome.itemId() == null || !expected.contains(outcome.itemId());
                if (unknownItem
                        || outcome.choice() == null
                        || choices.put(outcome.itemId(), outcome.choice()) != null) {
                    throw new BusinessException(RequestErrorCode.REQUEST_ITEM_OUTCOMES_REQUIRED);
                }
            }
        }
        if (!choices.keySet().containsAll(expected)) {
            throw new BusinessException(RequestErrorCode.REQUEST_ITEM_OUTCOMES_REQUIRED);
        }
        return choices;
    }

    // Xử lý một món, ghi nhật ký và trả câu nói về món đó cho hai bên (GN-14).
    private String applyItemOutcome(
            Request request, long itemId, ItemDisputeOutcome.Choice choice, Long adminId, Long holderUserId) {
        String title = findItemTitle(itemId);
        String name = title == null || title.isBlank() ? "đã chọn" : title;
        int leg = itemId == request.getItemId() ? 1 : 2;
        boolean awaitingReturn = choice == ItemDisputeOutcome.Choice.REOPEN && request.isLegShipped(leg);
        if (awaitingReturn) {
            itemService.holdForExchangeShipping(itemId, request.getId());
        }
        itemService.releaseIfReservedAfterCancel(itemId, request.getReservedAt());
        String logNote;
        String sentence;
        switch (choice) {
            case HIDE -> {
                itemService.hideByAdmin(itemId);
                logNote = "Bài bị ẩn theo kết luận khiếu nại giao dịch";
                sentence = " Món " + name + " bị ẩn.";
            }
            case TRANSFERRED -> {
                itemService.hideByAdmin(itemId);
                logNote = "Món đã được trao trong một giao dịch bị huỷ";
                String location;
                if (holderUserId == null) {
                    location = "đã được báo gửi và chưa xác định ai đang giữ";
                    logNote = "Món đã được báo gửi và chưa xác định ai đang giữ";
                } else {
                    location = "đã nằm ở chỗ " + nameOrDefault(holderUserId);
                }
                sentence = " Món " + name + " " + location + ". Hai bên liên hệ để hoàn trả nếu cần.";
            }
            default -> {
                logNote = awaitingReturn
                        ? "Giữ ẩn bài đến khi chủ món xác nhận đã nhận lại"
                        : "Món được mở lại theo kết luận khiếu nại giao dịch";
                sentence = awaitingReturn
                        ? " Món " + name + " đã gửi. Bài vẫn ẩn đến khi chủ món xác nhận đã nhận lại."
                        : " Món " + name + " được mở lại.";
            }
        }
        if (activityLogService != null && adminId != null) {
            ActivityType type = choice == ItemDisputeOutcome.Choice.REOPEN
                    ? ActivityType.REQUEST_CANCEL
                    : ActivityType.ADMIN_ITEM_HIDDEN;
            activityLogService.log(
                    type.name(),
                    adminId,
                    choice == ItemDisputeOutcome.Choice.REOPEN ? "REQUEST" : "ITEM",
                    choice == ItemDisputeOutcome.Choice.REOPEN ? request.getId() : itemId,
                    Map.<String, Object>of("requestId", request.getId(), "itemId", itemId, "choice", choice.name()),
                    logNote);
        }
        return sentence;
    }

    private void notifyBothParties(Request request, String type, String message) {
        String link = "/requests/" + request.getId();
        notificationService.notify(request.getReceiverId(), type, "Kết quả khiếu nại giao dịch", message, link);
        findItemSnapshot(request.getItemId())
                .ifPresent(item ->
                        notificationService.notify(item.donorId(), type, "Kết quả khiếu nại giao dịch", message, link));
    }

    /**
     * Huỷ mọi giao dịch đang mở (PENDING, RESERVED, AWAITING_LOGISTICS, LOGISTICS_CONFIRMED, AWAITING_HANDOVER) của một
     * tài khoản vừa bị khoá, dù họ là chủ bài hay người nhận. Bài và món mang đổi được nhả về APPROVED, bên còn lại được
     * thông báo. Dùng releaseIfReserved cho cả hai món để dữ liệu lệch không làm hỏng việc khoá tài khoản.
     *
     * @param lockedUserId tài khoản bị khoá
     * @return số giao dịch đã huỷ
     */
    @Transactional
    public int cancelOpenRequestsOfLockedUser(long lockedUserId) {
        List<Long> ownItemIds = itemQueryService.findItemIdsByDonor(lockedUserId);
        List<Request> openRequests =
                requestRepository.findOpenForAccountCleanup(lockedUserId, ownItemIds, LOCK_CANCEL_STATUSES);
        for (Request request : openRequests) {
            cancelBecauseUserLocked(request, lockedUserId);
        }
        return openRequests.size();
    }

    /** Huỷ các yêu cầu PENDING khi bài đăng bị gỡ (D-13, BD-11). */
    @Transactional
    public int cancelPendingRequestsForItemRemoved(long itemId) {
        List<Request> pendingRequests = requestRepository.findByItemIdAndStatus(itemId, RequestStatus.PENDING);
        for (Request request : pendingRequests) {
            request.cancel(Request.CANCEL_BY_SYSTEM + "Bài đã bị gỡ");
            requestRepository.save(request);
            notificationService.notify(
                    request.getReceiverId(),
                    "REQUEST_CANCELLED",
                    "Yêu cầu đã bị huỷ",
                    "Bài đăng đã bị gỡ nên yêu cầu đang chờ của bạn đã bị huỷ.",
                    "/requests/" + request.getId());
        }
        return pendingRequests.size();
    }

    /**
     * Huỷ các yêu cầu PENDING đang dùng bài làm món đem đổi, khi bài đó không còn dùng được (bị giữ chỗ ở giao dịch
     * khác, bị xoá, ẩn, sửa hoặc hết hạn; YC-04, YC-07). Người gửi và chủ bài đích đều được báo. Yêu cầu vừa được chọn
     * đã là RESERVED nên không bị lấy ra.
     *
     * @return số yêu cầu đã huỷ
     */
    @Transactional
    public int cancelPendingRequestsOfferingItem(long offeredItemId) {
        List<Request> pendingRequests =
                requestRepository.findByOfferedItemIdAndStatus(offeredItemId, RequestStatus.PENDING);
        for (Request request : pendingRequests) {
            request.cancel(Request.CANCEL_BY_SYSTEM + "Món bạn đề nghị đổi không còn khả dụng");
            requestRepository.save(request);
            notifyOfferedItemUnavailable(request);
        }
        return pendingRequests.size();
    }

    private void notifyOfferedItemUnavailable(Request request) {
        String link = "/requests/" + request.getId();
        notificationService.notify(
                request.getReceiverId(),
                "REQUEST_CANCELLED",
                "Yêu cầu trao đổi bị huỷ",
                "Món bạn đề nghị đổi không còn khả dụng nên yêu cầu đã tự huỷ.",
                link);
        findItemSnapshot(request.getItemId())
                .ifPresent(item -> notificationService.notify(
                        item.donorId(),
                        "REQUEST_CANCELLED",
                        "Một yêu cầu đã tự huỷ",
                        "Món người gửi đề nghị đổi không còn khả dụng nên yêu cầu tới bài của bạn đã tự huỷ.",
                        link));
    }

    /**
     * Bài đang hiển thị vừa bị chủ bài sửa và chờ duyệt lại: báo người có yêu cầu PENDING tới bài. Không huỷ yêu cầu;
     * chủ bài chọn người được sau khi bài được duyệt lại.
     */
    @Transactional
    public void notifyPendingRequestersItemEdited(long itemId) {
        for (Request request : requestRepository.findByItemIdAndStatus(itemId, RequestStatus.PENDING)) {
            notificationService.notify(
                    request.getReceiverId(),
                    "REQUEST_ITEM_EDITED",
                    "Bài bạn xin vừa được sửa",
                    "Chủ bài vừa sửa bài, bài đang chờ duyệt lại.",
                    "/requests/" + request.getId());
        }
    }

    /**
     * Admin ẩn bài đang có yêu cầu chờ chọn: huỷ mọi yêu cầu PENDING tới bài và báo từng người xin. Người xin không
     * thấy lý do ẩn chi tiết, chỉ biết bài đã bị ẩn. Giao dịch đã chọn (RESERVED trở lên) không bị lấy ra vì
     * AdminItemService đã chặn ẩn bài đang có giao dịch chạy.
     *
     * @return số yêu cầu đã huỷ
     */
    @Transactional
    public int cancelPendingRequestsToItem(long itemId, String reason) {
        return cancelPendingRequestsToItem(itemId, reason, "Bài bạn xin đã bị quản trị viên ẩn nên yêu cầu đã tự huỷ.");
    }

    /**
     * Bài không còn chọn được (hết hạn, bị ẩn, bản sửa bị từ chối): huỷ các yêu cầu PENDING tới bài, ghi đúng nguyên nhân
     * và báo từng người xin (C1). Lý do khác (giữ chỗ, xoá, sửa) không đi qua đây nên trả 0.
     *
     * @return số yêu cầu đã huỷ
     */
    @Transactional
    public int cancelPendingRequestsToItem(long itemId, ItemUnavailableEvent.Reason reason) {
        switch (reason) {
            case EXPIRED:
                return cancelPendingRequestsToItem(
                        itemId,
                        "Bài đã hết thời gian hiển thị",
                        "Bài bạn xin đã hết thời gian hiển thị nên yêu cầu đã tự huỷ.");
            case HIDDEN:
                return cancelPendingRequestsToItem(
                        itemId, "Bài đang tạm ẩn", "Bài bạn xin đang tạm ẩn nên yêu cầu đã tự huỷ.");
            case HIDDEN_BY_ADMIN:
                return cancelPendingRequestsToItem(
                        itemId,
                        "Bài đã bị quản trị viên ẩn",
                        "Bài bạn xin đã bị quản trị viên ẩn nên yêu cầu đã tự huỷ.");
            case HIDDEN_BY_ACCOUNT:
                return cancelPendingRequestsToItem(
                        itemId,
                        "Chủ bài đang bị khoá tài khoản",
                        "Chủ bài đang bị khoá tài khoản nên yêu cầu bạn gửi đã tự huỷ.");
            case EDIT_REJECTED:
                return cancelPendingRequestsToItem(
                        itemId,
                        "Bài đang được chủ bài chỉnh sửa và chưa được duyệt",
                        "Bài bạn xin đang được chủ bài chỉnh sửa và chưa được duyệt nên yêu cầu đã tự huỷ.");
            default:
                return 0;
        }
    }

    // Dùng chung cho mọi nguyên nhân: huỷ yêu cầu PENDING tới bài, lưu lý do hệ thống và thông báo người xin.
    private int cancelPendingRequestsToItem(long itemId, String systemReason, String requesterMessage) {
        List<Request> pendingRequests = requestRepository.findByItemIdAndStatus(itemId, RequestStatus.PENDING);
        for (Request request : pendingRequests) {
            request.cancel(Request.CANCEL_BY_SYSTEM + systemReason);
            requestRepository.save(request);
            notificationService.notify(
                    request.getReceiverId(),
                    "REQUEST_CANCELLED",
                    "Yêu cầu của bạn bị huỷ",
                    requesterMessage,
                    "/requests/" + request.getId());
        }
        return pendingRequests.size();
    }

    private void cancelBecauseUserLocked(Request request, long lockedUserId) {
        boolean wasPending = request.getStatus() == RequestStatus.PENDING;
        request.cancel(Request.CANCEL_BY_SYSTEM + LOCKED_ACCOUNT_REASON);
        requestRepository.save(request);

        // Yêu cầu PENDING chưa giữ chỗ món nào và chưa mở chat nên không có gì để nhả hay huỷ đề nghị
        if (!wasPending) {
            holdShippedItems(request);
            itemService.releaseIfReservedAfterCancel(request.getItemId(), request.getReservedAt());
            if (request.getOfferedItemId() != null) {
                itemService.releaseIfReservedAfterCancel(request.getOfferedItemId(), request.getReservedAt());
            }
            publishNegotiationEnded(request);
        }

        long donorId =
                findItemSnapshot(request.getItemId()).map(ItemSnapshot::donorId).orElse(lockedUserId);
        long otherUserId = donorId == lockedUserId ? request.getReceiverId() : donorId;
        if (otherUserId == lockedUserId) {
            return;
        }
        notificationService.notify(
                otherUserId,
                "TRANSACTION_CANCELLED",
                "Giao dịch đã bị huỷ",
                "Giao dịch đã bị huỷ vì tài khoản của đối phương đã bị khoá." + shippedItemsNotice(request),
                "/requests/" + request.getId());
    }

    /**
     * Admin huỷ giao dịch đang mở hoặc đang DISPUTED (thường là giao dịch kẹt). Cùng cách huỷ như
     * {@link #cancelTransaction}: nhả bài chính và món mang đổi về APPROVED, nhưng thông báo cả hai bên và ghi
     * activity log với người thực hiện là Admin.
     *
     * @throws BusinessException REQUEST_NOT_FOUND, REQUEST_INVALID_STATE_TRANSITION khi giao dịch đã kết thúc hoặc
     *     chưa được chọn người
     */
    @Transactional
    public RequestResponse cancelByAdmin(long requestId, long adminId, CancelTransactionRequest requestDto) {
        Request request = loadRequestForUpdate(requestId);
        boolean cancellable = CANCELLABLE_TRANSACTION_STATUSES.contains(request.getStatus())
                || request.getStatus() == RequestStatus.DISPUTED;
        if (!cancellable) {
            throw new BusinessException(RequestErrorCode.REQUEST_INVALID_STATE_TRANSITION);
        }

        String reason = requestDto.reason().trim();
        request.cancel(Request.CANCEL_BY_ADMIN + reason);
        Request saved = requestRepository.save(request);
        releaseReservedItems(saved);
        publishNegotiationEnded(saved);
        notifyItemReopened(saved);

        notifyBothParties(
                saved, "TRANSACTION_CANCELLED", "Admin đã huỷ giao dịch. Lý do: " + reason + shippedItemsNotice(saved));
        if (activityLogService != null) {
            activityLogService.log(
                    ActivityType.REQUEST_CANCEL.name(),
                    adminId,
                    "REQUEST",
                    saved.getId(),
                    (String) null,
                    Request.CANCEL_BY_ADMIN + reason);
        }
        return toResponse(saved, adminId);
    }

    // Bài chính vừa về APPROVED: báo những người từng bị từ chối ở bài này (mỗi người một lần) để họ xin lại.
    // itemReopenedNotifier null chỉ gặp ở unit test dựng service rút gọn.
    private void notifyItemReopened(Request request) {
        if (itemReopenedNotifier != null && !request.isLegShipped(1)) {
            itemReopenedNotifier.notifyRejectedRequesters(request.getItemId(), request.getReceiverId());
        }
    }

    /** Xác nhận hoàn trả chỉ áp dụng cho chiều gửi của người gọi trong giao dịch đã huỷ. */
    @Transactional
    public RequestResponse confirmShipmentReturn(long requestId, long currentUserId) {
        Request request = loadRequestForUpdate(requestId);
        boolean isDonor = requireParty(request, loadItemSnapshot(request), currentUserId);
        int leg = request.outgoingLegOf(isDonor);
        if (request.getStatus() != RequestStatus.CANCELLED
                || !request.isShipping()
                || leg == 0
                || !request.isLegShipped(leg)
                || !itemService.confirmShipmentReturn(
                        itemOfLeg(request, leg), requestId, currentUserId, request.getReservedAt())) {
            throw new BusinessException(RequestErrorCode.REQUEST_RETURN_NOT_AVAILABLE);
        }
        request.scheduleExchangeItemReopen(leg, null);
        if (leg == 1 && itemReopenedNotifier != null) {
            itemReopenedNotifier.notifyRejectedRequesters(request.getItemId(), request.getReceiverId());
        }
        notificationService.publishRealtimeUpdate(currentUserId, "REQUEST", requestId);
        return getDetail(requestId, currentUserId);
    }

    private void holdShippedItems(Request request) {
        for (int leg = 1; leg <= request.requiredLegs(); leg++) {
            if (request.isLegShipped(leg)) {
                itemService.holdForExchangeShipping(itemOfLeg(request, leg), request.getId());
            }
        }
    }

    private void releaseReservedItems(Request request) {
        holdShippedItems(request);
        itemService.releaseAfterCancel(request.getItemId(), request.getReservedAt());
        if (request.getOfferedItemId() != null) {
            itemService.releaseIfReservedAfterCancel(request.getOfferedItemId(), request.getReservedAt());
        }
    }

    /**
     * Xem thông tin chi tiết của một yêu cầu giao dịch (F10; dùng chung cho các use case giao dịch UC-22 … UC-30).
     *
     * <p>Chỉ chủ bài đăng (donor) hoặc người nhận (receiver) mới có quyền xem.
     */
    @Transactional(readOnly = true)
    public RequestResponse getDetail(long requestId, long currentUserId) {
        Request request = requestRepository
                .findById(requestId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_NOT_FOUND));

        ItemSnapshot item = findItemSnapshot(request.getItemId())
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));

        if (request.getReceiverId() != currentUserId && item.donorId() != currentUserId) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }

        String receiverName = findUserName(request.getReceiverId());
        RequestItemInfo itemInfo = findItemInfo(request, new HashMap<>());
        Instant complaintDeadline = ComplaintWindow.deadline(request.getCompletedAt(), complaintWindowHours());
        Instant lastMessageAt = findLastMessageAt(request.getId());
        Instant disputeResponseDueAt = findDisputeResponseDueAt(request);
        // Chi tiết là nơi duy nhất kèm ảnh giao nhận, để màn Tiến trình giao dịch không phải gọi thêm API.
        List<RequestMediaResponse> handoverMedia = findHandoverMedia(request.getId());
        if (item.donorId() == currentUserId) {
            ReputationSummary rep = findReceiverReputation(request.getReceiverId());
            Integer trustStars = rep != null ? rep.trustStars() : 5;
            String rank = rep != null && rep.rank() != null ? rep.rank().name() : Rank.BRONZE.name();
            RequestResponse response = RequestMapper.toResponse(
                    request,
                    receiverName,
                    trustStars,
                    rank,
                    itemInfo,
                    complaintDeadline,
                    lastMessageAt,
                    disputeResponseDueAt);
            return withReports(
                            addExtraInfo(request, response, handoverMedia, currentUserId),
                            request.getId(),
                            currentUserId)
                    .withFlags(detailFlagsOf(request, request.getItemId()));
        }

        RequestResponse response = RequestMapper.toResponse(
                request, receiverName, null, null, itemInfo, complaintDeadline, lastMessageAt, disputeResponseDueAt);
        return withReports(
                        addExtraInfo(request, response, handoverMedia, currentUserId), request.getId(), currentUserId)
                .withFlags(detailFlagsOf(request, request.getItemId()));
    }

    /**
     * Đề xuất hoặc cập nhật lịch hẹn giao nhận (GN-01, GN-02).
     *
     * <p>Chỉ bên tham gia giao dịch mới được đề xuất; chuyển sang AWAITING_LOGISTICS nếu đang RESERVED.
     */
    @Transactional
    public RequestResponse updateSchedule(long requestId, long currentUserId, ScheduleRequest requestDto) {
        Request request = requestRepository
                .findByIdForScheduleUpdate(requestId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_NOT_FOUND));

        ItemSnapshot item = findItemSnapshot(request.getItemId())
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));

        if (request.getReceiverId() != currentUserId && item.donorId() != currentUserId) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }

        if (request.getStatus() == RequestStatus.RESERVED || request.getStatus() == RequestStatus.AWAITING_LOGISTICS) {
            boolean firstProposal = request.getStatus() == RequestStatus.RESERVED && request.getScheduleRevision() == 0;
            if (!firstProposal || requestDto.scheduleRevision() != null) {
                requireScheduleRevision(request, requestDto.scheduleRevision());
            }
        }

        Instant now = Instant.now();
        if ("SHIPPING".equals(requestDto.deliveryMethod()) && request.requiredLegs() == 2) {
            deadlineCalculator.exchangeShippingWindowStart(requestDto.meetingTime(), now);
        } else if (requestDto.meetingTime().isBefore(now)) {
            throw new BusinessException(RequestErrorCode.REQUEST_SCHEDULE_PAST_TIME);
        }
        requireMeetingTimeNotTooFar(requestDto.meetingTime(), now);

        boolean isDonor = item.donorId() == currentUserId;

        request.proposeSchedule(
                requestDto.deliveryMethod(),
                requestDto.meetingPlace(),
                requestDto.meetingTime(),
                isDonor,
                Boolean.TRUE.equals(requestDto.agreeToWaiver()),
                now,
                requestDto.shippingAddress());

        Request saved = requestRepository.save(request);

        if (eventPublisher != null) {
            eventPublisher.publishEvent(new ScheduleSavedEvent(requestId, currentUserId));
        }
        // Bắn thông báo cho bên còn lại
        long otherUserId = isDonor ? request.getReceiverId() : item.donorId();
        notificationService.notify(
                otherUserId,
                "SCHEDULE_UPDATED",
                "Cập nhật lịch hẹn",
                "Đối phương đã cập nhật lịch hẹn giao nhận.",
                "/requests/" + saved.getId());

        return toResponse(saved, currentUserId);
    }

    private void requireScheduleRevision(Request request, Long revision) {
        if (revision == null || revision != request.getScheduleRevision()) {
            throw new BusinessException(RequestErrorCode.REQUEST_SCHEDULE_CHANGED);
        }
    }

    /**
     * Xác nhận lịch hẹn giao nhận và cam kết trách nhiệm (GN-02, GN-03).
     *
     * <p>Khi cả hai bên đều đã đồng ý, Request chuyển sang LOGISTICS_CONFIRMED và khoá lịch.
     */
    @Transactional
    public RequestResponse confirmLogistics(long requestId, long currentUserId, ConfirmLogisticsRequest requestDto) {
        Request request = requestRepository
                .findByIdForScheduleUpdate(requestId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_NOT_FOUND));

        ItemSnapshot item = findItemSnapshot(request.getItemId())
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));

        if (request.getReceiverId() != currentUserId && item.donorId() != currentUserId) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }

        boolean isDonor = item.donorId() == currentUserId;
        boolean agreeToWaiver = requestDto != null && Boolean.TRUE.equals(requestDto.agreeToWaiver());

        if (request.getStatus() == RequestStatus.AWAITING_LOGISTICS
                && request.getMeetingTime() != null
                && request.getDeliveryMethod() != null) {
            requireScheduleRevision(request, requestDto == null ? null : requestDto.scheduleRevision());
        }
        String shippingAddress = requestDto == null ? null : requestDto.shippingAddress();
        Instant now = Instant.now();
        Instant windowStart = null;
        if (request.getStatus() == RequestStatus.AWAITING_LOGISTICS && request.getMeetingTime() != null) {
            Instant deadline = deadlineCalculator.autoCancelAt(request);
            if (deadline != null && !deadline.isAfter(now)) {
                throw new BusinessException(RequestErrorCode.REQUEST_SCHEDULE_WINDOW_EXPIRED);
            }
            if (request.isExchangeShipping()) {
                windowStart = deadlineCalculator.exchangeShippingWindowStart(request.getMeetingTime(), now);
            } else if (!request.getMeetingTime().isAfter(now)) {
                throw new BusinessException(RequestErrorCode.REQUEST_SCHEDULE_PAST_TIME);
            }
        }
        request.confirmLogistics(isDonor, agreeToWaiver, now, shippingAddress);
        if (windowStart != null && request.getStatus() == RequestStatus.LOGISTICS_CONFIRMED) {
            request.setExchangeShippingWindowStart(windowStart);
        }
        Request saved = requestRepository.save(request);

        long otherUserId = isDonor ? request.getReceiverId() : item.donorId();
        // Nếu cả hai đã xác nhận và sang LOGISTICS_CONFIRMED, thông báo cho bên còn lại
        if (saved.getStatus() == RequestStatus.LOGISTICS_CONFIRMED) {
            publishNegotiationEnded(saved);
            notificationService.notify(
                    otherUserId,
                    "LOGISTICS_CONFIRMED",
                    "Lịch hẹn đã được chốt",
                    "Cả hai bên đã xác nhận lịch hẹn giao nhận thành công.",
                    "/requests/" + saved.getId());
        } else {
            notificationService.publishRealtimeUpdate(otherUserId, "REQUEST", requestId);
        }

        return toResponse(saved, currentUserId);
    }

    /**
     * Lấy thông tin liên lạc của đối tác khi giao dịch đã chốt lịch (GN-04).
     *
     * <p>Chỉ thành viên trong giao dịch mới được gọi và chỉ trả về khi giao dịch đã ở trạng thái
     * chốt lịch hẹn (contactRevealedAt != null, tức từ LOGISTICS_CONFIRMED trở lên).
     *
     * @param requestId id của yêu cầu giao dịch
     * @param currentUserId id của người đang gọi
     * @return thông tin liên lạc (họ tên, email, số điện thoại) của đối tác
     */
    @Transactional(readOnly = true)
    public RequestContactResponse getContactInfo(long requestId, long currentUserId) {
        Request request = requestRepository
                .findById(requestId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_NOT_FOUND));

        ItemSnapshot item = findItemSnapshot(request.getItemId())
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));

        if (request.getReceiverId() != currentUserId && item.donorId() != currentUserId) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }

        if (request.getContactRevealedAt() == null) {
            throw new BusinessException(RequestErrorCode.REQUEST_CONTACT_NOT_REVEALED);
        }

        long partnerId = (currentUserId == request.getReceiverId()) ? item.donorId() : request.getReceiverId();
        ContactInfo contact = userService.findContact(partnerId);

        return new RequestContactResponse(contact.userId(), contact.fullName(), contact.email(), contact.phone());
    }

    /**
     * Một bên bấm "Hoàn tất giao nhận" (GN-06, GN-08, UC-27).
     *
     * <p>Chỉ chủ bài đăng (donor) hoặc người nhận (receiver) mới có quyền xác nhận.
     * Khi một bên bấm, Request chuyển sang AWAITING_HANDOVER và tiếp tục chờ bên còn lại (GN-08).
     * Khi cả hai bên đều đã bấm xác nhận:
     * <ul>
     *   <li>Request chuyển sang COMPLETED (ghi nhận completedAt).</li>
     *   <li>Bài đăng chuyển sang TRADED qua ItemService.markTraded (cả 2 bài nếu là SWAP).</li>
     *   <li>Ghi nhận sự kiện hoàn tất giao dịch tới ReputationService.onCompleted.</li>
     *   <li>Gửi thông báo hoàn tất giao dịch tới cả hai bên.</li>
     * </ul>
     *
     * @param requestId id của yêu cầu giao dịch
     * @param currentUserId id của người đang thao tác
     * @param requestDto ảnh hoặc video minh chứng (tuỳ chọn, có thể null)
     * @return RequestResponse sau khi xác nhận
     */
    @Transactional
    public RequestResponse confirmHandover(long requestId, long currentUserId, HandoverConfirmRequest requestDto) {
        // Khoá dòng để việc bấm hoàn tất và việc đồng ý đề nghị huỷ cùng lúc không đè nhau (GN-06)
        Request request = loadRequestForUpdate(requestId);
        ItemSnapshot item = loadItemSnapshot(request);
        boolean isDonor = requireParty(request, item, currentUserId);

        boolean answersCancelRequest = request.hasPendingCancelRequest();
        if (answersCancelRequest && Long.valueOf(currentUserId).equals(request.getCancelRequestedBy())) {
            // Người đề nghị huỷ không thể vừa chờ huỷ vừa báo đã giao nhận xong: phải rút đề nghị trước
            throw new BusinessException(RequestErrorCode.REQUEST_CANCEL_REQUEST_PENDING);
        }

        Instant now = Instant.now();
        if (!request.isShipping()
                && request.isHandoverOpen()
                && !request.hasConfirmedHandover(isDonor)
                && request.isBeforeMeetingTime(now)) {
            throw new BusinessException(RequestErrorCode.REQUEST_BEFORE_MEETING_TIME);
        }
        // Đính kèm ảnh hoặc video minh chứng khi giao nhận nếu có (GN-10)
        if (requestDto != null) {
            attachHandoverEvidence(request, currentUserId, requestDto.mediaIds());
        }

        if (request.isShipping()) {
            // GN-12: giao hàng thì nút này là "Tôi đã nhận được hàng" cho chiều mình nhận
            request.markReceived(isDonor, now);
        } else {
            request.confirmHandover(isDonor, now);
        }
        if (answersCancelRequest) {
            // GN-06: bên kia bấm "Đã giao nhận xong" khi có đề nghị huỷ đang chờ thì coi như không đồng ý
            Request disputed = disputeCancelRequest(
                    request, currentUserId, "Tôi đã bấm đã giao nhận xong nên không đồng ý huỷ giao dịch.", null);
            return withReports(toResponse(disputed, currentUserId), requestId, currentUserId);
        }
        Request saved = requestRepository.save(request);

        long otherUserId = isDonor ? request.getReceiverId() : item.donorId();

        if (saved.getStatus() == RequestStatus.COMPLETED) {
            // 1. Chuyển bài đăng sang TRADED (GN-06, GN-08, #94)
            itemService.markTraded(saved.getItemId());
            if ("SWAP".equalsIgnoreCase(saved.getType()) && saved.getOfferedItemId() != null) {
                itemService.markTraded(saved.getOfferedItemId());
            }

            long targetRequestId = saved.getId() != null ? saved.getId() : requestId;

            // 2. Chữ ký thông báo sang ReputationService (BC-12, UT-02, UT-05, #94)
            if (reputationService != null) {
                reputationService.onCompleted(targetRequestId);
            }

            // 3. Gửi thông báo COMPLETED cho cả hai bên, ghi rõ hạn khiếu nại (U08)
            int complaintHours = complaintWindowHours();
            Instant completedAt = saved.getCompletedAt() != null ? saved.getCompletedAt() : Instant.now();
            String completedBody = "Giao dịch đã được hai bên xác nhận hoàn tất thành công. "
                    + ComplaintWindow.sentence(complaintHours, ComplaintWindow.deadline(completedAt, complaintHours));
            notificationService.notify(
                    currentUserId,
                    "TRANSACTION_COMPLETED",
                    "Giao dịch hoàn tất",
                    completedBody,
                    "/requests/" + targetRequestId);
            notificationService.notify(
                    otherUserId,
                    "TRANSACTION_COMPLETED",
                    "Giao dịch hoàn tất",
                    completedBody,
                    "/requests/" + targetRequestId);
        } else if (saved.getStatus() == RequestStatus.AWAITING_HANDOVER) {
            long targetRequestId = saved.getId() != null ? saved.getId() : requestId;
            notificationService.notify(
                    otherUserId,
                    "HANDOVER_CONFIRMED",
                    "Đối phương đã xác nhận giao nhận",
                    saved.isShipping()
                            ? nameOrDefault(currentUserId) + " đã nhận được hàng của bạn."
                            : nameOrDefault(currentUserId)
                                    + " đã xác nhận hoàn tất giao nhận. Vui lòng kiểm tra và xác nhận. Nếu bạn không"
                                    + " phản hồi, hệ thống sẽ tự ghi nhận hoàn tất lúc "
                                    + VietnamTime.format(deadlineCalculator.autoConfirmAt(saved)) + ".",
                    "/requests/" + targetRequestId);
        }

        return toResponse(saved, currentUserId);
    }

    /**
     * Đính kèm ảnh hoặc video minh chứng vào yêu cầu giao dịch (GN-10, UC-28).
     *
     * <p>Chỉ chủ bài đăng hoặc người nhận mới có quyền đính kèm.
     * Sử dụng MediaService.attach để chuyển trạng thái media sang ATTACHED.
     *
     * @param requestId id của yêu cầu giao dịch
     * @param currentUserId id của người đang thao tác
     * @param mediaIds danh sách id của các tệp media đã tải lên
     * @param stage giai đoạn đính kèm ('HANDOVER' hoặc 'DISPUTE')
     * @return danh sách minh chứng của yêu cầu sau khi đính kèm
     */
    @Transactional
    public List<RequestMediaResponse> attachMedia(
            long requestId, long currentUserId, List<Long> mediaIds, String stage) {
        Request request = requestRepository
                .findById(requestId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_NOT_FOUND));

        ItemSnapshot item = findItemSnapshot(request.getItemId())
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));

        if (request.getReceiverId() != currentUserId && item.donorId() != currentUserId) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }

        // Minh chứng giao nhận chỉ được đính kèm ở giai đoạn giao nhận trở đi (GN-10)
        boolean canAttachMedia = request.getStatus() == RequestStatus.LOGISTICS_CONFIRMED
                || request.getStatus() == RequestStatus.AWAITING_HANDOVER
                || request.getStatus() == RequestStatus.COMPLETED
                || request.getStatus() == RequestStatus.DISPUTED;
        if (!canAttachMedia) {
            throw new BusinessException(RequestErrorCode.REQUEST_INVALID_STATE_TRANSITION);
        }

        if (mediaIds == null || mediaIds.isEmpty()) {
            throw new BusinessException(RequestErrorCode.REQUEST_MEDIA_REQUIRED);
        }

        String effectiveStage = (stage != null && !stage.isBlank()) ? stage.toUpperCase() : "HANDOVER";
        if (!"HANDOVER".equals(effectiveStage) && !"DISPUTE".equals(effectiveStage)) {
            throw new BusinessException(RequestErrorCode.REQUEST_MEDIA_STAGE_INVALID);
        }

        attachMediaInternal(requestId, currentUserId, mediaIds, effectiveStage);

        return getMediaList(requestId, currentUserId);
    }

    /**
     * Lấy danh sách ảnh hoặc video minh chứng của yêu cầu giao dịch (GN-10).
     *
     * <p>Chỉ hai bên tham gia giao dịch (donor hoặc receiver) mới có quyền xem minh chứng.
     *
     * @param requestId id của yêu cầu giao dịch
     * @param currentUserId id của người đang gọi API
     * @return danh sách minh chứng đã đính kèm
     */
    @Transactional(readOnly = true)
    public List<RequestMediaResponse> getMediaList(long requestId, long currentUserId) {
        Request request = requestRepository
                .findById(requestId)
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_NOT_FOUND));

        ItemSnapshot item = findItemSnapshot(request.getItemId())
                .orElseThrow(() -> new BusinessException(RequestErrorCode.REQUEST_ITEM_NOT_FOUND));

        // Chỉ hai bên tham gia giao dịch mới có quyền xem minh chứng (GN-10)
        if (request.getReceiverId() != currentUserId && item.donorId() != currentUserId) {
            throw new BusinessException(RequestErrorCode.REQUEST_FORBIDDEN);
        }

        return findHandoverMedia(requestId);
    }

    /** Minh chứng giao nhận của một giao dịch, cũ trước, cho trang chi tiết của Admin (Admin không phải một bên của giao dịch). */
    @Transactional(readOnly = true)
    public List<RequestMediaResponse> getMediaListForAdmin(long requestId) {
        return findHandoverMedia(requestId);
    }

    // Đường dẫn đọc ảnh riêng tư của một giao dịch (D2): kiểm quyền ở readMedia, không dùng đường công khai.
    static String mediaPath(long requestId, long mediaId) {
        return "/api/v1/requests/" + requestId + "/media/" + mediaId;
    }

    /**
     * Đọc nội dung ảnh chat hoặc ảnh giao nhận của một giao dịch (D2). Chỉ hai bên và Admin xem được, và ảnh phải thuộc
     * đúng giao dịch này. Người không có quyền hoặc ảnh không thuộc giao dịch đều nhận MEDIA_NOT_FOUND (404) chứ không phải
     * 403, để không lộ ảnh có tồn tại.
     */
    @Transactional(readOnly = true)
    public MediaService.MediaContent readMedia(long requestId, long mediaId, long currentUserId) {
        Request request = requestRepository
                .findById(requestId)
                .orElseThrow(() -> new BusinessException(MediaErrorCode.MEDIA_NOT_FOUND));
        ItemSnapshot item = findItemSnapshot(request.getItemId())
                .orElseThrow(() -> new BusinessException(MediaErrorCode.MEDIA_NOT_FOUND));
        boolean isParty = request.getReceiverId() == currentUserId || item.donorId() == currentUserId;
        boolean isAdmin = userService != null && userService.isAdmin(currentUserId);
        if ((!isParty && !isAdmin) || !isMediaOfRequest(requestId, mediaId)) {
            throw new BusinessException(MediaErrorCode.MEDIA_NOT_FOUND);
        }
        return mediaService.readPrivateAttached(mediaId);
    }

    // Ảnh thuộc giao dịch khi là ảnh giao nhận hoặc ảnh trong tin nhắn đã qua kiểm duyệt của giao dịch đó.
    private boolean isMediaOfRequest(long requestId, long mediaId) {
        if (jdbcClient == null) {
            return false;
        }
        return Boolean.TRUE.equals(jdbcClient
                .sql(
                        "SELECT EXISTS (SELECT 1 FROM request_media_mappings WHERE request_id = :requestId AND media_id = :mediaId)"
                                + " OR EXISTS (SELECT 1 FROM messages WHERE request_id = :requestId AND media_id = :mediaId AND moderation = 'PASS')")
                .param("requestId", requestId)
                .param("mediaId", mediaId)
                .query(Boolean.class)
                .single());
    }

    // Đọc minh chứng của một yêu cầu, cũ trước. Không kiểm quyền: nơi gọi đã kiểm người xem là một trong hai bên.
    private List<RequestMediaResponse> findHandoverMedia(Long requestId) {
        if (requestId == null) {
            return List.of();
        }
        if (requestMediaRepository != null) {
            return requestMediaRepository.findByRequestIdOrderByCreatedAtAsc(requestId).stream()
                    .map(m -> new RequestMediaResponse(
                            m.getMediaId(),
                            mediaPath(requestId, m.getMediaId()),
                            m.getStage(),
                            m.getUploadedBy(),
                            m.getCreatedAt()))
                    .toList();
        }

        if (jdbcClient != null) {
            return jdbcClient
                    .sql("SELECT media_id, stage, uploaded_by, created_at FROM request_media_mappings "
                            + "WHERE request_id = :requestId ORDER BY created_at ASC")
                    .param("requestId", requestId)
                    .query((rs, rowNum) -> new RequestMediaResponse(
                            rs.getLong("media_id"),
                            mediaPath(requestId, rs.getLong("media_id")),
                            rs.getString("stage"),
                            rs.getLong("uploaded_by"),
                            rs.getTimestamp("created_at").toInstant()))
                    .list();
        }

        return List.of();
    }

    private void attachMediaInternal(long requestId, long currentUserId, List<Long> mediaIds, String stage) {
        if (mediaIds == null || mediaIds.isEmpty()) {
            return;
        }

        if (mediaService != null) {
            // Ảnh giao nhận riêng tư: chỉ hai bên và Admin xem được (D2)
            mediaService.attachPrivate(mediaIds, currentUserId);
        }

        saveMediaMappings(requestId, currentUserId, mediaIds, stage);
    }

    private void saveMediaMappings(long requestId, long currentUserId, List<Long> mediaIds, String stage) {
        String effectiveStage = (stage != null && !stage.isBlank()) ? stage.toUpperCase() : "HANDOVER";
        for (Long mediaId : mediaIds) {
            if (requestMediaRepository != null) {
                if (!requestMediaRepository.existsByRequestIdAndMediaId(requestId, mediaId)) {
                    requestMediaRepository.save(
                            new RequestMediaMapping(requestId, mediaId, effectiveStage, currentUserId));
                }
            } else if (jdbcClient != null) {
                jdbcClient
                        .sql(
                                "INSERT INTO request_media_mappings (request_id, media_id, stage, uploaded_by, created_at) "
                                        + "VALUES (:reqId, :mediaId, :stage, :userId, :now) ON CONFLICT DO NOTHING")
                        .param("reqId", requestId)
                        .param("mediaId", mediaId)
                        .param("stage", effectiveStage)
                        .param("userId", currentUserId)
                        .param("now", Instant.now())
                        .update();
            }
        }
    }

    /**
     * Kiểm tra người dùng có đang trong giai đoạn giao nhận hay không (F03, TK-11).
     */
    @Transactional(readOnly = true)
    public boolean hasActiveDelivery(long userId) {
        return requestRepository.hasActiveDelivery(userId);
    }

    /**
     * Kiểm tra bài đăng đã có yêu cầu ở trạng thái RESERVED trở lên hay chưa (F07 bước 1, BD-10).
     */
    @Transactional(readOnly = true)
    public boolean hasReservedOrHigherRequest(long itemId) {
        return requestRepository.hasReservedOrHigherRequest(itemId);
    }

    /**
     * Lấy thông tin ngữ cảnh yêu cầu giao dịch dùng cho xác thực truy cập và trạng thái chat (CH-01, GN-05).
     */
    @Transactional(readOnly = true)
    public RequestChatContext getChatContext(long requestId) {
        return chatContextOf(loadRequest(requestId));
    }

    /** Các thao tác với đề nghị đổi món giữ khóa giao dịch trước khi khóa hoặc cập nhật tin nhắn. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public RequestChatContext getChatContextForUpdate(long requestId) {
        return chatContextOf(loadRequestForUpdate(requestId));
    }

    private RequestChatContext chatContextOf(Request request) {
        ItemSnapshot item = loadItemSnapshot(request);
        return new RequestChatContext(
                request.getId(),
                request.getStatus(),
                request.getReceiverId(),
                item.donorId(),
                request.getItemId(),
                request.getOfferedItemId(),
                request.getType());
    }

    // Số giờ được khiếu nại sau hoàn tất (U08), đọc ConfigService để không viết cứng 24 giờ.
    private int complaintWindowHours() {
        return configService.getInt(ConfigKey.COMPLAINT_WINDOW_HOURS);
    }

    // Phản hồi của các thao tác (tạo, huỷ, chọn, chốt lịch...) cũng kèm tên người xin và tên món đồ, để giao diện
    // không bị mất tên khi thay yêu cầu cũ bằng phản hồi mới.
    private RequestResponse toResponse(Request request, Long viewerId) {
        Instant complaintDeadline = request != null && request.getCompletedAt() != null
                ? ComplaintWindow.deadline(request.getCompletedAt(), complaintWindowHours())
                : null;
        Instant lastMessageAt = request != null ? findLastMessageAt(request.getId()) : null;
        Instant disputeResponseDueAt = findDisputeResponseDueAt(request);
        RequestResponse response = RequestMapper.toResponse(
                request,
                findUserName(request.getReceiverId()),
                null,
                null,
                findItemInfo(request, new HashMap<>()),
                complaintDeadline,
                lastMessageAt,
                disputeResponseDueAt);
        return addExtraInfo(request, response, null, viewerId);
    }

    // Gắn ảnh đại diện hai bên, cờ hết hạn khiếu nại và phí chuyển sang Trao đổi; handoverMedia chỉ truyền ở chi tiết,
    // danh sách để null.
    private RequestResponse addExtraInfo(
            Request request, RequestResponse response, List<RequestMediaResponse> handoverMedia, Long viewerId) {
        if (response == null) {
            return null;
        }
        String donorAvatarUrl = findAvatarUrl(response.donorId());
        String receiverAvatarUrl = findAvatarUrl(response.receiverId());
        boolean disputeExpired = isComplaintWindowClosed(response.complaintDeadline());
        Integer conversionFee = conversionFeeOf(response);
        return response.withExtraInfo(donorAvatarUrl, receiverAvatarUrl, disputeExpired, handoverMedia, conversionFee)
                .withDeadlines(deadlineCalculator.of(request))
                .withShipping(shippingInfoFor(request, response, viewerId));
    }

    // GN-12: địa chỉ của chính mình luôn thấy, địa chỉ của bên kia chỉ thấy sau khi chốt lịch (giống thông tin liên
    // hệ).
    // Không biết người xem thì ẩn cả hai.
    private ShippingInfo shippingInfoFor(Request request, RequestResponse response, Long viewerId) {
        ShippingInfo full = response.shipping();
        boolean revealed = request.getContactRevealedAt() != null;
        // Chỉ hai bên (và Admin) nhận được phản hồi này nên không phải người nhận thì coi là chủ bài
        boolean viewerIsReceiver = viewerId != null && viewerId.equals(response.receiverId());
        boolean viewerIsDonor = viewerId != null && !viewerIsReceiver;
        String receiverAddress = viewerIsReceiver || (viewerIsDonor && revealed) ? full.receiverAddress() : null;
        String donorAddress = viewerIsDonor || (viewerIsReceiver && revealed) ? full.donorAddress() : null;
        return new ShippingInfo(
                receiverAddress,
                donorAddress,
                full.donorShippedAt(),
                full.receiverShippedAt(),
                full.receiverAddressProvided(),
                full.donorAddressProvided(),
                request.getExchangeShippingWindowStart(),
                request.getExchangeShippingUnsentLeg(),
                request.isLegShipped(1) ? null : request.exchangeItemReopenAt(1),
                request.isLegShipped(2) ? null : request.exchangeItemReopenAt(2),
                request.getStatus() == RequestStatus.CANCELLED
                        && request.isShipping()
                        && (viewerIsDonor || viewerIsReceiver)
                        && request.outgoingLegOf(viewerIsDonor) != 0
                        && request.isLegShipped(request.outgoingLegOf(viewerIsDonor))
                        && itemService.isHeldForShipment(
                                itemOfLeg(request, request.outgoingLegOf(viewerIsDonor)), request.getId()),
                request.needsGiftReceipt());
    }

    private Integer conversionFeeOf(RequestResponse response) {
        if (OfferType.SWAP.name().equals(response.itemOfferType())) {
            return 0;
        }
        if (OfferType.GIVE.name().equals(response.itemOfferType()) && response.donorId() != null) {
            return swapConversionFee(response.donorId(), response.itemId());
        }
        return null;
    }
    // Hết hạn khiếu nại khi đã có hạn (giao dịch đã hoàn tất) và hiện tại không còn trước hạn đó (U08).
    // complaintDeadline đã tính từ ConfigKey.COMPLAINT_WINDOW_HOURS nên ở đây không đọc lại cấu hình.
    private static boolean isComplaintWindowClosed(Instant complaintDeadline) {
        return complaintDeadline != null && !Instant.now().isBefore(complaintDeadline);
    }

    // userService null chỉ gặp ở unit test dựng service rút gọn; user không còn thì UserService trả null.
    private String findAvatarUrl(Long userId) {
        if (userId == null || userService == null) {
            return null;
        }
        return userService.findAvatarUrl(userId);
    }

    // Hạn giải trình của khiếu nại đang mở thuộc giao dịch (U5-BE, D-04, GN-07).
    // Chỉ có giá trị khi status == DISPUTED, ngược lại là null.
    private Instant findDisputeResponseDueAt(Request request) {
        if (request == null
                || request.getId() == null
                || (request.getStatus() != RequestStatus.DISPUTED && request.getExchangeShippingUnsentLeg() == null)) {
            return null;
        }
        return reportService != null ? reportService.findDisputeResponseDueAt(request.getId()) : null;
    }

    // Khiếu nại theo vai của người xem (D-04). Không có module report (unit test rút gọn) thì trả danh sách rỗng.
    private List<RequestDisputeSummary> findDisputes(Long requestId, long viewerId) {
        if (reportService == null || requestId == null) {
            return List.of();
        }
        return reportService.findDisputesForRequest(requestId, viewerId);
    }

    private Map<Long, List<RequestDisputeSummary>> findDisputesMap(List<Long> requestIds, long viewerId) {
        if (reportService == null || requestIds == null || requestIds.isEmpty()) {
            return Map.of();
        }
        return reportService.findDisputesForRequests(requestIds, viewerId);
    }

    // Gắn khiếu nại theo vai (D-04) và báo cáo từ chối nhận (GN-07) của người xem vào một giao dịch.
    private RequestResponse withReports(RequestResponse response, Long requestId, long viewerId) {
        RequestDisputeSummary refusalReport = requestId == null
                ? null
                : findRefusalMap(List.of(requestId), viewerId).get(requestId);
        return response.withReports(findDisputes(requestId, viewerId), refusalReport);
    }

    private Map<Long, RequestDisputeSummary> findRefusalMap(List<Long> requestIds, long viewerId) {
        if (reportService == null || requestIds == null || requestIds.isEmpty()) {
            return Map.of();
        }
        return reportService.findRefusalReportsForRequests(requestIds, viewerId);
    }

    private static RequestDisputeSummary refusalOf(Map<Long, RequestDisputeSummary> refusalMap, Request request) {
        // Map.of() ném lỗi khi tra khoá null, nên Request chưa có id thì trả null luôn
        return request.getId() == null ? null : refusalMap.get(request.getId());
    }

    private static List<RequestDisputeSummary> disputesOf(
            Map<Long, List<RequestDisputeSummary>> disputesMap, Request request) {
        // Map.of() ném lỗi khi tra khoá null, nên Request chưa có id thì trả rỗng luôn
        if (request.getId() == null) {
            return List.of();
        }
        return disputesMap.getOrDefault(request.getId(), List.of());
    }

    private Map<Long, Instant> findDisputeResponseDueAtMap(List<Long> disputedRequestIds) {
        if (disputedRequestIds == null || disputedRequestIds.isEmpty() || reportService == null) {
            return Map.of();
        }
        return reportService.findDisputeResponseDueAtMap(disputedRequestIds);
    }

    // Tên món đồ, ảnh đầu tiên và tên chủ bài để giao diện hiện tên thay vì id. Cần vì GET /items/{id} chỉ cho xem
    // bài APPROVED hoặc của chính mình, còn người xin thì vẫn phải thấy tên món đã được chọn (RESERVED trở lên).
    // itemCards giữ thẻ bài đã tra trong cùng một lần gọi để danh sách nhiều yêu cầu không tra lại cùng một bài.
    private RequestItemInfo findItemInfo(Request request, Map<Long, ItemCardDto> itemCards) {
        ItemCardDto card = findItemCard(request.getItemId(), itemCards);
        Long offeredItemId = request.getOfferedItemId();
        OfferedItemDetails offeredItem = offeredItemId == null || itemQueryService == null
                ? null
                : itemQueryService.findOfferedItemDetails(offeredItemId).orElse(null);
        String offeredItemTitle = offeredItem == null ? null : offeredItem.title();
        Long offeredItemReferencePrice = offeredItem == null ? null : offeredItem.referencePrice();
        Long offeredItemAreaId = offeredItem == null ? null : offeredItem.areaId();
        if (card == null) {
            return new RequestItemInfo(
                    null, null, null, null, offeredItemTitle, null, offeredItemReferencePrice, offeredItemAreaId);
        }
        String itemOfferType = card.offerType() != null ? card.offerType().name() : null;
        return new RequestItemInfo(
                card.title(),
                card.imageUrl(),
                card.donorId(),
                findUserName(card.donorId()),
                offeredItemTitle,
                itemOfferType,
                offeredItemReferencePrice,
                offeredItemAreaId);
    }

    // Bài đã xoá hoặc service chưa sẵn sàng thì trả null để API vẫn trả được phần còn lại.
    private ItemCardDto findItemCard(long itemId, Map<Long, ItemCardDto> itemCards) {
        if (itemQueryService == null) {
            return null;
        }
        if (itemCards.containsKey(itemId)) {
            return itemCards.get(itemId);
        }
        ItemCardDto card;
        try {
            card = itemQueryService.getItemCard(itemId);
        } catch (BusinessException e) {
            card = null;
        }
        itemCards.put(itemId, card);
        return card;
    }

    private String findItemTitle(Long itemId) {
        if (itemId == null || itemQueryService == null) {
            return null;
        }
        return itemQueryService.findTitles(List.of(itemId)).get(itemId);
    }

    // Chỉ lấy họ tên để hiển thị; email, số điện thoại chỉ trao qua getContactInfo khi đã chốt lịch (GN-04).
    // Tra tên lỗi thì trả null để danh sách yêu cầu vẫn hiện được, không làm hỏng cả API.
    private String findUserName(long userId) {
        if (userService == null) {
            return null;
        }
        try {
            ContactInfo contact = userService.findContact(userId);
            if (contact == null) {
                return null;
            }
            return contact.fullName();
        } catch (BusinessException e) {
            return null;
        }
    }

    // Lấy thông tin uy tín (TrustStars, hạng, tỉ lệ đúng mô tả) qua ReputationService (YC-06, Issue #110).
    // Tra lỗi hoặc service chưa sẵn sàng thì trả null để danh sách yêu cầu vẫn hiển thị an toàn.
    private ReputationSummary findReceiverReputation(long receiverId) {
        if (reputationService == null) {
            return null;
        }
        try {
            return reputationService.getReputationSummary(receiverId);
        } catch (Exception e) {
            return null;
        }
    }

    Optional<ItemSnapshot> findItemSnapshot(long itemId) {
        if (itemQueryService != null) {
            try {
                ItemSummary summary = itemQueryService.getSummary(itemId);
                if (summary != null) {
                    return Optional.of(new ItemSnapshot(
                            summary.donorId(),
                            summary.offerType() != null ? summary.offerType().name() : null,
                            summary.status() != null ? summary.status().name() : null,
                            summary.active()));
                }
            } catch (BusinessException e) {
                if (e.getErrorCode() == ItemErrorCode.ITEM_NOT_FOUND) {
                    return Optional.empty();
                }
                throw e;
            }
        }
        if (jdbcClient != null) {
            return jdbcClient
                    .sql(
                            "SELECT donor_id, offer_type, status, is_active FROM items WHERE id = :id AND is_deleted = false")
                    .param("id", itemId)
                    .query((rs, rowNum) -> new ItemSnapshot(
                            rs.getLong("donor_id"),
                            rs.getString("offer_type"),
                            rs.getString("status"),
                            rs.getBoolean("is_active")))
                    .optional();
        }
        return Optional.empty();
    }

    private Instant findLastMessageAt(Long requestId) {
        if (jdbcClient == null || requestId == null) {
            return null;
        }
        try {
            return jdbcClient
                    .sql("SELECT MAX(created_at) FROM messages WHERE request_id = :requestId")
                    .param("requestId", requestId)
                    .query(Instant.class)
                    .optional()
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private Map<Long, Instant> findLastMessageAtMap(List<Long> requestIds) {
        if (jdbcClient == null || requestIds == null || requestIds.isEmpty()) {
            return new HashMap<>();
        }
        List<Long> validIds =
                requestIds.stream().filter(java.util.Objects::nonNull).toList();
        if (validIds.isEmpty()) {
            return new HashMap<>();
        }
        try {
            Map<Long, Instant> map = new HashMap<>();
            jdbcClient
                    .sql(
                            "SELECT request_id, MAX(created_at) AS last_message_at FROM messages WHERE request_id IN (:requestIds) GROUP BY request_id")
                    .param("requestIds", validIds)
                    .query((rs, rowNum) -> {
                        long reqId = rs.getLong("request_id");
                        java.sql.Timestamp ts = rs.getTimestamp("last_message_at");
                        if (ts != null) {
                            map.put(reqId, ts.toInstant());
                        }
                        return null;
                    })
                    .list();
            return map;
        } catch (Exception e) {
            return new HashMap<>();
        }
    }

    record ItemSnapshot(long donorId, String offerType, String status, boolean isActive) {
        ItemSnapshot(long donorId, String offerType, String status) {
            this(donorId, offerType, status, true);
        }
    }
}
