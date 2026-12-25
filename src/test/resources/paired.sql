BEGIN;
-- Validate the actual install before adding any test-only rows.
DO $$
BEGIN
  IF (SELECT version FROM redesign_schema) IS DISTINCT FROM 2 THEN
    RAISE EXCEPTION 'Unexpected redesign schema';
  END IF;
END $$;

-- All synthetic accounts use the clean-install testAccount hash.
INSERT INTO users (id, managerid, username, password, firstname, lastname, changed, points, added)
SELECT account_id, manager, handle || '@example.invalid', admin.password, first_name, last_name, true, 0, timestamp '2026-12-20 12:00'
FROM users AS admin CROSS JOIN (VALUES
  (4, 1, 'manager',    'Morgan', 'Brooks'),
  (5, 1, 'manager2',   'Robin',  'Patel'),
  (6, 1, 'analyst',    'Sam',    'Watson'),
  (7, 1, 'supervisor', 'Sid',    'Morris')
) seed(account_id, manager, handle, first_name, last_name)
WHERE admin.username = 'test@account.com';

INSERT INTO user_roles (user_id, role_id)
SELECT u.id, r.role_id FROM users u JOIN roles r
ON r.name = upper(regexp_replace(split_part(u.username, '@', 1), '2$', ''))
WHERE u.username LIKE '%@example.invalid';

INSERT INTO users (id, managerid, username, password, firstname, lastname, changed, points, added)
SELECT account_id, m.id, handle || '@example.invalid', m.password, first_name, last_name, handle <> 'forced',
       CASE WHEN handle = 'driver' THEN 4 ELSE 0 END, timestamp '2026-12-20 12:00'
FROM (VALUES
  (8, 'manager',  'driver', 'Ray',  'Test'),
  (9, 'manager',  'alex-a', 'Alex', 'Kim'),
  (10, 'manager2', 'alex-b', 'Alex', 'Kim'),
  (11, 'manager2', 'forced', 'Jo',   'Reed')
) seed(account_id, manager, handle, first_name, last_name)
JOIN users m ON m.username = manager || '@example.invalid';

SELECT setval(pg_get_serial_sequence('users', 'id'), 11);

INSERT INTO user_dpms (user_dpm_id, create_id, user_id, block, date, dpm_id, points, created_at, approved, start_time, end_time)
SELECT event_id, u.managerid, u.id, block, date '2026-12-24', type_id, amount, timestamptz '2026-12-25 00:30-05',
       approved, '23:00', '00:15'
FROM users u CROSS JOIN (VALUES (1, 'EB1', 3, 2, true), (2, 'EB2', 6, -1, false)) seed(event_id, block, type_id, amount, approved)
WHERE u.username = 'driver@example.invalid';

-- Preserve a historical out-of-range amount without putting it in the active queue.
INSERT INTO user_dpms (user_dpm_id, create_id, user_id, block, date, dpm_id, points,
                       created_at, approved, ignored, start_time, end_time)
VALUES (3, 5, 10, 'EB3', '2025-12-24', 3, 120, '2025-12-25 00:30-05', true, true, '23:00', '00:15');
-- Exercise deep links beyond page one, late entries and independent balances.
UPDATE users SET points=7 WHERE id=9;
INSERT INTO user_dpms (user_dpm_id, create_id, user_id, block, date, dpm_id,
                       points, created_at, approved, start_time, end_time)
SELECT n, 5, 10, 'HX' || n, DATE '2026-11-02', 3, 2,
       TIMESTAMPTZ '2026-12-25 11:45-05' - (n-10)*interval '1 day', true, '10:00', '13:00'
FROM generate_series(10,21) n;
SELECT setval(pg_get_serial_sequence('user_dpms', 'user_dpm_id'), 21);

CREATE TABLE paired_fixture (version integer PRIMARY KEY);
INSERT INTO paired_fixture VALUES (2);
COMMIT;
