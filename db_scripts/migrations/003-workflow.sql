-- Historical labels before this upgrade may already have changed. Keep the
-- observable catalog as of cutover without inventing a historical suggestion.
ALTER TABLE user_dpms ADD COLUMN type_name text, ADD COLUMN group_name text;
-- ALTER TABLE holds ACCESS EXCLUSIVE through commit. This one backfill
-- must not invalidate the reviewed revision of every registered event.
ALTER TABLE user_dpms DISABLE TRIGGER advance_revision;
UPDATE user_dpms e SET type_name=d.name, group_name=g.group_name
FROM dpms d JOIN dpm_groups g USING (dpm_group_id) WHERE e.dpm_id=d.dpm_id;
ALTER TABLE user_dpms ENABLE TRIGGER advance_revision;
ALTER TABLE user_dpms ALTER COLUMN type_name SET NOT NULL, ALTER COLUMN group_name SET NOT NULL;

CREATE FUNCTION preserve_event_labels() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        SELECT d.name, g.group_name INTO STRICT NEW.type_name, NEW.group_name
        FROM dpms d JOIN dpm_groups g USING (dpm_group_id) WHERE d.dpm_id=NEW.dpm_id;
    ELSIF (NEW.dpm_id, NEW.type_name, NEW.group_name)
        IS DISTINCT FROM (OLD.dpm_id, OLD.type_name, OLD.group_name) THEN
        RAISE EXCEPTION 'Event type and group cannot be rewritten';
    END IF;
    RETURN NEW;
END $$;
CREATE TRIGGER preserve_event_labels BEFORE INSERT OR UPDATE ON user_dpms
    FOR EACH ROW EXECUTE FUNCTION preserve_event_labels();

CREATE INDEX pending_in_order ON user_dpms (created_at, user_dpm_id)
    WHERE approved IS NOT TRUE AND ignored IS NOT TRUE;
CREATE INDEX personal_in_order ON user_dpms (user_id, created_at DESC, user_dpm_id DESC)
    WHERE approved AND ignored IS NOT TRUE;
