"""Exercise historical schema variations in a fresh, networkless PG17 container."""
import sys

from drill import ACK, Cluster, DAYS, FIXTURES, HERE, INIT, LEGACY, ROOT, TABLES, UPGRADE, equal, run

ALL = (*TABLES, "dpms_og")
ADD_KEY = """ALTER TABLE user_dpms ADD CONSTRAINT dpms_id_new_user_dpms_dpm_id_fk
             FOREIGN KEY (dpm_id) REFERENCES dpms(dpm_id)"""
HAS_KEY = """SELECT count(*) FROM pg_constraint WHERE conrelid='user_dpms'::regclass
             AND confrelid='dpms'::regclass AND contype='f' AND convalidated
             AND pg_get_constraintdef(oid)='FOREIGN KEY (dpm_id) REFERENCES dpms(dpm_id)'"""


def seed(pg):
    pg.stage("bootstrap", f"{LEGACY}/.")
    pg.psql("legacy", "-f", f"{INIT}/init.sql")
    pg.psql("legacy", stdin=(FIXTURES / "records.sql").read_text() + "\n" + (HERE / "scale.sql").read_text())
    pg.sql("legacy", """
        ALTER TABLE user_dpms DROP CONSTRAINT dpms_id_new_user_dpms_dpm_id_fk;
        ALTER SEQUENCE dpms_dpm_id_seq RENAME TO dpms_v2_dpm_id_seq;
        CREATE TABLE dpms_og (
          id serial CONSTRAINT dpms_pk PRIMARY KEY, createid int NOT NULL, userid int NOT NULL,
          block varchar(20) NOT NULL, date date NOT NULL, dpmtype text NOT NULL,
          points smallint NOT NULL, notes text, created timestamptz NOT NULL,
          approved boolean NOT NULL DEFAULT false, location varchar(10) NOT NULL DEFAULT 'N/A',
          starttime time NOT NULL, endtime time NOT NULL, ignored boolean NOT NULL DEFAULT false
        );
        ALTER SEQUENCE dpms_og_id_seq RENAME TO dpms_id_seq;
        CREATE UNIQUE INDEX dpms_id_uindex ON dpms_og(id);
        INSERT INTO dpms_og(createid,userid,block,date,dpmtype,points,created,starttime,endtime)
        SELECT -99,n,'Old','2001-01-01','Historic',-1,'2001-01-02 02:00+00','19:00','20:00'
          FROM generate_series(1,5000) n;
    """)
    pg.stage("upgrade", f"{ROOT}/db_scripts/migrations")


