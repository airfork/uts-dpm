-- A balance or assignment edit must not invalidate an invitation or sign-in.
ALTER TABLE users ADD COLUMN credential_revision bigint NOT NULL DEFAULT 0;

CREATE FUNCTION guard_account_access() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        NEW.credential_revision := OLD.credential_revision +
            ((NEW.password, NEW.changed, NEW.enabled)
                IS DISTINCT FROM (OLD.password, OLD.changed, OLD.enabled))::int;
        IF NEW.username IS NOT DISTINCT FROM OLD.username THEN
            RETURN NEW;
        END IF;
    END IF;

    -- Keep legacy collisions intact for review. Serialize new assignments
    -- with competing writers and the access mail recipient check.
    PERFORM pg_advisory_xact_lock(11704, hashtext(lower(trim(NEW.username))));
    IF EXISTS (SELECT FROM users
               WHERE lower(trim(username)) = lower(trim(NEW.username))
                 AND id IS DISTINCT FROM NEW.id) THEN
        RAISE EXCEPTION 'Address already assigned (constraint "users_username_canonical")' USING ERRCODE = '23505',
            CONSTRAINT = 'users_username_canonical';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER guard_account_access BEFORE INSERT OR UPDATE ON users
    FOR EACH ROW EXECUTE FUNCTION guard_account_access();
