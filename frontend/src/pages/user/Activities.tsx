import { formatReferencePrice, parseReferencePrice } from '../../utils/referencePrice';
import { useEffect, useRef, useState } from 'react';
import { Link, useLocation, useSearchParams } from 'react-router-dom';
import { useAppSelector } from '../../app/hooks';
import { selectCurrentUser } from '../../app/store';
import {
  Alert,
  Avatar,
  Button,
  EmptyState,
  Field,
  Icon,
  ItemImage,
  PageHeader,
  Select,
  SkeletonRows,
  StatusBadge,
  RequestOfferBadge,
  TextArea,
  TypeBadge,
} from '../../components/ui';
import { ConversionTopUpNotice, OfferConversionWarning } from '../../components/OfferConversionNotice';
import {
  conversionFeeChangedMessage,
  offerConversion,
  requestOfferLabel,
  selectionQuestion,
  updatedConversionFee,
} from '../../utils/requestOffer';
import { DialogFrame } from '../../components/Dialog';
import { ChangeOfferedItem } from '../../components/transaction/ChangeOfferedItem';
import { toast } from '../../components/toast';
import { boostStatusLines, formatDateTime, formatRemaining } from '../../utils/boostMessages';
import { userProfilePath } from '../../utils/chatMessages';
import { ActivitiesComplaints } from './ActivitiesComplaints';
import { BoostDialogBody, type BoostFailure } from './BoostDialogBody';
import { DescribeItemSuggestion } from '../../components/ai/DescribeItemSuggestion';
import {
  CONDITIONS,
  ELECTRONIC_DEFECT_HINT,
  ITEM_IMAGES_MAX,
  ITEM_IMAGES_MIN,
  REQUEST_FLAG_LABELS,
} from '../../constants/domain';
import { conditionLabel } from '../../utils/formatting';
import { fileToDataUrl } from '../../utils/files';
import {
  catalogApi,
  type CategoryAttributeResponse,
  type CategoryResponse,
} from '../../services/catalogApi';
import {
  itemApi,
  type ApiCondition,
  type EditQuote,
  type EditQuoteReason,
  type BoostQuote,
  type ItemResponse,
  type OperatingStatus,
  type UpdateItemRequest,
} from '../../services/itemApi';
import { mediaApi } from '../../services/mediaApi';
import {
  toAreaNameMap,
  toAreaOptions,
  toCategoryNameMap,
  toFeItem,
  type AreaOption,
} from '../../services/mappers';
import { requestApi, toBackendUserId, toFeItemRequest } from '../../services/requestApi';
import type { Item, ItemRequest } from '../../types/domain';
import type { ApiError } from '../../services/http';
import { useWallet } from '../../app/useWallet';
import { canChat, requestStatusLabel } from '../../utils/request';
import {
  itemActivityStatusOptions,
  matchesItemActivityStatus,
  matchesSentRequestActivityStatus,
  sentRequestActivityStatusOptions,
  type ActivityStatusFilter,
} from '../../utils/activityStatusFilter';
import { reputationBlockedMessage } from '../../utils/apiErrorMessages';
import { ReputationBadge } from '../../components/ReputationBadge';
import { useRealtimeRefresh } from '../../utils/useRealtimeRefresh';

const editQuoteReasonLabel: Record<EditQuoteReason, string> = {
  NOT_YET_APPROVED: 'Bài chưa được duyệt lần đầu',
  REPOST_FEE: 'Gửi lại bài sau khi bị từ chối',
  PENDING_REVIEW_OVERWRITE: 'Cập nhật bản sửa đang chờ duyệt',
  FIRST_FREE_EDIT: 'Lượt sửa miễn phí đầu tiên',
  PAID_EDIT: 'Lượt sửa có phí',
  OFFER_TYPE_CHANGE_FREE: 'Đổi hình thức không thu thêm phí đăng',
  OFFER_TYPE_CHANGE_POST_FEE: 'Đổi sang Trao đổi và giữ phí đăng',
};

function getEditQuoteReasonLabel(reason: string) {
  return editQuoteReasonLabel[reason as EditQuoteReason] ?? 'Theo quy định của ShareLoop';
}

type ListingFeeAction = { type: 'renew' | 'boost'; item: Item };
type ListingFeeQuote = {
  fee: number;
  newDeadline: string;
  allowed: boolean;
  reason: string | null;
};
const WALLET_INSUFFICIENT_BALANCE = 'WALLET_INSUFFICIENT_BALANCE';
const ITEM_OFFER_TYPE_CHANGE_NOT_ALLOWED = 'ITEM_OFFER_TYPE_CHANGE_NOT_ALLOWED';

const OPERATING_STATUS_LABELS: Record<OperatingStatus, string> = {
  NORMAL: 'Hoạt động bình thường',
  PARTIAL: 'Hoạt động một phần',
  NOT_WORKING: 'Không hoạt động',
};

const isOperatingStatus = (value: string): value is OperatingStatus =>
  value === 'NORMAL' || value === 'PARTIAL' || value === 'NOT_WORKING';

type EditFormErrors = Partial<
  Record<
    | 'title'
    | 'category'
    | 'area'
    | 'description'
    | 'desiredItem'
    | 'referencePrice'
    | 'brand'
    | 'images'
    | 'defectNote'
    | 'defectImages'
    | 'operatingStatus',
    string
  >
>;

type ActivitiesTab = 'items' | 'sent' | 'complaints';

// Giá trị lạ trong ?tab= thì về tab mặc định, không để trang trống.
function parseActivitiesTab(value: string | null): ActivitiesTab {
  return value === 'sent' || value === 'complaints' ? value : 'items';
}

