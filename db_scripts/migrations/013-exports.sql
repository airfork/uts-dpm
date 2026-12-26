-- Snapshot scope changes survive a transfer away and back. A balance change
-- does not expire an otherwise authorized historical report.
ALTER TABLE users ADD COLUMN report_revision bigint NOT NULL DEFAULT 0;

CREATE FUNCTION track_report_scope() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.managerid, NEW.enabled, NEW.changed, NEW.password)
        IS DISTINCT FROM (OLD.managerid, OLD.enabled, OLD.changed, OLD.password) THEN
        NEW.report_revision := OLD.report_revision + 1;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER track_report_scope BEFORE UPDATE ON users
    FOR EACH ROW EXECUTE FUNCTION track_report_scope();

-- Preserve the profile revision bump from 008. The same users UPDATE also
-- fires advance_revision, so roles change both revisions exactly once.
CREATE OR REPLACE FUNCTION advance_role_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' AND OLD IS NOT DISTINCT FROM NEW THEN
        RETURN NULL;
    END IF;
    IF TG_OP <> 'INSERT' THEN
        UPDATE users SET report_revision = report_revision + 1 WHERE id = OLD.user_id;
    END IF;
    IF TG_OP = 'INSERT' OR (TG_OP = 'UPDATE' AND NEW.user_id <> OLD.user_id) THEN
        UPDATE users SET report_revision = report_revision + 1 WHERE id = NEW.user_id;
    END IF;
    RETURN NULL;
END $$;

-- A recipient's history must no longer be downloadable after erasure.
-- Account removal can delete years of events in a single statement.
CREATE FUNCTION invalidate_erased_reports() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE users SET report_revision = report_revision + 1
        WHERE id IN (SELECT user_id FROM erased);
    RETURN NULL;
END $$;
CREATE TRIGGER invalidate_erased_reports AFTER DELETE ON user_dpms
    REFERENCING OLD TABLE AS erased FOR EACH STATEMENT
    EXECUTE FUNCTION invalidate_erased_reports();
