package com.shareloop.report.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.shareloop.audit.service.ActivityLogService;
import com.shareloop.common.exception.BusinessException;
import com.shareloop.item.dto.ItemSummary;
import com.shareloop.item.entity.ItemStatus;
import com.shareloop.item.entity.OfferType;
import com.shareloop.item.service.ItemQueryService;
import com.shareloop.item.service.ItemService;
import com.shareloop.notification.service.NotificationService;
import com.shareloop.report.ReportErrorCode;
import com.shareloop.report.dto.ConcludeReportRequest;
import com.shareloop.report.dto.CreateDisputeRequest;
import com.shareloop.report.dto.CreateReportRequest;
import com.shareloop.report.dto.DisputeResponse;
import com.shareloop.report.dto.DisputeResponseRequest;
import com.shareloop.report.dto.ReportConclusionResponse;
import com.shareloop.report.dto.ReportDecision;
import com.shareloop.report.dto.ReportResponse;
import com.shareloop.report.dto.RequestDisputeSummary;
import com.shareloop.report.entity.Report;
import com.shareloop.report.entity.ReportReason;
import com.shareloop.report.entity.ReportStage;
import com.shareloop.report.entity.ReportStatus;
import com.shareloop.report.entity.TargetType;
import com.shareloop.report.repository.ReportRepository;
import com.shareloop.reputation.service.ReputationService;
import com.shareloop.request.dto.RequestChatContext;
import com.shareloop.request.entity.RequestStatus;
import com.shareloop.request.service.RequestService;
import com.shareloop.setting.ConfigKey;
import com.shareloop.setting.service.ConfigService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class ReportServiceTest {

    private static final Instant BASE_TIME = Instant.parse("2026-10-18T10:00:00Z");
    private static final List<ReportStatus> PENDING = List.of(ReportStatus.OPEN, ReportStatus.AWAITING_RESPONSE);

    @Mock
    ReportRepository reportRepository;

    @Mock
    ItemQueryService itemQueryService;

    @Mock
    ItemService itemService;

    @Mock
    ReportEvidenceService evidenceService;

    @Mock
    NotificationService notificationService;

    @Mock
    ReputationService reputationService;

    @Mock
    ActivityLogService activityLogService;

    @Mock
    ConfigService configService;

    @Mock
    RequestService requestService;

    @Mock
    com.shareloop.user.service.UserService userService;

    @Mock
    JdbcClient jdbcClient;

    Clock clock = Clock.fixed(BASE_TIME, ZoneId.of("UTC"));

    @Mock
    org.springframework.context.ApplicationEventPublisher eventPublisher;

    ReportService reportService;

    @BeforeEach
    void setUp() {
        // U08: hạn khiếu nại 24 giờ, hạn giải trình 48 giờ, đọc qua ConfigKey
        org.mockito.Mockito.lenient()
                .when(configService.getInt(ConfigKey.COMPLAINT_WINDOW_HOURS))
                .thenReturn(24);
        org.mockito.Mockito.lenient()
                .when(configService.getInt(ConfigKey.RESPONSE_WINDOW_HOURS))
                .thenReturn(48);
        // Tên bài dùng trong câu chữ thông báo và ghi chú thay cho "#id"
        org.mockito.Mockito.lenient()
                .when(itemQueryService.findTitles(any()))
                .thenReturn(java.util.Map.of(10L, "Bàn học gỗ", 105L, "Áo khoác", 200L, "Nồi cơm điện"));
        org.mockito.Mockito.lenient()
                .when(configService.getInt(ConfigKey.REPORT_HIDE_THRESHOLD))
                .thenReturn(3);
        // BC-01: Cấu hình giới hạn báo cáo bài và cửa sổ thời gian
        org.mockito.Mockito.lenient()
                .when(configService.getInt(ConfigKey.REPORT_MAX_ITEMS_PER_OWNER))
                .thenReturn(3);
        org.mockito.Mockito.lenient()
                .when(configService.getInt(ConfigKey.REPORT_WINDOW_DAYS))
                .thenReturn(30);
        // L13: lý do nghiêm trọng đọc qua ConfigKey report_serious_reasons, mặc định hàng cấm và hàng giả
        org.mockito.Mockito.lenient()
                .when(configService.getCodes(ConfigKey.REPORT_SERIOUS_REASONS))
                .thenReturn(List.of("PROHIBITED_ITEM", "COUNTERFEIT"));
        reportService = spy(new ReportService(
                reportRepository,
                itemQueryService,
                itemService,
                evidenceService,
                notificationService,
                reputationService,
                activityLogService,
                configService,
                requestService,
                userService,
                jdbcClient,
                clock,
                eventPublisher));
    }

    @Test
    @DisplayName("Tạo report ITEM thành công khi dữ liệu hợp lệ")
    void createReport_item_success() {
        Long reporterId = 1L;
        Long itemId = 10L;
        Long donorId = 2L;

        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED));
        when(reportRepository.existsByReporterIdAndTargetTypeAndItemId(reporterId, TargetType.ITEM, itemId))
                .thenReturn(false);
        when(reportRepository.countByTargetTypeAndItemIdAndStatusIn(TargetType.ITEM, itemId, PENDING))
                .thenReturn(1L);
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        CreateReportRequest req = new CreateReportRequest(
                TargetType.ITEM, itemId, null, null, null, ReportReason.PROHIBITED_ITEM, "Hàng cấm");

        ReportResponse res = reportService.create(reporterId, req);

        assertThat(res.targetType()).isEqualTo(TargetType.ITEM);
        assertThat(res.stage()).isEqualTo(ReportStage.BEFORE);
        assertThat(res.status()).isEqualTo(ReportStatus.OPEN);
        verify(reportRepository).save(any(Report.class));
        verify(itemService, never()).hide(anyLong());
    }

    @Test
    @DisplayName("Không được tự report bài đăng của chính mình")
    void reportItem_selfReport_throwsException() {
        Long userId = 1L;
        Long itemId = 10L;

        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, userId, OfferType.GIVE, ItemStatus.APPROVED));

        CreateReportRequest req = new CreateReportRequest(
                TargetType.ITEM, itemId, null, null, null, ReportReason.PROHIBITED_ITEM, "Tự report");

        assertThatThrownBy(() -> reportService.create(userId, req))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.REPORT_CANNOT_REPORT_SELF));
    }

    @Test
    @DisplayName("Không được tự report chính mình khi targetType là USER")
    void reportUser_selfReport_throwsException() {
        Long userId = 1L;

        CreateReportRequest req = new CreateReportRequest(
                TargetType.USER, userId, null, null, null, ReportReason.HARASSMENT, "Tự report user");

        assertThatThrownBy(() -> reportService.create(userId, req))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.REPORT_CANNOT_REPORT_SELF));
    }

    @Test
    @DisplayName("Report cùng một bài đăng lần 2 thì ném REPORT_ALREADY_REPORTED")
    void reportItem_alreadyReported_throwsException() {
        Long reporterId = 1L;
        Long itemId = 10L;
        Long donorId = 2L;

        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED));
        when(reportRepository.existsByReporterIdAndTargetTypeAndItemId(reporterId, TargetType.ITEM, itemId))
                .thenReturn(true);

        CreateReportRequest req = new CreateReportRequest(
                TargetType.ITEM, itemId, null, null, null, ReportReason.PROHIBITED_ITEM, "Report lại");

        assertThatThrownBy(() -> reportService.create(reporterId, req))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.REPORT_ALREADY_REPORTED));
    }

    @Test
    @DisplayName("BC-02: Khi số lượng report bài đăng >= 3 thì tự động ẩn bài")
    void reportItem_countReached3_callsItemServiceHide() {
        Long reporterId = 1L;
        Long itemId = 10L;
        Long donorId = 2L;

        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED));
        when(reportRepository.existsByReporterIdAndTargetTypeAndItemId(reporterId, TargetType.ITEM, itemId))
                .thenReturn(false);
        when(reportRepository.countByTargetTypeAndItemIdAndStatusIn(TargetType.ITEM, itemId, PENDING))
                .thenReturn(3L);
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        CreateReportRequest req = new CreateReportRequest(
                TargetType.ITEM, itemId, null, null, null, ReportReason.PROHIBITED_ITEM, "Vi phạm lần 3");

        reportService.create(reporterId, req);

        verify(itemService).hide(itemId);
    }

    @Test
    @DisplayName("L6: bài có báo cáo được chấp thuận thì tiếp tục ẩn khi mở khoá")
    void keepsItemHidden_whenItemHasUpheldReport_returnsTrue() {
        doReturn(null).when(reportService).findItemApprovedAt(10L);
        when(reportRepository.existsByTargetTypeAndItemIdAndStatus(TargetType.ITEM, 10L, ReportStatus.RESOLVED))
                .thenReturn(true);

        assertThat(reportService.keepsItemHidden(10L)).isTrue();
    }

    @Test
    @DisplayName("L6: bài còn đủ ngưỡng báo cáo chờ (3) thì tiếp tục ẩn, dưới ngưỡng thì được hiện lại")
    void keepsItemHidden_dependsOnPendingReportThreshold() {
        doReturn(null).when(reportService).findItemApprovedAt(anyLong());
        when(reportRepository.countByTargetTypeAndItemIdAndStatusIn(TargetType.ITEM, 10L, PENDING))
                .thenReturn(3L);
        when(reportRepository.countByTargetTypeAndItemIdAndStatusIn(TargetType.ITEM, 11L, PENDING))
                .thenReturn(2L);

        assertThat(reportService.keepsItemHidden(10L)).isTrue();
        assertThat(reportService.keepsItemHidden(11L)).isFalse();
    }

    @Test
    @DisplayName("Báo cáo được chấp thuận từ trước lần duyệt lại gần nhất không còn giữ bài ẩn")
    void keepsItemHidden_whenUpheldReportOlderThanLastApproval_returnsFalse() {
        Instant approvedAt = Instant.parse("2026-11-20T10:00:00Z");
        doReturn(approvedAt).when(reportService).findItemApprovedAt(10L);
        when(reportRepository.existsByTargetTypeAndItemIdAndStatusAndResolvedAtAfter(
                        TargetType.ITEM, 10L, ReportStatus.RESOLVED, approvedAt))
                .thenReturn(false);

        assertThat(reportService.keepsItemHidden(10L)).isFalse();
    }

    private void givenHiddenApprovedItem(long itemId, long donorId) {
        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED, false));
    }

    private void givenUpheldReportSinceLastApproval(long itemId, boolean upheld) {
        Instant approvedAt = Instant.parse("2026-11-20T10:00:00Z");
        doReturn(approvedAt).when(reportService).findItemApprovedAt(itemId);
        when(reportRepository.existsByTargetTypeAndItemIdAndStatusAndResolvedAtAfter(
                        TargetType.ITEM, itemId, ReportStatus.RESOLVED, approvedAt))
                .thenReturn(upheld);
    }

    @Test
    @DisplayName("Bài ẩn vì báo cáo được chấp nhận, chủ bài sửa và được duyệt lại: bài hiện lại và báo chủ bài")
    void relistItemAfterReapproval_whenHiddenByUpheldReport_unhidesItem() {
        givenHiddenApprovedItem(200L, 20L);
        givenUpheldReportSinceLastApproval(200L, true);
        when(reputationService.canPost(20L)).thenReturn(true);

        reportService.relistItemAfterReapproval(200L);

        verify(itemService).unhide(200L);
        verify(notificationService).notify(eq(20L), eq("ITEM_REOPENED"), any(), any(), any());
    }

    @Test
    @DisplayName("Bài ẩn vì lý do khác (không có báo cáo chấp nhận sau lần duyệt trước) thì không hiện lại")
    void relistItemAfterReapproval_whenNoUpheldReport_keepsItemHidden() {
        givenHiddenApprovedItem(200L, 20L);
        givenUpheldReportSinceLastApproval(200L, false);

        reportService.relistItemAfterReapproval(200L);

        verify(itemService, never()).unhide(anyLong());
    }

    @Test
    @DisplayName("Bài đang hiện hoặc chưa APPROVED thì không làm gì")
    void relistItemAfterReapproval_whenAlreadyVisible_doesNothing() {
        when(itemQueryService.getSummary(200L))
                .thenReturn(new ItemSummary(200L, 20L, OfferType.GIVE, ItemStatus.APPROVED, true));

        reportService.relistItemAfterReapproval(200L);

        verify(itemService, never()).unhide(anyLong());
    }

    @Test
    @DisplayName("Chủ bài đang bị khoá thì không hiện lại bài")
    void relistItemAfterReapproval_whenDonorLocked_keepsItemHidden() {
        givenHiddenApprovedItem(200L, 20L);
        givenUpheldReportSinceLastApproval(200L, true);
        when(userService.isLocked(20L)).thenReturn(true);

        reportService.relistItemAfterReapproval(200L);

        verify(itemService, never()).unhide(anyLong());
    }

    @Test
    @DisplayName("BC-02: ngưỡng đọc từ ConfigService, chưa đủ ngưỡng cấu hình (5) thì chưa ẩn bài")
    void reportItem_belowConfiguredThreshold_doesNotHide() {
        givenItemCanBeReported(1L, 10L, 2L);
        when(configService.getInt(ConfigKey.REPORT_HIDE_THRESHOLD)).thenReturn(5);
        when(reportRepository.countByTargetTypeAndItemIdAndStatusIn(TargetType.ITEM, 10L, PENDING))
                .thenReturn(4L);

        reportService.create(1L, itemReport(10L));

        verify(itemService, never()).hide(anyLong());
        verify(notificationService, never()).notifyAdmins(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("BC-02: vừa đủ ngưỡng report đang chờ xử lý thì ẩn bài và báo Admin về hàng chờ khiếu nại")
    void reportItem_reachesThreshold_hidesAndNotifiesAdmins() {
        givenItemCanBeReported(1L, 10L, 2L);
        when(reportRepository.countByTargetTypeAndItemIdAndStatusIn(TargetType.ITEM, 10L, PENDING))
                .thenReturn(3L);

        reportService.create(1L, itemReport(10L));

        verify(itemService).hide(10L);
        verify(notificationService)
                .notifyAdmins(
                        "ITEM_AUTO_HIDDEN",
                        "Bài đăng bị ẩn do nhiều báo cáo",
                        "Bài “Bàn học gỗ” đã tự ẩn sau 3 báo cáo đang chờ xử lý. Vui lòng xem xét trong hàng chờ"
                                + " khiếu nại.",
                        "/admin/complaints");
    }

    @Test
    @DisplayName("U04: vừa đủ ngưỡng thì chủ bài nhận thông báo bài đang tạm ẩn, bấm mở trang Hoạt động")
    void reportItem_reachesThreshold_notifiesDonor() {
        givenItemCanBeReported(1L, 10L, 2L);
        when(reportRepository.countByTargetTypeAndItemIdAndStatusIn(TargetType.ITEM, 10L, PENDING))
                .thenReturn(3L);

        reportService.create(1L, itemReport(10L));

        verify(notificationService)
                .notify(
                        2L,
                        "ITEM_AUTO_HIDDEN",
                        "Bài đăng đang tạm ẩn",
                        "Bài «Bàn học gỗ» đang tạm ẩn do có nhiều báo cáo. Admin sẽ xem xét và báo kết quả.",
                        "/activities");
    }

    @Test
    @DisplayName("BC-02: report thứ 4 vào bài đã ẩn: vẫn giữ ẩn nhưng không báo Admin lần nữa")
    void reportItem_aboveThreshold_doesNotNotifyAdminsAgain() {
        givenItemCanBeReported(1L, 10L, 2L);
        when(reportRepository.countByTargetTypeAndItemIdAndStatusIn(TargetType.ITEM, 10L, PENDING))
                .thenReturn(4L);

        reportService.create(1L, itemReport(10L));

        verify(itemService).hide(10L);
        verify(notificationService, never()).notifyAdmins(anyString(), anyString(), anyString(), anyString());
        verify(notificationService, never()).notify(anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    private void givenItemCanBeReported(Long reporterId, Long itemId, Long donorId) {
        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED));
        when(reportRepository.existsByReporterIdAndTargetTypeAndItemId(reporterId, TargetType.ITEM, itemId))
                .thenReturn(false);
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));
    }

    private static CreateReportRequest itemReport(Long itemId) {
        return new CreateReportRequest(
                TargetType.ITEM, itemId, null, null, null, ReportReason.PROHIBITED_ITEM, "Bài đăng hàng cấm");
    }

    // ==================== NOT_AS_DESCRIBED TỰ ĐỘNG (GN-07) ====================

    // ==================== BÁO CHƯA NHẬN / CHƯA GIAO ĐƯỢC ĐỒ ====================

    @Test
    void openHandoverIssueReport_whenReceiverReports_createsNoShowDisputeForDonorWithEvidence() {
        // given
        ReportService.RequestSnapshot snapshot = new ReportService.RequestSnapshot(100L, 200L, 10L, "DISPUTED", null);
        doReturn(snapshot).when(reportService).findRequest(100L);
        when(itemQueryService.getSummary(200L))
                .thenReturn(new ItemSummary(200L, 20L, OfferType.GIVE, ItemStatus.APPROVED));
        when(evidenceService.attach(List.of(7L), 10L)).thenReturn("[7]");
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> {
            Report saved = inv.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", 6L);
            return saved;
        });

        // when
        reportService.openHandoverIssueReport(10L, 100L, "Chờ mãi không thấy người giao", List.of(7L), null);

        // then
        ArgumentCaptor<Report> captor = ArgumentCaptor.forClass(Report.class);
        verify(reportRepository).save(captor.capture());
        Report report = captor.getValue();
        assertThat(report.getReporterId()).isEqualTo(10L);
        assertThat(report.getTargetUserId()).isEqualTo(20L);
        assertThat(report.getReason()).isEqualTo(ReportReason.NO_SHOW);
        assertThat(report.getDescription()).isEqualTo("Chờ mãi không thấy người giao");
        assertThat(report.getEvidence()).isEqualTo("[7]");
        assertThat(report.getStatus()).isEqualTo(ReportStatus.AWAITING_RESPONSE);
        verify(notificationService).notify(eq(20L), eq("DISPUTE_OPENED"), any(), any(), eq("/me/disputes/6"));
    }

    @Test
    void openHandoverIssueReport_whenDonorReports_respondentIsReceiver() {
        // given
        ReportService.RequestSnapshot snapshot = new ReportService.RequestSnapshot(100L, 200L, 10L, "DISPUTED", null);
        doReturn(snapshot).when(reportService).findRequest(100L);
        when(itemQueryService.getSummary(200L))
                .thenReturn(new ItemSummary(200L, 20L, OfferType.GIVE, ItemStatus.APPROVED));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        // when
        reportService.openHandoverIssueReport(20L, 100L, "Người nhận không đến lấy", null, null);

        // then
        ArgumentCaptor<Report> captor = ArgumentCaptor.forClass(Report.class);
        verify(reportRepository).save(captor.capture());
        assertThat(captor.getValue().getTargetUserId()).isEqualTo(10L);
    }

    @Test
    void openHandoverIssueReport_whenCalledTwice_createsOnlyOneReport() {
        // given
        when(reportRepository.existsByReporterIdAndTargetTypeAndRequestId(10L, TargetType.REQUEST, 100L))
                .thenReturn(true);
        when(reportRepository.existsByReporterIdAndTargetTypeAndRequestIdAndStatusIn(
                        10L, TargetType.REQUEST, 100L, List.of(ReportStatus.OPEN, ReportStatus.AWAITING_RESPONSE)))
                .thenReturn(true);

        // when
        reportService.openHandoverIssueReport(10L, 100L, "Chưa nhận được", null, null);

        // then
        verify(reportRepository, never()).save(any(Report.class));
    }

    @Test
    void openHandoverIssueReport_whenNotAParty_throwsNotAParty() {
        // given
        ReportService.RequestSnapshot snapshot = new ReportService.RequestSnapshot(100L, 200L, 10L, "DISPUTED", null);
        doReturn(snapshot).when(reportService).findRequest(100L);
        when(itemQueryService.getSummary(200L))
                .thenReturn(new ItemSummary(200L, 20L, OfferType.GIVE, ItemStatus.APPROVED));

        // when / then
        assertThatThrownBy(() -> reportService.openHandoverIssueReport(99L, 100L, "Ghi chú", null, null))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ReportErrorCode.DISPUTE_NOT_A_PARTY));
        verify(reportRepository, never()).save(any(Report.class));
    }

    @Test
    void openRefusalReport_createsItemReportAgainstOwnerWithoutDeadline() {
        // given
        when(evidenceService.attach(List.of(8L), 10L)).thenReturn("[8]");

        // when
        reportService.openRefusalReport(10L, 100L, 200L, 20L, "Máy không bật được", List.of(8L));

        // then: báo cáo bài, không phải khiếu nại, không có hạn giải trình và không báo lại hai bên
        ArgumentCaptor<Report> captor = ArgumentCaptor.forClass(Report.class);
        verify(reportRepository).save(captor.capture());
        Report report = captor.getValue();
        assertThat(report.getTargetType()).isEqualTo(TargetType.ITEM);
        assertThat(report.getItemId()).isEqualTo(200L);
        assertThat(report.getTargetUserId()).isEqualTo(20L);
        assertThat(report.getRequestId()).isEqualTo(100L);
        assertThat(report.getReporterId()).isEqualTo(10L);
        assertThat(report.getReason()).isEqualTo(ReportReason.NOT_AS_DESCRIBED);
        assertThat(report.getDescription()).isEqualTo("Máy không bật được");
        assertThat(report.getEvidence()).isEqualTo("[8]");
        assertThat(report.getStatus()).isEqualTo(ReportStatus.OPEN);
        assertThat(report.getResponseDueAt()).isNull();
        verify(notificationService, never()).notify(anyLong(), any(), any(), any(), any());
    }

    @Test
    void openRefusalReport_whenCalledTwice_createsOnlyOneReport() {
        // given: lần gọi thứ hai thấy báo cáo của người từ chối đã có
        when(reportRepository.existsByReporterIdAndTargetTypeAndRequestId(10L, TargetType.ITEM, 100L))
                .thenReturn(true);

        // when
        reportService.openRefusalReport(10L, 100L, 200L, 20L, "Máy không bật được", null);

        // then
        verify(reportRepository, never()).save(any(Report.class));
    }

    @Test
    void conclude_whenRefusalReportUpheld_deductsStarFromOwnerAndKeepsItemHidden() {
        // given: người nhận 10 từ chối bài 200 của chủ bài 20
        Report report = Report.createRefusalReport(10L, 100L, 200L, 20L, "Máy không bật được", null);
        ReflectionTestUtils.setField(report, "id", 30L);
        when(reportRepository.findByIdForUpdate(30L)).thenReturn(Optional.of(report));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));
        when(itemQueryService.getSummary(200L))
                .thenReturn(new ItemSummary(200L, 20L, OfferType.GIVE, ItemStatus.APPROVED));

        // when
        reportService.conclude(1L, 30L, new ConcludeReportRequest(ReportDecision.UPHOLD, "Món sai mô tả"));

        // then: bên bị báo cáo bị trừ sao, bài giữ ẩn, giao dịch không bị đụng tới
        verify(reputationService).deductStar(20L, 1, "Món sai mô tả");
        verify(reputationService, never()).deductStar(eq(10L), any(Integer.class), any());
        verify(itemService).hide(200L);
        verify(itemService, never()).unhide(anyLong());
        verify(requestService, never())
                .resolveDisputedRequest(anyLong(), org.mockito.ArgumentMatchers.anyBoolean(), any(), any(), any());
    }

    @Test
    void conclude_whenRefusalReportDismissed_reopensItemAndDeductsStarFromReporter() {
        // given
        Report report = Report.createRefusalReport(10L, 100L, 200L, 20L, "Máy không bật được", null);
        ReflectionTestUtils.setField(report, "id", 31L);
        when(reportRepository.findByIdForUpdate(31L)).thenReturn(Optional.of(report));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));
        when(itemQueryService.getSummary(200L))
                .thenReturn(new ItemSummary(200L, 20L, OfferType.GIVE, ItemStatus.APPROVED, false));
        when(reputationService.canPost(20L)).thenReturn(true);

        // when
        reportService.conclude(1L, 31L, new ConcludeReportRequest(ReportDecision.DISMISS, null));

        // then: bài mở lại, người báo cáo chịu phạt như một vi phạm, bên bị báo cáo không bị trừ
        verify(itemService).unhide(200L);
        verify(reputationService).deductStar(eq(10L), eq(1), anyString());
        verify(reputationService, never()).deductStar(eq(20L), any(Integer.class), any());
        verify(requestService, never())
                .resolveDisputedRequest(anyLong(), org.mockito.ArgumentMatchers.anyBoolean(), any(), any(), any());
    }

    @Test
    void findRefusalReportsForRequests_letsReportedUserRespondWithoutDeadline() {
        // given
        Report report = Report.createRefusalReport(10L, 100L, 200L, 20L, "Máy không bật được", null);
        ReflectionTestUtils.setField(report, "id", 32L);
        when(reportRepository.findByTargetTypeAndRequestIdInOrderByCreatedAtAsc(TargetType.ITEM, List.of(100L)))
                .thenReturn(List.of(report));

        // when
        var forReported = reportService.findRefusalReportsForRequests(List.of(100L), 20L);
        var forReporter = reportService.findRefusalReportsForRequests(List.of(100L), 10L);

        // then
        assertThat(forReported.get(100L).canRespond()).isTrue();
        assertThat(forReported.get(100L).openedByMe()).isFalse();
        assertThat(forReporter.get(100L).canRespond()).isFalse();
        assertThat(forReporter.get(100L).openedByMe()).isTrue();
    }

    @Test
    void hasReportForRequest_returnsRepositoryAnswer() {
        // given
        when(reportRepository.existsByRequestId(100L)).thenReturn(true);

        // when và then
        assertThat(reportService.hasReportForRequest(100L)).isTrue();
        assertThat(reportService.hasReportForRequest(101L)).isFalse();
    }

    // ==================== DISPUTE TESTS (#112) ====================

    @Test
    @DisplayName("Mở khiếu nại giao dịch đã COMPLETED trong vòng 24 giờ: thành công và mở cửa sổ giải trình 48 giờ")
    void openDispute_completedWithin24Hours_success() {
        Long receiverId = 10L;
        Long donorId = 20L;
        Long requestId = 100L;
        Long itemId = 200L;

        ReportService.RequestSnapshot snapshot = new ReportService.RequestSnapshot(
                requestId, itemId, receiverId, "COMPLETED", BASE_TIME.minus(Duration.ofHours(12)));
        doReturn(snapshot).when(reportService).findRequest(requestId);

        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED));
        when(reportRepository.existsByReporterIdAndTargetTypeAndRequestId(receiverId, TargetType.REQUEST, requestId))
                .thenReturn(false);
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> {
            Report r = inv.getArgument(0);
            ReflectionTestUtils.setField(r, "id", 1L);
            return r;
        });

        CreateDisputeRequest request =
                new CreateDisputeRequest(ReportReason.NOT_AS_DESCRIBED, "Hàng bị lỗi không như mô tả", List.of(50L));

        when(evidenceService.attach(List.of(50L), receiverId)).thenReturn("[50]");
        DisputeResponse response = reportService.openDispute(receiverId, requestId, request);

        assertThat(response.id()).isEqualTo(1L);
        assertThat(response.responseDueAt()).isEqualTo(BASE_TIME.plus(Duration.ofDays(2)));

        verify(evidenceService).attach(List.of(50L), receiverId);
        verify(notificationService)
                .notify(
                        eq(donorId),
                        eq("DISPUTE_OPENED"),
                        eq("Giao dịch “Nồi cơm điện” bị khiếu nại"),
                        eq("Giao dịch “Nồi cơm điện” đã bị đối tác khiếu nại. Bạn có 48 giờ, đến 17:00 20/10, để"
                                + " giải trình."),
                        eq("/me/disputes/1"));
    }

    @Test
    @DisplayName("Khiếu nại giao dịch chưa COMPLETED ném lỗi DISPUTE_REQUEST_NOT_COMPLETED (409)")
    void openDispute_notCompleted_throwsException() {
        Long receiverId = 10L;
        Long donorId = 20L;
        Long requestId = 101L;
        Long itemId = 201L;

        ReportService.RequestSnapshot snapshot =
                new ReportService.RequestSnapshot(requestId, itemId, receiverId, "CONFIRMED", null);
        doReturn(snapshot).when(reportService).findRequest(requestId);

        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED));

        CreateDisputeRequest request = new CreateDisputeRequest(ReportReason.NOT_AS_DESCRIBED, "Chưa nhận đồ", null);

        assertThatThrownBy(() -> reportService.openDispute(receiverId, requestId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.DISPUTE_REQUEST_NOT_COMPLETED));
    }

    @Test
    @DisplayName("Khiếu nại sau 24 giờ ném lỗi DISPUTE_WINDOW_EXPIRED (422)")
    void openDispute_after24Hours_throwsException() {
        Long receiverId = 10L;
        Long donorId = 20L;
        Long requestId = 102L;
        Long itemId = 202L;

        Instant completedAt = BASE_TIME.minus(Duration.ofHours(25));
        ReportService.RequestSnapshot snapshot =
                new ReportService.RequestSnapshot(requestId, itemId, receiverId, "COMPLETED", completedAt);
        doReturn(snapshot).when(reportService).findRequest(requestId);

        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED));

        CreateDisputeRequest request = new CreateDisputeRequest(ReportReason.NOT_AS_DESCRIBED, "Quá hạn", null);

        assertThatThrownBy(() -> reportService.openDispute(receiverId, requestId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.DISPUTE_WINDOW_EXPIRED));
    }

    @Test
    @DisplayName("Người dùng ngoài giao dịch khiếu nại ném DISPUTE_NOT_A_PARTY (403)")
    void openDispute_outsider_throwsForbidden() {
        Long receiverId = 10L;
        Long donorId = 20L;
        Long outsiderId = 99L;
        Long requestId = 103L;
        Long itemId = 203L;

        ReportService.RequestSnapshot snapshot =
                new ReportService.RequestSnapshot(requestId, itemId, receiverId, "COMPLETED", BASE_TIME);
        doReturn(snapshot).when(reportService).findRequest(requestId);

        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED));

        CreateDisputeRequest request = new CreateDisputeRequest(ReportReason.NOT_AS_DESCRIBED, "Người ngoài", null);

        assertThatThrownBy(() -> reportService.openDispute(outsiderId, requestId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.DISPUTE_NOT_A_PARTY));
    }

    @Test
    @DisplayName("Khiếu nại lần 2 cùng một giao dịch ném lỗi REPORT_ALREADY_REPORTED (409)")
    void openDispute_alreadyReported_throwsException() {
        Long receiverId = 10L;
        Long donorId = 20L;
        Long requestId = 105L;
        Long itemId = 205L;

        ReportService.RequestSnapshot snapshot =
                new ReportService.RequestSnapshot(requestId, itemId, receiverId, "COMPLETED", BASE_TIME);
        doReturn(snapshot).when(reportService).findRequest(requestId);

        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED));
        when(reportRepository.existsByReporterIdAndTargetTypeAndRequestId(receiverId, TargetType.REQUEST, requestId))
                .thenReturn(true);

        CreateDisputeRequest request = new CreateDisputeRequest(ReportReason.NOT_AS_DESCRIBED, "Lần 2", null);

        assertThatThrownBy(() -> reportService.openDispute(receiverId, requestId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.REPORT_ALREADY_REPORTED));
    }

    @Test
    @DisplayName("Bên bị khiếu nại giải trình trong vòng 48 giờ kèm bằng chứng: thành công")
    void respondDispute_within48Hours_success() {
        Long respondentId = 20L;
        Long disputeId = 1L;

        Report dispute = Report.createDispute(
                10L,
                100L,
                200L,
                respondentId,
                ReportReason.NOT_AS_DESCRIBED,
                "Áo rách",
                "[50]",
                BASE_TIME.plus(Duration.ofDays(2)));
        ReflectionTestUtils.setField(dispute, "id", disputeId);

        when(reportRepository.findByIdForUpdate(disputeId)).thenReturn(Optional.of(dispute));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        DisputeResponseRequest request = new DisputeResponseRequest("Áo nguyên vẹn", List.of(60L));

        when(evidenceService.attach(List.of(60L), respondentId)).thenReturn("[60]");
        reportService.respondDispute(respondentId, disputeId, request);

        assertThat(dispute.getResponse()).isEqualTo("Áo nguyên vẹn");
        assertThat(dispute.getRespondedAt()).isEqualTo(BASE_TIME);
        assertThat(dispute.getResponseEvidence()).isEqualTo("[60]");
        assertThat(dispute.getStatus()).isEqualTo(ReportStatus.OPEN);

        verify(evidenceService).attach(List.of(60L), respondentId);
    }

    @Test
    @DisplayName("Giải trình sau 48 giờ hết hạn ném lỗi DISPUTE_RESPONSE_WINDOW_EXPIRED (422)")
    void respondDispute_after48Hours_throwsExpired() {
        Long respondentId = 20L;
        Long disputeId = 2L;

        Instant pastDue = BASE_TIME.minus(Duration.ofHours(1));
        Report dispute = Report.createDispute(
                10L, 100L, 200L, respondentId, ReportReason.NOT_AS_DESCRIBED, "Áo rách", null, pastDue);
        ReflectionTestUtils.setField(dispute, "id", disputeId);

        when(reportRepository.findByIdForUpdate(disputeId)).thenReturn(Optional.of(dispute));

        DisputeResponseRequest request = new DisputeResponseRequest("Giải trình trễ", null);

        assertThatThrownBy(() -> reportService.respondDispute(respondentId, disputeId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.DISPUTE_RESPONSE_WINDOW_EXPIRED));
    }

    @Test
    @DisplayName("Người không phải bên bị khiếu nại ném DISPUTE_NOT_RESPONDENT (403)")
    void respondDispute_notRespondent_throwsException() {
        Long reporterId = 10L;
        Long respondentId = 20L;
        Long disputeId = 3L;

        Report dispute = Report.createDispute(
                reporterId,
                100L,
                200L,
                respondentId,
                ReportReason.NOT_AS_DESCRIBED,
                "Áo rách",
                null,
                BASE_TIME.plus(Duration.ofDays(3)));
        ReflectionTestUtils.setField(dispute, "id", disputeId);

        when(reportRepository.findByIdForUpdate(disputeId)).thenReturn(Optional.of(dispute));

        DisputeResponseRequest request = new DisputeResponseRequest("Người khiếu nại giải trình", null);

        assertThatThrownBy(() -> reportService.respondDispute(reporterId, disputeId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.DISPUTE_NOT_RESPONDENT));
    }

    @Test
    @DisplayName("Giải trình lần 2 khi đã gửi bản giải trình trước đó ném DISPUTE_ALREADY_RESPONDED (409)")
    void respondDispute_alreadyResponded_throwsException() {
        Long respondentId = 20L;
        Long disputeId = 4L;

        Report dispute = Report.createDispute(
                10L,
                100L,
                200L,
                respondentId,
                ReportReason.NOT_AS_DESCRIBED,
                "Áo rách",
                null,
                BASE_TIME.plus(Duration.ofDays(3)));
        ReflectionTestUtils.setField(dispute, "id", disputeId);
        ReflectionTestUtils.setField(dispute, "respondedAt", BASE_TIME.minus(Duration.ofHours(2)));

        when(reportRepository.findByIdForUpdate(disputeId)).thenReturn(Optional.of(dispute));

        DisputeResponseRequest request = new DisputeResponseRequest("Gửi lần 2", null);

        assertThatThrownBy(() -> reportService.respondDispute(respondentId, disputeId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.DISPUTE_ALREADY_RESPONDED));
    }

    @Test
    @DisplayName("Giải trình khiếu nại đã được Admin kết luận (RESOLVED) ném DISPUTE_ALREADY_CONCLUDED (409)")
    void respondDispute_alreadyConcluded_throwsException() {
        Long respondentId = 20L;
        Long disputeId = 5L;

        Report dispute = Report.createDispute(
                10L,
                100L,
                200L,
                respondentId,
                ReportReason.NOT_AS_DESCRIBED,
                "Áo rách",
                null,
                BASE_TIME.plus(Duration.ofDays(3)));
        ReflectionTestUtils.setField(dispute, "id", disputeId);
        ReflectionTestUtils.setField(dispute, "status", ReportStatus.RESOLVED);

        when(reportRepository.findByIdForUpdate(disputeId)).thenReturn(Optional.of(dispute));

        DisputeResponseRequest request = new DisputeResponseRequest("Gửi khi đã kết luận", null);

        assertThatThrownBy(() -> reportService.respondDispute(respondentId, disputeId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.DISPUTE_ALREADY_CONCLUDED));
    }

    // ==================== CONCLUSION TESTS (#113) ====================

    @Test
    @DisplayName("Admin kết luận DISMISS: cập nhật DISMISSED, không trừ sao, không ẩn bài, có ghi activity log")
    void conclude_dismiss_success() {
        Long adminId = 1L;
        Long reportId = 10L;

        Report report = new Report(
                100L, TargetType.USER, null, 200L, null, ReportReason.HARASSMENT, "Báo cáo bừa", ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "id", reportId);

        when(reportRepository.findByIdForUpdate(reportId)).thenReturn(Optional.of(report));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        ConcludeReportRequest request = new ConcludeReportRequest(ReportDecision.DISMISS, "Không đủ bằng chứng");
        ReportConclusionResponse response = reportService.conclude(adminId, reportId, request);

        assertThat(response.status()).isEqualTo(ReportStatus.DISMISSED);
        assertThat(response.starsDeducted()).isEqualTo((short) 0);
        assertThat(response.resolvedBy()).isEqualTo(adminId);

        verify(reputationService, never()).deductStar(anyLong(), any(Integer.class), any());
        verify(itemService, never()).hide(anyLong());
        verify(activityLogService)
                .log(
                        eq("REPORT_DISMISSED"),
                        eq(adminId),
                        eq("REPORT"),
                        eq(reportId),
                        anyMap(),
                        eq("Không đủ bằng chứng"));
    }

    @Test
    @DisplayName("Kết luận UPHOLD khiếu nại giao dịch: yêu cầu RequestService giải quyết DISPUTED theo hướng huỷ")
    void conclude_upholdRequestReport_resolvesDisputedRequestAsCancelled() {
        // given
        Report report = new Report(
                100L, TargetType.REQUEST, 105L, 200L, 77L, ReportReason.NO_SHOW, "Chưa nhận được", ReportStage.AFTER);
        ReflectionTestUtils.setField(report, "id", 14L);
        when(reportRepository.findByIdForUpdate(14L)).thenReturn(Optional.of(report));
        doReturn(new ReportService.RequestSnapshot(77L, 105L, 200L, "DISPUTED", null))
                .when(reportService)
                .findRequest(77L);
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        // when: Admin chọn cách xử lý cho từng món (GN-14)
        java.util.List<com.shareloop.request.dto.ItemDisputeOutcome> outcomes =
                java.util.List.of(new com.shareloop.request.dto.ItemDisputeOutcome(
                        105L, com.shareloop.request.dto.ItemDisputeOutcome.Choice.HIDE));
        reportService.conclude(1L, 14L, new ConcludeReportRequest(ReportDecision.UPHOLD, null, false, outcomes));

        // then: chuyển nguyên danh sách lựa chọn và Admin kết luận cho RequestService
        verify(requestService).resolveDisputedRequest(77L, true, 1L, outcomes, null);
    }

    @Test
    @DisplayName("Kết luận DISMISS khiếu nại giao dịch: yêu cầu RequestService giải quyết DISPUTED theo hướng hoàn tất")
    void conclude_dismissRequestReport_resolvesDisputedRequestAsCompleted() {
        // given
        Report report = new Report(
                100L, TargetType.REQUEST, 105L, 200L, 77L, ReportReason.NO_SHOW, "Chưa nhận được", ReportStage.AFTER);
        ReflectionTestUtils.setField(report, "id", 15L);
        when(reportRepository.findByIdForUpdate(15L)).thenReturn(Optional.of(report));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        // when
        reportService.conclude(1L, 15L, new ConcludeReportRequest(ReportDecision.DISMISS, null));

        // then
        verify(requestService).resolveDisputedRequest(77L, false, 1L, null, null);
    }

    @Test
    @DisplayName("Kết luận báo cáo bài đăng không đụng tới giao dịch")
    void conclude_itemReport_doesNotResolveRequest() {
        // given
        Report report =
                new Report(100L, TargetType.ITEM, 105L, null, null, ReportReason.OTHER, "Báo cáo", ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "id", 16L);
        when(reportRepository.findByIdForUpdate(16L)).thenReturn(Optional.of(report));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        // when
        reportService.conclude(1L, 16L, new ConcludeReportRequest(ReportDecision.DISMISS, null));

        // then
        verify(requestService, never())
                .resolveDisputedRequest(anyLong(), org.mockito.ArgumentMatchers.anyBoolean(), any(), any(), any());
    }

    @Test
    @DisplayName("Kết luận không kèm ghi chú: ghi chú mặc định gọi báo cáo bằng tên bài, không có #id")
    void conclude_withoutNote_defaultNotesUseItemTitle() {
        Long adminId = 1L;
        Report dismissed =
                new Report(100L, TargetType.ITEM, 105L, null, null, ReportReason.OTHER, "Báo cáo", ReportStage.BEFORE);
        ReflectionTestUtils.setField(dismissed, "id", 12L);
        Report upheld = new Report(
                100L, TargetType.ITEM, 105L, null, null, ReportReason.NOT_AS_DESCRIBED, "Báo cáo", ReportStage.BEFORE);
        ReflectionTestUtils.setField(upheld, "id", 13L);
        when(reportRepository.findByIdForUpdate(12L)).thenReturn(Optional.of(dismissed));
        when(reportRepository.findByIdForUpdate(13L)).thenReturn(Optional.of(upheld));
        when(itemQueryService.getSummary(105L))
                .thenReturn(new ItemSummary(105L, 205L, OfferType.GIVE, ItemStatus.APPROVED));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        reportService.conclude(adminId, 12L, new ConcludeReportRequest(ReportDecision.DISMISS, null));
        reportService.conclude(adminId, 13L, new ConcludeReportRequest(ReportDecision.UPHOLD, null));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<java.util.Map<String, Object>> data = ArgumentCaptor.forClass(java.util.Map.class);
        verify(activityLogService)
                .log(
                        eq("REPORT_DISMISSED"),
                        eq(adminId),
                        eq("REPORT"),
                        eq(12L),
                        data.capture(),
                        eq("Bác bỏ báo cáo về “Áo khoác”"));
        // Nhật ký Admin dùng itemId để hiện tên bài thay cho "Báo cáo #id"
        assertThat(data.getValue()).containsEntry("itemId", 105L);
        verify(reputationService).deductStar(205L, 1, "Bị kết luận vi phạm theo báo cáo về “Áo khoác”");
        verify(activityLogService)
                .log(
                        eq("REPORT_UPHELD"),
                        eq(adminId),
                        eq("REPORT"),
                        eq(13L),
                        anyMap(),
                        eq("Chấp thuận báo cáo về “Áo khoác”, xử phạt trừ 1 sao uy tín"));
    }

    @Test
    @DisplayName(
            "Admin kết luận UPHOLD cho bài ITEM thông thường: trừ 1 sao chủ bài, ẩn bài đó, không ẩn toàn bộ bài khác")
    void conclude_uphold_itemTarget_success() {
        Long adminId = 1L;
        Long reportId = 11L;
        Long itemId = 105L;
        Long donorId = 205L;

        Report report = new Report(
                100L,
                TargetType.ITEM,
                itemId,
                null,
                null,
                ReportReason.NOT_AS_DESCRIBED,
                "Đồ cũ nát",
                ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "id", reportId);

        when(reportRepository.findByIdForUpdate(reportId)).thenReturn(Optional.of(report));
        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        ConcludeReportRequest request =
                new ConcludeReportRequest(ReportDecision.UPHOLD, "Xác minh hàng không đúng mô tả");
        ReportConclusionResponse response = reportService.conclude(adminId, reportId, request);

        assertThat(response.status()).isEqualTo(ReportStatus.RESOLVED);
        assertThat(response.starsDeducted()).isEqualTo((short) 1);
        assertThat(response.resolvedBy()).isEqualTo(adminId);

        verify(reputationService).deductStar(eq(donorId), eq(1), eq("Xác minh hàng không đúng mô tả"));
        verify(itemService).hide(itemId);
        verify(itemService, never()).hideAllOfUser(anyLong());
        verify(activityLogService)
                .log(
                        eq("REPORT_UPHELD"),
                        eq(adminId),
                        eq("REPORT"),
                        eq(reportId),
                        anyMap(),
                        eq("Xác minh hàng không đúng mô tả"));
    }

    @Test
    @DisplayName(
            "Admin kết luận UPHOLD với lý do nghiêm trọng (PROHIBITED_ITEM): trừ 1 sao và ẩn TOÀN BỘ bài khác của người vi phạm (BC-06)")
    void conclude_uphold_seriousReason_hidesAllOfUser() {
        Long adminId = 1L;
        Long reportId = 12L;
        Long itemId = 202L;
        Long donorId = 302L;

        Report report = new Report(
                100L,
                TargetType.ITEM,
                itemId,
                null,
                null,
                ReportReason.PROHIBITED_ITEM,
                "Bán vũ khí",
                ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "id", reportId);

        when(reportRepository.findByIdForUpdate(reportId)).thenReturn(Optional.of(report));
        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED));
        when(configService.getCodes(ConfigKey.REPORT_SERIOUS_REASONS))
                .thenReturn(List.of("PROHIBITED_ITEM", "COUNTERFEIT"));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        ConcludeReportRequest request = new ConcludeReportRequest(ReportDecision.UPHOLD, "Vi phạm hàng cấm");
        ReportConclusionResponse response = reportService.conclude(adminId, reportId, request);

        assertThat(response.status()).isEqualTo(ReportStatus.RESOLVED);
        assertThat(response.starsDeducted()).isEqualTo((short) 1);

        verify(reputationService).deductStar(eq(donorId), eq(1), eq("Vi phạm hàng cấm"));
        verify(itemService).hide(itemId);
        verify(itemService).hideAllOfUser(donorId);
    }

    @Test
    @DisplayName("Admin kết luận UPHOLD khi target là USER: trừ sao đúng targetUserId")
    void conclude_uphold_userTarget_success() {
        Long adminId = 1L;
        Long reportId = 13L;
        Long targetUserId = 401L;

        Report report = new Report(
                100L,
                TargetType.USER,
                null,
                targetUserId,
                null,
                ReportReason.HARASSMENT,
                "Quấy rối",
                ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "id", reportId);

        when(reportRepository.findByIdForUpdate(reportId)).thenReturn(Optional.of(report));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        ConcludeReportRequest request =
                new ConcludeReportRequest(ReportDecision.UPHOLD, "Xác minh có hành vi quấy rối");
        ReportConclusionResponse response = reportService.conclude(adminId, reportId, request);

        assertThat(response.status()).isEqualTo(ReportStatus.RESOLVED);
        verify(reputationService).deductStar(eq(targetUserId), eq(1), eq("Xác minh có hành vi quấy rối"));
    }

    @Test
    @DisplayName("Admin kết luận UPHOLD khi target là REQUEST: xác định người bị khiếu nại qua RequestChatContext")
    void conclude_uphold_requestTarget_success() {
        Long adminId = 1L;
        Long reportId = 14L;
        Long requestId = 501L;
        Long reporterId = 100L;
        Long violatorId = 601L;

        Report report = new Report(
                reporterId,
                TargetType.REQUEST,
                null,
                null,
                requestId,
                ReportReason.NO_SHOW,
                "Bùng hẹn",
                ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "id", reportId);

        doReturn(new ReportService.RequestSnapshot(requestId, 1L, reporterId, "DISPUTED", null))
                .when(reportService)
                .findRequest(requestId);
        when(reportRepository.findByIdForUpdate(reportId)).thenReturn(Optional.of(report));
        when(requestService.getChatContext(requestId))
                .thenReturn(
                        new RequestChatContext(requestId, RequestStatus.COMPLETED, reporterId, violatorId, 1L, null));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        ConcludeReportRequest request = new ConcludeReportRequest(ReportDecision.UPHOLD, "Bùng hẹn không lý do");
        ReportConclusionResponse response = reportService.conclude(adminId, reportId, request);

        assertThat(response.status()).isEqualTo(ReportStatus.RESOLVED);
        verify(reputationService).deductStar(eq(violatorId), eq(1), eq("Bùng hẹn không lý do"));
    }

    private Report cancelRejectedReport(Long reportId, Long requestId, Long reporterId, Long respondentId) {
        Report report = new Report(
                reporterId,
                TargetType.REQUEST,
                null,
                respondentId,
                requestId,
                ReportReason.OTHER,
                "Bên kia không đồng ý huỷ",
                ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "id", reportId);
        when(reportRepository.findByIdForUpdate(reportId)).thenReturn(Optional.of(report));
        when(requestService.isCancelDisputeWithoutAccusation(requestId)).thenReturn(true);
        org.mockito.Mockito.lenient()
                .when(reportRepository.save(any(Report.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        org.mockito.Mockito.lenient()
                .doReturn(new ReportService.RequestSnapshot(requestId, 1L, respondentId, "DISPUTED", null))
                .when(reportService)
                .findRequest(requestId);
        return report;
    }

    @Test
    @DisplayName("Chấp thuận khiếu nại đề nghị huỷ không tố ai, Admin không chọn ai: không trừ sao bên không đồng ý")
    void conclude_uphold_cancelDisputeWithoutAccusationAndNoPenalty_deductsNoStar() {
        // given: người cho 601 đề nghị huỷ vì bận, người nhận 100 không đồng ý nên 100 là bên bị khiếu nại
        Report report = cancelRejectedReport(21L, 502L, 601L, 100L);

        // when
        reportService.conclude(1L, 21L, new ConcludeReportRequest(ReportDecision.UPHOLD, "Huỷ không phạt"));

        // then
        verify(reputationService, never()).deductStar(anyLong(), org.mockito.ArgumentMatchers.anyInt(), any());
        assertThat(report.getStarsDeducted()).isZero();
        verify(requestService).resolveDisputedRequest(502L, true, 1L, null, null);
    }

    @Test
    @DisplayName("Chấp thuận khiếu nại đề nghị huỷ không tố ai, Admin chọn bên bị trừ: chỉ bên đó mất 1 sao")
    void conclude_uphold_cancelDisputeWithoutAccusationAndChosenParty_deductsOnlyThatParty() {
        // given
        Report report = cancelRejectedReport(22L, 503L, 601L, 100L);
        when(requestService.getChatContext(503L))
                .thenReturn(new RequestChatContext(503L, RequestStatus.DISPUTED, 100L, 601L, 1L, null));

        // when
        reportService.conclude(
                1L, 22L, new ConcludeReportRequest(ReportDecision.UPHOLD, "Trừ người đề nghị", false, null, 601L));

        // then
        verify(reputationService).deductStar(eq(601L), eq(1), eq("Trừ người đề nghị"));
        verify(reputationService, never()).deductStar(eq(100L), org.mockito.ArgumentMatchers.anyInt(), any());
        assertThat(report.getStarsDeducted()).isEqualTo((short) 1);
    }

    @Test
    @DisplayName("Admin chọn bên bị trừ không thuộc giao dịch: ném REPORT_PENALIZED_USER_INVALID, không trừ sao")
    void conclude_uphold_cancelDisputeWithoutAccusationAndStranger_throwsPenalizedUserInvalid() {
        // given
        cancelRejectedReport(23L, 504L, 601L, 100L);
        when(requestService.getChatContext(504L))
                .thenReturn(new RequestChatContext(504L, RequestStatus.DISPUTED, 100L, 601L, 1L, null));
        ConcludeReportRequest request = new ConcludeReportRequest(ReportDecision.UPHOLD, "Ghi chú", false, null, 999L);

        // when and then
        assertThatThrownBy(() -> reportService.conclude(1L, 23L, request))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getErrorCode())
                .isEqualTo(ReportErrorCode.REPORT_PENALIZED_USER_INVALID);
        verify(reputationService, never()).deductStar(anyLong(), org.mockito.ArgumentMatchers.anyInt(), any());
    }

    @Test
    @DisplayName("Chấp thuận khiếu nại có tố bên kia: vẫn trừ 1 sao bên bị tố, bỏ qua penalizedUserId")
    void conclude_uphold_accusationDispute_stillDeductsAccusedParty() {
        // given: requestService.isCancelDisputeWithoutAccusation mặc định false
        Report report = new Report(
                100L,
                TargetType.REQUEST,
                null,
                601L,
                505L,
                ReportReason.NO_SHOW,
                "Không đến điểm hẹn",
                ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "id", 24L);
        when(reportRepository.findByIdForUpdate(24L)).thenReturn(Optional.of(report));
        doReturn(new ReportService.RequestSnapshot(505L, 1L, 100L, "DISPUTED", null))
                .when(reportService)
                .findRequest(505L);
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        // when
        reportService.conclude(
                1L, 24L, new ConcludeReportRequest(ReportDecision.UPHOLD, "Có cơ sở", false, null, 100L));

        // then
        verify(reputationService).deductStar(eq(601L), eq(1), eq("Có cơ sở"));
        verify(reputationService, never()).deductStar(eq(100L), org.mockito.ArgumentMatchers.anyInt(), any());
    }

    @Test
    @DisplayName("Kết luận báo cáo không tồn tại ném REPORT_NOT_FOUND")
    void conclude_notFound_throwsException() {
        Long adminId = 1L;
        Long reportId = 999L;

        when(reportRepository.findByIdForUpdate(reportId)).thenReturn(Optional.empty());

        ConcludeReportRequest request = new ConcludeReportRequest(ReportDecision.UPHOLD, "Note");

        assertThatThrownBy(() -> reportService.conclude(adminId, reportId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.REPORT_NOT_FOUND));
    }

    @Test
    @DisplayName("Kết luận báo cáo đã RESOLVED hoặc DISMISSED ném REPORT_ALREADY_CONCLUDED")
    void conclude_alreadyConcluded_throwsException() {
        Long adminId = 1L;
        Long reportId = 15L;

        Report report = new Report(
                100L, TargetType.USER, null, 200L, null, ReportReason.HARASSMENT, "Quấy rối", ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "id", reportId);
        ReflectionTestUtils.setField(report, "status", ReportStatus.RESOLVED);

        when(reportRepository.findByIdForUpdate(reportId)).thenReturn(Optional.of(report));

        ConcludeReportRequest request = new ConcludeReportRequest(ReportDecision.UPHOLD, "Note");

        assertThatThrownBy(() -> reportService.conclude(adminId, reportId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.REPORT_ALREADY_CONCLUDED));
    }

    @Test
    @DisplayName("D-15: đang chờ giải trình và còn hạn thì chưa kết luận được, trả kèm hạn giải trình")
    void conclude_whileResponseWindowOpen_throwsWindowOpenAndChangesNothing() {
        Report report = awaitingResponseReport(17L, BASE_TIME.plusSeconds(3600));

        assertThatThrownBy(() ->
                        reportService.conclude(1L, 17L, new ConcludeReportRequest(ReportDecision.UPHOLD, "Có cơ sở")))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException business = (BusinessException) ex;
                    assertThat(business.getErrorCode()).isEqualTo(ReportErrorCode.REPORT_RESPONSE_WINDOW_OPEN);
                    assertThat(business.getErrorCode().status().value()).isEqualTo(409);
                    assertThat(business.getDetails())
                            .containsEntry(
                                    "responseDueAt", BASE_TIME.plusSeconds(3600).toString());
                });

        assertThat(report.getStatus()).isEqualTo(ReportStatus.AWAITING_RESPONSE);
        verify(reputationService, never()).deductStar(anyLong(), org.mockito.ArgumentMatchers.anyInt(), any());
    }

    @Test
    @DisplayName("D-15: đúng mốc hạn giải trình vẫn tính là còn hạn (giống respond)")
    void conclude_exactlyAtDeadline_isStillBlocked() {
        awaitingResponseReport(18L, BASE_TIME);

        assertThatThrownBy(
                        () -> reportService.conclude(1L, 18L, new ConcludeReportRequest(ReportDecision.DISMISS, null)))
                .hasFieldOrPropertyWithValue("errorCode", ReportErrorCode.REPORT_RESPONSE_WINDOW_OPEN);
    }

    @Test
    @DisplayName("D-15: đã quá hạn giải trình mà chưa giải trình thì Admin kết luận được")
    void conclude_afterResponseDeadline_isAllowed() {
        Report report = awaitingResponseReport(19L, BASE_TIME.minusSeconds(1));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        ReportConclusionResponse response =
                reportService.conclude(1L, 19L, new ConcludeReportRequest(ReportDecision.DISMISS, null));

        assertThat(response.status()).isEqualTo(ReportStatus.DISMISSED);
        assertThat(report.getStatus()).isEqualTo(ReportStatus.DISMISSED);
    }

    @Test
    @DisplayName("D-15: bên bị báo cáo đã giải trình (status về OPEN) thì kết luận được dù còn trong hạn")
    void conclude_afterResponseWithinWindow_isAllowed() {
        Report report = awaitingResponseReport(20L, BASE_TIME.plusSeconds(3600));
        report.respond("Đã giải trình", null, BASE_TIME.minusSeconds(60));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        ReportConclusionResponse response =
                reportService.conclude(1L, 20L, new ConcludeReportRequest(ReportDecision.DISMISS, null));

        assertThat(response.status()).isEqualTo(ReportStatus.DISMISSED);
    }

    private Report awaitingResponseReport(long reportId, java.time.Instant responseDueAt) {
        Report report = new Report(
                100L, TargetType.USER, null, 200L, null, ReportReason.HARASSMENT, "Quấy rối", ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "id", reportId);
        report.awaitResponse(responseDueAt);
        when(reportRepository.findByIdForUpdate(reportId)).thenReturn(Optional.of(report));
        return report;
    }

    @Test
    void requestCreationStoresPrivateEvidenceAndConfiguredDeadline() {
        doReturn(new ReportService.RequestSnapshot(7L, 5L, 10L, "COMPLETED", BASE_TIME))
                .when(reportService)
                .findRequest(7L);
        when(itemQueryService.getSummary(5L)).thenReturn(new ItemSummary(5L, 20L, OfferType.GIVE, ItemStatus.APPROVED));
        // Hạn giải trình đi theo cấu hình response_window_hours (đổi bằng migration) -> hạn đổi theo
        when(configService.getInt(ConfigKey.RESPONSE_WINDOW_HOURS)).thenReturn(72);
        when(evidenceService.attach(java.util.List.of(12L), 10L)).thenReturn("[12]");
        when(reportRepository.save(any())).thenAnswer(invocation -> {
            Report report = invocation.getArgument(0);
            assertThat(report.getEvidence()).isEqualTo("[12]");
            assertThat(report.getResponseDueAt()).isEqualTo(BASE_TIME.plus(Duration.ofHours(72)));
            return report;
        });
        var result = reportService.createReport(
                10L,
                new CreateReportRequest(
                        TargetType.REQUEST,
                        null,
                        null,
                        null,
                        7L,
                        ReportReason.OTHER,
                        "Khiếu nại",
                        java.util.List.of(12L)));
        assertThat(result.status()).isEqualTo(ReportStatus.AWAITING_RESPONSE);
        assertThat(result.targetUserId()).isEqualTo(20L);
        assertThat(result.itemId()).isEqualTo(5L);
    }

    @Test
    void genericRequestReportsPreserveCompletedWindowAndParticipantChecks() {
        var input = new CreateReportRequest(TargetType.REQUEST, null, null, null, 100L, ReportReason.OTHER, "Nội dung");
        when(itemQueryService.getSummary(200L))
                .thenReturn(new ItemSummary(200L, 20L, OfferType.GIVE, ItemStatus.TRADED));
        doReturn(new ReportService.RequestSnapshot(100L, 200L, 10L, "RESERVED", null))
                .when(reportService)
                .findRequest(100L);
        assertThatThrownBy(() -> reportService.createReport(10L, input))
                .hasFieldOrPropertyWithValue("errorCode", ReportErrorCode.DISPUTE_REQUEST_NOT_COMPLETED);
        doReturn(new ReportService.RequestSnapshot(100L, 200L, 10L, "COMPLETED", BASE_TIME.minus(Duration.ofDays(8))))
                .when(reportService)
                .findRequest(100L);
        assertThatThrownBy(() -> reportService.createReport(10L, input))
                .hasFieldOrPropertyWithValue("errorCode", ReportErrorCode.DISPUTE_WINDOW_EXPIRED);
        doReturn(new ReportService.RequestSnapshot(100L, 200L, 10L, "COMPLETED", BASE_TIME))
                .when(reportService)
                .findRequest(100L);
        assertThatThrownBy(() -> reportService.createReport(99L, input))
                .hasFieldOrPropertyWithValue("errorCode", ReportErrorCode.DISPUTE_NOT_A_PARTY);
        org.mockito.Mockito.verifyNoInteractions(evidenceService, notificationService);
    }

    @Test
    @DisplayName("U08: còn trong 24 giờ sau hoàn tất thì mở được khiếu nại, hạn giải trình là 48 giờ")
    void dispute_within24HoursAfterCompleted_opensWith48HourResponseWindow() {
        doReturn(new ReportService.RequestSnapshot(100L, 200L, 10L, "COMPLETED", BASE_TIME.minus(Duration.ofHours(23))))
                .when(reportService)
                .findRequest(100L);
        when(itemQueryService.getSummary(200L))
                .thenReturn(new ItemSummary(200L, 20L, OfferType.GIVE, ItemStatus.TRADED));
        when(reportRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));

        var result =
                reportService.openDispute(10L, 100L, new CreateDisputeRequest(ReportReason.OTHER, "Nội dung", null));

        assertThat(result.responseDueAt()).isEqualTo(BASE_TIME.plus(Duration.ofHours(48)));
        verify(configService).getInt(ConfigKey.COMPLAINT_WINDOW_HOURS);
        verify(configService).getInt(ConfigKey.RESPONSE_WINDOW_HOURS);
    }

    @Test
    @DisplayName("U08: quá 24 giờ sau hoàn tất thì API khiếu nại bị từ chối")
    void dispute_after24HoursAfterCompleted_isRejected() {
        doReturn(new ReportService.RequestSnapshot(100L, 200L, 10L, "COMPLETED", BASE_TIME.minus(Duration.ofHours(25))))
                .when(reportService)
                .findRequest(100L);
        when(itemQueryService.getSummary(200L))
                .thenReturn(new ItemSummary(200L, 20L, OfferType.GIVE, ItemStatus.TRADED));

        assertThatThrownBy(() -> reportService.openDispute(
                        10L, 100L, new CreateDisputeRequest(ReportReason.OTHER, "Nội dung", null)))
                .hasFieldOrPropertyWithValue("errorCode", ReportErrorCode.DISPUTE_WINDOW_EXPIRED);
        verify(reportRepository, never()).save(any());
    }

    @Test
    void responseRequiresTargetAndOpenWindowAndOnlyAcceptsOnce() {
        Report report =
                new Report(10L, TargetType.USER, null, 20L, null, ReportReason.OTHER, "Nội dung", ReportStage.BEFORE);
        report.awaitResponse(BASE_TIME.plusSeconds(3600));
        when(reportRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(report));
        var input = new com.shareloop.report.dto.RespondReportRequest(" Giải trình ", java.util.List.of(15L));
        assertThatThrownBy(() -> reportService.respond(30L, 1L, input))
                .hasFieldOrPropertyWithValue("errorCode", ReportErrorCode.REPORT_NOT_PARTICIPANT);
        when(evidenceService.attach(java.util.List.of(15L), 20L)).thenReturn("[15]");
        reportService.respond(20L, 1L, input);
        assertThat(report.getResponse()).isEqualTo("Giải trình");
        assertThat(report.getResponseEvidence()).isEqualTo("[15]");
        assertThat(report.getStatus()).isEqualTo(ReportStatus.OPEN);
        assertThatThrownBy(() -> reportService.respond(20L, 1L, input))
                .hasFieldOrPropertyWithValue("errorCode", ReportErrorCode.REPORT_RESPONSE_NOT_ALLOWED);
    }

    @Test
    void expiredResponseCannotAttachEvidence() {
        Report report =
                new Report(10L, TargetType.USER, null, 20L, null, ReportReason.OTHER, "Nội dung", ReportStage.BEFORE);
        report.awaitResponse(BASE_TIME.minusSeconds(1));
        when(reportRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(report));
        assertThatThrownBy(() -> reportService.respond(
                        20L,
                        1L,
                        new com.shareloop.report.dto.RespondReportRequest("Giải trình", java.util.List.of(15L))))
                .hasFieldOrPropertyWithValue("errorCode", ReportErrorCode.REPORT_RESPONSE_NOT_ALLOWED);
        org.mockito.Mockito.verifyNoInteractions(evidenceService);
    }

    @Test
    @DisplayName("Báo cáo bài đăng hợp lệ thành công")
    void createReport_itemTarget_success() {
        Long reporterId = 10L;
        Long itemId = 100L;
        Long donorId = 20L;

        CreateReportRequest request = new CreateReportRequest(
                TargetType.ITEM,
                null,
                itemId,
                null,
                null,
                ReportReason.NOT_AS_DESCRIBED,
                "Đồ rách nát không giống mô tả");

        ItemSummary summary = new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED);

        when(itemQueryService.getSummary(itemId)).thenReturn(summary);
        when(reportRepository.existsByReporterIdAndTargetTypeAndItemId(reporterId, TargetType.ITEM, itemId))
                .thenReturn(false);
        when(reportRepository.countByTargetTypeAndItemIdAndStatusIn(TargetType.ITEM, itemId, PENDING))
                .thenReturn(1L);

        when(reportRepository.save(any(Report.class))).thenAnswer(invocation -> {
            Report saved = invocation.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", 1L);
            return saved;
        });

        ReportResponse response = reportService.createReport(reporterId, request);

        assertThat(response).isNotNull();
        assertThat(response.id()).isEqualTo(1L);
        assertThat(response.reporterId()).isEqualTo(reporterId);
        assertThat(response.targetType()).isEqualTo(TargetType.ITEM);
        assertThat(response.itemId()).isEqualTo(itemId);
        assertThat(response.reason()).isEqualTo(ReportReason.NOT_AS_DESCRIBED);
        assertThat(response.description()).isEqualTo("Đồ rách nát không giống mô tả");
        assertThat(response.status()).isEqualTo(ReportStatus.OPEN);

        verify(itemService, never()).hide(itemId);
    }

    @Test
    @DisplayName("Báo cáo người dùng hợp lệ thành công")
    void createReport_userTarget_success() {
        Long reporterId = 10L;
        Long targetUserId = 20L;

        CreateReportRequest request = new CreateReportRequest(
                TargetType.USER, targetUserId, null, null, null, ReportReason.HARASSMENT, "Quấy rối qua tin nhắn");

        when(reportRepository.existsByReporterIdAndTargetTypeAndTargetUserIdAndCreatedAtGreaterThanEqual(
                        eq(reporterId), eq(TargetType.USER), eq(targetUserId), any(Instant.class)))
                .thenReturn(false);

        when(reportRepository.save(any(Report.class))).thenAnswer(invocation -> {
            Report saved = invocation.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", 2L);
            return saved;
        });

        ReportResponse response = reportService.createReport(reporterId, request);

        assertThat(response).isNotNull();
        assertThat(response.id()).isEqualTo(2L);
        assertThat(response.targetType()).isEqualTo(TargetType.USER);
        assertThat(response.targetUserId()).isEqualTo(targetUserId);
        assertThat(response.reason()).isEqualTo(ReportReason.HARASSMENT);
    }

    @Test
    @DisplayName("Báo cáo yêu cầu giao dịch hợp lệ thành công")
    void createReport_requestTarget_success() {
        Long reporterId = 10L;
        Long requestId = 50L;
        doReturn(new ReportService.RequestSnapshot(requestId, 100L, reporterId, "COMPLETED", BASE_TIME))
                .when(reportService)
                .findRequest(requestId);
        when(itemQueryService.getSummary(100L))
                .thenReturn(new ItemSummary(100L, 20L, OfferType.GIVE, ItemStatus.APPROVED));

        CreateReportRequest request = new CreateReportRequest(
                TargetType.REQUEST, null, null, null, requestId, ReportReason.NO_SHOW, "Không đến nhận đồ");

        when(reportRepository.existsByReporterIdAndTargetTypeAndRequestId(reporterId, TargetType.REQUEST, requestId))
                .thenReturn(false);

        when(reportRepository.save(any(Report.class))).thenAnswer(invocation -> {
            Report saved = invocation.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", 3L);
            return saved;
        });

        ReportResponse response = reportService.createReport(reporterId, request);

        assertThat(response).isNotNull();
        assertThat(response.id()).isEqualTo(3L);
        assertThat(response.targetType()).isEqualTo(TargetType.REQUEST);
        assertThat(response.requestId()).isEqualTo(requestId);
    }

    @Test
    @DisplayName("Tự báo cáo bài của mình ném lỗi REPORT_CANNOT_REPORT_SELF")
    void createReport_selfItem_throwsException() {
        Long reporterId = 10L;
        Long itemId = 100L;

        CreateReportRequest request = new CreateReportRequest(
                TargetType.ITEM, null, itemId, null, null, ReportReason.OTHER, "Tự báo cáo mình");

        ItemSummary summary = new ItemSummary(itemId, reporterId, OfferType.GIVE, ItemStatus.APPROVED);

        when(itemQueryService.getSummary(itemId)).thenReturn(summary);

        assertThatThrownBy(() -> reportService.createReport(reporterId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.REPORT_CANNOT_REPORT_SELF));
    }

    @Test
    @DisplayName("Tự báo cáo chính mình ném lỗi REPORT_CANNOT_REPORT_SELF")
    void createReport_selfUser_throwsException() {
        Long reporterId = 10L;

        CreateReportRequest request = new CreateReportRequest(
                TargetType.USER, reporterId, null, null, null, ReportReason.OTHER, "Tự báo cáo mình");

        assertThatThrownBy(() -> reportService.createReport(reporterId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.REPORT_CANNOT_REPORT_SELF));
    }

    @Test
    @DisplayName("Báo cáo trùng lặp bài đăng ném lỗi REPORT_ALREADY_REPORTED")
    void createReport_alreadyReportedItem_throwsException() {
        Long reporterId = 10L;
        Long itemId = 100L;
        Long donorId = 20L;

        CreateReportRequest request =
                new CreateReportRequest(TargetType.ITEM, null, itemId, null, null, ReportReason.OTHER, "Báo cáo lần 2");

        ItemSummary summary = new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED);

        when(itemQueryService.getSummary(itemId)).thenReturn(summary);
        when(reportRepository.existsByReporterIdAndTargetTypeAndItemId(reporterId, TargetType.ITEM, itemId))
                .thenReturn(true);

        assertThatThrownBy(() -> reportService.createReport(reporterId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.REPORT_ALREADY_REPORTED));
    }

    @Test
    @DisplayName("Báo cáo bài không tồn tại ném lỗi REPORT_TARGET_NOT_FOUND")
    void createReport_itemNotFound_throwsException() {
        Long reporterId = 10L;
        Long itemId = 999L;

        CreateReportRequest request =
                new CreateReportRequest(TargetType.ITEM, null, itemId, null, null, ReportReason.OTHER, "Bài ảo");

        when(itemQueryService.getSummary(itemId)).thenReturn(null);

        assertThatThrownBy(() -> reportService.createReport(reporterId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.REPORT_TARGET_NOT_FOUND));
    }

    @Test
    @DisplayName("BC-02: Khi số lượng báo cáo bài đăng đạt ngưỡng >= 3 thì tự động ẩn bài")
    void createReport_reachesThreshold_hidesItem() {
        Long reporterId = 10L;
        Long itemId = 100L;
        Long donorId = 20L;

        CreateReportRequest request = new CreateReportRequest(
                TargetType.ITEM, itemId, null, null, null, ReportReason.PROHIBITED_ITEM, "Đồ cấm nguy hiểm");

        ItemSummary summary = new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED);

        when(itemQueryService.getSummary(itemId)).thenReturn(summary);
        when(reportRepository.existsByReporterIdAndTargetTypeAndItemId(reporterId, TargetType.ITEM, itemId))
                .thenReturn(false);
        when(reportRepository.countByTargetTypeAndItemIdAndStatusIn(TargetType.ITEM, itemId, PENDING))
                .thenReturn(3L);

        when(reportRepository.save(any(Report.class))).thenAnswer(invocation -> {
            Report saved = invocation.getArgument(0);
            ReflectionTestUtils.setField(saved, "id", 5L);
            return saved;
        });

        reportService.createReport(reporterId, request);

        verify(itemService).hide(itemId);
    }

    @Test
    @DisplayName("Thiếu targetId/itemId ném lỗi REPORT_TARGET_REQUIRED")
    void createReport_missingTargetId_throwsException() {
        Long reporterId = 10L;
        CreateReportRequest request =
                new CreateReportRequest(TargetType.ITEM, null, null, null, null, ReportReason.OTHER, "Không có id");

        assertThatThrownBy(() -> reportService.createReport(reporterId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.REPORT_TARGET_REQUIRED));
    }

    // =========================================================================
    // Các ca kiểm thử cho Admin Conclude Report (Issue #113)
    // =========================================================================

    @Test
    @DisplayName("Admin kết luận UPHOLD với lý do thường: trừ 1 sao chủ bài, ẩn bài bị báo cáo, KHÔNG ẩn toàn bộ bài")
    void conclude_uphold_itemTarget_normalReason_success() {
        Long adminId = 1L;
        Long reportId = 11L;
        Long itemId = 201L;
        Long donorId = 301L;

        Report report = new Report(
                100L,
                TargetType.ITEM,
                itemId,
                null,
                null,
                ReportReason.NOT_AS_DESCRIBED,
                "Đồ cũ nát",
                ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "id", reportId);

        when(reportRepository.findByIdForUpdate(reportId)).thenReturn(Optional.of(report));
        when(itemQueryService.getSummary(itemId))
                .thenReturn(new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        ConcludeReportRequest request =
                new ConcludeReportRequest(ReportDecision.UPHOLD, "Xác minh hàng không đúng mô tả");
        ReportConclusionResponse response = reportService.conclude(adminId, reportId, request);

        assertThat(response.status()).isEqualTo(ReportStatus.RESOLVED);
        assertThat(response.starsDeducted()).isEqualTo((short) 1);
        assertThat(response.resolvedBy()).isEqualTo(adminId);

        // Trừ 1 sao chủ bài
        verify(reputationService).deductStar(eq(donorId), eq(1), eq("Xác minh hàng không đúng mô tả"));
        // Ẩn bài đăng bị khiếu nại
        verify(itemService).hide(itemId);
        // Không phải lý do nghiêm trọng nên không gọi hideAllOfUser
        verify(itemService, never()).hideAllOfUser(anyLong());
        // Ghi activity log
        verify(activityLogService)
                .log(
                        eq("REPORT_UPHELD"),
                        eq(adminId),
                        eq("REPORT"),
                        eq(reportId),
                        anyMap(),
                        eq("Xác minh hàng không đúng mô tả"));
    }

    // ---------- D-07: báo cáo bài (BC-03 yêu cầu giải trình, BC-04 bác bỏ mở lại bài, BC-05 chấp thuận đóng báo cáo
    // khác)

    private static final long ITEM_ID = 200L;
    private static final long DONOR_ID = 20L;

    private Report itemReport(long reportId, long reporterId) {
        Report report = new Report(
                reporterId,
                TargetType.ITEM,
                ITEM_ID,
                DONOR_ID,
                null,
                ReportReason.OTHER,
                "Ảnh mạng",
                ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "id", reportId);
        return report;
    }

    private void givenHiddenItem() {
        when(itemQueryService.getSummary(ITEM_ID))
                .thenReturn(new ItemSummary(ITEM_ID, DONOR_ID, OfferType.GIVE, ItemStatus.APPROVED, false));
    }

    // Báo cáo được kết luận: lưu xong trả lại chính nó, các báo cáo khác của bài theo danh sách cho trước
    private Report givenConcludable(long reportId, List<Report> otherPending) {
        Report report = itemReport(reportId, 1L);
        when(reportRepository.findByIdForUpdate(reportId)).thenReturn(Optional.of(report));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));
        when(reportRepository.findByTargetTypeAndItemIdAndStatusInAndIdNot(TargetType.ITEM, ITEM_ID, PENDING, reportId))
                .thenReturn(otherPending);
        return report;
    }

    @Test
    @DisplayName("BC-03: yêu cầu giải trình chuyển báo cáo bài sang Chờ giải trình, hạn 48 giờ, báo chủ bài kèm hạn")
    void requestResponse_openItemReport_awaitsResponseAndNotifiesDonor() {
        Report report = itemReport(31L, 1L);
        when(reportRepository.findByIdForUpdate(31L)).thenReturn(Optional.of(report));
        givenHiddenItem();

        reportService.requestResponse(99L, 31L);

        assertThat(report.getStatus()).isEqualTo(ReportStatus.AWAITING_RESPONSE);
        assertThat(report.getResponseDueAt()).isEqualTo(BASE_TIME.plus(Duration.ofHours(48)));
        verify(reportRepository).save(report);
        // 10:00 UTC 18/10 + 48 giờ = 17:00 ngày 20/10 giờ Việt Nam
        verify(notificationService)
                .notify(
                        eq(DONOR_ID),
                        eq("REPORT_RESPONSE_REQUESTED"),
                        eq("Bài đăng cần giải trình"),
                        org.mockito.ArgumentMatchers.argThat(body -> body.contains("“Nồi cơm điện”")
                                && body.contains("Bạn có 48 giờ, đến 17:00 20/10, để giải trình.")),
                        eq("/me/reports/31"));
        verify(activityLogService)
                .log(eq("REPORT_RESPONSE_REQUESTED"), eq(99L), eq("REPORT"), eq(31L), anyMap(), anyString());
    }

    @Test
    @DisplayName(
            "BC-03: bài nhiều báo cáo thì mọi báo cáo OPEN chưa giải trình chuyển cùng lúc, chung một hạn, báo một lần")
    void requestResponse_itemWithSeveralReports_movesAllOpenReportsWithSharedDeadline() {
        Report report = itemReport(44L, 1L);
        Report otherOpen = itemReport(45L, 2L);
        Report alreadyResponded = itemReport(46L, 3L);
        alreadyResponded.respond("Giải trình cũ", null, BASE_TIME.minusSeconds(60));
        when(reportRepository.findByIdForUpdate(44L)).thenReturn(Optional.of(report));
        when(reportRepository.findByTargetTypeAndItemIdAndStatusInAndIdNot(TargetType.ITEM, ITEM_ID, PENDING, 44L))
                .thenReturn(List.of(otherOpen, alreadyResponded));
        givenHiddenItem();

        reportService.requestResponse(99L, 44L);

        Instant dueAt = BASE_TIME.plus(Duration.ofHours(48));
        assertThat(report.getStatus()).isEqualTo(ReportStatus.AWAITING_RESPONSE);
        assertThat(otherOpen.getStatus()).isEqualTo(ReportStatus.AWAITING_RESPONSE);
        assertThat(otherOpen.getResponseDueAt()).isEqualTo(dueAt);
        // Báo cáo đã có giải trình thì giữ nguyên, không bắt giải trình lại
        assertThat(alreadyResponded.getStatus()).isEqualTo(ReportStatus.OPEN);
        verify(notificationService, org.mockito.Mockito.times(1))
                .notify(
                        eq(DONOR_ID),
                        eq("REPORT_RESPONSE_REQUESTED"),
                        anyString(),
                        org.mockito.ArgumentMatchers.argThat(
                                body -> body.contains("Bạn chỉ cần giải trình một lần cho cả bài.")),
                        anyString());
        verify(activityLogService)
                .log(
                        eq("REPORT_RESPONSE_REQUESTED"),
                        eq(99L),
                        eq("REPORT"),
                        eq(44L),
                        org.mockito.ArgumentMatchers.<java.util.Map<String, Object>>argThat(
                                data -> List.of(44L, 45L).equals(data.get("reportIds"))),
                        anyString());
    }

    @Test
    @DisplayName("BC-03: bài đang chờ giải trình còn hạn thì báo cáo mới vào chung hạn cũ, không kéo dài")
    void requestResponse_whenItemAlreadyAwaiting_reusesExistingDeadline() {
        Report report = itemReport(47L, 1L);
        Report awaiting = itemReport(48L, 2L);
        Instant existingDueAt = BASE_TIME.plus(Duration.ofHours(10));
        awaiting.awaitResponse(existingDueAt);
        when(reportRepository.findByIdForUpdate(47L)).thenReturn(Optional.of(report));
        when(reportRepository.findByTargetTypeAndItemIdAndStatusInAndIdNot(TargetType.ITEM, ITEM_ID, PENDING, 47L))
                .thenReturn(List.of(awaiting));
        givenHiddenItem();

        reportService.requestResponse(99L, 47L);

        assertThat(report.getResponseDueAt()).isEqualTo(existingDueAt);
        assertThat(awaiting.getResponseDueAt()).isEqualTo(existingDueAt);
        // 20:00 UTC 18/10 là 03:00 ngày 19/10 giờ Việt Nam
        verify(notificationService)
                .notify(
                        eq(DONOR_ID),
                        eq("REPORT_RESPONSE_REQUESTED"),
                        anyString(),
                        org.mockito.ArgumentMatchers.argThat(
                                body -> body.endsWith("Hạn giải trình vẫn là 03:00 19/10.")),
                        anyString());
    }

    @Test
    @DisplayName(
            "D-07: chủ bài giải trình một lần thì mọi báo cáo cùng bài đang chờ giải trình nhận chung bản giải trình")
    void respond_itemReport_appliesResponseToAllAwaitingReportsOfItem() {
        Report report = itemReport(49L, 1L);
        Report sibling = itemReport(50L, 2L);
        Instant dueAt = BASE_TIME.plus(Duration.ofHours(48));
        report.awaitResponse(dueAt);
        sibling.awaitResponse(dueAt);
        when(reportRepository.findByIdForUpdate(49L)).thenReturn(Optional.of(report));
        when(reportRepository.findByTargetTypeAndItemIdAndStatusInAndIdNot(
                        TargetType.ITEM, ITEM_ID, List.of(ReportStatus.AWAITING_RESPONSE), 49L))
                .thenReturn(List.of(sibling));
        givenHiddenItem();
        when(evidenceService.attach(List.of(15L), DONOR_ID)).thenReturn("[15]");

        reportService.respond(
                DONOR_ID, 49L, new com.shareloop.report.dto.RespondReportRequest(" Ảnh tự chụp ", List.of(15L)));

        for (Report each : List.of(report, sibling)) {
            assertThat(each.getStatus()).isEqualTo(ReportStatus.OPEN);
            assertThat(each.getResponse()).isEqualTo("Ảnh tự chụp");
            assertThat(each.getResponseEvidence()).isEqualTo("[15]");
            assertThat(each.getRespondedAt()).isEqualTo(BASE_TIME);
        }
    }

    @Test
    @DisplayName("BC-03: không yêu cầu được khi báo cáo đã chờ giải trình hoặc là khiếu nại giao dịch")
    void requestResponse_whenNotOpenOrDispute_throwsNotAllowed() {
        Report awaiting = itemReport(32L, 1L);
        awaiting.awaitResponse(BASE_TIME.plusSeconds(60));
        Report dispute = Report.createDispute(
                1L, 7L, ITEM_ID, DONOR_ID, ReportReason.OTHER, "Không đúng", null, BASE_TIME.plusSeconds(60));
        ReflectionTestUtils.setField(dispute, "id", 33L);
        dispute.respond("Đã giải trình", null, BASE_TIME);
        when(reportRepository.findByIdForUpdate(32L)).thenReturn(Optional.of(awaiting));
        when(reportRepository.findByIdForUpdate(33L)).thenReturn(Optional.of(dispute));
        when(itemQueryService.getSummary(ITEM_ID))
                .thenReturn(new ItemSummary(ITEM_ID, DONOR_ID, OfferType.GIVE, ItemStatus.APPROVED));

        assertThatThrownBy(() -> reportService.requestResponse(99L, 32L))
                .hasFieldOrPropertyWithValue("errorCode", ReportErrorCode.REPORT_RESPONSE_REQUEST_NOT_ALLOWED);
        assertThatThrownBy(() -> reportService.requestResponse(99L, 33L))
                .hasFieldOrPropertyWithValue("errorCode", ReportErrorCode.REPORT_RESPONSE_REQUEST_NOT_ALLOWED);
        verify(notificationService, never()).notify(anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("BC-03: báo cáo đã kết luận thì trả REPORT_ALREADY_CONCLUDED")
    void requestResponse_whenConcluded_throwsAlreadyConcluded() {
        Report report = itemReport(34L, 1L);
        report.conclude(ReportDecision.DISMISS, 99L, null);
        when(reportRepository.findByIdForUpdate(34L)).thenReturn(Optional.of(report));

        assertThatThrownBy(() -> reportService.requestResponse(99L, 34L))
                .hasFieldOrPropertyWithValue("errorCode", ReportErrorCode.REPORT_ALREADY_CONCLUDED);
    }

    @Test
    @DisplayName("BC-04: bác bỏ báo cáo cuối cùng của bài đang tạm ẩn thì mở lại bài và báo chủ bài")
    void conclude_dismissLastPendingReport_reopensHiddenItem() {
        givenConcludable(35L, List.of());
        givenHiddenItem();
        when(userService.isLocked(DONOR_ID)).thenReturn(false);
        when(reputationService.canPost(DONOR_ID)).thenReturn(true);

        reportService.conclude(99L, 35L, new ConcludeReportRequest(ReportDecision.DISMISS, null));

        verify(itemService).unhide(ITEM_ID);
        verify(notificationService)
                .notify(eq(DONOR_ID), eq("ITEM_REOPENED"), anyString(), anyString(), eq("/activities"));
    }

    @Test
    @DisplayName("BC-04: còn báo cáo khác đang chờ thì bác bỏ không mở lại bài")
    void conclude_dismissWhileOtherReportsPending_keepsItemHidden() {
        givenConcludable(36L, List.of(itemReport(37L, 2L)));

        reportService.conclude(99L, 36L, new ConcludeReportRequest(ReportDecision.DISMISS, null));

        verify(itemService, never()).unhide(anyLong());
    }

    @Test
    @DisplayName("BC-04: chủ bài bị khoá hoặc cấm thì bác bỏ không mở lại bài")
    void conclude_dismissWhenDonorLocked_keepsItemHidden() {
        givenConcludable(38L, List.of());
        givenHiddenItem();
        when(userService.isLocked(DONOR_ID)).thenReturn(true);

        reportService.conclude(99L, 38L, new ConcludeReportRequest(ReportDecision.DISMISS, null));

        verify(itemService, never()).unhide(anyLong());
    }

    @Test
    @DisplayName("BC-04: chủ bài đã hết sao thì bác bỏ không mở lại bài")
    void conclude_dismissWhenDonorHasNoStars_keepsItemHidden() {
        givenConcludable(39L, List.of());
        givenHiddenItem();
        when(userService.isLocked(DONOR_ID)).thenReturn(false);
        when(reputationService.canPost(DONOR_ID)).thenReturn(false);

        reportService.conclude(99L, 39L, new ConcludeReportRequest(ReportDecision.DISMISS, null));

        verify(itemService, never()).unhide(anyLong());
    }

    @Test
    @DisplayName("BC-04: bài từng có báo cáo được chấp thuận thì bác bỏ báo cáo khác không mở lại bài")
    void conclude_dismissWhenItemHasUpheldReport_keepsItemHidden() {
        givenConcludable(40L, List.of());
        when(reportRepository.existsByTargetTypeAndItemIdAndStatus(TargetType.ITEM, ITEM_ID, ReportStatus.RESOLVED))
                .thenReturn(true);

        reportService.conclude(99L, 40L, new ConcludeReportRequest(ReportDecision.DISMISS, null));

        verify(itemService, never()).unhide(anyLong());
    }

    @Test
    @DisplayName("BC-05: chấp thuận đóng các báo cáo đang chờ khác của bài, chỉ trừ 1 sao")
    void conclude_upholdItemReport_closesOtherPendingReportsWithoutExtraStars() {
        Report otherOpen = itemReport(42L, 2L);
        Report otherAwaiting = itemReport(43L, 3L);
        otherAwaiting.awaitResponse(BASE_TIME.plusSeconds(3600));
        givenConcludable(41L, List.of(otherOpen, otherAwaiting));
        givenHiddenItem();

        ReportConclusionResponse response =
                reportService.conclude(99L, 41L, new ConcludeReportRequest(ReportDecision.UPHOLD, "Ảnh lấy trên mạng"));

        assertThat(response.status()).isEqualTo(ReportStatus.RESOLVED);
        assertThat(response.starsDeducted()).isEqualTo((short) 1);
        for (Report other : List.of(otherOpen, otherAwaiting)) {
            assertThat(other.getStatus()).isEqualTo(ReportStatus.RESOLVED);
            assertThat(other.getStarsDeducted()).isZero();
            assertThat(other.getResolvedBy()).isEqualTo(99L);
            assertThat(other.getResolution()).isEqualTo("Đóng theo kết luận báo cáo #41");
        }
        verify(reputationService, org.mockito.Mockito.times(1)).deductStar(eq(DONOR_ID), eq(1), anyString());
        verify(activityLogService)
                .log(
                        eq("REPORT_UPHELD"),
                        eq(99L),
                        eq("REPORT"),
                        eq(41L),
                        org.mockito.ArgumentMatchers.<java.util.Map<String, Object>>argThat(
                                data -> List.of(42L, 43L).equals(data.get("closedReportIds"))),
                        anyString());
    }

    @Test
    @DisplayName("U5-BE: findDisputeResponseDueAt trả null khi requestId null")
    void findDisputeResponseDueAt_whenNullRequestId_returnsNull() {
        assertThat(reportService.findDisputeResponseDueAt(null)).isNull();
    }

    @Test
    @DisplayName("U5-BE: findDisputeResponseDueAt trả responseDueAt của khiếu nại đang mở")
    void findDisputeResponseDueAt_whenDisputeExists_returnsDueAt() {
        Long reqId = 123L;
        Instant expectedDue = Instant.parse("2026-11-03T10:00:00Z");
        Report report = new Report(
                10L, TargetType.REQUEST, null, null, reqId, ReportReason.NOT_AS_DESCRIBED, "Lý do", ReportStage.BEFORE);
        ReflectionTestUtils.setField(report, "responseDueAt", expectedDue);

        when(reportRepository.findFirstByTargetTypeAndRequestIdAndStatusInOrderByCreatedAtDesc(
                        eq(TargetType.REQUEST), eq(reqId), any()))
                .thenReturn(Optional.of(report));

        Instant actualDue = reportService.findDisputeResponseDueAt(reqId);
        assertThat(actualDue).isEqualTo(expectedDue);
    }

    @Test
    @DisplayName("U5-BE: findDisputeResponseDueAt trả null khi không có khiếu nại đang mở")
    void findDisputeResponseDueAt_whenNoDispute_returnsNull() {
        Long reqId = 123L;
        when(reportRepository.findFirstByTargetTypeAndRequestIdAndStatusInOrderByCreatedAtDesc(
                        eq(TargetType.REQUEST), eq(reqId), any()))
                .thenReturn(Optional.empty());

        assertThat(reportService.findDisputeResponseDueAt(reqId)).isNull();
    }

    @Test
    @DisplayName("U5-BE: findDisputeResponseDueAtMap tra cứu theo lô cho danh sách requestId")
    void findDisputeResponseDueAtMap_batchLookup_success() {
        Long reqId1 = 101L;
        Long reqId2 = 102L;
        Instant due1 = Instant.parse("2026-11-03T12:00:00Z");
        Instant due2 = Instant.parse("2026-11-03T15:00:00Z");

        Report r1 = new Report(
                10L,
                TargetType.REQUEST,
                null,
                null,
                reqId1,
                ReportReason.NOT_AS_DESCRIBED,
                "Lý do 1",
                ReportStage.BEFORE);
        ReflectionTestUtils.setField(r1, "responseDueAt", due1);

        Report r2 = new Report(
                11L,
                TargetType.REQUEST,
                null,
                null,
                reqId2,
                ReportReason.NOT_AS_DESCRIBED,
                "Lý do 2",
                ReportStage.BEFORE);
        ReflectionTestUtils.setField(r2, "responseDueAt", due2);

        when(reportRepository.findByTargetTypeAndRequestIdInAndStatusIn(
                        eq(TargetType.REQUEST), eq(List.of(reqId1, reqId2)), any()))
                .thenReturn(List.of(r1, r2));

        Map<Long, Instant> map = reportService.findDisputeResponseDueAtMap(List.of(reqId1, reqId2));
        assertThat(map).hasSize(2).containsEntry(reqId1, due1).containsEntry(reqId2, due2);
        assertThat(reportService.findDisputeResponseDueAtMap(List.of())).isEmpty();
        assertThat(reportService.findDisputeResponseDueAtMap(null)).isEmpty();
    }

    @Test
    @DisplayName("BC-01: Báo cáo user trong vòng 30 ngày bị ném REPORT_ALREADY_REPORTED")
    void createReport_alreadyReportedUserWithin30Days_throwsException() {
        Long reporterId = 10L;
        Long targetUserId = 20L;

        CreateReportRequest request = new CreateReportRequest(
                TargetType.USER,
                targetUserId,
                null,
                null,
                null,
                ReportReason.HARASSMENT,
                "Báo cáo lần 2 trong 30 ngày");

        when(reportRepository.existsByReporterIdAndTargetTypeAndTargetUserIdAndCreatedAtGreaterThanEqual(
                        eq(reporterId), eq(TargetType.USER), eq(targetUserId), any(Instant.class)))
                .thenReturn(true);

        assertThatThrownBy(() -> reportService.createReport(reporterId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ReportErrorCode.REPORT_ALREADY_REPORTED));
    }

    @Test
    @DisplayName("BC-01: Báo cáo bài thứ 4 của cùng một chủ trong 30 ngày bị chặn REPORT_OWNER_LIMIT_REACHED")
    void createReport_item_ownerLimitReached_throwsException() {
        Long reporterId = 10L;
        Long itemId = 104L;
        Long donorId = 20L;

        CreateReportRequest request = new CreateReportRequest(
                TargetType.ITEM, null, itemId, null, null, ReportReason.OTHER, "Bài thứ 4 của cùng chủ");

        ItemSummary summary = new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED);
        when(itemQueryService.getSummary(itemId)).thenReturn(summary);
        when(reportRepository.existsByReporterIdAndTargetTypeAndItemId(reporterId, TargetType.ITEM, itemId))
                .thenReturn(false);
        when(configService.getInt(ConfigKey.REPORT_MAX_ITEMS_PER_OWNER)).thenReturn(3);
        when(configService.getInt(ConfigKey.REPORT_WINDOW_DAYS)).thenReturn(30);
        when(reportRepository.countByReporterIdAndTargetTypeAndTargetUserIdAndCreatedAtGreaterThanEqual(
                        eq(reporterId), eq(TargetType.ITEM), eq(donorId), any(Instant.class)))
                .thenReturn(3L);

        assertThatThrownBy(() -> reportService.createReport(reporterId, request))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    BusinessException be = (BusinessException) ex;
                    assertThat(be.getErrorCode()).isEqualTo(ReportErrorCode.REPORT_OWNER_LIMIT_REACHED);
                    assertThat(be.getMessage())
                            .isEqualTo("Bạn đã báo cáo 3 bài của người này trong 30 ngày qua. Vui lòng thử lại sau.");
                });
    }

    @Test
    @DisplayName("BC-01: Báo cáo bài thứ 3 của cùng một chủ trong 30 ngày được chấp nhận thành công")
    void createReport_item_ownerLimitNotReached_success() {
        Long reporterId = 10L;
        Long itemId = 103L;
        Long donorId = 20L;

        CreateReportRequest request = new CreateReportRequest(
                TargetType.ITEM, null, itemId, null, null, ReportReason.OTHER, "Bài thứ 3 của cùng chủ");

        ItemSummary summary = new ItemSummary(itemId, donorId, OfferType.GIVE, ItemStatus.APPROVED);
        when(itemQueryService.getSummary(itemId)).thenReturn(summary);
        when(reportRepository.existsByReporterIdAndTargetTypeAndItemId(reporterId, TargetType.ITEM, itemId))
                .thenReturn(false);
        when(configService.getInt(ConfigKey.REPORT_MAX_ITEMS_PER_OWNER)).thenReturn(3);
        when(configService.getInt(ConfigKey.REPORT_WINDOW_DAYS)).thenReturn(30);
        // Mới có 2 bài đã báo cáo trước đó (< 3)
        when(reportRepository.countByReporterIdAndTargetTypeAndTargetUserIdAndCreatedAtGreaterThanEqual(
                        eq(reporterId), eq(TargetType.ITEM), eq(donorId), any(Instant.class)))
                .thenReturn(2L);
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> {
            Report r = inv.getArgument(0);
            ReflectionTestUtils.setField(r, "id", 100L);
            return r;
        });

        ReportResponse response = reportService.createReport(reporterId, request);
        assertThat(response).isNotNull();
        assertThat(response.id()).isEqualTo(100L);
        assertThat(response.targetUserId()).isEqualTo(donorId);
    }

    // ---------- Khiếu nại theo vai của người xem (D-04) ----------

    private Report disputeOf(long reporterId, long respondentId, Instant responseDueAt) {
        Report dispute = Report.createDispute(
                reporterId, 100L, 200L, respondentId, ReportReason.NO_SHOW, "Không đến điểm hẹn", null, responseDueAt);
        ReflectionTestUtils.setField(dispute, "id", 7L);
        when(reportRepository.findByTargetTypeAndRequestIdInOrderByCreatedAtAsc(TargetType.REQUEST, List.of(100L)))
                .thenReturn(List.of(dispute));
        return dispute;
    }

    @Test
    @DisplayName("Bên khiếu nại thấy openedByMe = true và không giải trình được")
    void findDisputesForRequest_whenViewerIsReporter_marksOpenedByMeAndCannotRespond() {
        // given
        disputeOf(10L, 20L, BASE_TIME.plus(Duration.ofHours(48)));

        // when
        List<RequestDisputeSummary> disputes = reportService.findDisputesForRequest(100L, 10L);

        // then
        assertThat(disputes).hasSize(1);
        assertThat(disputes.get(0).id()).isEqualTo(7L);
        assertThat(disputes.get(0).reason()).isEqualTo(ReportReason.NO_SHOW);
        assertThat(disputes.get(0).openedByMe()).isTrue();
        assertThat(disputes.get(0).canRespond()).isFalse();
    }

    @Test
    @DisplayName("Bên bị khiếu nại còn trong hạn và chưa giải trình thì canRespond = true")
    void findDisputesForRequest_whenViewerIsRespondentWithinWindow_canRespond() {
        // given
        disputeOf(10L, 20L, BASE_TIME.plus(Duration.ofHours(48)));

        // when
        RequestDisputeSummary dispute =
                reportService.findDisputesForRequest(100L, 20L).get(0);

        // then
        assertThat(dispute.openedByMe()).isFalse();
        assertThat(dispute.canRespond()).isTrue();
        assertThat(dispute.responseDueAt()).isEqualTo(BASE_TIME.plus(Duration.ofHours(48)));
    }

    @Test
    @DisplayName("Quá hạn giải trình thì bên bị khiếu nại không còn giải trình được")
    void findDisputesForRequest_whenWindowExpired_cannotRespond() {
        // given
        disputeOf(10L, 20L, BASE_TIME.minus(Duration.ofMinutes(1)));

        // when
        RequestDisputeSummary dispute =
                reportService.findDisputesForRequest(100L, 20L).get(0);

        // then
        assertThat(dispute.canRespond()).isFalse();
    }

    @Test
    @DisplayName("Đã giải trình thì canRespond = false và có respondedAt")
    void findDisputesForRequest_whenAlreadyResponded_cannotRespond() {
        // given
        Report dispute = disputeOf(10L, 20L, BASE_TIME.plus(Duration.ofHours(48)));
        dispute.respond("Tôi có đến, đối phương không nghe máy", null, BASE_TIME);

        // when
        RequestDisputeSummary summary =
                reportService.findDisputesForRequest(100L, 20L).get(0);

        // then
        assertThat(summary.canRespond()).isFalse();
        assertThat(summary.respondedAt()).isEqualTo(BASE_TIME);
    }

    @Test
    @DisplayName("Giao dịch chưa có khiếu nại trả danh sách rỗng")
    void findDisputesForRequest_whenNoDispute_returnsEmpty() {
        // given
        when(reportRepository.findByTargetTypeAndRequestIdInOrderByCreatedAtAsc(TargetType.REQUEST, List.of(100L)))
                .thenReturn(List.of());

        // when
        List<RequestDisputeSummary> disputes = reportService.findDisputesForRequest(100L, 10L);

        // then
        assertThat(disputes).isEmpty();
    }

    @Test
    @DisplayName("D2: giải trình không phụ thuộc trạng thái giao dịch (DISPUTED hay COMPLETED đều được)")
    void respondDispute_doesNotCheckRequestStatus() {
        // given: khiếu nại mở từ nút Từ chối giao nhận khi giao dịch còn DISPUTED
        Report dispute = Report.createDispute(
                10L,
                100L,
                200L,
                20L,
                ReportReason.NOT_AS_DESCRIBED,
                "Máy không bật được",
                null,
                BASE_TIME.plus(Duration.ofHours(48)));
        ReflectionTestUtils.setField(dispute, "id", 8L);
        when(reportRepository.findByIdForUpdate(8L)).thenReturn(Optional.of(dispute));
        when(reportRepository.save(any(Report.class))).thenAnswer(inv -> inv.getArgument(0));

        // when
        reportService.respondDispute(20L, 8L, new DisputeResponseRequest("Máy vẫn bật khi tôi giao", null));

        // then
        assertThat(dispute.getRespondedAt()).isEqualTo(BASE_TIME);
        verify(reportService, never()).findRequest(anyLong());
    }
}