export function Activities() {
  const location = useLocation();
  const user = useAppSelector(selectCurrentUser)!;
  const { wallet, refresh: refreshWallet } = useWallet();
  const [searchParams, setSearchParams] = useSearchParams();
  const tabFromUrl = parseActivitiesTab(searchParams.get('tab'));
  const [tab, setTabState] = useState<ActivitiesTab>(tabFromUrl);
  // Đang ở trang này mà bấm link /activities?tab=complaints (vd. từ thông báo) thì cũng chuyển tab theo URL.
  useEffect(() => {
    setTabState(tabFromUrl);
  }, [tabFromUrl]);
  const setTab = (next: ActivitiesTab) => {
    setTabState(next);
    const params = new URLSearchParams(searchParams);
    if (next === 'items') params.delete('tab');
    else params.set('tab', next);
    // replace: đổi tab không tạo thêm mục lịch sử; giữ state để thông báo đầu trang không mất.
    setSearchParams(params, { replace: true, state: location.state });
  };
  const [itemStatusFilter, setItemStatusFilter] = useState<ActivityStatusFilter>('all');
  const [sentStatusFilter, setSentStatusFilter] = useState<ActivityStatusFilter>('all');
  const [editingId, setEditingId] = useState('');
  const [removeConfirmId, setRemoveConfirmId] = useState('');
  const [requestsItemId, setRequestsItemId] = useState('');
  const [acceptConfirmId, setAcceptConfirmId] = useState('');
  const [acceptError, setAcceptError] = useState('');
  // Backend báo 402 khi chủ bài thiếu Credit để chuyển bài sang Trao đổi; hộp xác nhận vẫn mở để nạp rồi thử lại.
  const [acceptNeedsTopUp, setAcceptNeedsTopUp] = useState(false);
  const [selectNotice, setSelectNotice] = useState('');
  const [selectingRequestId, setSelectingRequestId] = useState('');
  const [editNotice, setEditNotice] = useState('');
  const [editQuote, setEditQuote] = useState<EditQuote | null>(null);
  const [editQuoteLoading, setEditQuoteLoading] = useState(false);
  const [editQuoteError, setEditQuoteError] = useState('');
  const [editQuoteNeedsTopUp, setEditQuoteNeedsTopUp] = useState(false);
  const [apiEditingItem, setApiEditingItem] = useState<ItemResponse | null>(null);
  // Bản sửa đang chờ chủ bài xác nhận (bài đã từng duyệt sẽ tạm ẩn khi chờ duyệt lại).
  const [confirmEditInput, setConfirmEditInput] = useState<UpdateItemRequest | null>(null);
  const [editSaving, setEditSaving] = useState(false);
  const [myItems, setMyItems] = useState<Item[]>([]);
  const [apiRequestsByItem, setApiRequestsByItem] = useState<Record<string, ItemRequest[]>>({});
  const [apiSentRequests, setApiSentRequests] = useState<ItemRequest[]>([]);
  const [myItemsLoading, setMyItemsLoading] = useState(true);
  const [myItemsError, setMyItemsError] = useState('');
  const [cancelingRequestId, setCancelingRequestId] = useState('');
  const [renewingItemId, setRenewingItemId] = useState('');
  const [boostingItemId, setBoostingItemId] = useState('');
  const [listingFeeAction, setListingFeeAction] = useState<ListingFeeAction | null>(null);
  const [feeQuote, setFeeQuote] = useState<ListingFeeQuote | null>(null);
  const [feeQuoteLoading, setFeeQuoteLoading] = useState(false);
  // Đẩy bài cần đủ báo giá (các mốc, suất, lý do) chứ không chỉ phí và hạn mới như gia hạn.
  const [boostQuote, setBoostQuote] = useState<BoostQuote | null>(null);
  // Số ngày mỗi gói từ GET /listing-fees để ghi trong câu xác nhận; null khi chưa tải được.
  const [boostDays, setBoostDays] = useState<number | null>(null);
  const [boostFailure, setBoostFailure] = useState<BoostFailure | null>(null);
  const [listingFeeError, setListingFeeError] = useState('');
  const [listingFeeNeedsTopUp, setListingFeeNeedsTopUp] = useState(false);
  const [listingFeeNotice, setListingFeeNotice] = useState('');
  const [removeNotice, setRemoveNotice] = useState('');
  const [removingItemId, setRemovingItemId] = useState('');
  const [itemsReloadKey, setItemsReloadKey] = useState(0);
  useRealtimeRefresh(['REQUEST', 'ITEM', 'NOTIFICATION'], (update) => {
    if (update.kind !== 'NOTIFICATION' || tab === 'complaints') {
      setItemsReloadKey((value) => value + 1);
    }
  });
  const [editCategories, setEditCategories] = useState<CategoryResponse[]>([]);
  const [boostableCategoryIds, setBoostableCategoryIds] = useState<number[]>([]);
  const [editAreas, setEditAreas] = useState<AreaOption[]>([]);
  const selectInFlight = useRef(false);
  const listingFeeInFlight = useRef(false);
  const currentUserId = toBackendUserId(user.id);

  // Báo giá chỉ đọc dùng cùng phép tính với thao tác thật để hạn mới hiển thị khớp Backend.
  useEffect(() => {
    if (!currentUserId || !listingFeeAction) return;
    const itemId = Number(listingFeeAction.item.id);
    if (!Number.isSafeInteger(itemId)) return;
    let active = true;
    setFeeQuote(null);
    setBoostQuote(null);
    setBoostFailure(null);
    setFeeQuoteLoading(true);
    if (listingFeeAction.type === 'boost') {
      // Bảng phí lỗi thì vẫn hiện hộp xác nhận, chỉ không ghi số ngày mỗi gói.
      Promise.all([
        itemApi.getBoostQuote(itemId),
        itemApi.getListingFees().then((fees) => fees.boostDays).catch(() => null),
      ])
        .then(([quote, days]) => {
          if (!active) return;
          setBoostQuote(quote);
          setBoostDays(days);
        })
        .catch(() => {
          if (active) setBoostQuote(null);
        })
        .finally(() => {
          if (active) setFeeQuoteLoading(false);
        });
      return () => {
        active = false;
      };
    }
    const quoteRequest = itemApi.getRenewQuote(itemId).then((quote): ListingFeeQuote => ({
      fee: quote.fee,
      newDeadline: quote.newExpireAt,
      allowed: quote.allowed,
      reason: quote.reason,
    }));
    quoteRequest
      .then((quote) => {
        if (active) setFeeQuote(quote);
      })
      .catch(() => {
        if (active) setFeeQuote(null);
      })
      .finally(() => {
        if (active) setFeeQuoteLoading(false);
      });
    return () => {
      active = false;
    };
  }, [currentUserId, listingFeeAction]);

  const openEditor = async (item: Item) => {
    setEditNotice('');
    setEditingId(item.id);
    setEditQuote(null);
    setApiEditingItem(null);
    setEditQuoteError('');
    setEditQuoteNeedsTopUp(false);
    if (!/^\d+$/.test(item.id)) return;
    setEditQuoteLoading(true);
    try {
      const [quote, detail] = await Promise.all([
        itemApi.getEditQuote(Number(item.id)),
        itemApi.detail(Number(item.id)),
      ]);
      setEditQuote(quote);
      setApiEditingItem(detail);
    } catch (error) {
      const apiError = error as ApiError;
      setEditQuoteError(apiError.message || 'Không tải được báo giá chỉnh sửa.');
    } finally {
      setEditQuoteLoading(false);
    }
  };

  // Bài đã từng duyệt: hỏi lại trước khi gửi bản sửa vì bài sẽ ẩn trong lúc chờ duyệt.
  const requestSaveApiItem = async (input: UpdateItemRequest) => {
    if (apiEditingItem?.expireAt) {
      setConfirmEditInput(input);
      return;
    }
    await saveApiItem(input);
  };

  const saveApiItem = async (input: UpdateItemRequest) => {
    if (!apiEditingItem || editSaving) return;
    setEditSaving(true);
    setEditQuoteError('');
    setEditQuoteNeedsTopUp(false);
    try {
      const latestQuote = await itemApi.getEditQuote(apiEditingItem.id);
      setEditQuote(latestQuote);
      if (editQuote && latestQuote.amount !== editQuote.amount) {
        setEditQuoteError(
          `Mức phí vừa đổi thành ${latestQuote.amount} Credit. Vui lòng xem lại và bấm Lưu lần nữa.`,
        );
        return;
      }
      const updated = await itemApi.update(apiEditingItem.id, input);
      const mapped = toFeItem(
        updated,
        toCategoryNameMap(editCategories),
        new Map(editAreas.map((area) => [area.id, area.label])),
      );
      setMyItems((current) =>
        current.map((item) =>
          item.id === mapped.id
            ? { ...mapped, expiresAt: item.expiresAt, boostedUntil: item.boostedUntil }
            : item,
        ),
      );
      setEditingId('');
      setApiEditingItem(null);
      setEditNotice('Đã cập nhật bài đăng và gửi duyệt lại.');
      refreshWallet();
    } catch (error) {
      const apiError = error as ApiError;
      const insufficientCredit = apiError.code === WALLET_INSUFFICIENT_BALANCE;
      const offerTypeChangeNotAllowed = apiError.code === ITEM_OFFER_TYPE_CHANGE_NOT_ALLOWED;
      setEditQuoteNeedsTopUp(insufficientCredit);
      setEditQuoteError(
        insufficientCredit
          ? 'Số dư khả dụng không đủ để chỉnh sửa bài. Vui lòng nạp thêm Credit.'
          : offerTypeChangeNotAllowed
            ? apiError.message || 'Không đổi hình thức Cho tặng / Trao đổi khi sửa bài.'
            : (reputationBlockedMessage(apiError.code) ??
              (apiError.message || 'Không cập nhật được bài đăng.')),
      );
    } finally {
      setEditSaving(false);
    }
  };

  const removeApiItem = async (itemId: string) => {
    const id = Number(itemId);
    if (!Number.isSafeInteger(id) || removingItemId) return;
    const withdrawingReviewRequest =
      myItems.find((item) => item.id === itemId)?.status === 'PENDING_REVIEW';
    setRemovingItemId(itemId);
    setMyItemsError('');
    setRemoveNotice('');
    try {
      await itemApi.remove(id);
      setMyItems((current) => current.filter((item) => item.id !== itemId));
      setRemoveConfirmId('');
      const notice = withdrawingReviewRequest
        ? 'Đã thu hồi yêu cầu đăng bài.'
        : 'Đã gỡ bài đăng.';
      setRemoveNotice(notice);
      toast.warning(notice);
    } catch (error) {
      const apiError = error as ApiError;
      const fallback = withdrawingReviewRequest
        ? 'Không thu hồi được yêu cầu đăng bài. Vui lòng thử lại.'
        : 'Không gỡ được bài đăng. Vui lòng thử lại.';
      const message = apiError.message || fallback;
      setMyItemsError(message);
      toast.error(message);
    } finally {
      setRemovingItemId('');
    }
  };

  useEffect(() => {
    let active = true;
    setMyItemsLoading(true);
    setMyItemsError('');
    if (!currentUserId) {
      setMyItems([]);
      setApiRequestsByItem({});
      setApiSentRequests([]);
      setMyItemsLoading(false);
      return () => {
        active = false;
      };
    }
    Promise.all([
      catalogApi.categories(),
      catalogApi.areas(),
      itemApi.mine(),
      requestApi.mine(currentUserId),
    ])
      .then(async ([categories, areas, items, sentRequests]) => {
        if (!active) return;
        const categoryNames = toCategoryNameMap(categories);
        const areaNames = toAreaNameMap(areas);
        setEditCategories(categories.filter((category) => !category.restricted));
        setBoostableCategoryIds(
          categories.filter((category) => category.boostable).map((category) => category.id),
        );
        setEditAreas(toAreaOptions(areas));
        const mappedItems = items.map((item) => toFeItem(item, categoryNames, areaNames));
        const requestEntries = await Promise.all(
          mappedItems.map(async (item) => {
            const requests = await requestApi.forItem(Number(item.id), currentUserId);
            return [item.id, requests.map((request) => toFeItemRequest(request))] as const;
          }),
        );
        if (!active) return;
        setMyItems(mappedItems);
        setApiRequestsByItem(Object.fromEntries(requestEntries));
        setApiSentRequests(sentRequests.map((request) => toFeItemRequest(request, user.id)));
      })
      .catch((caught) => {
        if (!active) return;
        const apiError = caught as ApiError;
        setMyItems([]);
        setEditCategories([]);
        setBoostableCategoryIds([]);
        setEditAreas([]);
        setApiRequestsByItem({});
        setApiSentRequests([]);
        setMyItemsError(apiError.message || 'Không tải được bài đăng của bạn.');
      })
      .finally(() => {
        if (active) setMyItemsLoading(false);
      });
    return () => {
      active = false;
    };
  }, [currentUserId, itemsReloadKey, user.id]);
  // B24, B19: thông báo dẫn tới /activities?boost=<id> hoặc ?renew=<id> → mở sẵn hộp Đẩy bài / Gia hạn của bài đó.
  // Chờ tải xong danh sách bài, xoá tham số khỏi URL (để tải lại trang không mở lại hộp) rồi mở hộp như khi bấm nút;
  // bài không đủ điều kiện thì báo giá trong hộp tự nêu lý do.
  const [deepLinkNotice, setDeepLinkNotice] = useState('');
  useEffect(() => {
    if (myItemsLoading || myItemsError) return;
    const boostId = searchParams.get('boost');
    const renewId = searchParams.get('renew');
    const requestedId = boostId ?? renewId;
    if (!requestedId) return;
    const params = new URLSearchParams(searchParams);
    for (const key of ['boost', 'renew', 'until']) params.delete(key);
    setSearchParams(params, { replace: true, state: location.state });
    const item = myItems.find((entry) => entry.id === requestedId);
    if (!item) {
      setDeepLinkNotice('Không tìm thấy bài trong thông báo. Bài có thể đã bị gỡ hoặc đã hết hạn.');
      return;
    }
    setDeepLinkNotice('');
    setListingFeeError('');
    setListingFeeNeedsTopUp(false);
    setListingFeeAction({ type: boostId ? 'boost' : 'renew', item });
  }, [myItemsLoading, myItemsError, myItems, searchParams, setSearchParams, location.state]);
  const acceptApiRequest = Object.values(apiRequestsByItem)
    .flat()
    .find((request) => request.id === acceptConfirmId);
  const acceptRequest = acceptApiRequest;
  const acceptItem = myItems.find((item) => item.id === acceptRequest?.itemId);
  const acceptRequesterName = acceptRequest ? requesterDisplayName(acceptRequest) : undefined;
  const acceptConversion = acceptRequest ? offerConversion(acceptRequest) : null;
  const cancelApiRequest = async (requestId: string) => {
    if (!currentUserId || cancelingRequestId) return;
    const numericRequestId = Number(requestId.replace(/^api_req_/, ''));
    if (!Number.isSafeInteger(numericRequestId)) return;
    setCancelingRequestId(requestId);
    try {
      const request = await requestApi.cancel(numericRequestId, currentUserId);
      setApiSentRequests((current) =>
        current.map((entry) =>
          entry.id === requestId ? toFeItemRequest(request, user.id) : entry,
        ),
      );
    } catch {
      setMyItemsError('Không hủy được yêu cầu. Vui lòng thử lại.');
    } finally {
      setCancelingRequestId('');
    }
  };

  // Hạn đẩy của bài đang chờ xác nhận gỡ, chỉ khi còn đang đẩy (so với giờ hiện tại để hiển thị cảnh báo).
  const removeConfirmItem = myItems.find((entry) => entry.id === removeConfirmId);
  const removeConfirmBoostedUntil =
    removeConfirmItem?.boostedUntil && Date.parse(removeConfirmItem.boostedUntil) > Date.now()
      ? removeConfirmItem.boostedUntil
      : null;
  const withdrawingReviewRequest = removeConfirmItem?.status === 'PENDING_REVIEW';

  // Số Credit còn thiếu so với phí BE báo; chỉ để hiển thị, việc trừ tiền và kiểm số dư thật vẫn ở BE.
  const creditShortage =
    feeQuote && wallet && feeQuote.fee > wallet.available ? feeQuote.fee - wallet.available : 0;

  // POST /boost bị từ chối: thiếu Credit thì báo theo phí; lý do khác thì tải lại báo giá để popup có đủ mốc mới nhất
  // (vd suất sớm nhất trống lúc nào). Báo giá mới lại cho phép (vừa có suất) thì hiện nguyên thông điệp backend.
  const showBoostRejection = async (itemId: number, apiError: ApiError) => {
    const fallback = { code: apiError.code ?? null, message: apiError.message || 'Không đẩy được bài đăng.' };
    if (apiError.code === WALLET_INSUFFICIENT_BALANCE) {
      setBoostFailure(fallback);
      return;
    }
    try {
      const latestQuote = await itemApi.getBoostQuote(itemId);
      setBoostQuote(latestQuote);
      setBoostFailure(latestQuote.allowed ? fallback : null);
    } catch {
      setBoostFailure(fallback);
    }
  };

  const confirmListingFeeAction = async () => {
    if (!listingFeeAction || listingFeeInFlight.current) return;
    const { item, type } = listingFeeAction;
    const itemId = Number(item.id);
    if (!Number.isSafeInteger(itemId)) return;
    listingFeeInFlight.current = true;
    setListingFeeError('');
    setListingFeeNeedsTopUp(false);
    setListingFeeNotice('');
    if (type === 'renew') setRenewingItemId(item.id);
    else setBoostingItemId(item.id);
    try {
      if (type === 'renew') {
        const renewed = await itemApi.renewItem(itemId);
        setMyItems((current) =>
          current.map((entry) =>
            entry.id === item.id ? { ...entry, expiresAt: renewed.expireAt } : entry,
          ),
        );
        setListingFeeNotice(
          renewed.fee > 0
            ? `Đã gia hạn bài và trừ ${renewed.fee} Credit.`
            : 'Đã gia hạn bài miễn phí.',
        );
      } else {
        const boosted = await itemApi.boostItem(itemId);
        // Mốc cuối đợt và mốc được đẩy lại lấy từ báo giá vừa xác nhận (backend tính cùng công thức với lần đẩy).
        setMyItems((current) =>
          current.map((entry) =>
            entry.id === item.id
              ? {
                  ...entry,
                  boostedUntil: boosted.boostedUntil,
                  boostChainEndsAt: boostQuote?.chainEndsAt ?? entry.boostChainEndsAt,
                  boostCooldownUntil: boostQuote?.cooldownUntil ?? entry.boostCooldownUntil,
                }
              : entry,
          ),
        );
        toast.success(
          `Đã đẩy bài đến ${formatDateTime(boosted.boostedUntil)}. Số dư: ${boosted.creditBalance} Credit.`,
        );
      }
      refreshWallet();
      setListingFeeAction(null);
    } catch (error) {
      const apiError = error as ApiError;
      if (type === 'boost') {
        await showBoostRejection(itemId, apiError);
        return;
      }
      const insufficientCredit = apiError.code === WALLET_INSUFFICIENT_BALANCE;
      setListingFeeNeedsTopUp(insufficientCredit);
      setListingFeeError(
        insufficientCredit
          ? // B19: cùng câu với lỗi WALLET_INSUFFICIENT_BALANCE của backend.
            'Số dư Credit khả dụng không đủ. Vui lòng nạp thêm Credit.'
          : apiError.message ||
              `Không ${type === 'renew' ? 'gia hạn' : 'đẩy'} được bài đăng. Vui lòng thử lại.`,
      );
    } finally {
      listingFeeInFlight.current = false;
      setRenewingItemId('');
      setBoostingItemId('');
    }
  };

  const selectApiRequest = async (request: ItemRequest) => {
    if (!currentUserId || selectInFlight.current || request.status !== 'PENDING') return;
    const numericRequestId = Number(request.id.replace(/^api_req_/, ''));
    const numericItemId = Number(request.itemId);
    if (!Number.isSafeInteger(numericRequestId) || !Number.isSafeInteger(numericItemId)) {
      setAcceptError('Yêu cầu hoặc bài đăng không hợp lệ.');
      return;
    }

    selectInFlight.current = true;
    setSelectingRequestId(request.id);
    setAcceptError('');
    setAcceptNeedsTopUp(false);
    setSelectNotice('');
    try {
      const selected = await requestApi.select(numericRequestId, currentUserId, request.conversionFee);
      setApiRequestsByItem((current) => ({
        ...current,
        [request.itemId]: (current[request.itemId] ?? []).map((entry) =>
          entry.id === request.id ? toFeItemRequest(selected) : entry,
        ),
      }));
      // Chọn người có thể làm backend trừ phí chuyển sang Trao đổi, nên tải lại số dư ví.
      refreshWallet();

      try {
        const [categories, areas, requests, item] = await Promise.all([
          catalogApi.categories(),
          catalogApi.areas(),
          requestApi.forItem(numericItemId, currentUserId),
          itemApi.detail(numericItemId),
        ]);
        setApiRequestsByItem((current) => ({
          ...current,
          [request.itemId]: requests.map((entry) => toFeItemRequest(entry)),
        }));
        const mappedItem = toFeItem(item, toCategoryNameMap(categories), toAreaNameMap(areas));
        setMyItems((current) =>
          current.map((entry) => (entry.id === request.itemId ? mappedItem : entry)),
        );
      } catch {
        setSelectNotice('Đã chọn người nhận, nhưng chưa thể cập nhật đầy đủ trạng thái mới nhất.');
      }
      setAcceptConfirmId('');
    } catch (error) {
      const apiError = error as ApiError;
      const fee = updatedConversionFee(apiError);
      if (fee !== null) {
        setApiRequestsByItem((current) => ({
          ...current,
          [request.itemId]: (current[request.itemId] ?? []).map((entry) => ({ ...entry, conversionFee: fee })),
        }));
        setAcceptError(conversionFeeChangedMessage);
        return;
      }
      if (apiError.code === WALLET_INSUFFICIENT_BALANCE) {
        setAcceptNeedsTopUp(true);
        return;
      }
      setAcceptError('Không chọn được người nhận. Vui lòng làm mới dữ liệu và thử lại.');
    } finally {
      selectInFlight.current = false;
      setSelectingRequestId('');
    }
  };

  const allReceivedRequests = Object.values(apiRequestsByItem).flat();
  const itemsWaitingForChoice = myItems.filter((item) => {
    const requests = apiRequestsByItem[item.id] ?? [];
    return (
      requests.some((request) => request.status === 'PENDING') &&
      !requests.some((request) => canChat(request.status))
    );
  });
  const pendingRequestCount = itemsWaitingForChoice.reduce(
    (total, item) =>
      total +
      (apiRequestsByItem[item.id] ?? []).filter((request) => request.status === 'PENDING').length,
    0,
  );
  const awaitingScheduleCount = new Set(
    [...apiSentRequests, ...allReceivedRequests]
      .filter((request) => request.status === 'RESERVED' || request.status === 'AWAITING_LOGISTICS')
      .map((request) => request.id),
  ).size;
  const sentSelectedCount = apiSentRequests.filter((request) => canChat(request.status)).length;
  const sentPendingCount = apiSentRequests.filter((request) => request.status === 'PENDING').length;
  const filteredItems = myItems.filter((item) =>
    matchesItemActivityStatus(item, itemStatusFilter, apiRequestsByItem[item.id] ?? []),
  );
  const filteredSentRequests = apiSentRequests.filter((request) =>
    matchesSentRequestActivityStatus(request, sentStatusFilter),
  );
  const activeStatusFilter = tab === 'items' ? itemStatusFilter : sentStatusFilter;
  const activeStatusOptions =
    tab === 'items' ? itemActivityStatusOptions : sentRequestActivityStatusOptions;
  const activeResultCount = tab === 'items' ? filteredItems.length : filteredSentRequests.length;
  const pageNotice = (location.state as { notice?: string } | null)?.notice;

  return (
    <div className="page-shell">
      <PageHeader
        title="Hoạt động"
        description="Quản lý bài đăng và chọn người nhận ở đây. Sau khi chọn, hẹn lịch và bàn giao diễn ra trong Tin nhắn."
      />
      <div className="space-y-3 empty:hidden [&:not(:empty)]:mb-6">
        {pageNotice ? <Alert tone="success">{pageNotice}</Alert> : null}
        {editNotice ? <Alert tone="warning">{editNotice}</Alert> : null}
        {listingFeeNotice ? <Alert tone="success">{listingFeeNotice}</Alert> : null}
        {removeNotice ? <Alert tone="warning">{removeNotice}</Alert> : null}
        {deepLinkNotice ? <Alert tone="warning">{deepLinkNotice}</Alert> : null}
        {selectNotice ? <Alert tone="warning">{selectNotice}</Alert> : null}
      </div>

      {!myItemsLoading && !myItemsError ? (
        <section aria-label="Việc cần bạn xử lý" className="mb-7 grid gap-3 md:grid-cols-3">
          <button
            type="button"
            onClick={() => setTab('items')}
            className="flex flex-col gap-1 rounded-lg border border-primary-fixed bg-white px-4 py-4 text-left transition hover:bg-primary-faint"
          >
            <span className="text-xs font-semibold text-text-secondary">Chờ bạn chọn người</span>
            <span className="text-2xl font-bold tabular-nums text-primary">
              {itemsWaitingForChoice.length} bài
            </span>
            <span className="text-xs leading-5 text-text-muted">
              {pendingRequestCount
                ? `${pendingRequestCount} người đang xin.`
                : 'Chưa có ai đang chờ bạn chọn.'}
            </span>
          </button>
          <Link
            to="/messages"
            className="flex flex-col gap-1 rounded-lg border border-secondary-fixed bg-white px-4 py-4 transition hover:bg-secondary-soft"
          >
            <span className="text-xs font-semibold text-text-secondary">
              Giao dịch chờ chốt lịch
            </span>
            <span className="text-2xl font-bold tabular-nums text-secondary-hover">
              {awaitingScheduleCount} giao dịch
            </span>
            <span className="text-xs leading-5 text-text-muted">
              Mở Tin nhắn để hẹn lịch giao nhận.
            </span>
          </Link>
          <button
            type="button"
            onClick={() => setTab('sent')}
            className="flex flex-col gap-1 rounded-lg border border-border bg-white px-4 py-4 text-left transition hover:bg-surface-low"
          >
            <span className="text-xs font-semibold text-text-secondary">Yêu cầu bạn đã gửi</span>
            <span className="text-2xl font-bold tabular-nums">
              {apiSentRequests.length} yêu cầu
            </span>
            <span className="text-xs leading-5 text-text-muted">
              {sentSelectedCount} đã được chọn, {sentPendingCount} đang chờ chủ bài.
            </span>
          </button>
        </section>
      ) : null}

      <div className="mb-5 flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
        <div
          role="tablist"
          aria-label="Danh sách"
          className="inline-flex w-full gap-1 rounded-lg bg-surface-low p-1 sm:w-auto"
        >
          {(
            [
              ['items', `Bài của tôi (${filteredItems.length})`],
              ['sent', `Yêu cầu tôi đã gửi (${filteredSentRequests.length})`],
              ['complaints', 'Khiếu nại và Báo cáo'],
            ] as const
          ).map(([value, label]) => (
            <button
              key={value}
              type="button"
              role="tab"
              aria-selected={tab === value}
              onClick={() => setTab(value)}
              className={`min-h-11 flex-1 rounded-md px-4 text-sm font-semibold transition sm:flex-none ${tab === value ? 'bg-white text-primary shadow-sm' : 'text-text-muted hover:text-text-primary'}`}
            >
              {label}
            </button>
          ))}
        </div>
        {/* Tab Khiếu nại và Báo cáo có hai danh sách riêng, không dùng chung bộ lọc trạng thái bài/yêu cầu. */}
        {tab === 'complaints' ? null : (
        <div className="flex w-full items-center justify-between gap-3 sm:w-auto sm:justify-end">
          <span className="shrink-0 text-xs text-text-muted">{activeResultCount} kết quả</span>
          <div className="w-full sm:w-auto">
            <Select
              aria-label={`Lọc trạng thái ${tab === 'items' ? 'bài của tôi' : 'yêu cầu đã gửi'}`}
              value={activeStatusFilter}
              className="w-full sm:w-[190px]"
              onChange={(event) => {
                const filter = event.target.value as ActivityStatusFilter;
                if (tab === 'items') setItemStatusFilter(filter);
                else setSentStatusFilter(filter);
              }}
            >
              {activeStatusOptions.map((option) => (
                <option key={option.value} value={option.value}>
                  {option.label}
                </option>
              ))}
            </Select>
          </div>
        </div>
        )}
      </div>

      {tab === 'complaints' ? (
        <ActivitiesComplaints />
      ) : myItemsLoading ? (
        <SkeletonRows rows={4} label="Đang tải hoạt động" />
      ) : myItemsError ? (
        <EmptyState
          title="Không tải được dữ liệu"
          text={myItemsError}
          action={
            <Button variant="outline" onClick={() => setItemsReloadKey((key) => key + 1)}>
              Thử lại
            </Button>
          }
        />
      ) : tab === 'items' ? (
        filteredItems.length ? (
          <div className="space-y-4">
            {filteredItems.map((item) => {
              const apiItem = /^\d+$/.test(item.id);
              const canEdit = ['PENDING_REVIEW', 'APPROVED', 'REJECTED'].includes(item.status);
              // Bài đang tạm ẩn (U04) không gia hạn hay đẩy được cho tới khi Admin xem xét xong.
              const canUseListingFee = apiItem && item.status === 'APPROVED' && !item.hidden;
              const canBoost =
                canUseListingFee &&
                item.categoryId !== undefined &&
                boostableCategoryIds.includes(item.categoryId);
              const canRemove = !['RESERVED', 'TRADED', 'EXPIRED', 'removed'].includes(item.status);
              const itemRequests = apiRequestsByItem[item.id] ?? [];
              const pendingRequests = itemRequests.filter(
                (request) => request.status === 'PENDING',
              );
              const chosenRequest = itemRequests.find((request) => canChat(request.status));
              const hasAcceptedRequest = itemRequests.some(
                (request) => request.status === 'RESERVED',
              );
              const summary = itemSummary(item, pendingRequests.length, chosenRequest);
              // "Đang đẩy · còn ..." hoặc "Được đẩy lại từ ..."; các mốc lấy từ API, chỉ đếm ngược để hiển thị.
              const boostStatus = boostStatusLines(item, Date.now());
              const open = requestsItemId === item.id;
              return (
                <article
                  key={item.id}
                  className="overflow-hidden rounded-lg bg-white ring-1 ring-border/80"
                >
                  <div className="grid grid-cols-[96px_minmax(0,1fr)] gap-4 p-4 sm:grid-cols-[140px_minmax(0,1fr)] sm:gap-5">
                    <Link
                      to={`/items/${item.id}`}
                      className="block self-start overflow-hidden rounded-md bg-surface-container"
                    >
                      <ItemImage
                        src={item.images[0]}
                        alt={item.title}
                        className="aspect-[4/3] w-full object-cover"
                      />
                    </Link>
                    <div className="min-w-0 space-y-2.5">
                      <div className="flex flex-wrap items-center gap-2">
                        <TypeBadge type={item.type} />
                        {item.hidden ? (
                          <span className="inline-flex whitespace-nowrap rounded-sm bg-warning-soft px-2 py-1 text-2xs font-semibold text-warning">
                            Đang tạm ẩn
                          </span>
                        ) : (
                          <StatusBadge status={item.status} />
                        )}
                        <span className="text-xs text-text-muted">
                          {item.district}
                          {item.expiresAt
                            ? ` · hết hạn ${new Date(item.expiresAt).toLocaleDateString('vi-VN')}`
                            : ''}
                        </span>
                      </div>
                      <Link
                        to={`/items/${item.id}`}
                        className="block truncate text-base font-bold transition hover:text-link"
                      >
                        {item.title}
                      </Link>
                      {item.hidden ? (
                        <p className="text-sm leading-6 text-warning">
                          {item.hiddenReason?.trim() ||
                            'Bài đang tạm ẩn khỏi Tìm đồ.'}
                        </p>
                      ) : null}
                      <p className="text-sm leading-6">
                        <strong>{summary.headline}</strong>{' '}
                        <span className="text-text-secondary">{summary.detail}</span>
                      </p>
                      {boostStatus ? (
                        <div className="text-xs leading-5">
                          <p className="font-semibold text-primary">{boostStatus.main}</p>
                          {boostStatus.extra ? (
                            <p className="text-text-muted">{boostStatus.extra}</p>
                          ) : null}
                        </div>
                      ) : null}
                      <div className="flex flex-wrap items-center gap-2">
                        {itemRequests.length ? (
                          <Button
                            size="sm"
                            variant={
                              pendingRequests.length && !chosenRequest ? 'primary' : 'outline'
                            }
                            aria-expanded={open}
                            onClick={() => setRequestsItemId(open ? '' : item.id)}
                          >
                            {open ? 'Ẩn yêu cầu' : `Xem ${itemRequests.length} yêu cầu`}
                          </Button>
                        ) : null}
                        {chosenRequest ? (
                          <Link to={`/requests/${chosenRequest.id.replace(/^api_req_/, '')}`}>
                            <Button size="sm">Mở cuộc trò chuyện</Button>
                          </Link>
                        ) : null}
                        <div className="grid w-full grid-cols-2 gap-2 sm:grid-cols-4">
                          <Button
                            size="sm"
                            variant="outline"
                            className="w-full"
                            disabled={!canEdit}
                            onClick={() => void openEditor(item)}
                          >
                            Sửa bài
                          </Button>
                          <Button
                            size="sm"
                            variant="outline"
                            className="w-full"
                            disabled={!canUseListingFee || Boolean(renewingItemId || boostingItemId)}
                            onClick={() => {
                              setListingFeeError('');
                              setListingFeeNeedsTopUp(false);
                              setListingFeeAction({ type: 'renew', item });
                            }}
                          >
                            {renewingItemId === item.id ? 'Đang gia hạn...' : 'Gia hạn'}
                          </Button>
                          <Button
                            size="sm"
                            variant="outline"
                            className="w-full"
                            disabled={!canBoost || Boolean(renewingItemId || boostingItemId)}
                            onClick={() => {
                              setListingFeeError('');
                              setListingFeeNeedsTopUp(false);
                              setListingFeeAction({ type: 'boost', item });
                            }}
                          >
                            {boostingItemId === item.id ? 'Đang đẩy...' : 'Đẩy bài'}
                          </Button>
                          <Button
                            size="sm"
                            variant="outline"
                            className="w-full !border-error/25 !text-error/80 hover:!border-error/40 hover:!bg-error-soft hover:!text-error"
                            disabled={!canRemove || removingItemId === item.id}
                            onClick={() => setRemoveConfirmId(item.id)}
                          >
                            {item.status === 'PENDING_REVIEW'
                              ? 'Thu hồi yêu cầu đăng bài'
                              : item.status === 'APPROVED'
                                ? 'Gỡ bài đăng'
                                : 'Gỡ bài'}
                          </Button>
                        </div>
                      </div>
                      {lockNote(item, canBoost) ? (
                        <p className="text-xs leading-5 text-text-muted">
                          {lockNote(item, canBoost)}
                        </p>
                      ) : null}
                    </div>
                  </div>
                  {open ? (
                    <RequestPanel
                      itemStatus={item.status}
                      hasAcceptedRequest={hasAcceptedRequest}
                      itemRequests={itemRequests}
                      areas={editAreas}
                      allowAccept={Boolean(currentUserId)}
                      onAccept={(requestId) => {
                        setAcceptError('');
                        setAcceptNeedsTopUp(false);
                        setAcceptConfirmId(requestId);
                      }}
                    />
                  ) : null}
                </article>
              );
            })}
          </div>
        ) : (
          <EmptyState
            title={myItems.length ? 'Không có bài phù hợp' : 'Bạn chưa đăng món nào'}
            text={
              myItems.length
                ? 'Thử chọn trạng thái khác để xem các bài còn lại.'
                : 'Đăng món đầu tiên để bắt đầu chia sẻ với cộng đồng.'
            }
            action={
              myItems.length ? undefined : (
                <Link to="/post">
                  <Button className="bronze-action">Đăng tin</Button>
                </Link>
              )
            }
          />
        )
      ) : (
        <SentRequestList
          itemRequests={filteredSentRequests}
          totalCount={apiSentRequests.length}
          items={myItems}
          onOfferedItemUpdated={(updated) =>
            setApiSentRequests((current) =>
              current.map((entry) =>
                entry.id === `api_req_${updated.id}` ? toFeItemRequest(updated, user.id) : entry,
              ),
            )
          }
          cancelingRequestId={cancelingRequestId}
          onCancel={(requestId) => void cancelApiRequest(requestId)}
        />
      )}

      {editingId ? (
        <div className="fixed inset-0 z-40 grid place-items-end bg-black/45 sm:place-items-center sm:p-4">
          <div className="max-h-[calc(100dvh-2rem)] w-full overflow-y-auto rounded-t-xl bg-white p-5 shadow-lg sm:max-w-lg sm:rounded-xl sm:p-6">
            <h2 className="text-xl font-bold">Chỉnh sửa bài đăng</h2>
            <p className="mt-1 text-sm text-text-muted">Bài sẽ chờ duyệt lại sau khi lưu.</p>
            {/^[0-9]+$/.test(editingId) ? (
              <div className="mt-4">
                {editQuoteLoading ? <Alert>Đang tải báo giá chỉnh sửa...</Alert> : null}
                {editQuoteError ? <Alert tone="error">{editQuoteError}</Alert> : null}
                {editQuote ? (
                  <Alert tone={editQuote.free ? 'success' : 'warning'}>
                    {editQuote.free
                      ? `Lượt sửa này miễn phí. ${getEditQuoteReasonLabel(editQuote.reason)}.`
                      : `Sửa bài sẽ giữ ${editQuote.amount} Credit. ${getEditQuoteReasonLabel(editQuote.reason)}.`}
                  </Alert>
                ) : null}
                {editQuoteNeedsTopUp ? (
                  <Link className="mt-3 inline-block" to="/credit">
                    <Button>Nạp Credit</Button>
                  </Link>
                ) : null}
              </div>
            ) : null}
            {apiEditingItem ? (
              <EditItemForm
                key={apiEditingItem.id}
                item={apiEditingItem}
                categories={editCategories}
                areas={editAreas}
                disabled={editSaving || editQuoteLoading}
                onCancel={() => setEditingId('')}
                onSave={requestSaveApiItem}
              />
            ) : editQuoteLoading ? null : (
              <div className="mt-6 flex justify-end">
                <Button variant="outline" onClick={() => setEditingId('')}>
                  Hủy
                </Button>
              </div>
            )}
          </div>
        </div>
      ) : null}

      {confirmEditInput && apiEditingItem ? (
        <DialogFrame
          labelledBy="confirm-edit-title"
          onClose={() => setConfirmEditInput(null)}
        >
          <h2 id="confirm-edit-title" className="text-xl font-bold">
            Gửi bản sửa để duyệt lại
          </h2>
          <p className="mt-2 text-sm">
            Bài sẽ tạm ẩn khi chờ duyệt. Thời gian chờ duyệt sẽ được cộng bù vào hạn hiển thị khi bản sửa
            được duyệt. Nếu bản sửa bị từ chối, bài bị gỡ cho tới khi bạn sửa lại.
          </p>
          <ul className="mt-3 list-disc pl-5 text-sm text-text-secondary">
            {apiEditingItem.expireAt ? (
              <li>Hạn hiển thị còn {formatRemaining(apiEditingItem.expireAt, Date.now())}.</li>
            ) : null}
            {apiEditingItem.boostedUntil &&
            new Date(apiEditingItem.boostedUntil).getTime() > Date.now() ? (
              <li>Lượt đẩy đang chạy còn {formatRemaining(apiEditingItem.boostedUntil, Date.now())}.</li>
            ) : null}
          </ul>
          <div className="mt-5 flex justify-end gap-2">
            <Button variant="outline" onClick={() => setConfirmEditInput(null)}>
              Xem lại
            </Button>
            <Button
              onClick={() => {
                const input = confirmEditInput;
                setConfirmEditInput(null);
                void saveApiItem(input);
              }}
            >
              Gửi duyệt lại
            </Button>
          </div>
        </DialogFrame>
      ) : null}

      {listingFeeAction?.type === 'boost' ? (
        // Hộp đẩy bài rộng (xl) để chia hai cột, cả nội dung nằm gọn một màn hình không phải cuộn.
        <DialogFrame
          size="xl"
          labelledBy="listing-fee-confirm-title"
          busy={Boolean(boostingItemId)}
          onClose={() => setListingFeeAction(null)}
        >
          <BoostDialogBody
            titleId="listing-fee-confirm-title"
            itemTitle={listingFeeAction.item.title}
            loading={feeQuoteLoading}
            quote={boostQuote}
            boostDays={boostDays}
            failure={boostFailure}
            busy={Boolean(boostingItemId)}
            onConfirm={() => void confirmListingFeeAction()}
            onCancel={() => setListingFeeAction(null)}
            onRenew={() => {
              setListingFeeError('');
              setListingFeeNeedsTopUp(false);
              setListingFeeAction({ type: 'renew', item: listingFeeAction.item });
            }}
          />
        </DialogFrame>
      ) : listingFeeAction ? (
        <DialogFrame
          labelledBy="listing-fee-confirm-title"
          busy={Boolean(renewingItemId || boostingItemId)}
          onClose={() => setListingFeeAction(null)}
        >
          <h2 id="listing-fee-confirm-title" className="text-xl font-bold">
            {listingFeeAction.type === 'renew' ? 'Xác nhận gia hạn bài' : 'Xác nhận đẩy bài'}
          </h2>
          <p className="mt-2 text-sm font-semibold">{listingFeeAction.item.title}</p>
          {feeQuoteLoading ? (
            <p className="mt-2 text-sm leading-6 text-text-muted">Đang tính phí...</p>
          ) : feeQuote ? (
            <div className="mt-2 text-sm leading-6 text-text-muted">
              <p>
                {feeQuote.fee > 0 ? `Phí: ${feeQuote.fee} Credit. Phí không hoàn lại.` : 'Miễn phí'}
              </p>
              <p className="mt-1 text-text-primary">
                <strong>
                  {listingFeeAction.type === 'renew' ? 'Hạn hiển thị mới' : 'Hạn đẩy mới'}:
                </strong>{' '}
                {new Date(feeQuote.newDeadline).toLocaleString('vi-VN')}
              </p>
            </div>
          ) : (
            <p className="mt-2 text-sm leading-6 text-text-muted">
              Không tải được báo giá. Vui lòng đóng hộp thoại và thử lại.
            </p>
          )}
          {feeQuote && !feeQuote.allowed ? (
            <div className="mt-4">
              <Alert tone="warning">
                {feeQuote.reason || 'Thao tác này hiện chưa thể thực hiện.'}
              </Alert>
            </div>
          ) : null}
          {creditShortage > 0 ? (
            <div className="mt-4">
              <Alert tone="warning">{`Số dư Credit khả dụng không đủ. Còn thiếu ${creditShortage} Credit.`}</Alert>
              <Link className="mt-3 inline-block" to="/credit">
                <Button>Nạp Credit</Button>
              </Link>
            </div>
          ) : null}
          {listingFeeError ? (
            <div className="mt-4">
              <Alert tone="error">{listingFeeError}</Alert>
              {listingFeeNeedsTopUp ? (
                <Link className="mt-3 inline-block" to="/credit">
                  <Button>Nạp Credit</Button>
                </Link>
              ) : null}
            </div>
          ) : null}
          <div className="mt-6 flex justify-end gap-2">
            <Button
              variant="outline"
              disabled={Boolean(renewingItemId || boostingItemId)}
              onClick={() => setListingFeeAction(null)}
            >
              Hủy
            </Button>
            <Button
              disabled={
                Boolean(renewingItemId || boostingItemId) ||
                feeQuoteLoading ||
                !feeQuote ||
                !feeQuote.allowed ||
                creditShortage > 0
              }
              onClick={() => void confirmListingFeeAction()}
            >
              {renewingItemId || boostingItemId ? 'Đang xử lý...' : 'Xác nhận'}
            </Button>
          </div>
        </DialogFrame>
      ) : null}

      {removeConfirmId ? (
        <DialogFrame>
          <h2 className="text-xl font-bold">
            {withdrawingReviewRequest ? 'Thu hồi yêu cầu đăng bài?' : 'Gỡ bài đăng?'}
          </h2>
          <p className="mt-2 text-sm leading-6 text-text-muted">
            {withdrawingReviewRequest
              ? 'Yêu cầu sẽ được thu hồi và bài bị gỡ khỏi hệ thống. Phí đang giữ sẽ được nhả. Các yêu cầu đang chờ (nếu có) sẽ bị hủy.'
              : 'Bài đăng sẽ không còn hiển thị với người dùng khác.'}
          </p>
          {/* Chủ bài tự gỡ thì backend không gửi thông báo dừng đẩy, nên đây là nơi duy nhất người dùng được biết. */}
          {removeConfirmBoostedUntil ? (
            <div className="mt-4">
              <Alert tone="warning">
                {`Bài đang được đẩy tới ${formatDateTime(removeConfirmBoostedUntil)}. Gỡ bài sẽ mất thời gian đẩy còn lại và không được hoàn phí.`}
              </Alert>
            </div>
          ) : null}
          <div className="mt-6 flex justify-end gap-2">
            <Button
              variant="outline"
              disabled={Boolean(removingItemId)}
              onClick={() => setRemoveConfirmId('')}
            >
              Hủy
            </Button>
            <Button
              variant="danger"
              disabled={Boolean(removingItemId)}
              onClick={() => void removeApiItem(removeConfirmId)}
            >
              {removingItemId
                ? withdrawingReviewRequest
                  ? 'Đang thu hồi...'
                  : 'Đang gỡ...'
                : withdrawingReviewRequest
                  ? 'Xác nhận thu hồi'
                  : 'Xác nhận gỡ'}
            </Button>
          </div>
        </DialogFrame>
      ) : null}

      {acceptRequest && acceptItem && acceptRequesterName ? (
        <DialogFrame>
          <h2 className="text-xl font-bold">Xác nhận chọn người</h2>
          <p className="mt-2 text-sm leading-6 text-text-muted">
            {selectionQuestion(
              requestOfferLabel(acceptRequest),
              acceptRequesterName,
              acceptItem.title,
              acceptRequest.offeredItemTitle ?? 'món được đề nghị',
            )}
          </p>
          <OfferConversionWarning conversion={acceptConversion} />
          <div className="mt-3 rounded-md bg-surface-low p-3">
            <p className="text-xs font-semibold text-text-muted">Thông tin người nhận:</p>
            <div className="mt-1 flex flex-wrap items-center justify-between gap-2">
              <strong className="text-sm">{acceptRequesterName}</strong>
              <ReputationBadge
                trustStars={acceptRequest.requesterTrustStars}
                rank={acceptRequest.requesterRank}
              />
            </div>
          </div>
          {acceptError ? (
            <div className="mt-3 rounded-md bg-warning-soft p-3 text-xs leading-5 text-warning">
              {acceptError}
            </div>
          ) : null}
          {acceptNeedsTopUp ? (
            <ConversionTopUpNotice fee={acceptConversion?.to === 'SWAP' ? acceptConversion.fee : null} />
          ) : null}
          <div className="mt-6 flex justify-end gap-2">
            <Button
              variant="outline"
              disabled={selectingRequestId === acceptRequest.id}
              onClick={() => {
                setAcceptError('');
                setAcceptNeedsTopUp(false);
                setAcceptConfirmId('');
              }}
            >
              Hủy
            </Button>
            <Button
              disabled={selectingRequestId === acceptRequest.id}
              onClick={() => {
                void selectApiRequest(acceptApiRequest ?? acceptRequest);
              }}
            >
              {selectingRequestId === acceptRequest.id ? 'Đang chọn...' : 'Xác nhận'}
            </Button>
          </div>
        </DialogFrame>
      ) : null}
    </div>
  );
}

