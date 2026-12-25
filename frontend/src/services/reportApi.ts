import { http } from './http';

export type ReportTargetType = 'ITEM' | 'USER' | 'REQUEST';

export type ReportReason =
  | 'NOT_AS_DESCRIBED'
  | 'COUNTERFEIT'
  | 'PROHIBITED_ITEM'
  | 'NO_SHOW'
  | 'WRONG_CONTACT_INFO'
  | 'HARASSMENT'
  | 'OTHER';

export type ReportTarget =
  | { targetType: 'ITEM'; itemId: number; targetId?: never }
  | { targetType: 'ITEM'; targetId: number; itemId?: never }
  | { targetType: 'USER'; targetUserId: number; targetId?: never; requestId?: number }
  | { targetType: 'USER'; targetId: number; targetUserId?: never; requestId?: number }
  | { targetType: 'REQUEST'; requestId: number };

export type CreateReportRequest = ReportTarget & {
  reason: ReportReason;
  description: string;
  evidenceMediaIds?: number[];
};

export interface ReportResponse {
  id: number;
  reporterId: number;
  targetType: ReportTargetType;
  itemId: number | null;
  targetUserId: number | null;
  requestId: number | null;
  reason: ReportReason;
  description: string;
  stage: 'BEFORE' | 'AFTER';
  status: 'OPEN' | 'AWAITING_RESPONSE' | 'RESOLVED' | 'DISMISSED';
  createdAt: string;
  // Chỉ có trong API của Admin (docs/api/report.md): họ tên người gửi và tên đối tượng bị báo cáo.
  reporterName?: string | null;
  targetName?: string | null;
  // Người gửi chưa đủ tin cậy (tài khoản mới): báo cáo vào hàng chờ nhưng không tính vào ngưỡng tự ẩn bài.
  newReporterAccount?: boolean | null;
}

export type ReportStatus = ReportResponse['status'];
export type ReportDecision = 'UPHOLD' | 'DISMISS';
export interface ReportConclusionResponse {
  id: number;
  targetType: ReportTargetType;
  itemId: number | null;
  targetUserId: number | null;
  requestId: number | null;
  reason: ReportReason;
  status: ReportStatus;
  resolvedBy: number;
  resolution: string | null;
  starsDeducted: number;
  resolvedAt: string;
}
export interface AdminReportPage {
  items: ReportResponse[];
  page: number;
  size: number;
  totalElements: number;
  totalPages: number;
}
export interface AdminReportDetail {
  report: ReportResponse;
  reporter: { id: number; fullName: string | null };
  reportedUser: { id: number; fullName: string | null } | null;
  relatedItemId: number | null;
  response: string | null;
  respondedAt: string | null;
  responseDueAt: string | null;
  evidence: ReportEvidence[];
  responseEvidence: ReportEvidence[];
  resolvedBy: number | null;
  resolution: string | null;
  starsDeducted: number;
  resolvedAt: string | null;
  relatedItemTitle?: string | null;
  resolvedByName?: string | null;
  /** Backend tính: còn chờ giải trình và chưa tới hạn thì Admin chưa được kết luận (D-15, BC-10). */
  responseWindowOpen?: boolean;
  /** Tên bên còn lại của giao dịch đang mở của bài bị báo cáo, null khi bài không có giao dịch đang mở. */
  openTransactionPartnerName?: string | null;
  /** Lý do thuộc nhóm nghiêm trọng: chấp thuận sẽ huỷ giao dịch đang mở của bài. */
  seriousReason?: boolean;
  exchangeShippingTimeout?: boolean;
}
export interface ReportEvidence {
  id: number;
  url: string | null;
  available: boolean;
}

export interface CreateDisputeRequest {
  reason: ReportReason;
  note?: string;
  evidenceMediaIds?: number[];
}

export interface DisputeResponseRequest {
  note: string;
  evidenceMediaIds?: number[];
}

export interface RespondReportRequest {
  response: string;
  evidenceMediaIds?: number[];
}

export interface DisputeResponse {
  id: number;
  responseDueAt: string;
}

/** Hồ sơ trong tab Khiếu nại và Báo cáo của Member (docs/api/report.md mục 6, 7). Không có người gửi và mô tả. */
export interface MyReportSummary {
  id: number;
  targetType: ReportTargetType;
  itemId: number | null;
  requestId: number | null;
  reason: ReportReason;
  status: ReportStatus;
  targetName: string | null;
  createdAt: string;
  responseDueAt: string | null;
  respondedAt: string | null;
  /** Backend tính: còn chờ giải trình, chưa giải trình và chưa tới hạn. */
  responseWindowOpen: boolean;
  resolution: string | null;
  resolvedAt: string | null;
}

