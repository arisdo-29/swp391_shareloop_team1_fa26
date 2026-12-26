-- Ảnh giao nhận cũ có thể là ảnh trao đồ hoặc ảnh bổ sung. Chỉ bắt đầu tính hạn khi có biên nhận xác thực.
ALTER TABLE requests ADD COLUMN gift_receipt_at TIMESTAMPTZ;