function EditItemForm({
  item,
  categories,
  areas,
  disabled,
  onCancel,
  onSave,
}: {
  item: ItemResponse;
  categories: CategoryResponse[];
  areas: AreaOption[];
  disabled: boolean;
  onCancel: () => void;
  onSave: (input: UpdateItemRequest) => Promise<void>;
}) {
  const [title, setTitle] = useState(item.title);
  const [description, setDescription] = useState(item.description);
  const [desiredItem, setDesiredItem] = useState(item.desiredItem ?? '');
  const [referencePrice, setReferencePrice] = useState(item.referencePrice?.toString() ?? '');
  const [categoryId, setCategoryId] = useState(item.categoryId);
  const [selectedCondition, setCondition] = useState<ApiCondition>(item.condition);
  const [defectNote, setDefectNote] = useState(item.defectNote ?? '');
  const [brand, setBrand] = useState(item.brand ?? '');
  const [areaId, setAreaId] = useState(item.areaId);
  const [images, setImages] = useState(item.images);
  const [newImages, setNewImages] = useState<Array<{ file: File; preview: string }>>([]);
  const [defectImages, setDefectImages] = useState(item.defectImages ?? []);
  const [newDefectImages, setNewDefectImages] = useState<Array<{ file: File; preview: string }>>(
    [],
  );
  const [operatingStatus, setOperatingStatus] = useState<OperatingStatus | ''>(
    item.operatingStatus ?? '',
  );
  const [categoryAttributes, setCategoryAttributes] = useState<CategoryAttributeResponse[]>([]);
  const [attributesLoading, setAttributesLoading] = useState(false);
  const [attributesError, setAttributesError] = useState('');
  const [errors, setErrors] = useState<EditFormErrors>({});
  const [uploading, setUploading] = useState(false);
  const [uploadError, setUploadError] = useState('');
  const totalImageCount = images.length + newImages.length;
  const totalDefectImageCount = defectImages.length + newDefectImages.length;
  const sortedCategoryAttributes = [...categoryAttributes].sort(
    (left, right) => left.sortOrder - right.sortOrder || left.id - right.id,
  );
  const operatingStatusAttribute = sortedCategoryAttributes.find(
    (attribute) =>
      attribute.dataType === 'SELECT' &&
      ['NORMAL', 'PARTIAL', 'NOT_WORKING'].every((option) => attribute.options.includes(option)),
  );
  const operatingStatusRequired = operatingStatusAttribute?.required ?? false;
  const operatingStatusOptions = operatingStatusAttribute?.options.filter(isOperatingStatus) ?? [];
  const requiresDefect = Boolean(operatingStatusAttribute && operatingStatus && operatingStatus !== 'NORMAL');
  const condition = requiresDefect ? 'DEFECTIVE' : selectedCondition;
  const formDisabled = disabled || uploading;

  useEffect(() => {
    let active = true;
    setAttributesLoading(true);
    setAttributesError('');
    catalogApi
      .categoryAttributes(categoryId)
      .then((response) => {
        if (active) setCategoryAttributes(response);
      })
      .catch(() => {
        if (!active) return;
        setCategoryAttributes([]);
        setAttributesError('Không tải được thông tin bổ sung của danh mục.');
      })
      .finally(() => {
        if (active) setAttributesLoading(false);
      });
    return () => {
      active = false;
    };
  }, [categoryId]);

  const validate = () => {
    const nextErrors: EditFormErrors = {};
    if (!categories.some((category) => category.id === categoryId)) {
      nextErrors.category = 'Danh mục này đã ngưng, vui lòng chọn mục khác.';
    }
    if (!areas.some((area) => area.id === areaId)) {
      nextErrors.area = 'Khu vực này đã ngưng, vui lòng chọn mục khác.';
    }
    if (!title.trim()) nextErrors.title = 'Vui lòng nhập tiêu đề.';
    else if (title.trim().length > 150) nextErrors.title = 'Tiêu đề tối đa 150 ký tự.';
    if (referencePrice && parseReferencePrice(referencePrice) === undefined) {
      nextErrors.referencePrice = 'Vui lòng nhập giá tham khảo là số nguyên dương.';
    }
    if (!description.trim()) nextErrors.description = 'Vui lòng nhập mô tả.';
    if (item.offerType === 'SWAP' && !desiredItem.trim()) {
      nextErrors.desiredItem = 'Vui lòng nhập món đồ mong muốn.';
    }
    if (brand.trim().length > 80) nextErrors.brand = 'Thương hiệu tối đa 80 ký tự.';
    if (totalImageCount < ITEM_IMAGES_MIN) {
      nextErrors.images = `Vui lòng chọn ít nhất ${ITEM_IMAGES_MIN} ảnh.`;
    } else if (totalImageCount > ITEM_IMAGES_MAX) {
      nextErrors.images = `Chỉ được chọn tối đa ${ITEM_IMAGES_MAX} ảnh.`;
    }
    if (condition === 'DEFECTIVE' && !defectNote.trim()) {
      nextErrors.defectNote = 'Vui lòng mô tả lỗi của món đồ.';
    }
    if (condition === 'DEFECTIVE' && totalDefectImageCount === 0) {
      nextErrors.defectImages = 'Vui lòng chọn ít nhất một ảnh lỗi.';
    }
    if (operatingStatusRequired && !operatingStatus) {
      nextErrors.operatingStatus = 'Vui lòng chọn trạng thái hoạt động.';
    }
    setErrors(nextErrors);
    return Object.keys(nextErrors).length === 0;
  };

  const addImages = async (files: File[]) => {
    setUploadError('');
    if (files.some((file) => !file.type.startsWith('image/'))) {
      setErrors((current) => ({ ...current, images: 'Vui lòng chỉ chọn tệp hình ảnh.' }));
      return;
    }
    if (totalImageCount + files.length > ITEM_IMAGES_MAX) {
      setErrors((current) => ({
        ...current,
        images: `Chỉ được chọn tối đa ${ITEM_IMAGES_MAX} ảnh.`,
      }));
      return;
    }
    try {
      const previews = await Promise.all(files.map(fileToDataUrl));
      setNewImages((current) => [
        ...current,
        ...files.map((file, index) => ({ file, preview: previews[index] })),
      ]);
      const nextCount = totalImageCount + files.length;
      setErrors((current) => ({
        ...current,
        images:
          nextCount < ITEM_IMAGES_MIN ? `Vui lòng chọn ít nhất ${ITEM_IMAGES_MIN} ảnh.` : undefined,
      }));
    } catch {
      setUploadError('Không đọc được ảnh đã chọn. Vui lòng chọn lại.');
    }
  };

  const addDefectImages = async (files: File[]) => {
    setUploadError('');
    if (files.some((file) => !file.type.startsWith('image/'))) {
      setErrors((current) => ({ ...current, defectImages: 'Vui lòng chỉ chọn tệp hình ảnh.' }));
      return;
    }
    try {
      const previews = await Promise.all(files.map(fileToDataUrl));
      setNewDefectImages((current) => [
        ...current,
        ...files.map((file, index) => ({ file, preview: previews[index] })),
      ]);
      setErrors((current) => ({ ...current, defectImages: undefined }));
    } catch {
      setUploadError('Không đọc được ảnh lỗi đã chọn. Vui lòng chọn lại.');
    }
  };

  const submit = async () => {
    if (formDisabled || !validate()) return;
    setUploading(true);
    setUploadError('');
    try {
      const [uploadedImages, uploadedDefectImages] = await Promise.all([
        Promise.all(newImages.map(async ({ file }) => (await mediaApi.upload(file)).url)),
        condition === 'DEFECTIVE'
          ? Promise.all(newDefectImages.map(async ({ file }) => (await mediaApi.upload(file)).url))
          : Promise.resolve([]),
      ]);
      await onSave({
        categoryId,
        areaId,
        offerType: item.offerType,
        title: title.trim(),
        description: description.trim(),
        desiredItem: item.offerType === 'SWAP' ? desiredItem.trim() : null,
        referencePrice: parseReferencePrice(referencePrice),
        condition,
        defectNote: condition === 'DEFECTIVE' ? defectNote.trim() : null,
        brand: brand.trim() || null,
        images: [...images, ...uploadedImages],
        defectImages: condition === 'DEFECTIVE' ? [...defectImages, ...uploadedDefectImages] : [],
        operatingStatus: operatingStatusRequired
          ? operatingStatus || null
          : categoryId === item.categoryId
            ? item.operatingStatus
            : null,
      });
    } catch (caught) {
      const apiError = caught as ApiError;
      setUploadError(apiError.message || 'Không tải được ảnh lên. Vui lòng thử lại.');
    } finally {
      setUploading(false);
    }
  };

  return (
    <form
      className="mt-5 space-y-4"
      onSubmit={(event) => {
        event.preventDefault();
        void submit();
      }}
    >
      <div>
        <Select
          label="Hình thức"
          value={item.offerType}
          disabled
          hint="Hình thức được giữ nguyên khi sửa bài. Muốn đổi, bạn cần đóng bài hiện tại và đăng bài mới."
        >
          <option value="GIVE">Cho tặng</option>
          <option value="SWAP">Trao đổi</option>
        </Select>
      </div>
      {item.offerType === 'SWAP' ? (
        <Field
          label="Món muốn đổi"
          value={desiredItem}
          disabled={formDisabled}
          error={errors.desiredItem}
          onChange={(event) => setDesiredItem(event.target.value)}
        />
      ) : null}
      <Field
        label="Giá tham khảo (đồng)"
        inputMode="numeric"
        value={referencePrice}
        disabled={formDisabled}
        error={errors.referencePrice}
        onChange={(event) => setReferencePrice(event.target.value)}
      />
      <Field
        label="Tên món đồ"
        value={title}
        disabled={formDisabled}
        error={errors.title}
        onChange={(event) => setTitle(event.target.value)}
      />
      <Select
        label="Danh mục"
        error={errors.category}
        value={categoryId}
        disabled={formDisabled}
        onChange={(event) => setCategoryId(Number(event.target.value))}
      >
        {!categories.some((category) => category.id === categoryId) ? (
          <option value={categoryId}>Đã ngưng, vui lòng chọn mục khác</option>
        ) : null}
        {[...categories]
          .sort(
            (left, right) =>
              left.sortOrder - right.sortOrder || left.name.localeCompare(right.name, 'vi'),
          )
          .map((category) => (
            <option key={category.id} value={category.id}>
              {category.name}
            </option>
          ))}
      </Select>
      <Select
        label="Tình trạng"
        value={condition}
        disabled={formDisabled}
        onChange={(event) => setCondition(event.target.value as ApiCondition)}
      >
        {CONDITIONS.map((value) => (
          <option key={value} value={value} disabled={requiresDefect && value !== 'DEFECTIVE'}>
            {conditionLabel[value]}
          </option>
        ))}
      </Select>
      {operatingStatusAttribute ? (
        <div>
          <Select
            label={`${operatingStatusAttribute.name}${operatingStatusRequired ? '' : ' (không bắt buộc)'}`}
            value={operatingStatus}
            disabled={formDisabled}
            hint={requiresDefect ? ELECTRONIC_DEFECT_HINT : undefined}
            onChange={(event) => {
              const status = event.target.value as OperatingStatus | '';
              setOperatingStatus(status);
              if (status && status !== 'NORMAL') setCondition('DEFECTIVE');
              setErrors((current) => ({ ...current, operatingStatus: undefined }));
            }}
          >
            <option value="">Chọn trạng thái hoạt động</option>
            {operatingStatusOptions.map((option) => (
              <option key={option} value={option}>
                {OPERATING_STATUS_LABELS[option]}
              </option>
            ))}
          </Select>
          {errors.operatingStatus ? (
            <span className="mt-1 block text-xs text-error">{errors.operatingStatus}</span>
          ) : null}
        </div>
      ) : null}
      {condition === 'DEFECTIVE' ? (
        <>
          <TextArea
            label="Ghi chú lỗi"
            value={defectNote}
            disabled={formDisabled}
            error={errors.defectNote}
            onChange={(event) => setDefectNote(event.target.value)}
          />
          <ImageEditor
            label="Ảnh lỗi"
            hint="Cần ít nhất một ảnh thể hiện rõ lỗi."
            images={defectImages}
            newImages={newDefectImages}
            disabled={formDisabled}
            error={errors.defectImages}
            onAdd={addDefectImages}
            onRemoveExisting={(index) => {
              setDefectImages((current) => current.filter((_, itemIndex) => itemIndex !== index));
              if (totalDefectImageCount - 1 === 0)
                setErrors((current) => ({
                  ...current,
                  defectImages: 'Vui lòng chọn ít nhất một ảnh lỗi.',
                }));
            }}
            onRemoveNew={(index) => {
              setNewDefectImages((current) =>
                current.filter((_, itemIndex) => itemIndex !== index),
              );
              if (totalDefectImageCount - 1 === 0)
                setErrors((current) => ({
                  ...current,
                  defectImages: 'Vui lòng chọn ít nhất một ảnh lỗi.',
                }));
            }}
          />
        </>
      ) : null}
      <Field
        label="Thương hiệu (không bắt buộc)"
        value={brand}
        disabled={formDisabled}
        error={errors.brand}
        onChange={(event) => setBrand(event.target.value)}
      />
      <Select
        label="Khu vực"
        error={errors.area}
        value={areaId}
        disabled={formDisabled}
        onChange={(event) => setAreaId(Number(event.target.value))}
      >
        {!areas.some((area) => area.id === areaId) ? (
          <option value={areaId}>Đã ngưng, vui lòng chọn mục khác</option>
        ) : null}
        {areas.map((area) => (
          <option key={area.id} value={area.id}>
            {area.label}
          </option>
        ))}
      </Select>
      <TextArea
        label="Mô tả"
        value={description}
        disabled={formDisabled}
        error={errors.description}
        onChange={(event) => setDescription(event.target.value)}
      />
      <DescribeItemSuggestion title={title} disabled={formDisabled} onUse={setDescription} />
      {attributesError ? <p className="text-xs text-error">{attributesError}</p> : null}

      <ImageEditor
        label="Ảnh"
        hint={`Từ ${ITEM_IMAGES_MIN} đến ${ITEM_IMAGES_MAX} ảnh.`}
        images={images}
        newImages={newImages}
        disabled={formDisabled}
        error={errors.images}
        onAdd={addImages}
        onRemoveExisting={(index) => {
          setImages((current) => current.filter((_, itemIndex) => itemIndex !== index));
          const nextCount = totalImageCount - 1;
          setErrors((current) => ({
            ...current,
            images:
              nextCount < ITEM_IMAGES_MIN
                ? `Vui lòng chọn ít nhất ${ITEM_IMAGES_MIN} ảnh.`
                : undefined,
          }));
        }}
        onRemoveNew={(index) => {
          setNewImages((current) => current.filter((_, itemIndex) => itemIndex !== index));
          const nextCount = totalImageCount - 1;
          setErrors((current) => ({
            ...current,
            images:
              nextCount < ITEM_IMAGES_MIN
                ? `Vui lòng chọn ít nhất ${ITEM_IMAGES_MIN} ảnh.`
                : undefined,
          }));
        }}
      />
      {uploadError ? <Alert tone="error">{uploadError}</Alert> : null}
      <div className="flex justify-end gap-2 pt-2">
        <Button type="button" variant="outline" disabled={formDisabled} onClick={onCancel}>
          Hủy
        </Button>
        <Button type="submit" disabled={formDisabled || attributesLoading}>
          {uploading || disabled ? 'Đang lưu...' : 'Lưu thay đổi'}
        </Button>
      </div>
    </form>
  );
}