def verify(pg, db, baseline, upgraded=False, corrected=False):
    schema, rows, seq, scope = baseline
    if not upgraded and not corrected:
        equal("schema", pg.schema(db), schema)
    equal("all original rows", pg.facts(db, ALL, legacy=upgraded), rows)
    equal("review scope", pg.scope(db, upgraded), scope)
    pg.occupancy(db, upgraded)
    current = pg.sequences(db)
    equal("sequence values", {k: current[k] for k in seq}, seq)
    equal("sequence ownership and defaults", pg.sql(db, """
        SELECT count(*) FROM pg_attrdef d JOIN pg_attribute a
          ON d.adrelid=a.attrelid AND d.adnum=a.attnum
        JOIN (VALUES ('dpms','dpm_id','dpms_v2_dpm_id_seq'),
                     ('dpms_og','id','dpms_id_seq')) v(t,col,s)
          ON d.adrelid=t::regclass AND a.attname=col
        WHERE pg_get_serial_sequence(t,col)::regclass=s::regclass
          AND pg_get_expr(d.adbin,d.adrelid)=format('nextval(%L::regclass)',s)
    """), "2")
    equal("event type FK", pg.sql(db, HAS_KEY), "1" if corrected else "0")
    if upgraded:
        equal("reserved days without details", pg.sql(db, """
            SELECT day FROM autogen_days WHERE NOT details_available ORDER BY day
        """), "\n".join(sorted(DAYS)))
        equal("all reserved days", pg.sql(db, "SELECT count(*) FROM autogen_days"), str(len(DAYS)))
        equal("exact marker IDs, timestamps and service days", pg.sql(db, """
            SELECT count(*) FROM auto_submissions a FULL JOIN autogen_markers m
            USING(auto_submission_id,submitted)
            WHERE a.submitted IS NULL OR m.submitted IS NULL
               OR m.day IS DISTINCT FROM (a.submitted AT TIME ZONE 'America/New_York')::date
        """), "0")
        equal("version", pg.sql(db, "SELECT version FROM redesign_schema"), "9")
        equal("type and author labels", pg.sql(db, """
            SELECT count(*) FROM user_dpms e JOIN dpms d USING(dpm_id)
            JOIN dpm_groups g USING(dpm_group_id) JOIN users u ON e.create_id=u.id
            WHERE e.type_name=d.name AND e.group_name=g.group_name AND e.author_id=u.id
              AND e.author_name=trim(u.firstname||' '||u.lastname)
        """), "20004")
        tables = set(pg.sql(db, "SELECT tablename FROM pg_tables WHERE schemaname='public'").splitlines())
        extras = sorted(tables - set(ALL) -
                        {"autogen_markers", "autogen_days", "catalog_revision", "redesign_schema"})
        equal("no generated work", pg.sql(db, "SELECT " + "+".join(
            f"(SELECT count(*) FROM {name})" for name in extras)), "0")


def exercise(pg):
    pg.ready()
    pg.execute("createdb", "-U", "postgres", "legacy")
    seed(pg)
    baseline = pg.schema("legacy"), pg.facts("legacy", ALL), pg.sequences("legacy"), pg.scope("legacy")
    equal("legacy sequence count", len(baseline[2]), 9)
    equal("archive rows", pg.sql("legacy", "SELECT count(*) FROM dpms_og"), "5000")
    verify(pg, "legacy", baseline)
    pg.execute("pg_dump", "-U", "postgres", "-Fc", "-f", "/tmp/legacy.dump", "legacy")
    pg.psql("legacy", "-f", UPGRADE, expect_error="Resolve legacy days")
    verify(pg, "legacy", baseline)
    pg.install("legacy", "rollback", *ACK, "-v", "rehearsal_rollback=on")
    verify(pg, "legacy", baseline)
    pg.install("legacy", "unchanged installer", *ACK)
    verify(pg, "legacy", baseline, upgraded=True)
    print("Archive preserved. Upgrade alone leaves the event type FK absent.")

    db = "restored"
    pg.execute("createdb", "-U", "postgres", "-T", "template0", db)
    pg.execute("pg_restore", "--exit-on-error", "-U", "postgres", "-d", db, "/tmp/legacy.dump")
    verify(pg, db, baseline)
    pg.psql(db, "-v", "VERBOSITY=verbose", "-c", f"""
        BEGIN;
        UPDATE user_dpms SET dpm_id=-999 WHERE user_dpm_id=-701;
        {ADD_KEY};
        ROLLBACK;
    """, expect_error="23503")
    verify(pg, db, baseline)
    pg.sql(db, f"BEGIN; {ADD_KEY}; COMMIT")
    verify(pg, db, baseline, corrected=True)
    pg.install(db, "upgrade after FK", *ACK)
    verify(pg, db, baseline, upgraded=True, corrected=True)
    print("Separate restore preserved all ten tables, nine sequences, pending scope and days.")
    print("Orphan refused. Validated FK survived the isolated upgrade.")


if __name__ == "__main__":
    if sys.argv[1:]:
        raise SystemExit("No target arguments accepted")
    cluster = Cluster("postgres:17")
    try:
        exercise(cluster)
    finally:
        run("docker", "stop", cluster.id)
