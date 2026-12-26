"""Synthetic PostgreSQL cutover rehearsal. No connection or data arguments."""
from pathlib import Path
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
FIXTURES = ROOT / "src/test/resources/legacy"
LEGACY = FIXTURES / "35e9444/db_scripts"
DEPLOYED = "cd40d563eedd7a67356912e76f1ae0231b566795"
INIT = "/docker-entrypoint-initdb.d"
UPGRADE = f"{INIT}/migrations/upgrade.sql"
ACK = ["-v", "acknowledge_legacy_days=on"]
DAYS = {"2026-11-01": 2, "2026-12-24": 2, "2026-12-25": 1}
TABLES = ("auto_submissions", "dpm_groups", "dpm_order", "dpms", "roles",
          "user_dpms", "user_roles", "users", "w2w_colors")


def equal(label, actual, expected):
    if actual != expected:
        raise RuntimeError(f"Mismatch in {label}")


def run(*args, stdin=None, expect_error=None):
    proc = subprocess.run(args, cwd=ROOT, input=stdin, text=True, capture_output=True, timeout=120)
    if expect_error:
        if proc.returncode == 0 or expect_error not in proc.stderr:
            raise RuntimeError(f"Expected failure containing {expect_error!r}: {proc.stderr}")
        return proc.stderr
    if proc.returncode:
        raise RuntimeError(f"{args[0]} failed: {proc.stderr}")
    return proc.stdout.strip()