function ImageEditor({
  label,
  hint,
  images,
  newImages,
  disabled,
  error,
  onAdd,
  onRemoveExisting,
  onRemoveNew,
}: {
  label: string;
  hint: string;
  images: string[];
  newImages: Array<{ file: File; preview: string }>;
  disabled: boolean;
  error?: string;
  onAdd: (files: File[]) => Promise<void>;
  onRemoveExisting: (index: number) => void;
  onRemoveNew: (index: number) => void;
}) {
  return (
    <div>
      <label
        className={`block rounded-lg border border-dashed p-4 text-sm ${error ? 'border-error' : 'border-border'}`}
      >
        <span className="font-semibold">{label}</span>
        <span className="mt-1 block text-xs text-text-muted">{hint}</span>
        {/* Nút tiếng Việt thay cho ô chọn file gốc ("Choose Files") của trình duyệt. */}
        <span
          aria-hidden="true"
          className={`mt-3 inline-flex min-h-11 items-center gap-2 rounded-md border border-border bg-white px-3 font-semibold text-primary ${disabled ? 'opacity-40' : 'cursor-pointer hover:bg-primary-faint'}`}
        >
          <Icon name="image" className="size-4" />
          Chọn ảnh
        </span>
        <input
          className="sr-only"
          type="file"
          accept="image/jpeg,image/png,image/webp"
          multiple
          disabled={disabled}
          onChange={(event) => {
            const files = Array.from(event.target.files ?? []);
            event.currentTarget.value = '';
            void onAdd(files);
          }}
        />
      </label>
      {error ? <span className="mt-1.5 block text-xs text-error">{error}</span> : null}
      {images.length || newImages.length ? (
        <div className="mt-3 grid grid-cols-4 gap-2">
          {images.map((image, index) => (
            <EditableImage
              key={`${image}-${index}`}
              src={image}
              alt={`${label} ${index + 1}`}
              disabled={disabled}
              onRemove={() => onRemoveExisting(index)}
            />
          ))}
          {newImages.map(({ preview }, index) => (
            <EditableImage
              key={`${preview.slice(-16)}-${index}`}
              src={preview}
              alt={`${label} ${images.length + index + 1}`}
              disabled={disabled}
              onRemove={() => onRemoveNew(index)}
            />
          ))}
        </div>
      ) : null}
    </div>
  );
}

