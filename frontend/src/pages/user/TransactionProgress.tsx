import { useEffect, useState } from 'react';
import { useLocation, useNavigate, useParams } from 'react-router-dom';
import { useAppSelector } from '../../app/hooks';
import { selectCurrentUser } from '../../app/store';
import { Alert, Button, EmptyState, LoadingState, StatusBadge } from '../../components/ui';
import { ReportDialog } from '../../components/ReportDialog';
import { StepsCard } from '../../components/transaction/StepsCard';
import { ScheduleCard } from '../../components/transaction/ScheduleCard';
import { ChangeOfferedItem } from '../../components/transaction/ChangeOfferedItem';
import { HandoverCard } from '../../components/transaction/HandoverCard';
import { ShipmentCard } from '../../components/transaction/ShipmentCard';
import { HandoverMediaCard } from '../../components/transaction/HandoverMediaCard';
import { ItemSideCard, PartnerCard } from '../../components/transaction/SideCards';
import { PendingCard } from '../../components/transaction/PendingCard';
import { DeadlinesCard } from '../../components/transaction/DeadlinesCard';
import {
  CancelRequestDialog,
  CancelTransactionDialog,
  DisputeDialog,
  HandoverFailedDialog,
  RefuseHandoverDialog,
  RejectCancelRequestDialog,
} from '../../components/transaction/TransactionDialogs';
import {
  conversationImage,
  conversationTitle,
  isDonorView,
  partnerAvatarUrl,
  partnerIdOf,
  partnerRoleLabel,
  requestParticipantName,
  type ApiConversation,
} from '../../components/messages/conversation';
import type { DisputeResponse } from '../../services/reportApi';
import {
  requestApi,
  toBackendUserId,
  type RequestDispute,
  type RequestResponse,
} from '../../services/requestApi';
import { canCancelTransaction, formatDeadline, requestStatusLabel } from '../../utils/request';
import { transactionDisputeReasonLabel } from '../../utils/disputeView';
import { DisputeResponseDialog } from '../../components/DisputeResponseDialog';
import { requestConversationPath, SCHEDULE_SECTION_ID } from '../../utils/chatMessages';
import { useTransactionDetail } from './useTransactionDetail';
import { useRealtimeRefresh } from '../../utils/useRealtimeRefresh';

type OpenDialog =
  | 'cancel'
  | 'failed'
  | 'refuse'
  | 'cancelRequest'
  | 'rejectCancel'
  | 'dispute'
  | 'report'
  | null;

/** Chi tiết giao dịch mở từ danh sách giao dịch hoặc cuộc trò chuyện. */
export function TransactionProgress({ fromTransactions = false }: { fromTransactions?: boolean }) {
  const user = useAppSelector(selectCurrentUser);
  const currentUserId = toBackendUserId(user?.id);
  const { conversationId } = useParams();
  if (!currentUserId) {
    return (
      <div className="page-shell">
        <EmptyState title="Chưa đăng nhập" text="Vui lòng đăng nhập lại để xem giao dịch." />
      </div>
    );
  }
  return (
    <TransactionProgressView
      key={conversationId}
      requestId={Number(conversationId)}
      currentUserId={currentUserId}
      fromTransactions={fromTransactions}
    />
  );
}