/** Chi tiết hồ sơ cho bên bị phản ánh. Không có người gửi; url ảnh trỏ tới API của Member. */
export interface RespondentReportDetail {
  id: number;
  targetType: ReportTargetType;
  itemId: number | null;
  requestId: number | null;
  reason: ReportReason;
  description: string;
  targetName: string | null;
  status: ReportStatus;
  createdAt: string;
  responseDueAt: string;
  responseWindowOpen: boolean;
  evidence: ReportEvidence[];
  response: string | null;
  respondedAt: string | null;
  responseEvidence: ReportEvidence[];
  resolution: string | null;
  resolvedAt: string | null;
}

export function openDispute(requestId: number, body: CreateDisputeRequest): Promise<DisputeResponse> {
  return http.post<DisputeResponse>(`/api/v1/requests/${requestId}/disputes`, body).then(res => res.data);
}

export function respondDispute(disputeId: number, body: DisputeResponseRequest): Promise<void> {
  return http.post<void>(`/api/v1/disputes/${disputeId}/response`, body).then(() => undefined);
}

export const reportApi = {
  async respond(reportId: number, input: RespondReportRequest): Promise<void> {
    await http.post<void>(`/api/v1/reports/${reportId}/response`, input);
  },
  /** Admin yêu cầu bên bị báo cáo giải trình trong 48 giờ (D-07, BC-03). */
  async requestResponse(reportId: number): Promise<void> {
    await http.post<void>(`/api/v1/admin/reports/${reportId}/request-response`);
  },
  async evidence(reportId: number, mediaId: number, signal?: AbortSignal) {
    const { data } = await http.get<Blob>(`/api/v1/admin/reports/${reportId}/evidence/${mediaId}`, {
      responseType: 'blob',
      signal,
    });
    return data;
  },
  async list(
    params: {
      page?: number;
      size?: number;
      status?: ReportStatus;
      targetType?: ReportTargetType;
    } = {},
    signal?: AbortSignal,
  ) {
    const { data } = await http.get<AdminReportPage>('/api/v1/admin/reports', { params, signal });
    return data;
  },
  async detail(reportId: number, signal?: AbortSignal) {
    const { data } = await http.get<AdminReportDetail>(`/api/v1/admin/reports/${reportId}`, {
      signal,
    });
    return data;
  },
  // Chấp thuận khiếu nại sự cố giao nhận đang DISPUTED thì bắt buộc có itemOutcomes đủ mọi món (docs/api/report.md).
  async conclude(
    reportId: number,
    input: {
      decision: ReportDecision;
      note?: string;
      deliberateFalseReport?: boolean;
      handoverVerified?: boolean;
      itemOutcomes?: { itemId: number; choice: 'REOPEN' | 'HIDE' | 'TRANSFERRED' }[];
      // Chỉ khi chấp thuận khiếu nại đề nghị huỷ không tố ai: bên bị trừ 1 sao, bỏ trống thì không trừ ai
      penalizedUserId?: number;
    },
  ) {
    const { data } = await http.post<ReportConclusionResponse>(`/api/v1/admin/reports/${reportId}/conclude`, input);
    return data;
  },
  async create(input: CreateReportRequest): Promise<ReportResponse> {
    const { data } = await http.post<ReportResponse>('/api/v1/reports', input);
    return data;
  },
  /** Báo cáo và khiếu nại tôi đã gửi, mới nhất lên trước. */
  async listMine(signal?: AbortSignal) {
    const { data } = await http.get<MyReportSummary[]>('/api/v1/reports/mine', { signal });
    return data;
  },
  /** Chi tiết hồ sơ cho bên bị phản ánh trên trang giải trình (docs/api/report.md mục 8). */
  async respondentView(reportId: number, signal?: AbortSignal) {
    const { data } = await http.get<RespondentReportDetail>(`/api/v1/reports/${reportId}/respondent-view`, {
      signal,
    });
    return data;
  },
  /** Ảnh của hồ sơ cần giải trình; ảnh riêng tư nên tải bằng token rồi hiện qua object URL. */
  async respondentEvidence(reportId: number, mediaId: number, signal?: AbortSignal) {
    const { data } = await http.get<Blob>(`/api/v1/reports/${reportId}/evidence/${mediaId}`, {
      responseType: 'blob',
      signal,
    });
    return data;
  },
  /** Hồ sơ nhắm vào tôi đã có hạn giải trình, mới nhất lên trước. */
  async listAgainstMe(signal?: AbortSignal) {
    const { data } = await http.get<MyReportSummary[]>('/api/v1/reports/against-me', { signal });
    return data;
  },
  openDispute,
  respondDispute,
};