function EditableImage({
  src,
  alt,
  disabled,
  onRemove,
}: {
  src: string;
  alt: string;
  disabled: boolean;
  onRemove: () => void;
}) {
  return (
    <div className="relative">
      <ItemImage src={src} alt={alt} className="aspect-square w-full rounded-md object-cover" />
      <button
        type="button"
        aria-label="Xóa ảnh"
        disabled={disabled}
        onClick={onRemove}
        className="absolute right-1 top-1 grid size-8 place-items-center rounded-full bg-white text-error shadow-sm transition hover:bg-error-soft"
      >
        <Icon name="close" className="size-3" />
      </button>
    </div>
  );
}

// Lấy chữ cái đầu của 2 từ cuối trong họ tên, ví dụ "Nguyễn Văn B" → "VB".
function nameInitials(name: string): string {
  const words = name.trim().split(/\s+/);
  const lastTwoWords = words.slice(-2);
  return lastTwoWords
    .map((word) => word.charAt(0))
    .join('')
    .toUpperCase();
}

// Backend có thể không trả tên người gửi yêu cầu nên cần tên dự phòng để không hiện ô trống.
function requesterDisplayName(request: ItemRequest): string {
  return request.requesterName?.trim() || 'Người dùng';
}

/** Câu tóm tắt tình trạng của một bài: đang có bao nhiêu người xin, đã chọn ai, hay đang chờ duyệt. */
function itemSummary(item: Item, pendingCount: number, chosenRequest?: ItemRequest) {
  const status = item.status.toUpperCase();
  if (chosenRequest) {
    return {
      headline: `Đã chọn ${requesterDisplayName(chosenRequest)}.`,
      detail:
        chosenRequest.status === 'COMPLETED'
          ? 'Giao dịch đã hoàn tất.'
          : 'Hẹn lịch và bàn giao trong Tin nhắn.',
    };
  }
  if (status === 'PENDING_REVIEW')
    return {
      headline: 'Yêu cầu đăng bài đang chờ quản trị viên xét duyệt.',
      detail: 'Bài chưa hiển thị với người khác.',
    };
  if (status === 'REJECTED' || status === 'VIOLATION') {
    return {
      headline: 'Bài chưa được duyệt.',
      detail: item.rejectionReason || item.moderationReason || 'Sửa bài rồi gửi duyệt lại.',
    };
  }
  if (status === 'EXPIRED')
    return { headline: 'Bài đã hết hạn hiển thị.', detail: 'Bài không còn hiện với người khác.' };
  if (pendingCount) {
    return {
      headline: `${pendingCount} người muốn ${item.type === 'trade' ? 'đổi' : 'nhận'}.`,
      detail: 'Chọn 1 người để mở chat và hẹn lịch.',
    };
  }
  if (status === 'APPROVED') {
    // Bài đang được đẩy thì không gợi ý đẩy nữa; dòng trạng thái đẩy bên dưới đã nói rõ.
    const isBoosting = Boolean(item.boostedUntil && Date.parse(item.boostedUntil) > Date.now());
    return {
      headline: 'Chưa có ai gửi yêu cầu.',
      detail: isBoosting ? '' : 'Đẩy bài để nhiều người thấy hơn.',
    };
  }
  return { headline: '', detail: '' };
}

