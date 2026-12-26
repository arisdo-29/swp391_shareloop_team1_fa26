package com.shareloop.request.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.shareloop.item.dto.ItemSummary;
import com.shareloop.item.service.ItemQueryService;
import com.shareloop.item.service.ItemService;
import com.shareloop.notification.service.NotificationService;
import com.shareloop.report.service.ReportService;
import com.shareloop.reputation.service.ReputationService;
import com.shareloop.request.entity.Request;
import com.shareloop.request.entity.RequestStatus;
import com.shareloop.request.repository.RequestRepository;
import com.shareloop.setting.ConfigKey;
import com.shareloop.setting.service.ConfigService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(MockitoExtension.class)
class RequestJobServiceTest {

    @Mock
    private RequestRepository requestRepository;

    @Mock
    private ItemService itemService;

    @Mock
    private NotificationService notificationService;

    @Mock
    private ConfigService configService;

    @Mock
    private ReputationService reputationService;

    @Mock
    private ItemQueryService itemQueryService;

    @Mock
    private TransactionTemplate transactionTemplate;

    @Mock
    private ReportService reportService;

    private RequestJobService requestJobService;

    private final Instant now = Instant.parse("2026-10-16T12:00:00Z");

    @BeforeEach
    void setUp() {
        // Execute callback directly inside transactionTemplate.execute
        lenient().when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(null);
        });

        requestJobService = new RequestJobService(
                requestRepository,
                itemService,
                notificationService,
                configService,
                reputationService,
                itemQueryService,
                null,
                transactionTemplate,
                reportService);
    }

    @Nested
    @DisplayName("expirePendingRequests (YC-05, TD-02)")
    class ExpirePendingRequestsTests {

        @Test
        @DisplayName("Quá hạn 3 ngày PENDING thì tự huỷ sang CANCELLED và gửi notification")
        void expirePendingRequests_whenOverdue_cancelsAndNotifies() {
            when(configService.getInt(ConfigKey.REQUEST_PENDING_DAYS)).thenReturn(3);
            Instant cutoff = now.minus(3, ChronoUnit.DAYS);

            Request request = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(request, "id", 101L);
            ReflectionTestUtils.setField(request, "createdAt", cutoff.minus(1, ChronoUnit.HOURS));

            when(requestRepository.findByStatusAndCreatedAtBefore(
                            eq(RequestStatus.PENDING), eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(request), List.of());
            when(requestRepository.findById(101L)).thenReturn(Optional.of(request));

            int cancelledCount = requestJobService.expirePendingRequests(now);

            assertThat(cancelledCount).isEqualTo(1);
            assertThat(request.getStatus()).isEqualTo(RequestStatus.CANCELLED);
            assertThat(request.getCancelReason()).contains("Hết hạn");
            verify(requestRepository).save(request);
            verify(notificationService).notify(eq(10L), eq("REQUEST_EXPIRED"), anyString(), anyString(), contains("1"));
        }

        @Test
        @DisplayName("Quét theo từng lô 100 bản ghi cho đến khi hết (Mục Q)")
        void expirePendingRequests_whenMultipleBatches_processesAllUntilEmpty() {
            when(configService.getInt(ConfigKey.REQUEST_PENDING_DAYS)).thenReturn(3);
            Instant cutoff = now.minus(3, ChronoUnit.DAYS);

            Request r1 = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(r1, "id", 101L);
            ReflectionTestUtils.setField(r1, "createdAt", cutoff.minus(1, ChronoUnit.HOURS));

            Request r2 = new Request(2L, 20L, null, "GIVE");
            ReflectionTestUtils.setField(r2, "id", 102L);
            ReflectionTestUtils.setField(r2, "createdAt", cutoff.minus(1, ChronoUnit.HOURS));

            when(requestRepository.findByStatusAndCreatedAtBefore(
                            eq(RequestStatus.PENDING), eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(r1), List.of(r2), List.of());
            when(requestRepository.findById(101L)).thenReturn(Optional.of(r1));
            when(requestRepository.findById(102L)).thenReturn(Optional.of(r2));

            int cancelledCount = requestJobService.expirePendingRequests(now);

            assertThat(cancelledCount).isEqualTo(2);
            assertThat(r1.getStatus()).isEqualTo(RequestStatus.CANCELLED);
            assertThat(r2.getStatus()).isEqualTo(RequestStatus.CANCELLED);
        }

        @Test
        @DisplayName("Request chưa quá hạn hoặc không còn PENDING thì không huỷ")
        void expirePendingRequests_whenNotOverdueOrNotPending_doesNotCancel() {
            when(configService.getInt(ConfigKey.REQUEST_PENDING_DAYS)).thenReturn(3);
            Instant cutoff = now.minus(3, ChronoUnit.DAYS);

            Request request = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(request, "id", 101L);
            // Vừa tạo sau cutoff
            ReflectionTestUtils.setField(request, "createdAt", cutoff.plus(1, ChronoUnit.HOURS));

            when(requestRepository.findByStatusAndCreatedAtBefore(
                            eq(RequestStatus.PENDING), eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(request), List.of());
            when(requestRepository.findById(101L)).thenReturn(Optional.of(request));

            int cancelledCount = requestJobService.expirePendingRequests(now);

            assertThat(cancelledCount).isEqualTo(0);
            assertThat(request.getStatus()).isEqualTo(RequestStatus.PENDING);
            verify(requestRepository, never()).save(request);
            verify(notificationService, never()).notify(anyLong(), anyString(), anyString(), anyString(), anyString());
        }
    }

    @Nested
    @DisplayName("expireSilentReservedRequests (GN-05, TD-02, CH-01)")
    class ExpireSilentReservedRequestsTests {

        @Test
        @DisplayName("Quá hạn 10 ngày RESERVED thì huỷ Request, nhả bài về APPROVED và bắn notification")
        void expireSilentReservedRequests_whenReservedOverdue_cancelsReleasesAndNotifies() {
            when(configService.getInt(ConfigKey.CHAT_OPEN_DAYS)).thenReturn(10);
            Instant cutoff = now.minus(10, ChronoUnit.DAYS);

            Request request = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(request, "id", 201L);
            request.select(cutoff.minus(1, ChronoUnit.HOURS)); // status -> RESERVED, reservedAt set

            when(requestRepository.findSilentReservedRequests(eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(request), List.of());
            when(requestRepository.findByIdForUpdate(201L)).thenReturn(Optional.of(request));
            when(itemQueryService.getSummary(1L)).thenReturn(new ItemSummary(1L, 20L, null, null));

            int cancelledCount = requestJobService.expireSilentReservedRequests(now);

            assertThat(cancelledCount).isEqualTo(1);
            assertThat(request.getStatus()).isEqualTo(RequestStatus.CANCELLED);
            assertThat(request.getCancelReason()).contains("10 ngày");
            verify(requestRepository).save(request);
            verify(itemService).releaseAfterCancel(eq(1L), any());
            // Thông báo cho cả donor (20L) và receiver (10L)
            verify(notificationService).notify(eq(20L), eq("REQUEST_CANCELLED"), anyString(), anyString(), anyString());
            verify(notificationService).notify(eq(10L), eq("REQUEST_CANCELLED"), anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("Quét theo từng lô 100 bản ghi cho đến khi hết (Mục Q)")
        void expireSilentReservedRequests_whenMultipleBatches_processesAllUntilEmpty() {
            when(configService.getInt(ConfigKey.CHAT_OPEN_DAYS)).thenReturn(10);
            Instant cutoff = now.minus(10, ChronoUnit.DAYS);

            Request r1 = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(r1, "id", 201L);
            r1.select(cutoff.minus(1, ChronoUnit.HOURS));

            Request r2 = new Request(2L, 20L, null, "GIVE");
            ReflectionTestUtils.setField(r2, "id", 202L);
            r2.select(cutoff.minus(2, ChronoUnit.HOURS));

            when(requestRepository.findSilentReservedRequests(eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(r1), List.of(r2), List.of());
            when(requestRepository.findByIdForUpdate(201L)).thenReturn(Optional.of(r1));
            when(requestRepository.findByIdForUpdate(202L)).thenReturn(Optional.of(r2));
            when(itemQueryService.getSummary(anyLong())).thenReturn(new ItemSummary(1L, 99L, null, null));

            int cancelledCount = requestJobService.expireSilentReservedRequests(now);

            assertThat(cancelledCount).isEqualTo(2);
            assertThat(r1.getStatus()).isEqualTo(RequestStatus.CANCELLED);
            assertThat(r2.getStatus()).isEqualTo(RequestStatus.CANCELLED);
        }

        @Test
        @DisplayName("Quá hạn 10 ngày ở AWAITING_LOGISTICS thì cũng huỷ và nhả bài")
        void expireSilentReservedRequests_whenAwaitingLogisticsOverdue_cancelsAndReleases() {
            when(configService.getInt(ConfigKey.CHAT_OPEN_DAYS)).thenReturn(10);
            Instant cutoff = now.minus(10, ChronoUnit.DAYS);

            Request request = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(request, "id", 202L);
            request.select(cutoff.minus(2, ChronoUnit.HOURS));
            request.proposeSchedule("DIRECT", "FPT Gate", now.plus(1, ChronoUnit.DAYS), true, true, cutoff);

            when(requestRepository.findSilentReservedRequests(eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(request), List.of());
            when(requestRepository.findByIdForUpdate(202L)).thenReturn(Optional.of(request));
            when(itemQueryService.getSummary(1L)).thenReturn(new ItemSummary(1L, 20L, null, null));

            int cancelledCount = requestJobService.expireSilentReservedRequests(now);

            assertThat(cancelledCount).isEqualTo(1);
            assertThat(request.getStatus()).isEqualTo(RequestStatus.CANCELLED);
            verify(itemService).releaseAfterCancel(eq(1L), any());
        }

        @Test
        @DisplayName("Giao dịch SWAP quá hạn thì nhả cả bài chính lẫn món mang đổi")
        void expireSilentReservedRequests_whenSwapOverdue_releasesBothItems() {
            // given
            when(configService.getInt(ConfigKey.CHAT_OPEN_DAYS)).thenReturn(10);
            Instant cutoff = now.minus(10, ChronoUnit.DAYS);
            Request request = new Request(1L, 10L, 50L, "SWAP");
            ReflectionTestUtils.setField(request, "id", 203L);
            request.select(cutoff.minus(1, ChronoUnit.HOURS));
            when(requestRepository.findSilentReservedRequests(eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(request), List.of());
            when(requestRepository.findByIdForUpdate(203L)).thenReturn(Optional.of(request));
            when(itemQueryService.getSummary(1L)).thenReturn(new ItemSummary(1L, 20L, null, null));

            // when
            int cancelledCount = requestJobService.expireSilentReservedRequests(now);

            // then
            assertThat(cancelledCount).isEqualTo(1);
            verify(itemService).releaseAfterCancel(eq(1L), any());
            verify(itemService).releaseIfReservedAfterCancel(eq(50L), any());
        }
    }

    @Nested
    @DisplayName("autoConfirmHandoverRequests (GN-09)")
    class AutoConfirmHandoverRequestsTests {

        @Test
        @DisplayName(
                "Donor đã xác nhận, receiver im lặng quá 3 ngày -> tự động COMPLETED, markTraded, reputation và notification")
        void autoConfirmHandoverRequests_whenDonorConfirmedAndReceiverSilent_autoCompletes() {
            when(configService.getInt(ConfigKey.AUTO_CONFIRM_DAYS)).thenReturn(3);
            Instant cutoff = now.minus(3, ChronoUnit.DAYS);

            Request request = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(request, "id", 301L);
            request.select(now.minus(5, ChronoUnit.DAYS));
            request.proposeSchedule(
                    "DIRECT", "Gate", now.plus(1, ChronoUnit.DAYS), true, true, now.minus(4, ChronoUnit.DAYS));
            request.confirmLogistics(false, true, now.minus(4, ChronoUnit.DAYS)); // status -> LOGISTICS_CONFIRMED
            request.confirmHandover(true, cutoff.minus(2, ChronoUnit.HOURS)); // donor confirms -> AWAITING_HANDOVER

            when(requestRepository.findOverdueHandoverRequests(eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(request), List.of());
            when(requestRepository.findByIdForUpdate(301L)).thenReturn(Optional.of(request));
            when(itemQueryService.getSummary(1L)).thenReturn(new ItemSummary(1L, 20L, null, null));

            int completedCount = requestJobService.autoConfirmHandoverRequests(now);

            assertThat(completedCount).isEqualTo(1);
            assertThat(request.getStatus()).isEqualTo(RequestStatus.COMPLETED);
            assertThat(request.isAutoConfirmed()).isTrue();
            assertThat(request.getCompletedAt()).isEqualTo(now);

            verify(requestRepository).save(request);
            verify(itemService).markTraded(1L);
            verify(reputationService).onCompleted(301L);
            verify(notificationService)
                    .notify(eq(20L), eq("TRANSACTION_COMPLETED"), anyString(), anyString(), anyString());
            verify(notificationService)
                    .notify(eq(10L), eq("TRANSACTION_COMPLETED"), anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("Hoàn tất tự động gửi hai câu khác nhau cho bên đã bấm và bên im lặng (GN-13)")
        void autoConfirmHandoverRequests_whenAutoCompleted_sendsDifferentSentencesToConfirmedAndSilentParty() {
            when(configService.getInt(ConfigKey.AUTO_CONFIRM_DAYS)).thenReturn(3);
            when(configService.getInt(ConfigKey.COMPLAINT_WINDOW_HOURS)).thenReturn(24);
            Instant cutoff = now.minus(3, ChronoUnit.DAYS);

            Request request = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(request, "id", 305L);
            request.select(now.minus(5, ChronoUnit.DAYS));
            request.proposeSchedule(
                    "DIRECT", "Gate", now.plus(1, ChronoUnit.DAYS), true, true, now.minus(4, ChronoUnit.DAYS));
            request.confirmLogistics(false, true, now.minus(4, ChronoUnit.DAYS));
            request.confirmHandover(true, cutoff.minus(2, ChronoUnit.HOURS)); // chủ bài đã bấm, người nhận im lặng

            when(requestRepository.findOverdueHandoverRequests(eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(request), List.of());
            when(requestRepository.findByIdForUpdate(305L)).thenReturn(Optional.of(request));
            when(itemQueryService.getSummary(1L)).thenReturn(new ItemSummary(1L, 20L, null, null));

            requestJobService.autoConfirmHandoverRequests(now);

            org.mockito.ArgumentCaptor<String> silent = org.mockito.ArgumentCaptor.forClass(String.class);
            org.mockito.ArgumentCaptor<String> confirmed = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(notificationService)
                    .notify(eq(10L), eq("TRANSACTION_COMPLETED"), anyString(), silent.capture(), anyString());
            verify(notificationService)
                    .notify(eq(20L), eq("TRANSACTION_COMPLETED"), anyString(), confirmed.capture(), anyString());
            assertThat(silent.getValue())
                    .startsWith(
                            "Giao dịch đã tự hoàn tất vì bạn không phản hồi trong 3 ngày. Bạn có thể khiếu nại tới");
            assertThat(confirmed.getValue())
                    .startsWith("Giao dịch đã hoàn tất vì")
                    .contains("không phản hồi trong 3 ngày");
            assertThat(confirmed.getValue()).doesNotContain("vì bạn không phản hồi");
        }

        @Test
        @DisplayName("Quét theo từng lô 100 bản ghi cho đến khi hết (Mục Q)")
        void autoConfirmHandoverRequests_whenMultipleBatches_processesAllUntilEmpty() {
            when(configService.getInt(ConfigKey.AUTO_CONFIRM_DAYS)).thenReturn(3);
            Instant cutoff = now.minus(3, ChronoUnit.DAYS);

            Request r1 = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(r1, "id", 301L);
            r1.select(now.minus(5, ChronoUnit.DAYS));
            r1.proposeSchedule(
                    "DIRECT", "Gate", now.plus(1, ChronoUnit.DAYS), true, true, now.minus(4, ChronoUnit.DAYS));
            r1.confirmLogistics(false, true, now.minus(4, ChronoUnit.DAYS));
            r1.confirmHandover(true, cutoff.minus(2, ChronoUnit.HOURS));

            Request r2 = new Request(2L, 20L, null, "GIVE");
            ReflectionTestUtils.setField(r2, "id", 302L);
            r2.select(now.minus(5, ChronoUnit.DAYS));
            r2.proposeSchedule(
                    "DIRECT", "Gate", now.plus(1, ChronoUnit.DAYS), true, true, now.minus(4, ChronoUnit.DAYS));
            r2.confirmLogistics(false, true, now.minus(4, ChronoUnit.DAYS));
            r2.confirmHandover(true, cutoff.minus(3, ChronoUnit.HOURS));

            when(requestRepository.findOverdueHandoverRequests(eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(r1), List.of(r2), List.of());
            when(requestRepository.findByIdForUpdate(301L)).thenReturn(Optional.of(r1));
            when(requestRepository.findByIdForUpdate(302L)).thenReturn(Optional.of(r2));
            when(itemQueryService.getSummary(anyLong())).thenReturn(new ItemSummary(1L, 99L, null, null));

            int completedCount = requestJobService.autoConfirmHandoverRequests(now);

            assertThat(completedCount).isEqualTo(2);
            assertThat(r1.getStatus()).isEqualTo(RequestStatus.COMPLETED);
            assertThat(r2.getStatus()).isEqualTo(RequestStatus.COMPLETED);
        }

        @Test
        void autoConfirmHandoverRequests_whenRequestHasReport_doesNotComplete() {
            // given: bên cho đã xác nhận giao đồ nhưng có report khiếu nại chưa xử lý, bên nhận im lặng quá 3 ngày
            when(configService.getInt(ConfigKey.AUTO_CONFIRM_DAYS)).thenReturn(3);
            Instant cutoff = now.minus(3, ChronoUnit.DAYS);

            Request request = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(request, "id", 303L);
            request.select(now.minus(5, ChronoUnit.DAYS));
            request.proposeSchedule(
                    "DIRECT", "Gate", now.plus(1, ChronoUnit.DAYS), true, true, now.minus(4, ChronoUnit.DAYS));
            request.confirmLogistics(false, true, now.minus(4, ChronoUnit.DAYS));
            request.confirmHandover(true, cutoff.minus(1, ChronoUnit.HOURS));

            when(requestRepository.findOverdueHandoverRequests(eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(request), List.of());
            when(requestRepository.findByIdForUpdate(303L)).thenReturn(Optional.of(request));
            when(reportService.hasReportForRequest(303L)).thenReturn(true);

            // when
            int completedCount = requestJobService.autoConfirmHandoverRequests(now);

            // then
            assertThat(completedCount).isZero();
            assertThat(request.getStatus()).isEqualTo(RequestStatus.AWAITING_HANDOVER);
            verify(requestRepository, never()).save(request);
            verify(itemService, never()).markTraded(anyLong());
            verify(reputationService, never()).onCompleted(anyLong());
        }

        @Test
        @DisplayName("Giao dịch DISPUTED có một bên đã xác nhận quá 3 ngày vẫn không bị tự hoàn tất")
        void autoConfirmHandoverRequests_whenRequestDisputed_doesNotComplete() {
            // given
            when(configService.getInt(ConfigKey.AUTO_CONFIRM_DAYS)).thenReturn(3);
            Instant cutoff = now.minus(3, ChronoUnit.DAYS);
            Request request = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(request, "id", 304L);
            ReflectionTestUtils.setField(request, "status", RequestStatus.DISPUTED);
            ReflectionTestUtils.setField(request, "donorHandoverAt", cutoff.minus(1, ChronoUnit.HOURS));
            when(requestRepository.findOverdueHandoverRequests(eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(request), List.of());
            when(requestRepository.findByIdForUpdate(304L)).thenReturn(Optional.of(request));

            // when
            int completedCount = requestJobService.autoConfirmHandoverRequests(now);

            // then
            assertThat(completedCount).isZero();
            assertThat(request.getStatus()).isEqualTo(RequestStatus.DISPUTED);
            verify(requestRepository, never()).save(request);
            verify(itemService, never()).markTraded(anyLong());
        }

        @Test
        @DisplayName(
                "Receiver đã xác nhận, donor im lặng quá 3 ngày trong giao dịch SWAP -> tự động COMPLETED cả 2 bài")
        void autoConfirmHandoverRequests_whenReceiverConfirmedInSwap_autoCompletesBothItems() {
            when(configService.getInt(ConfigKey.AUTO_CONFIRM_DAYS)).thenReturn(3);
            Instant cutoff = now.minus(3, ChronoUnit.DAYS);

            Request request = new Request(1L, 10L, 2L, "SWAP");
            ReflectionTestUtils.setField(request, "id", 302L);
            request.select(now.minus(5, ChronoUnit.DAYS));
            request.proposeSchedule(
                    "DIRECT", "Gate", now.plus(1, ChronoUnit.DAYS), true, true, now.minus(4, ChronoUnit.DAYS));
            request.confirmLogistics(false, true, now.minus(4, ChronoUnit.DAYS));
            request.confirmHandover(false, cutoff.minus(1, ChronoUnit.HOURS)); // receiver confirms -> AWAITING_HANDOVER

            when(requestRepository.findOverdueHandoverRequests(eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(request), List.of());
            when(requestRepository.findByIdForUpdate(302L)).thenReturn(Optional.of(request));
            when(itemQueryService.getSummary(1L)).thenReturn(new ItemSummary(1L, 20L, null, null));

            int completedCount = requestJobService.autoConfirmHandoverRequests(now);

            assertThat(completedCount).isEqualTo(1);
            assertThat(request.getStatus()).isEqualTo(RequestStatus.COMPLETED);
            assertThat(request.isAutoConfirmed()).isTrue();

            verify(itemService).markTraded(1L);
            verify(itemService).markTraded(2L); // Món đổi offeredItemId
            verify(reputationService).onCompleted(302L);
        }

        @Test
        @DisplayName("Chưa đủ 3 ngày kể từ lúc một bên xác nhận -> không auto confirm")
        void autoConfirmHandoverRequests_whenNotOverdue_doesNotComplete() {
            when(configService.getInt(ConfigKey.AUTO_CONFIRM_DAYS)).thenReturn(3);
            Instant cutoff = now.minus(3, ChronoUnit.DAYS);

            Request request = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(request, "id", 303L);
            request.select(now.minus(4, ChronoUnit.DAYS));
            request.proposeSchedule(
                    "DIRECT", "Gate", now.plus(1, ChronoUnit.DAYS), true, true, now.minus(3, ChronoUnit.DAYS));
            request.confirmLogistics(false, true, now.minus(3, ChronoUnit.DAYS));
            // Confirm mới 1 ngày trước (sau cutoff)
            request.confirmHandover(true, cutoff.plus(1, ChronoUnit.DAYS));

            when(requestRepository.findOverdueHandoverRequests(eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(request), List.of());
            when(requestRepository.findByIdForUpdate(303L)).thenReturn(Optional.of(request));

            int completedCount = requestJobService.autoConfirmHandoverRequests(now);

            assertThat(completedCount).isEqualTo(0);
            assertThat(request.getStatus()).isEqualTo(RequestStatus.AWAITING_HANDOVER);
            verify(itemService, never()).markTraded(anyLong());
        }

        @Test
        @DisplayName(
                "Giao hàng: việc tự hoàn tất của Gặp trực tiếp không đụng tới giao dịch Giao hàng (luật mới tính theo từng chiều)")
        void autoConfirmHandoverRequests_whenShippingRequestReturned_doesNotComplete() {
            // given: luật mới thay luật cũ ở GN-12, Giao hàng tự hoàn tất theo từng chiều ở RequestDeadlineJobService
            when(configService.getInt(ConfigKey.AUTO_CONFIRM_DAYS)).thenReturn(3);
            Instant inPersonCutoff = now.minus(3, ChronoUnit.DAYS);

            Request request = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(request, "id", 304L);
            request.select(now.minus(6, ChronoUnit.DAYS));
            request.proposeSchedule(
                    "SHIPPING",
                    null,
                    now.plus(1, ChronoUnit.DAYS),
                    false,
                    true,
                    now.minus(5, ChronoUnit.DAYS),
                    "12 Lê Lợi");
            request.confirmLogistics(true, true, now.minus(5, ChronoUnit.DAYS));
            // Người nhận bấm đã nhận được hàng 4 ngày trước: dù có lọt vào danh sách cũ, việc cũ cũng không hoàn tất
            request.markShipped(true, now.minus(5, ChronoUnit.DAYS));
            request.markReceived(false, now.minus(4, ChronoUnit.DAYS));
            ReflectionTestUtils.setField(request, "status", RequestStatus.AWAITING_HANDOVER);
            ReflectionTestUtils.setField(request, "completedAt", null);

            when(requestRepository.findOverdueHandoverRequests(eq(inPersonCutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(request), List.of());
            when(requestRepository.findByIdForUpdate(304L)).thenReturn(Optional.of(request));

            // when
            int completedCount = requestJobService.autoConfirmHandoverRequests(now);

            // then
            assertThat(completedCount).isEqualTo(0);
            assertThat(request.getStatus()).isEqualTo(RequestStatus.AWAITING_HANDOVER);
            verify(itemService, never()).markTraded(anyLong());
        }
    }

    @Nested
    @DisplayName("Transaction Isolation & Error Handling")
    class ErrorHandlingTests {

        @Test
        @DisplayName("Một request bị lỗi RuntimeException thì bắt lỗi và bỏ qua, không chặn request tiếp theo")
        void expirePendingRequests_whenOneFails_processesOthers() {
            when(configService.getInt(ConfigKey.REQUEST_PENDING_DAYS)).thenReturn(3);
            Instant cutoff = now.minus(3, ChronoUnit.DAYS);

            Request r1 = new Request(1L, 10L, null, "GIVE");
            ReflectionTestUtils.setField(r1, "id", 401L);
            ReflectionTestUtils.setField(r1, "createdAt", cutoff.minus(1, ChronoUnit.HOURS));

            Request r2 = new Request(2L, 20L, null, "GIVE");
            ReflectionTestUtils.setField(r2, "id", 402L);
            ReflectionTestUtils.setField(r2, "createdAt", cutoff.minus(1, ChronoUnit.HOURS));

            when(requestRepository.findByStatusAndCreatedAtBefore(
                            eq(RequestStatus.PENDING), eq(cutoff), anyLong(), any(Pageable.class)))
                    .thenReturn(List.of(r1, r2), List.of());

            when(requestRepository.findById(401L)).thenThrow(new RuntimeException("Database timeout"));
            when(requestRepository.findById(402L)).thenReturn(Optional.of(r2));

            int count = requestJobService.expirePendingRequests(now);

            assertThat(count).isEqualTo(1);
            assertThat(r2.getStatus()).isEqualTo(RequestStatus.CANCELLED);
        }
    }
}
