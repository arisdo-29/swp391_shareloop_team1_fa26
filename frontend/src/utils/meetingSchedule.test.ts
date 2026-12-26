import { describe, expect, it } from 'vitest';
import {
  exchangeShippingTimes,
  minimumMeetingTimeValue,
  parseLocalMeetingTime,
  scheduleApiErrorMessage,
  validateLocalMeetingTime,
  validateMeetingPlace,
  validateStoredMeetingTime,
} from './meetingSchedule';

import { DEFAULT_PUBLIC_CONFIG } from '../services/publicConfigApi';

const now = new Date(2026, 9, 22, 10, 30, 0, 0);

describe('meetingSchedule', () => {
  it('tính hạn chốt và giờ mở theo cấu hình mới khi đổi giờ đóng khung', () => {
    const config = { ...DEFAULT_PUBLIC_CONFIG, exchange_shipping_window_minutes: 15, exchange_shipping_lead_minutes: 45 };
    const window = exchangeShippingTimes(new Date('2030-01-02T03:00:00Z'), config);
    expect(window.confirmBy.toISOString()).toBe('2030-01-02T02:15:00.000Z');
    expect(window.opensAt.toISOString()).toBe('2030-01-02T02:45:00.000Z');
    expect(window.closesAt.toISOString()).toBe('2030-01-02T03:00:00.000Z');
  });
  it('từ chối ngày hôm qua, giờ đã qua và giờ bằng hiện tại', () => {
    expect(validateLocalMeetingTime('2026-10-21T15:00', now)).toMatch(/sau thời điểm hiện tại/);
    expect(validateLocalMeetingTime('2026-10-22T10:29', now)).toMatch(/sau thời điểm hiện tại/);
    expect(validateLocalMeetingTime('2026-10-22T10:30', now)).toMatch(/sau thời điểm hiện tại/);
  });

  it('chấp nhận giờ tương lai trong hôm nay và ngày mai bằng so sánh Date', () => {
    expect(validateLocalMeetingTime('2026-10-22T10:31', now)).toBeNull();
    expect(validateLocalMeetingTime('2026-10-23T08:00', now)).toBeNull();
    expect(parseLocalMeetingTime('2026-02-30T10:00')).toBeNull();
  });

  it('đặt min của datetime-local ở phút kế tiếp', () => {
    expect(minimumMeetingTimeValue(new Date(2026, 9, 22, 10, 30, 45))).toBe('2026-10-22T10:31');
  });

  it('kiểm tra địa điểm trống và quá dài', () => {
    expect(validateMeetingPlace('   ')).toBeTruthy();
    expect(validateMeetingPlace('x'.repeat(256))).toMatch(/255/);
  });

  it('tự hết hợp lệ khi thời gian thực vượt qua lịch đã chọn', () => {
    const storedMeetingTime = new Date(2026, 9, 22, 10, 31).toISOString();
    expect(validateStoredMeetingTime(storedMeetingTime, now)).toBeNull();
    expect(validateStoredMeetingTime(storedMeetingTime, new Date(2026, 9, 22, 10, 31))).toMatch(/đã qua/);
  });

  it('hiển thị thông báo rõ ràng khi Backend từ chối validation thời gian', () => {
    expect(scheduleApiErrorMessage(
      { code: 'REQUEST_SCHEDULE_PAST_TIME', message: 'technical', status: 400 },
      'Không lưu được lịch.',
    )).toMatch(/sau thời điểm hiện tại/);
    expect(scheduleApiErrorMessage(
      { code: 'VALIDATION_FAILED', message: 'technical', status: 400 },
      'Không lưu được lịch.',
    )).toMatch(/chưa hợp lệ/);
  });
});