/** Giải thích vì sao một số nút đang khoá, để người dùng không phải đoán. */
function lockNote(item: Item, canBoost: boolean) {
  const status = item.status.toUpperCase();
  if (status === 'RESERVED') return 'Không sửa, gia hạn, đẩy hay gỡ được khi đã chọn người nhận.';
  if (item.hidden) return 'Không gia hạn hay đẩy được khi bài đang tạm ẩn.';
  if (status === 'PENDING_REVIEW') return 'Gia hạn và đẩy bài mở sau khi bài được duyệt.';
  if (status === 'APPROVED' && !canBoost) return 'Danh mục của bài này không cho đẩy bài.';
  return '';
}

function sentRequestDetail(request: ItemRequest) {
  const owner = request.donorName?.trim() || 'Chủ bài';
  if (request.status === 'PENDING')
    return `Gửi ${new Date(request.createdAt).toLocaleDateString('vi-VN')}. Bạn hủy được tới khi chủ bài chọn.`;
  if (request.status === 'REJECTED') return `${owner} đã chọn người khác.`;
  if (request.status === 'CANCELLED') return 'Yêu cầu đã hủy.';
  if (request.status === 'COMPLETED') return 'Giao dịch đã hoàn tất.';
  if (request.status === 'DISPUTED') return 'Giao dịch đang có khiếu nại.';
  return `${owner} đã chọn bạn. Hẹn lịch giao nhận trong Tin nhắn.`;
}

