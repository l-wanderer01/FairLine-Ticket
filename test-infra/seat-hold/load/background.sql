-- State before every phase: no rows of an earlier phase, and past rows that the load never touches.
-- Without them ANALYZE would see empty tables, and PostgreSQL would then choose sequential scans that read
-- every new row (see "1차 측정의 왜곡" in storage-comparison/HOLD-LATENCY.md).
TRUNCATE comparison_hold, ticketing.ticketing_outbox, ticketing.ticketing_inbox_events,
    ticketing.reconciliation_tasks, ticketing.booking_items, ticketing.bookings;
UPDATE concert.seats SET status = 'AVAILABLE' WHERE status <> 'AVAILABLE';
INSERT INTO comparison_hold (concert_id, schedule_id, seat_id, user_id, expires_at)
SELECT 0, 1+n%10, n, 'bg-'||(n/4), now() + interval '1 hour' FROM generate_series(0, 49999) n;
WITH canceled AS (
    INSERT INTO ticketing.bookings (id, user_id, schedule_id, total_price, status, created_at, expires_at, canceled_at)
    SELECT gen_random_uuid(), 1000000, 902, 40000, 'CANCELED', now() - interval '1 day', now() - interval '1 day', now() - interval '1 day'
    FROM generate_series(1, 5000)
    RETURNING id
), numbered AS (SELECT id, row_number() OVER () - 1 AS n FROM canceled)
INSERT INTO ticketing.booking_items (booking_id, seat_id)
SELECT id, 10000000 + n*4 + k FROM numbered CROSS JOIN generate_series(0, 3) k;
INSERT INTO ticketing.ticketing_inbox_events (id, dedupe_key, event_type, producer, status)
SELECT gen_random_uuid(), 'bg-'||n, 'payment.confirmed', 'bg', 'RECEIVED' FROM generate_series(1, 5000) n;
VACUUM ANALYZE;
