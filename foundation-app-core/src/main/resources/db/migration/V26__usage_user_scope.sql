ALTER TABLE qt_usages ADD COLUMN user_id BIGINT NULL AFTER reservation_no;

UPDATE qt_usages u
JOIN qt_reservations r ON r.reservation_no = u.reservation_no
SET u.user_id = r.user_id
WHERE u.user_id IS NULL;

ALTER TABLE qt_usages ADD KEY idx_qt_usages_user (user_id, reservation_no);
