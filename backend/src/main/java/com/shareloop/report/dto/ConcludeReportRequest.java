package com.shareloop.report.dto;

import com.shareloop.request.dto.ItemDisputeOutcome;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

@Schema(description = "Yêu cầu kết luận khiếu nại của Admin")
public record ConcludeReportRequest(
        @NotNull(message = "Kết luận là bắt buộc (UPHOLD hoặc DISMISS).")
        @Schema(
                description = "Kết luận: UPHOLD (có cơ sở, trừ 1 sao) hoặc DISMISS (không có cơ sở)",
                example = "UPHOLD")
        ReportDecision decision,

        @Size(max = 500, message = "Ghi chú không được vượt quá 500 ký tự.")
        @Schema(description = "Ghi chú hoặc lý do kết luận của Admin", example = "Xác minh hàng cấm theo quy định")
        String note,

        @Schema(
                description =
                        "Khi bác báo cáo, kể cả từ chối giao nhận, chỉ trừ 1 sao người báo nếu xác định báo cáo sai có chủ ý. Mặc định không trừ sao. Bỏ qua cờ này khi quá hạn gửi hàng trao đổi.",
                example = "false")
        Boolean deliberateFalseReport,

        @Valid
        @Schema(
                description =
                        "Khi chấp thuận khiếu nại sự cố giao nhận đang DISPUTED thì bắt buộc có đủ mọi món của giao dịch, mỗi món một lựa chọn REOPEN, HIDE hoặc TRANSFERRED")
        List<ItemDisputeOutcome> itemOutcomes,

        @Schema(
                description =
                        "Chỉ dùng khi chấp thuận khiếu nại do bên kia không đồng ý một đề nghị huỷ không tố ai (bận, hết nhu cầu, khác): người bị trừ 1 sao, phải là chủ bài hoặc người nhận. Bỏ trống thì huỷ không phạt ai")
        Long penalizedUserId,

        @Schema(description = "Khi bác khiếu nại sự cố gặp trực tiếp, xác nhận đã có bằng chứng giao nhận hay chưa")
        Boolean handoverVerified) {

    public ConcludeReportRequest(
            ReportDecision decision,
            String note,
            Boolean deliberateFalseReport,
            List<ItemDisputeOutcome> itemOutcomes,
            Long penalizedUserId) {
        this(decision, note, deliberateFalseReport, itemOutcomes, penalizedUserId, null);
    }

    // Dạng 4 tham số (chưa có penalizedUserId) cho code đang gọi.
    public ConcludeReportRequest(
            ReportDecision decision,
            String note,
            Boolean deliberateFalseReport,
            List<ItemDisputeOutcome> itemOutcomes) {
        this(decision, note, deliberateFalseReport, itemOutcomes, null);
    }

    // Dạng 3 tham số (chưa có itemOutcomes) cho code đang gọi.
    public ConcludeReportRequest(ReportDecision decision, String note, Boolean deliberateFalseReport) {
        this(decision, note, deliberateFalseReport, null, null);
    }

    // Dạng 2 tham số (chưa có deliberateFalseReport) cho code đang gọi; mặc định không phạt.
    public ConcludeReportRequest(ReportDecision decision, String note) {
        this(decision, note, false, null, null);
    }
}
