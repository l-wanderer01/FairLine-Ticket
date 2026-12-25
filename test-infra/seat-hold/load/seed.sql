-- Load-test data on top of 01-schema.sql: one schedule with :seats seats and one user per seat.
-- Seat n is (section 'L', row n/1000, number n%1000), id 1000000+n. User n has id 1000000+n.
TRUNCATE ticketing.ticketing_outbox, ticketing.ticketing_inbox_events,
    ticketing.reconciliation_tasks, ticketing.booking_items, ticketing.bookings,
    queue.user_artist_fan_scores, concert.seats, concert.schedules,
    concert.concerts, concert.artist, auth.users RESTART IDENTITY;
INSERT INTO concert.artist (id, name) VALUES (1, 'Load artist');
INSERT INTO concert.concerts (id, title, artist_id, is_visible) VALUES (901, 'Load concert', 1, true);
INSERT INTO concert.schedules (id, concert_id, start_time, end_time, total_seats)
VALUES (902, 901, now() + interval '30 days', now() + interval '30 days 2 hours', :seats);
INSERT INTO auth.users (id, email, password, name, fan_score, created_at)
SELECT 1000000+n, 'load-'||n||'@seat-test.invalid', 'disabled-test-login', 'load', 0, now()
FROM generate_series(0, :seats-1) n;
INSERT INTO concert.seats (id, section, row_number, seat_number, schedule_id, status, version, grade, price)
SELECT 1000000+n, 'L', n/1000, n%1000, 902, 'AVAILABLE', 0, 'TEST', 10000
FROM generate_series(0, :seats-1) n;
-- Seats of the background bookings, never requested by the load.
INSERT INTO concert.seats (id, section, row_number, seat_number, schedule_id, status, version, grade, price)
SELECT 10000000+n, 'B', n/1000, n%1000, 902, 'AVAILABLE', 0, 'TEST', 10000
FROM generate_series(0, 19999) n;
VACUUM ANALYZE;
