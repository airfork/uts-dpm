-- Hold through bridge installation and commit. Even one timestamp cannot
-- prove that a batch committed in full, or reconstruct its assignments.
LOCK TABLE auto_submissions IN ACCESS EXCLUSIVE MODE;
DO $$
DECLARE
    occupied record;
BEGIN
    IF EXISTS (SELECT FROM auto_submissions WHERE NOT isfinite(submitted)) THEN
        RAISE EXCEPTION 'Non-finite AutoGen timestamp has no service day';
    END IF;
    FOR occupied IN
        SELECT (submitted AT TIME ZONE 'America/New_York')::date AS day, count(*) AS n
        FROM auto_submissions GROUP BY 1 ORDER BY 1
    LOOP
        RAISE NOTICE 'AutoGen %: % marker%, completeness unverifiable, details unavailable',
            occupied.day, occupied.n, CASE WHEN occupied.n > 1 THEN 's (duplicate)' ELSE '' END;
    END LOOP;
END $$;

SELECT EXISTS (SELECT FROM auto_submissions) AND NOT :'acknowledge_legacy_days'::boolean
    AS unresolved_days \gset
\if :unresolved_days
  DO $$ BEGIN
      RAISE EXCEPTION 'Resolve legacy days before using -v acknowledge_legacy_days=on';
  END $$;
\endif

CREATE TABLE autogen_days (
    day date PRIMARY KEY CHECK (isfinite(day)),
    details_available boolean NOT NULL DEFAULT false
);
CREATE TABLE autogen_markers (
    auto_submission_id integer PRIMARY KEY,
    submitted timestamptz NOT NULL,
    day date NOT NULL REFERENCES autogen_days,
    CHECK (day = (submitted AT TIME ZONE 'America/New_York')::date)
);
CREATE INDEX autogen_markers_by_day ON autogen_markers (day, submitted);

INSERT INTO autogen_days(day)
SELECT DISTINCT (submitted AT TIME ZONE 'America/New_York')::date FROM auto_submissions;
INSERT INTO autogen_markers(auto_submission_id, submitted, day)
SELECT auto_submission_id, submitted, (submitted AT TIME ZONE 'America/New_York')::date
FROM auto_submissions;

-- Old binaries may delete auto_submissions during cleanup. Their inserts
-- must still claim a unique day, even if cleanup removed the previous row.
CREATE FUNCTION reserve_autogen_day() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    service_day date := (NEW.submitted AT TIME ZONE 'America/New_York')::date;
BEGIN
    INSERT INTO autogen_days(day) VALUES (service_day);
    INSERT INTO autogen_markers(auto_submission_id, submitted, day)
    VALUES (NEW.auto_submission_id, NEW.submitted, service_day);
    RETURN NEW;
END $$;
CREATE TRIGGER reserve_autogen_day AFTER INSERT ON auto_submissions
    FOR EACH ROW EXECUTE FUNCTION reserve_autogen_day();

CREATE FUNCTION preserve_autogen_marker() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'AutoGen marker history is immutable';
END $$;
CREATE TRIGGER preserve_autogen_marker BEFORE UPDATE OR DELETE ON autogen_markers
    FOR EACH ROW EXECUTE FUNCTION preserve_autogen_marker();
CREATE TRIGGER preserve_submission_timestamp BEFORE UPDATE ON auto_submissions
    FOR EACH ROW EXECUTE FUNCTION preserve_autogen_marker();
