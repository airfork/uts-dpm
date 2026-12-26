-- src/test/resources/legacy/records.sql
-- Negative fixture IDs keep the seed sequences intact. The bootstrap supplies
-- admin 1 and type IDs 3 and 6. The authoritative balance differs from the list.
INSERT INTO users (id, managerid, username, password, firstname, lastname, fulltime, points)
VALUES (-701, 1, 'fixture@example.invalid', 'disabled', 'Case', 'Sample', false, 4);

INSERT INTO user_dpms (user_dpm_id, create_id, user_id, block, date, dpm_id,
                       points, created_at, approved, ignored, location, start_time, end_time)
SELECT v.id, 1, -701, 'EB2', DATE '2023-01-01', v.kind, v.amount,
       TIMESTAMPTZ '2023-01-02 00:00:00-05', v.approved, v.ignored, 'OFF',
       TIME '23:15', TIME '01:30'
FROM (VALUES (-701, 6, -1, false, false), (-702, 3, 2, true, false),
             (-703, 6, -1, false, true), (-704, 3, 120, true, true))
     AS v(id, kind, amount, approved, ignored);

-- The rehearsal clock is Dec 25 at noon Eastern. No reliable row-to-batch link exists.
INSERT INTO auto_submissions (submitted) VALUES
  (TIMESTAMPTZ '2026-12-25 03:30:00+00'),
  (TIMESTAMPTZ '2026-12-25 04:59:59+00'),
  (TIMESTAMPTZ '2026-12-25 05:00:00+00');