function requestChipClass(status: ItemRequest['status']) {
  if (status === 'COMPLETED' || canChat(status)) return 'bg-success-soft text-success';
  if (status === 'PENDING') return 'bg-warning-soft text-warning';
  return 'bg-error-soft text-error';
}

function SentRequestList({
  itemRequests,
  totalCount,
  items,
  cancelingRequestId,
  onCancel,
  onOfferedItemUpdated,
}: {
  itemRequests: ItemRequest[];
  totalCount: number;
  items: Item[];
  cancelingRequestId: string;
  onCancel: (requestId: string) => void;
  onOfferedItemUpdated: (request: import('../../services/requestApi').RequestResponse) => void;
}) {
  const currentUser = useAppSelector(selectCurrentUser);
  if (!itemRequests.length) {
    return (
      <EmptyState
        title={totalCount ? 'Không có yêu cầu phù hợp' : 'Bạn chưa gửi yêu cầu nào'}
        text={
          totalCount
            ? 'Thử chọn trạng thái khác để xem các yêu cầu còn lại.'
            : 'Tìm món bạn cần và gửi yêu cầu, hoàn toàn miễn phí.'
        }
        action={
          totalCount ? undefined : (
            <Link to="/browse">
              <Button>Tìm đồ</Button>
            </Link>
          )
        }
      />
    );
  }
  return (
    <div className="space-y-3">
      {itemRequests.map((request) => {
        const title =
          request.itemTitle ??
          items.find((entry) => entry.id === request.itemId)?.title ??
          'Món đồ';
        const offeredTitle =
          request.offeredItemTitle ??
          items.find((entry) => entry.id === request.offeredItemId)?.title;
        return (
          <article
            key={request.id}
            className="grid grid-cols-[72px_minmax(0,1fr)] items-center gap-4 rounded-lg bg-white p-3 ring-1 ring-border/80 sm:grid-cols-[96px_minmax(0,1fr)_auto] sm:px-4"
          >
            <Link
              to={`/items/${request.itemId}`}
              className="block overflow-hidden rounded-md bg-surface-container"
            >
              <ItemImage
                src={request.itemImage}
                alt={title}
                className="aspect-[4/3] w-full object-cover"
              />
            </Link>
            <div className="min-w-0 space-y-1.5">
              <div className="flex flex-wrap items-center gap-2">
                <RequestOfferBadge label={requestOfferLabel(request)} />
                <span
                  className={`rounded-sm px-2 py-1 text-2xs font-bold ${requestChipClass(request.status)}`}
                >
                  {requestStatusLabel[request.status]}
                </span>
              </div>
              <Link
                to={`/items/${request.itemId}`}
                className="block truncate text-sm font-bold transition hover:text-link sm:text-base"
              >
                {title}
              </Link>
              <p className="text-xs leading-5 text-text-secondary sm:text-sm">
                {sentRequestDetail(request)}
              </p>
              {offeredTitle ? (
                <p className="text-xs text-text-muted">Món mang đổi: {offeredTitle}</p>
              ) : null}
              {request.status === 'PENDING' && request.offeredItemId && currentUser?.id === request.requesterId ? (
                <ChangeOfferedItem
                  requestId={Number(request.id.replace(/^api_req_/, ''))}
                  currentUserId={toBackendUserId(currentUser.id)!}
                  currentItemId={Number(request.offeredItemId)}
                  onUpdated={onOfferedItemUpdated}
                />
              ) : null}
            </div>
            <div className="col-span-2 flex flex-wrap gap-2 sm:col-span-1 sm:justify-end">
              {canChat(request.status) ? (
                <Link to={`/requests/${request.id.replace(/^api_req_/, '')}`}>
                  <Button size="sm">Mở cuộc trò chuyện</Button>
                </Link>
              ) : null}
              {request.status === 'PENDING' && request.requesterId === currentUser?.id ? (
                <Button
                  size="sm"
                  variant="outline"
                  disabled={cancelingRequestId === request.id}
                  onClick={() => onCancel(request.id)}
                >
                  {cancelingRequestId === request.id ? 'Đang hủy...' : 'Hủy yêu cầu'}
                </Button>
              ) : null}
            </div>
          </article>
        );
      })}
    </div>
  );
}