class Cluster:
    def __init__(self, image):
        self.id = run("docker", "run", "--pull", "never", "--network", "none", "--rm",
                      "-d", "-e", "POSTGRES_HOST_AUTH_METHOD=trust", image,
                      "-c", "listen_addresses=")

    def execute(self, *args, **options):
        return run("docker", "exec", "-i", self.id, *args, **options)

    def ready(self):
        for _ in range(120):
            # PID 1 must be postgres. The entrypoint also runs a temporary server.
            if self.execute("sh", "-c", "cat /proc/1/comm") == "postgres":
                if self.execute("sh", "-c", "pg_isready -q -U postgres && echo ready || :"):
                    return
            time.sleep(.25)
        raise RuntimeError("PostgreSQL failed to start")

    def sql(self, db, query, **opts):
        return self.psql(db, "-c", query, **opts)

    def psql(self, db, *args, **opts):
        return self.execute("psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                            "-U", "postgres", "-d", db, *args, **opts)

    def schema(self, db):
        dump = self.execute("pg_dump", "-s", "-U", "postgres", db)
        return [line for line in dump.splitlines() if not line.startswith(("\\restrict ", "\\unrestrict "))]

    def sequences(self, db):
        rows = self.psql(db, stdin=r"""
            SELECT format('SELECT %L,last_value,is_called FROM public.%I',sequencename,sequencename)
            FROM pg_sequences WHERE schemaname='public' ORDER BY sequencename \gexec
        """)
        return dict(row.split("|", 1) for row in rows.splitlines())

    def facts(self, db, tables=TABLES, legacy=False):
        # Compare every column in every legacy row, including the authoritative
        # balance, without writing even synthetic account information to logs.
        extensions = {
            "users": " - ARRAY['revision','enabled','address_revision','report_revision','credential_revision']",
            "dpms": " - 'revision'",
            "dpm_groups": " - 'revision'",
            "user_dpms": """ - ARRAY['revision','source','author_id','author_name','original_suggestion',
                'disposition','type_name','group_name','closed_by','closed_at','reset_by','reset_at']""",
        }
        return self.sql(db, " UNION ALL ".join(f"""
            SELECT '{table}', count(*), encode(sha256(convert_to(string_agg(fact, E'\\n' ORDER BY fact), 'UTF8')), 'hex')
            FROM (SELECT (to_jsonb(t){extensions.get(table, '') if legacy else ''})::text AS fact FROM {table} t) rows
        """ for table in tables) + " ORDER BY 1")

    def scope(self, db, upgraded=False):
        return self.sql(db, f"""
            SELECT e.user_dpm_id,e.user_id,u.managerid,viewer.id,role.name
            FROM user_dpms e JOIN users u ON e.user_id=u.id
            CROSS JOIN users viewer JOIN user_roles r ON r.user_id=viewer.id
            JOIN roles role USING(role_id)
            WHERE viewer.changed AND (role.name='ADMIN' OR
                 (role.name='MANAGER' AND viewer.id=u.managerid))
              AND e.approved IS NOT TRUE AND e.ignored IS NOT TRUE
              {"AND viewer.enabled AND (e.disposition IS NULL OR e.disposition='PENDING')" if upgraded else ""}
            ORDER BY 1,4""")

    def occupancy(self, db, upgraded=False):
        day = "day" if upgraded else "(submitted AT TIME ZONE 'America/New_York')::date"
        table = "autogen_markers" if upgraded else "auto_submissions"
        rows = self.sql(db, f"SELECT {day},count(*) FROM {table} GROUP BY 1")
        actual = {key: int(n) for key, n in (row.split("|") for row in rows.splitlines())}
        equal("Eastern marker multiplicities", actual, DAYS)

    def size(self, db):
        return int(self.sql("postgres", f"SELECT pg_database_size('{db}')"))

    def measure(self, db, phase, *args):
        # Observe from postgres, outside the transaction and locks of the target DB.
        before = self.size(db)
        started = time.monotonic()
        samples = self.execute("sh", "-ec", """
            db=$1
            shift
            "$@" </dev/null >/dev/null &
            pid=$!
            while kill -0 "$pid" 2>/dev/null; do
                psql -XqAt -U postgres -d postgres -c "SELECT pg_database_size('$db')"
            done
            wait "$pid"
        """, "measure", db, *args)
        elapsed = time.monotonic() - started
        during = [int(n) for n in samples.splitlines()]
        if not during:
            raise RuntimeError("Missing storage samples")
        after = self.size(db)
        indexes = self.sql(db, """
            SELECT coalesce(sum(pg_indexes_size(relid)),0)
            FROM pg_stat_user_tables WHERE schemaname='public'""")
        print(f"{phase}: {elapsed:.3f}s, db bytes start/max/end {before}/{max(before, *during, after)}/{after}, "
              f"{len(during)} interior samples, end public indexes {indexes}", flush=True)

    def stage(self, phase, source):
        # init.sql includes absolute paths. Preserve prior files outside that
        # tree so a missing include must fail even when phases share a cluster.
        self.execute("mv", INIT, f"/tmp/before-{phase}")
        self.execute("mkdir", INIT)
        run("docker", "cp", source, f"{self.id}:{INIT}/")

    def install(self, db, phase, *options):
        self.measure(db, phase, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                     "-d", db, *options, "-f", f"{INIT}/init.sql" if db == "clean" else UPGRADE)


def deployed_probe(pg):
    pg.execute("createdb", "-U", "postgres", "source_probe")
    pg.execute("mkdir", "-p", f"{INIT}/scripts")
    # Only load the deployed source DDL reached before the first error. Never
    # extract its account seeds. No files from the later fixtures exist yet.
    for name in ("init.sql", "scripts/create_auto_submissions.sql", "scripts/create_roles.sql",
                 "scripts/create_users.sql", "scripts/create_dpms.sql"):
        sql = run("git", "show", f"{DEPLOYED}:db_scripts/{name}")
        pg.execute("sh", "-c", 'cat > "$1"', "stage", f"{INIT}/{name}", stdin=sql)
    error = pg.psql("source_probe", "-f", f"{INIT}/init.sql",
                    expect_error='relation "dpm_groups" does not exist')
    if "create_dpms.sql" not in error:
        raise RuntimeError(error)
    print("Confirmed deployed-source bootstrap blocker: create_dpms lacks dpm_groups")


def check_legacy(pg, db, legacy):
    schema, facts, sequences, scope = legacy
    equal(f"{db} schema", pg.schema(db), schema)
    equal(f"{db} rows", pg.facts(db), facts)
    equal(f"{db} sequence values/called flags", pg.sequences(db), sequences)
    equal(f"{db} pending scope", pg.scope(db), scope)
    pg.occupancy(db)


def restore(pg, target, legacy):
    pg.execute("createdb", "-U", "postgres", "-T", "template0", target)
    pg.measure(target, target, "pg_restore", "--exit-on-error", "-U", "postgres",
               "-d", target, "/tmp/recovery.dump")
    check_legacy(pg, target, legacy)
    print(f"{target}: restored schema, rows, scope, days and sequences match")


def check_initial_state(pg, db, accounts):
    equal("enabled accounts and initial revisions", pg.sql(db, """
        SELECT count(*),count(*) FILTER (WHERE enabled AND revision=0 AND address_revision=0
            AND credential_revision=0 AND report_revision=0) FROM users"""), f"{accounts}|{accounts}")
    for table, expected in (("dpms", 30), ("dpm_groups", 6)):
        equal(f"initial revisions in {table}", pg.sql(db, f"""
            SELECT count(*),count(*) FILTER (WHERE revision=0) FROM {table}"""),
              f"{expected}|{expected}")


def check_upgraded(pg, legacy, clean, phase):
    db = "legacy"
    _, facts, sequences, scope = legacy
    equal("schema 8", pg.schema(db), clean)
    check_initial_state(pg, db, 1004)
    equal("legacy rows", pg.facts(db, legacy=True), facts)
    current = pg.sequences(db)
    equal("legacy sequences", {k: current[k] for k in sequences}, sequences)
    equal("pending scope", pg.scope(db, True), scope)
    pg.occupancy(db, True)
    equal("dates with no invented details", pg.sql(db, """
        SELECT day FROM autogen_days WHERE NOT details_available ORDER BY day"""), "\n".join(sorted(DAYS)))
    equal("marker identities", pg.sql(db, """
        SELECT count(*) FROM auto_submissions a FULL JOIN autogen_markers m
        USING(auto_submission_id,submitted) WHERE a.submitted IS NULL OR m.submitted IS NULL"""), "0")
    equal("snapshots and references", pg.sql(db, """
        SELECT count(*) FROM user_dpms e
        JOIN users a ON a.id=e.create_id JOIN users u ON u.id=e.user_id
        JOIN users manager ON manager.id=u.managerid
        JOIN user_roles ur ON ur.user_id=manager.id JOIN roles r USING(role_id)
        JOIN dpms t ON t.dpm_id=e.dpm_id JOIN dpm_groups g USING(dpm_group_id)
        WHERE e.author_id=a.id AND e.author_name=trim(a.firstname||' '||a.lastname)
        AND e.type_name=t.name AND e.group_name=g.group_name AND e.revision=0
        AND e.source IS NULL AND e.original_suggestion IS NULL AND e.disposition IS NULL
        AND e.closed_by IS NULL AND e.reset_by IS NULL
        AND manager.changed AND manager.enabled AND r.name IN ('ADMIN','MANAGER')"""), "20004")
    equal("version and catalog", pg.sql(db, """
        SELECT version,revision FROM redesign_schema CROSS JOIN catalog_revision"""), "8|0")
    additional = pg.sql(db, """
        SELECT tablename FROM pg_tables WHERE schemaname='public' ORDER BY 1""").splitlines()
    empty = sorted(set(additional) - set(TABLES) -
                   {"autogen_markers", "autogen_days", "catalog_revision", "redesign_schema"})
    equal("no mail, receipts, effects, links or batch details",
          pg.sql(db, "SELECT " + "+".join(f"(SELECT count(*) FROM {t})" for t in empty)), "0")
    equal("all occupied days", pg.sql(db, "SELECT count(*) FROM autogen_days"), str(len(DAYS)))
    print(f"{phase}: schema, legacy rows, relationships, scope, authors, revisions, days, empty queues match")
    return pg.facts(db, additional), current


def drill(pg, major):
    pg.ready()
    version = pg.sql("postgres", "SHOW server_version")
    equal("PostgreSQL major", version.split(".")[0], major)
    print(version, run("docker", "inspect", "--format", "{{.Image}}", pg.id), flush=True)
    deployed_probe(pg)
    pg.execute("createdb", "-U", "postgres", "clean")
    pg.stage("clean", f"{ROOT}/db_scripts/.")
    pg.install("clean", "clean")
    equal("clean version", pg.sql("clean", "SELECT version FROM redesign_schema"), "8")
    check_initial_state(pg, "clean", 3)
    clean = pg.schema("clean")

    pg.execute("createdb", "-U", "postgres", "legacy")
    pg.stage("legacy", f"{LEGACY}/.")
    pg.psql("legacy", "-f", f"{INIT}/init.sql")
    pg.psql("legacy", stdin=(FIXTURES / "records.sql").read_text() + "\n" + (HERE / "scale.sql").read_text())
    equal("legacy relations", pg.sql("legacy", """
        SELECT tablename FROM pg_tables WHERE schemaname='public' ORDER BY 1"""), "\n".join(TABLES))
    equal("status counts", pg.sql("legacy", """
        SELECT approved,ignored,count(*) FROM user_dpms GROUP BY 1,2 ORDER BY 1,2"""),
          "f|f|5001\nf|t|5001\nt|f|5001\nt|t|5001")
    legacy = pg.schema("legacy"), pg.facts("legacy"), pg.sequences("legacy"), pg.scope("legacy")
    equal("reviewer-event pairs", len(legacy[-1].splitlines()), 7501)
    equal("legacy sequence count", len(legacy[2]), 8)
    pg.occupancy("legacy")
    print("20,004 events (5,001 per approved/ignored pair), 7,501 reviewer-event pairs, 8 sequences")
    # All fixture writers have exited. This isolated cluster has no application
    # connections, mail providers, network listener or background job runner.
    equal("drain", pg.sql("postgres", """
        SELECT count(*) FROM pg_stat_activity WHERE datname='legacy' AND backend_type='client backend'"""), "0")
    pg.measure("legacy", "backup", "pg_dump", "-U", "postgres", "-Fc", "-f", "/tmp/recovery.dump", "legacy")
    print("backup bytes", pg.execute("stat", "-c", "%s", "/tmp/recovery.dump"))
    restore(pg, "preflight_restore", legacy)

    pg.stage("migration", f"{ROOT}/db_scripts/migrations")
    refusal = pg.psql("legacy", "-f", UPGRADE, expect_error="Resolve legacy days")
    for day, count in DAYS.items():
        if f"{day}: {count} marker" not in refusal:
            raise RuntimeError(refusal)
    check_legacy(pg, "legacy", legacy)
    pg.install("legacy", "rollback", *ACK, "-v", "rehearsal_rollback=on")
    check_legacy(pg, "legacy", legacy)
    print("Unacknowledged migration refused with all counts, refusal and rollback preserved baseline")

    pg.install("legacy", "commit", *ACK)
    committed = check_upgraded(pg, legacy, clean, "commit")
    run("docker", "restart", pg.id)
    pg.ready()
    equal("restart", check_upgraded(pg, legacy, clean, "restart"), committed)
    pg.install("legacy", "retry")
    equal("retry", check_upgraded(pg, legacy, clean, "retry"), committed)
    # Restore elsewhere again after commit, before even transactional write probes.
    restore(pg, "postcommit_restore", legacy)
    for day in DAYS:
        pg.sql("legacy", f"""
            BEGIN;
            DELETE FROM auto_submissions;
            INSERT INTO auto_submissions(auto_submission_id,submitted)
            VALUES(-999, (DATE '{day}' + TIME '12:00') AT TIME ZONE 'America/New_York');
            ROLLBACK;
        """, expect_error='duplicate key value violates unique constraint "autogen_days_pkey"')
    equal("failed retries", check_upgraded(pg, legacy, clean, "occupied day retries"), committed)
    print(f"PG{major} PASS for synthetic drill only", flush=True)


if __name__ == "__main__":
    if sys.argv[1:] == ["--sentinel"]:
        equal("Eastern marker multiplicities", {"2026-12-24": 1}, {"2026-12-24": 2})
    if sys.argv[1:]:
        raise SystemExit("No target arguments accepted")
    for image, major in (("postgres:16-alpine", "16"), ("postgres:17", "17")):
        cluster = Cluster(image)
        try:
            drill(cluster, major)
        finally:
            run("docker", "stop", cluster.id)