function TransactionProgressView({
  requestId,
  currentUserId,
  fromTransactions,
}: {
  requestId: number;
  currentUserId: number;
  fromTransactions: boolean;
}) {
  const navigate = useNavigate();
  const { hash, search } = useLocation();
  const backPath = fromTransactions ? `/transactions${search}` : '/messages';
  const { request, offeredItem, loading, error, scheduleUpdateCount, applyUpdate, reload } = useTransactionDetail(
    requestId,
    currentUserId,
  );
  useRealtimeRefresh(['REQUEST', 'ITEM'], (update) => {
    if (update.kind === 'READY' || update.resourceId === requestId || update.resourceId === request?.itemId || update.resourceId === request?.offeredItemId) reload();
  });
  const [openDialog, setOpenDialog] = useState<OpenDialog>(null);
  const [notice, setNotice] = useState('');
  const [confirmingReturn, setConfirmingReturn] = useState(false);
  const [returnError, setReturnError] = useState('');
  const [disputeReceipt, setDisputeReceipt] = useState<DisputeResponse | null>(null);
  const [respondingDispute, setRespondingDispute] = useState<RequestDispute | null>(null);
  const loadedRequestId = request?.id;

  useEffect(() => {
    if (!loadedRequestId || hash !== `#${SCHEDULE_SECTION_ID}`) return;

    // Chờ hiệu ứng cuộn về đầu trang của khung ứng dụng trước khi đến mục lịch hẹn.
    const frame = window.requestAnimationFrame(() => {
      const heading = document.getElementById(SCHEDULE_SECTION_ID);
      heading?.focus({ preventScroll: true });
      heading?.scrollIntoView?.({ block: 'start' });
    });
    return () => window.cancelAnimationFrame(frame);
  }, [hash, loadedRequestId]);

  if (loading && !request) {
    return (
      <div className="page-shell">
        <LoadingState />
      </div>
    );
  }
  if (error === 'forbidden' || (!request && !error)) {
    return (
      <div className="page-shell">
        <EmptyState
          title="Không xem được giao dịch này"
          text="Chỉ hai bên mới xem được chi tiết giao dịch. Giao dịch có thể không tồn tại."
          action={
            <Button onClick={() => navigate(backPath)}>
              {fromTransactions ? 'Về danh sách giao dịch' : 'Về trang Tin nhắn'}
            </Button>
          }
        />
      </div>
    );
  }
  if (!request) {
    return (
      <div className="page-shell">
        <Alert tone="error">Không tải được giao dịch. Vui lòng thử lại.</Alert>
        <Button className="mt-4" variant="outline" onClick={reload}>
          Thử tải lại
        </Button>
      </div>
    );
  }

  const conversation: ApiConversation = { request, offeredItem: offeredItem ?? undefined };
  const viewerIsDonor = isDonorView(conversation, currentUserId);
  const partnerName = requestParticipantName(conversation, currentUserId);
  const partnerId = partnerIdOf(conversation, currentUserId);
  const title = conversationTitle(conversation);
  const reopenAt = viewerIsDonor ? request.donorItemReopenAt : request.receiverItemReopenAt;
  const affectedByShipmentTimeout = Boolean(request.exchangeShippingUnsentLeg);
  const missedShipmentWindow = request.exchangeShippingUnsentLeg === (viewerIsDonor ? 1 : 2);
  const confirmReturn = async () => {
    if (confirmingReturn || !request.awaitingShipmentReturn) return;
    setConfirmingReturn(true);
    setReturnError('');
    try {
      const updated = await requestApi.confirmShipmentReturn(request.id, currentUserId);
      applyUpdate(updated);
      setNotice('Đã xác nhận bạn nhận lại món. Bài của bạn đã mở lại.');
    } catch (error) {
      setReturnError(error instanceof Error ? error.message : 'Chưa thể xác nhận hoàn trả. Vui lòng tải lại trang.');
    } finally {
      setConfirmingReturn(false);
    }
  };

  const finishAction = (updated: RequestResponse, message: string) => {
    applyUpdate(updated);
    setOpenDialog(null);
    setNotice(message);
  };

  return (
    <div className="page-shell py-6 sm:py-8">
      <Button
        variant="outline"
        onClick={() => navigate(fromTransactions ? backPath : requestConversationPath(request.id))}
      >
        {fromTransactions ? 'Về danh sách giao dịch' : 'Quay lại tin nhắn'}
      </Button>
      <div className="mb-6 mt-2 flex flex-wrap items-start justify-between gap-3">
        <div className="min-w-0">
          <h1 className="page-title">Chi tiết giao dịch</h1>
          <p className="mt-1 truncate text-sm text-text-secondary">{title}</p>
        </div>
        <StatusBadge status={request.status} label={requestStatusLabel[request.status]} />
      </div>
      {notice ? (
        <div role="status" className="mb-4">
          <Alert tone="success">{notice}</Alert>
        </div>
      ) : null}
      {affectedByShipmentTimeout ? (
        <div className="mb-4">
          <Alert tone="warning">
            {missedShipmentWindow
              ? 'Giao dịch đã huỷ vì bạn chưa xác nhận gửi hàng đúng giờ.'
              : `Giao dịch đã huỷ vì ${partnerName} chưa xác nhận gửi hàng đúng giờ. Bạn liên hệ hãng vận chuyển để thu hồi sớm nhé.`}
            {reopenAt ? ` Bài của bạn sẽ tự mở lại lúc ${formatDeadline(reopenAt)}.` : ''}
          </Alert>
        </div>
      ) : null}
      {request.status === 'CANCELLED' && request.awaitingShipmentReturn ? (
        <div className="mb-4 space-y-2">
          <Alert tone="warning">
            Bài của món bạn đã gửi đang ẩn. Chỉ xác nhận khi bạn đã nhận lại món và có thể đăng lại.
          </Alert>
          <Button disabled={confirmingReturn} onClick={() => void confirmReturn()}>
            Tôi đã nhận lại món
          </Button>
          {returnError && <Alert tone="error">{returnError}</Alert>}
        </div>
      ) : null}
      {request.flags?.includes('ITEM_UNDER_REVIEW') && !affectedByShipmentTimeout ? (
        <div className="mb-4">
          <Alert tone="warning">
            Bài đang bị xem xét vi phạm. Giao dịch vẫn tiếp tục, bạn nên cẩn thận khi bàn giao.
          </Alert>
        </div>
      ) : null}

      <div className="grid grid-cols-1 gap-5 lg:grid-cols-[minmax(0,1fr)_360px]">
        <div className="min-w-0 space-y-5">
          <StepsCard
            request={request}
            partnerName={partnerName}
            disputeReceipt={disputeReceipt}
            onOpenDispute={() => setOpenDialog('dispute')}
            onRespondDispute={setRespondingDispute}
          />
          <DeadlinesCard request={request} viewerIsDonor={viewerIsDonor} partnerName={partnerName} />
          <PendingCard
            request={request}
            conversation={conversation}
            currentUserId={currentUserId}
            viewerIsDonor={viewerIsDonor}
            partnerName={partnerName}
            onUpdated={applyUpdate}
          />
          {!viewerIsDonor && request.offeredItemId &&
          (request.status === 'RESERVED' || request.status === 'AWAITING_LOGISTICS') ? (
            <section className="card space-y-2 p-5 sm:p-6">
              <h2 className="section-title">Món đề nghị trao đổi</h2>
              <p className="text-sm text-text-secondary">{request.offeredItemTitle ?? 'Món bạn đã chọn'}</p>
              <ChangeOfferedItem
                requestId={request.id}
                currentUserId={currentUserId}
                currentItemId={request.offeredItemId}
                onUpdated={applyUpdate}
              />
            </section>
          ) : null}
          <ScheduleCard
            request={request}
            key={request.id}
            currentUserId={currentUserId}
            viewerIsDonor={viewerIsDonor}
            partnerName={partnerName}
            scheduleUpdateCount={scheduleUpdateCount}
            onUpdated={applyUpdate}
          />
          {request.deliveryMethod === 'SHIPPING' ? (
            <ShipmentCard
              request={request}
              currentUserId={currentUserId}
              viewerIsDonor={viewerIsDonor}
              partnerName={partnerName}
              onUpdated={applyUpdate}
              onOpenFailed={() => setOpenDialog('failed')}
              onOpenRefuse={() => setOpenDialog('refuse')}
              onOpenCancelRequest={() => setOpenDialog('cancelRequest')}
              onOpenRejectCancel={() => setOpenDialog('rejectCancel')}
            />
          ) : (
            <HandoverCard
              request={request}
              currentUserId={currentUserId}
              viewerIsDonor={viewerIsDonor}
              partnerName={partnerName}
              onUpdated={applyUpdate}
              onOpenFailed={() => setOpenDialog('failed')}
              onOpenRefuse={() => setOpenDialog('refuse')}
              onOpenCancelRequest={() => setOpenDialog('cancelRequest')}
              onOpenRejectCancel={() => setOpenDialog('rejectCancel')}
            />
          )}
          <HandoverMediaCard request={request} />
          {canCancelTransaction(request.status) ? (
            <section className="space-y-2">
              <Button variant="danger" onClick={() => setOpenDialog('cancel')}>
                Hủy giao dịch
              </Button>
              <p className="text-xs leading-5 text-text-secondary">
                Cần nêu lý do. Bài đăng mở lại cho người khác, không mất phí đăng lần nữa.
              </p>
            </section>
          ) : null}
        </div>
        <aside className="min-w-0 space-y-5">
          <ItemSideCard
            request={request}
            title={title}
            image={conversationImage(conversation)}
            offeredItem={offeredItem}
          />
          <PartnerCard
            request={request}
            roleLabel={partnerRoleLabel(conversation, currentUserId)}
            name={partnerName}
            avatarUrl={partnerAvatarUrl(conversation, currentUserId)}
            partnerId={partnerId}
            canReport={partnerId !== undefined && partnerId !== currentUserId}
            onReport={() => setOpenDialog('report')}
          />
        </aside>
      </div>

      {openDialog === 'cancel' ? (
        <CancelTransactionDialog
          request={request}
          currentUserId={currentUserId}
          itemTitle={title}
          onClose={() => setOpenDialog(null)}
          onStale={reload}
          onCancelled={(updated) =>
            finishAction(updated, 'Đã hủy giao dịch. Bài đăng được mở lại cho người khác.')
          }
        />
      ) : null}
      {openDialog === 'failed' ? (
        <HandoverFailedDialog
          request={request}
          currentUserId={currentUserId}
          itemTitle={title}
          partnerName={partnerName}
          viewerIsDonor={viewerIsDonor}
          onClose={() => setOpenDialog(null)}
          onStale={reload}
          onDone={(updated) =>
            finishAction(
              updated,
              updated.status === 'DISPUTED'
                ? 'Đã báo sự cố giao nhận. Quản trị viên sẽ xác minh.'
                : `Đã gửi đề nghị huỷ. Đang chờ ${partnerName} phản hồi.`,
            )
          }
        />
      ) : null}
      {openDialog === 'cancelRequest' ? (
        <CancelRequestDialog
          request={request}
          currentUserId={currentUserId}
          itemTitle={title}
          partnerName={partnerName}
          viewerIsDonor={viewerIsDonor}
          onClose={() => setOpenDialog(null)}
          onStale={reload}
          onDone={(updated) =>
            finishAction(updated, `Đã gửi đề nghị huỷ. Đang chờ ${partnerName} phản hồi.`)
          }
        />
      ) : null}
      {openDialog === 'rejectCancel' ? (
        <RejectCancelRequestDialog
          request={request}
          currentUserId={currentUserId}
          itemTitle={title}
          partnerName={partnerName}
          viewerIsDonor={viewerIsDonor}
          onClose={() => setOpenDialog(null)}
          onStale={reload}
          onDone={(updated) =>
            finishAction(updated, 'Đã gửi giải trình. Giao dịch chuyển sang sự cố giao nhận, chờ Admin xác minh.')
          }
        />
      ) : null}
      {openDialog === 'refuse' ? (
        <RefuseHandoverDialog
          request={request}
          currentUserId={currentUserId}
          itemTitle={title}
          partnerName={partnerName}
          viewerIsDonor={viewerIsDonor}
          onClose={() => setOpenDialog(null)}
          onStale={reload}
          onDone={(updated) =>
            finishAction(updated, 'Bạn đã từ chối nhận và gửi báo cáo. Admin đang xem xét.')
          }
        />
      ) : null}
      {respondingDispute ? (
        <DisputeResponseDialog
          disputeId={respondingDispute.id}
          reasonLabel={transactionDisputeReasonLabel(respondingDispute.reason)}
          isReport={respondingDispute.id === request.refusalReport?.id}
          deadlineText={
            respondingDispute.responseDueAt
              ? `Hạn giải trình: ${formatDeadline(respondingDispute.responseDueAt)}. Mỗi khiếu nại chỉ giải trình được một lần.`
              : undefined
          }
          onClose={() => setRespondingDispute(null)}
          onSubmitted={() => {
            setRespondingDispute(null);
            setNotice('Đã gửi giải trình. Admin sẽ xem xét.');
            reload();
          }}
        />
      ) : null}
      {openDialog === 'dispute' ? (
        <DisputeDialog
          request={request}
          itemTitle={title}
          onClose={() => setOpenDialog(null)}
          onSubmitted={(receipt) => {
            setOpenDialog(null);
            setNotice('');
            setDisputeReceipt(receipt);
            reload();
          }}
        />
      ) : null}
      {openDialog === 'report' && partnerId !== undefined ? (
        <ReportDialog
          target={{ targetType: 'USER', targetUserId: partnerId, requestId: request.id }}
          contextLabel="Báo cáo người dùng trong yêu cầu này"
          onClose={() => setOpenDialog(null)}
          onSuccess={() => {
            setOpenDialog(null);
            setNotice('Báo cáo đã được gửi đến quản trị viên để xem xét.');
          }}
        />
      ) : null}
    </div>
  );
}