function RequestPanel({
  itemStatus,
  hasAcceptedRequest,
  itemRequests,
  areas,
  allowAccept,
  onAccept,
}: {
  itemStatus: string;
  hasAcceptedRequest: boolean;
  itemRequests: ItemRequest[];
  areas: AreaOption[];
  allowAccept: boolean;
  onAccept: (requestId: string) => void;
}) {
  const canChoose =
    allowAccept && !hasAcceptedRequest && !['IN_TRANSACTION', 'RESERVED'].includes(itemStatus);
  return (
    <div className="border-t border-border bg-primary-faint px-4 pb-5 pt-4">
      <div className="mb-3 flex flex-wrap items-baseline justify-between gap-2">
        <h3 className="text-sm font-bold">
          {canChoose ? 'Chọn 1 người nhận' : 'Yêu cầu cho bài này'}
        </h3>
        {canChoose ? (
          <p className="text-xs text-text-secondary">
            Khi bạn chọn, các yêu cầu còn lại tự đóng và chat với người được chọn mở ra.
          </p>
        ) : null}
      </div>
      <div className="space-y-2">
        {itemRequests.map((request) => {
          const requesterName = requesterDisplayName(request);
          const offeredArea = areas.find((area) => area.id === request.offeredItemAreaId)?.label;
          // requesterId dạng "api_12"; đổi về id số của backend để mở hồ sơ. Không đổi được thì không gắn link.
          const requesterUserId = toBackendUserId(request.requesterId);
          const profilePath = requesterUserId !== null ? userProfilePath(requesterUserId) : null;
          const avatar = <Avatar user={{ name: requesterName, avatarInitials: nameInitials(requesterName) }} />;
          return (
            <div
              key={request.id}
              className="grid grid-cols-[40px_minmax(0,1fr)] items-center gap-3 rounded-md bg-white p-3 ring-1 ring-border/80 sm:grid-cols-[40px_minmax(0,1fr)_auto]"
            >
              {/* Ảnh và tên dẫn tới hồ sơ công khai để chủ bài xem uy tín trước khi chọn người. */}
              {profilePath ? (
                <Link
                  to={profilePath}
                  aria-label={`Xem hồ sơ của ${requesterName}`}
                  className="rounded-full transition hover:opacity-80"
                >
                  {avatar}
                </Link>
              ) : (
                avatar
              )}
              <div className="min-w-0 space-y-1">
                <div className="flex flex-wrap items-center gap-2">
                  <RequestOfferBadge label={requestOfferLabel(request)} />
                  {profilePath ? (
                    <Link to={profilePath} className="text-sm font-bold hover:text-link hover:underline">
                      {requesterName}
                    </Link>
                  ) : (
                    <strong className="text-sm">{requesterName}</strong>
                  )}
                  <ReputationBadge
                    trustStars={request.requesterTrustStars}
                    rank={request.requesterRank}
                    compact
                  />
                  <span className="text-xs text-text-muted">
                    · {new Date(request.createdAt).toLocaleDateString('vi-VN')}
                  </span>
                </div>
                {request.message ? (
                  <p className="truncate text-xs text-text-secondary">{request.message}</p>
                ) : null}
                {request.offeredItemId ? (
                  <p className="text-xs text-text-secondary">
                    Mang đổi:{' '}
                    <Link
                      to={`/items/${request.offeredItemId}`}
                      className="font-semibold text-link hover:underline"
                    >
                      {request.offeredItemTitle ?? 'Xem chi tiết'}
                    </Link>
                    <span className="block">{formatReferencePrice(request.offeredItemReferencePrice)}</span>
                    {offeredArea ? <span className="block">Khu vực: {offeredArea}</span> : null}
                  </p>
                ) : null}
                {request.status === 'PENDING'
                  ? (request.flags ?? []).map((flag) =>
                      REQUEST_FLAG_LABELS[flag] ? (
                        <p key={flag} className="text-xs font-semibold text-warning">
                          {REQUEST_FLAG_LABELS[flag]}
                        </p>
                      ) : null,
                    )
                  : null}
                {request.status !== 'PENDING' ? (
                  <span
                    className={`inline-flex rounded-sm px-2 py-0.5 text-2xs font-bold ${requestChipClass(request.status)}`}
                  >
                    {requestStatusLabel[request.status]}
                  </span>
                ) : null}
              </div>
              <div className="col-span-2 flex justify-end sm:col-span-1">
                {canChat(request.status) ? (
                  <Link to={`/requests/${request.id.replace(/^api_req_/, '')}`}>
                    <Button size="sm" variant="outline">
                      Nhắn tin
                    </Button>
                  </Link>
                ) : canChoose && request.status === 'PENDING' ? (
                  <Button size="sm" onClick={() => onAccept(request.id)}>
                    Chọn người này
                  </Button>
                ) : null}
              </div>
            </div>
          );
        })}
      </div>
    </div>
  );
}
