-- The revision describes the whole editor, including order-only writes and
-- color configuration that do not touch type/group row revisions.
CREATE TABLE catalog_revision (
    id integer PRIMARY KEY CHECK (id = 1),
    revision bigint NOT NULL DEFAULT 0
);
INSERT INTO catalog_revision (id) VALUES (1);

CREATE FUNCTION advance_catalog() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE catalog_revision SET revision = revision + 1 WHERE id = 1;
    RETURN NULL;
END $$;
CREATE TRIGGER advance_catalog AFTER INSERT OR UPDATE OR DELETE ON dpm_groups
    FOR EACH STATEMENT EXECUTE FUNCTION advance_catalog();
CREATE TRIGGER advance_catalog AFTER INSERT OR UPDATE OR DELETE ON dpms
    FOR EACH STATEMENT EXECUTE FUNCTION advance_catalog();
CREATE TRIGGER advance_catalog AFTER INSERT OR UPDATE OR DELETE ON dpm_order
    FOR EACH STATEMENT EXECUTE FUNCTION advance_catalog();
CREATE TRIGGER advance_catalog AFTER INSERT OR UPDATE OR DELETE ON w2w_colors
    FOR EACH STATEMENT EXECUTE FUNCTION advance_catalog();

CREATE TABLE employee_links (
    company text NOT NULL CHECK (btrim(company) <> ''),
    employee_id text NOT NULL CHECK (btrim(employee_id) <> ''),
    user_id integer NOT NULL REFERENCES users ON DELETE CASCADE,
    PRIMARY KEY (company, employee_id)
);
CREATE INDEX linked_employees ON employee_links(user_id);

-- A shift moved to another date is still the same source event. Keep
-- only its company-scoped ID and original day, independent of private data.
CREATE TABLE autogen_shifts (
    company text NOT NULL CHECK (btrim(company) <> ''),
    shift_id text NOT NULL CHECK (btrim(shift_id) <> ''),
    day date NOT NULL REFERENCES autogen_days,
    PRIMARY KEY (company, shift_id)
);

CREATE TABLE reviewed_commands (
    seq bigint GENERATED ALWAYS AS IDENTITY,
    owner_id integer NOT NULL,
    request_id uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('CATALOG','AUTOGEN')),
    input jsonb NOT NULL,
    result jsonb,
    status text NOT NULL DEFAULT 'REGISTERED' CHECK (status IN ('REGISTERED','REJECTED','APPLIED')),
    reason text CHECK (reason IN ('STALE','DAY_CHANGED','COMPLETE','CANCELED','INVALID')),
    resolved_at timestamptz,
    acknowledged_at timestamptz,
    account_ids integer[] NOT NULL DEFAULT '{}',
    PRIMARY KEY (owner_id, request_id),
    FOREIGN KEY (owner_id, request_id) REFERENCES submission_request_keys ON DELETE CASCADE,
    CHECK ((status = 'REGISTERED') = (resolved_at IS NULL)),
    CHECK ((status = 'REJECTED') = (reason IS NOT NULL)),
    CHECK ((status = 'APPLIED') = (result IS NOT NULL)),
    CHECK (acknowledged_at IS NULL OR resolved_at IS NOT NULL)
);
CREATE UNIQUE INDEX one_open_review ON reviewed_commands(owner_id, kind) WHERE status='REGISTERED';
CREATE INDEX pending_reviews ON reviewed_commands(owner_id, kind, seq DESC) WHERE acknowledged_at IS NULL;

-- Shared day history is independent of the submitter's private request.
-- Legacy markers remain timestamp-only, including after legacy cleanup.
CREATE TABLE autogen_batches (
    day date PRIMARY KEY REFERENCES autogen_days,
    snapshot jsonb NOT NULL,
    account_ids integer[] NOT NULL CHECK (cardinality(account_ids) > 0)
);
CREATE TRIGGER preserve_batch BEFORE UPDATE ON autogen_batches
    FOR EACH ROW EXECUTE FUNCTION preserve_autogen_marker();
CREATE FUNCTION set_batch_availability() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE autogen_days SET details_available = (TG_OP = 'INSERT')
        WHERE day = coalesce(NEW.day, OLD.day);
    RETURN NULL;
END $$;
CREATE TRIGGER batch_availability AFTER INSERT OR DELETE ON autogen_batches
    FOR EACH ROW EXECUTE FUNCTION set_batch_availability();

-- A preview may also name candidates never selected. Remove the private
-- copy on their departure. Never release the request key or the daily marker.
CREATE FUNCTION purge_account_reviews() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM reviewed_commands WHERE OLD.id = ANY(account_ids);
    DELETE FROM autogen_batches WHERE OLD.id = ANY(account_ids);
    RETURN OLD;
END $$;
CREATE TRIGGER purge_account_reviews BEFORE DELETE ON users
    FOR EACH ROW EXECUTE FUNCTION purge_account_reviews();
