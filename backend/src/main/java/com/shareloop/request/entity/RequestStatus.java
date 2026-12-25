package com.shareloop.request.entity;

/**
 * Trạng thái của một Request giao dịch (SRS mục 3.9; Spike S8).
 * Quản lý vòng đời yêu cầu xin/đổi đồ và kiểm tra chuyển trạng thái hợp lệ.
 */
public enum RequestStatus {
    PENDING,
    RESERVED,
    AWAITING_LOGISTICS,
    LOGISTICS_CONFIRMED,
    AWAITING_HANDOVER,
    COMPLETED,
    DISPUTED,
    REJECTED,
    CANCELLED;

    /**
     * Kiểm tra có thể chuyển từ trạng thái {@code from} sang {@code to} theo sơ đồ vòng đời hay không.
     *
     * @param from trạng thái hiện tại
     * @param to trạng thái đích muốn chuyển
     * @return true nếu chuyển đổi hợp lệ
     */
    public static boolean canTransition(RequestStatus from, RequestStatus to) {
        if (from == null || to == null || from == to) {
            return false;
        }
        return switch (from) {
            case PENDING -> to == RESERVED || to == REJECTED || to == CANCELLED;
            case RESERVED -> to == AWAITING_LOGISTICS || to == CANCELLED;
            case AWAITING_LOGISTICS -> to == LOGISTICS_CONFIRMED || to == CANCELLED;
            // Cạnh sang DISPUTED chỉ dành cho "không đồng ý đề nghị huỷ" (Request.rejectCancelRequest), không đường nào
            // khác
            case LOGISTICS_CONFIRMED -> to == AWAITING_HANDOVER || to == CANCELLED || to == DISPUTED;
            // Hẹn lại sau khi bác khiếu nại gặp trực tiếp sẽ xoá xác nhận của lịch cũ.
            case AWAITING_HANDOVER -> to == COMPLETED || to == DISPUTED || to == CANCELLED || to == LOGISTICS_CONFIRMED;
            // Bác khiếu nại có thể cho hai bên tiếp tục giao nhận.
            case DISPUTED -> to == COMPLETED || to == CANCELLED || to == LOGISTICS_CONFIRMED || to == AWAITING_HANDOVER;
            case COMPLETED, REJECTED, CANCELLED -> false;
        };
    }
}
