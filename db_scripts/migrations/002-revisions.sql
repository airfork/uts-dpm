ALTER TABLE users
    ADD COLUMN enabled boolean NOT NULL DEFAULT true,
    ADD COLUMN revision bigint NOT NULL DEFAULT 0,
    ADD COLUMN address_revision bigint NOT NULL DEFAULT 0;
ALTER TABLE dpms ADD COLUMN revision bigint NOT NULL DEFAULT 0;
ALTER TABLE dpm_groups ADD COLUMN revision bigint NOT NULL DEFAULT 0;
ALTER TABLE user_dpms
    ADD COLUMN revision bigint NOT NULL DEFAULT 0,
    ADD COLUMN source text,
    ADD COLUMN author_id integer,
    ADD COLUMN author_name text,
    ADD COLUMN original_suggestion smallint,
    ADD COLUMN disposition text;

-- Preserve the recorded creator as of cutover. The old deletion workflow
-- reassigns create_id, so this snapshot must not reference a live account.
-- No source, historical suggestion or decision is implied by the old flags.
UPDATE user_dpms AS d SET author_id = u.id, author_name = trim(u.firstname || ' ' || u.lastname)
FROM users AS u WHERE d.create_id = u.id;

CREATE FUNCTION preserve_event_facts() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        SELECT id, trim(firstname || ' ' || lastname) INTO STRICT NEW.author_id, NEW.author_name
        FROM users WHERE id = NEW.create_id;
    ELSIF (NEW.author_id, NEW.author_name, NEW.source, NEW.original_suggestion)
        IS DISTINCT FROM (OLD.author_id, OLD.author_name, OLD.source, OLD.original_suggestion) THEN
        RAISE EXCEPTION 'Event authorship, source and original suggestion are immutable';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER preserve_event_facts BEFORE INSERT OR UPDATE ON user_dpms
    FOR EACH ROW EXECUTE FUNCTION preserve_event_facts();

-- Includes old ORM writes and bulk SQL. Never accept a writer's revision.
CREATE FUNCTION advance_revision() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.revision := OLD.revision + 1;
    IF TG_TABLE_NAME = 'users' THEN
        NEW.address_revision := OLD.address_revision + (NEW.username IS DISTINCT FROM OLD.username)::int;
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER advance_revision BEFORE UPDATE ON users
    FOR EACH ROW EXECUTE FUNCTION advance_revision();
CREATE TRIGGER advance_revision BEFORE UPDATE ON dpms
    FOR EACH ROW EXECUTE FUNCTION advance_revision();
CREATE TRIGGER advance_revision BEFORE UPDATE ON dpm_groups
    FOR EACH ROW EXECUTE FUNCTION advance_revision();
CREATE TRIGGER advance_revision BEFORE UPDATE ON user_dpms
    FOR EACH ROW EXECUTE FUNCTION advance_revision();
