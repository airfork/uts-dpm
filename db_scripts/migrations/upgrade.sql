-- Existing installs: pause writes, run psql -X -f db_scripts/migrations/upgrade.sql
-- and review the reported days. Only after reconciling every ambiguous day,
-- rerun with -v acknowledge_legacy_days=on. Add -v rehearsal_rollback=on
-- for a dry run. Do not run the seed scripts against a populated database.
\set ON_ERROR_STOP on
\if :{?acknowledge_legacy_days}
\else
  \set acknowledge_legacy_days off
\endif
\if :{?rehearsal_rollback}
\else
  \set rehearsal_rollback off
\endif

-- A waiting installer needs a fresh snapshot after the advisory lock.
BEGIN ISOLATION LEVEL READ COMMITTED;
SET LOCAL search_path = public;
SET LOCAL client_min_messages = notice;
SET LOCAL DateStyle = 'ISO, MDY';
SELECT pg_advisory_xact_lock(117, 1);
CREATE TABLE IF NOT EXISTS redesign_schema (version integer PRIMARY KEY);
DO $$
BEGIN
    IF EXISTS (SELECT FROM redesign_schema WHERE version NOT IN (1, 2, 3, 4, 5, 6, 7, 8, 9))
       OR (SELECT count(*) FROM redesign_schema) > 1 THEN
        RAISE EXCEPTION 'Unsupported redesign_schema version';
    END IF;
END $$;

SELECT NOT EXISTS (SELECT FROM redesign_schema) AS install_v1,
       :'rehearsal_rollback'::boolean AS rollback_requested \gset
\if :install_v1
  \ir 001-days.sql
  \ir 002-revisions.sql
  \ir actions.sql
  INSERT INTO redesign_schema VALUES (1);
\endif

SELECT EXISTS (SELECT FROM redesign_schema WHERE version = 1) AS install_v2 \gset
\if :install_v2
  \ir 003-workflow.sql
  \ir 004-manual.sql
  \ir 005-decisions.sql
  UPDATE redesign_schema SET version = 2 WHERE version = 1;
\endif

SELECT EXISTS (SELECT FROM redesign_schema WHERE version = 2) AS install_v3 \gset
\if :install_v3
  \ir 006-access.sql
  \ir 007-links.sql
  UPDATE redesign_schema SET version = 3 WHERE version = 2;
\endif

SELECT EXISTS (SELECT FROM redesign_schema WHERE version = 3) AS install_v4 \gset
\if :install_v4
  \ir 008-roster.sql
  \ir 009-transfers.sql
  UPDATE redesign_schema SET version = 4 WHERE version = 3;
\endif

SELECT EXISTS (SELECT FROM redesign_schema WHERE version = 4) AS install_v5 \gset
\if :install_v5
  \ir 010-balances.sql
  UPDATE redesign_schema SET version = 5 WHERE version = 4;
\endif

SELECT EXISTS (SELECT FROM redesign_schema WHERE version = 5) AS install_v6 \gset
\if :install_v6
  \ir 011-admin-jobs.sql
  UPDATE redesign_schema SET version = 6 WHERE version = 5;
\endif

SELECT EXISTS (SELECT FROM redesign_schema WHERE version = 6) AS install_v7 \gset
\if :install_v7
  \ir 012-catalog-autogen.sql
  UPDATE redesign_schema SET version = 7 WHERE version = 6;
\endif

SELECT EXISTS (SELECT FROM redesign_schema WHERE version = 7) AS install_v8 \gset
\if :install_v8
  \ir 013-exports.sql
  UPDATE redesign_schema SET version = 8 WHERE version = 7;
\endif

SELECT EXISTS (SELECT FROM redesign_schema WHERE version = 8) AS install_v9 \gset
\if :install_v9
  \ir 014-client-limits.sql
  UPDATE redesign_schema SET version = 9 WHERE version = 8;
\endif

-- A rerun must never silently accept an unreserved legacy write.
DO $$
BEGIN
    IF EXISTS (
        SELECT auto_submission_id, submitted FROM auto_submissions
        EXCEPT
        SELECT auto_submission_id, submitted FROM autogen_markers
    ) THEN
        RAISE EXCEPTION 'Legacy AutoGen markers disagree with the preserved history';
    END IF;
END $$;

\if :rollback_requested
  ROLLBACK;
\else
  COMMIT;
\endif
