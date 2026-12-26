package com.tunjicus.utsdpm

import java.io.File
import java.sql.DriverManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.MountableFile

class RedesignMigrationTest {
  private class Pg : PostgreSQLContainer<Pg>("postgres:16-alpine") {
    val root = "/docker-entrypoint-initdb.d"
    val upgrade = "$root/migrations/upgrade.sql"

    fun copy(source: String, destination: String = root) {
      copyFileToContainer(MountableFile.forHostPath(File(source).absolutePath), destination)
    }

    fun psql(vararg args: String) =
        execInContainer("psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1",
            "-U", username, "-d", databaseName, *args)

    fun runSql(vararg args: String): String {
      val result = psql(*args)
      assertThat(result.exitCode).withFailMessage("%s", result.stderr).isZero()
      return result.stdout.trim()
    }

    fun sql(query: String) = runSql("-c", query)

    fun legacy() {
      copy("src/test/resources/legacy/35e9444/db_scripts")
      runSql("-f", "$root/init.sql")
      copy("src/test/resources/legacy/records.sql", "/tmp/records.sql")
      runSql("-f", "/tmp/records.sql")
      copy("db_scripts/migrations", "$root/migrations")
    }

    fun migrate(vararg options: String) =
        runSql("-v", "acknowledge_legacy_days=on", *options, "-f", upgrade)

    fun schema(): List<String> {
      val dump = execInContainer("pg_dump", "-s", "-U", username, databaseName)
      assertThat(dump.exitCode).withFailMessage("%s", dump.stderr).isZero()
      // pg_dump randomizes its psql restrict key on each invocation.
      return dump.stdout.lines().filterNot { it.startsWith("\\restrict ") || it.startsWith("\\unrestrict ") }
    }

    fun legacyFacts(): String {
      val tables = listOf("users", "user_roles", "roles", "dpms", "dpm_groups", "w2w_colors",
          "dpm_order", "user_dpms", "auto_submissions")
      return sql(tables.joinToString(" UNION ALL ", postfix = " ORDER BY 1, 2") {
        """
          SELECT '$it', to_jsonb(t) - ARRAY['revision','enabled','address_revision','report_revision','credential_revision','source',
            'author_id','author_name','original_suggestion','disposition','type_name','group_name','closed_by','closed_at','reset_at','reset_by'] FROM $it t
        """.trimIndent()
      })
    }

    fun restartDatabase() {
      DockerClientFactory.instance().client().restartContainerCmd(containerId).exec()
      await().until { execInContainer("pg_isready", "-U", username).exitCode == 0 }
    }
  }

  @Test
  fun clientLimitUpgradeKeepsRecentRecoveryRequests() {
    Pg().use { pg ->
      pg.start()
      pg.legacy()
      pg.runSql("-v", "acknowledge_legacy_days=on",
          "-c", "BEGIN; CREATE TABLE redesign_schema(version integer primary key);",
          *listOf("001-days", "002-revisions", "actions", "003-workflow", "004-manual", "005-decisions",
              "006-access", "007-links", "008-roster", "009-transfers", "010-balances", "011-admin-jobs",
              "012-catalog-autogen", "013-exports")
              .flatMap { listOf("-f", "${pg.root}/migrations/$it.sql") }.toTypedArray(),
          "-c", "INSERT INTO redesign_schema VALUES (8); COMMIT;")
      pg.sql("INSERT INTO access_requests VALUES (false, sha256('a'), now())")
      val schema = pg.schema()
      val before = pg.legacyFacts()
      pg.migrate("-v", "rehearsal_rollback=on")
      assertThat(pg.schema()).isEqualTo(schema)
      pg.migrate()
      pg.migrate()
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("9")
      assertThat(pg.legacyFacts()).isEqualTo(before)
      assertThat(pg.sql("SELECT count(*) FROM access_requests WHERE client_digest IS NULL")).isEqualTo("1")
    }
  }

  @Test
  fun reportScopeSurvivesUpgradeAndTracksRoleAndAssignmentRoundTrips() {
    Pg().use { pg ->
      pg.start()
      pg.legacy()
      pg.runSql("-v", "acknowledge_legacy_days=on",
          "-c", "BEGIN; CREATE TABLE redesign_schema(version integer primary key);",
          *listOf("001-days", "002-revisions", "actions", "003-workflow", "004-manual", "005-decisions",
              "006-access", "007-links", "008-roster", "009-transfers", "010-balances", "011-admin-jobs",
              "012-catalog-autogen")
              .flatMap { listOf("-f", "${pg.root}/migrations/$it.sql") }.toTypedArray(),
          "-c", "INSERT INTO redesign_schema VALUES (7); COMMIT;")
      val schema = pg.schema()
      val before = pg.legacyFacts()
      pg.migrate("-v", "rehearsal_rollback=on")
      assertThat(pg.schema()).isEqualTo(schema)
      pg.migrate()
      pg.migrate()
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("9")
      assertThat(pg.legacyFacts()).isEqualTo(before)
      val scope = "SELECT report_revision FROM users WHERE id=-701"
      pg.sql("UPDATE users SET points=points+1 WHERE id=-701")
      assertThat(pg.sql(scope)).isEqualTo("0")
      pg.sql("UPDATE users SET managerid=2 WHERE id=-701; UPDATE users SET managerid=1 WHERE id=-701")
      assertThat(pg.sql(scope)).isEqualTo("2")
      val account = "SELECT revision FROM users WHERE id=-701"
      val revision = pg.sql(account).toLong()
      pg.sql("INSERT INTO user_roles(user_id,role_id) VALUES(-701,1); DELETE FROM user_roles WHERE user_id=-701")
      assertThat(pg.sql(account).toLong()).isEqualTo(revision + 2)
      assertThat(pg.sql(scope)).isEqualTo("4")
      pg.sql("UPDATE users SET enabled=false WHERE id=-701; UPDATE users SET enabled=true WHERE id=-701")
      assertThat(pg.sql(scope)).isEqualTo("6")
      pg.sql("DELETE FROM user_dpms WHERE user_dpm_id=-701")
      assertThat(pg.sql(scope)).isEqualTo("7")
    }
  }

  @Test
  fun catalogUpgradeReservesOnlyRealDaysAndPurgesPrivateDetails() {
    Pg().use { pg ->
      pg.start()
      pg.legacy()
      pg.runSql("-v", "acknowledge_legacy_days=on",
          "-c", "BEGIN; CREATE TABLE redesign_schema(version integer primary key);",
          *listOf("001-days", "002-revisions", "actions", "003-workflow", "004-manual", "005-decisions",
              "006-access", "007-links", "008-roster", "009-transfers", "010-balances", "011-admin-jobs")
              .flatMap { listOf("-f", "${pg.root}/migrations/$it.sql") }.toTypedArray(),
          "-c", "INSERT INTO redesign_schema VALUES (6); COMMIT;")
      val schema = pg.schema()
      val before = pg.legacyFacts()
      pg.migrate("-v", "rehearsal_rollback=on")
      assertThat(pg.schema()).isEqualTo(schema)
      pg.migrate()
      pg.migrate()
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("9")
      assertThat(pg.legacyFacts()).isEqualTo(before)
      assertThat(pg.sql("SELECT count(*) FROM autogen_days WHERE details_available")).isEqualTo("0")
      pg.sql("""
          UPDATE dpm_groups SET group_name=group_name;
          UPDATE dpms SET name=name;
          UPDATE w2w_colors SET color_name=color_name;
          INSERT INTO dpm_order (dpm_order) VALUES ('[]');
      """)
      assertThat(pg.sql("SELECT revision FROM catalog_revision")).isEqualTo("4")
      pg.sql("""
          INSERT INTO users(id,managerid,username,password,firstname,lastname)
            VALUES (998,1,'private@example.invalid','disabled','Former','Recipient');
          INSERT INTO employee_links VALUES ('uts','sample',998);
          INSERT INTO submission_request_keys VALUES (1,'00000000-0000-0000-0000-000000000998');
          INSERT INTO reviewed_commands(owner_id,request_id,kind,input,account_ids)
            VALUES (1,'00000000-0000-0000-0000-000000000998','AUTOGEN','{}','{998}');
          INSERT INTO auto_submissions(submitted) VALUES ('2031-12-25 20:00-05');
          INSERT INTO autogen_batches(day,snapshot,account_ids) VALUES ('2031-12-25','{}','{998}');
      """)
      val available = "SELECT details_available FROM autogen_days WHERE day='2031-12-25'"
      assertThat(pg.sql(available)).isEqualTo("t")
      assertThat(pg.psql("-c", "UPDATE autogen_batches SET snapshot='{}'").exitCode).isNotZero()
      pg.sql("DELETE FROM users WHERE id=998")
      assertThat(pg.sql("SELECT count(*) FROM employee_links")).isEqualTo("0")
      assertThat(pg.sql("SELECT count(*) FROM reviewed_commands")).isEqualTo("0")
      assertThat(pg.sql("SELECT count(*) FROM submission_request_keys")).isEqualTo("1")
      assertThat(pg.sql(available)).isEqualTo("f")
    }
  }

  @Test
  fun jobsUpgradePreservesAuthorAndAllowsOnlyTheLiveLinkToBeRemoved() {
    Pg().use { pg ->
      pg.start()
      pg.legacy()
      pg.runSql("-v", "acknowledge_legacy_days=on",
          "-c", "BEGIN; CREATE TABLE redesign_schema(version integer primary key);",
          "-f", "${pg.root}/migrations/001-days.sql", "-f", "${pg.root}/migrations/002-revisions.sql",
          "-f", "${pg.root}/migrations/actions.sql", "-f", "${pg.root}/migrations/003-workflow.sql",
          "-f", "${pg.root}/migrations/004-manual.sql", "-f", "${pg.root}/migrations/005-decisions.sql",
          "-f", "${pg.root}/migrations/006-access.sql", "-f", "${pg.root}/migrations/007-links.sql",
          "-f", "${pg.root}/migrations/008-roster.sql", "-f", "${pg.root}/migrations/009-transfers.sql",
          "-f", "${pg.root}/migrations/010-balances.sql",
          "-c", "INSERT INTO redesign_schema VALUES (5); COMMIT;")
      val schema = pg.schema()
      val revisions = "SELECT user_dpm_id, revision, approved, ignored, disposition FROM user_dpms ORDER BY 1"
      val before = pg.sql(revisions)
      assertThat(before).isNotEmpty()
      pg.migrate("-v", "rehearsal_rollback=on")
      assertThat(pg.schema()).isEqualTo(schema)
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("5")
      pg.migrate()
      pg.migrate()
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("9")
      assertThat(pg.sql(revisions)).isEqualTo(before)
      val authors = "SELECT user_dpm_id,author_id,author_name FROM user_dpms ORDER BY 1"
      val saved = pg.sql(authors)
      pg.sql("UPDATE user_dpms SET create_id=NULL")
      assertThat(pg.sql(authors)).isEqualTo(saved)
      assertThat(pg.sql("SELECT count(*) FROM user_dpms WHERE reset_at IS NOT NULL OR reset_by IS NOT NULL")).isEqualTo("0")
      assertThat(pg.sql("SELECT count(*) FROM admin_jobs")).isEqualTo("0")
      assertThat(pg.sql("SELECT count(*) FROM balance_messages")).isEqualTo("0")
    }
  }

  @Test
  fun balanceUpgradeDoesNotInferClosuresOrChangeExistingRevisions() {
    Pg().use { pg ->
      pg.start()
      pg.legacy()
      pg.runSql("-v", "acknowledge_legacy_days=on",
          "-c", "BEGIN; CREATE TABLE redesign_schema(version integer primary key);",
          "-f", "${pg.root}/migrations/001-days.sql", "-f", "${pg.root}/migrations/002-revisions.sql",
          "-f", "${pg.root}/migrations/actions.sql", "-f", "${pg.root}/migrations/003-workflow.sql",
          "-f", "${pg.root}/migrations/004-manual.sql", "-f", "${pg.root}/migrations/005-decisions.sql",
          "-f", "${pg.root}/migrations/006-access.sql", "-f", "${pg.root}/migrations/007-links.sql",
          "-f", "${pg.root}/migrations/008-roster.sql", "-f", "${pg.root}/migrations/009-transfers.sql",
          "-c", "INSERT INTO redesign_schema VALUES (4); COMMIT;")
      val schema = pg.schema()
      val revisions = "SELECT user_dpm_id, revision, approved, ignored, disposition FROM user_dpms ORDER BY 1"
      val before = pg.sql(revisions)
      assertThat(before).isNotEmpty()
      pg.migrate("-v", "rehearsal_rollback=on")
      assertThat(pg.schema()).isEqualTo(schema)
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("4")
      pg.migrate()
      pg.migrate()
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("9")
      assertThat(pg.sql(revisions)).isEqualTo(before)
      assertThat(pg.sql("SELECT count(*) FROM user_dpms WHERE closed_at IS NOT NULL OR closed_by IS NOT NULL"))
          .isEqualTo("0")
    }
  }

  @Test
  fun rosterUpgradeInvalidatesReviewedRolesWithoutChangingCredentials() {
    Pg().use { pg ->
      pg.start()
      pg.legacy()
      pg.runSql("-v", "acknowledge_legacy_days=on",
          "-c", "BEGIN; CREATE TABLE redesign_schema(version integer primary key);",
          "-f", "${pg.root}/migrations/001-days.sql", "-f", "${pg.root}/migrations/002-revisions.sql",
          "-f", "${pg.root}/migrations/actions.sql", "-f", "${pg.root}/migrations/003-workflow.sql",
          "-f", "${pg.root}/migrations/004-manual.sql", "-f", "${pg.root}/migrations/005-decisions.sql",
          "-f", "${pg.root}/migrations/006-access.sql", "-f", "${pg.root}/migrations/007-links.sql",
          "-c", "INSERT INTO redesign_schema VALUES (3); COMMIT;")
      val before = pg.schema()
      pg.migrate("-v", "rehearsal_rollback=on")
      assertThat(pg.schema()).isEqualTo(before)
      pg.migrate()
      pg.migrate()
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("9")
      val query = "SELECT revision, address_revision, credential_revision FROM users WHERE id="
      val other = pg.sql(query + "2")
      pg.sql("UPDATE user_roles SET role_id=role_id WHERE user_id=1")
      assertThat(pg.sql(query + "1")).isEqualTo("0|0|0")
      pg.sql("UPDATE user_roles SET role_id=(SELECT role_id FROM roles WHERE name='MANAGER') WHERE user_id=1")
      assertThat(pg.sql(query + "1")).isEqualTo("1|0|0")
      pg.sql("DELETE FROM user_roles WHERE user_id=1")
      assertThat(pg.sql(query + "1")).isEqualTo("2|0|0")
      pg.sql("INSERT INTO user_roles SELECT 1, role_id FROM roles WHERE name='ADMIN'")
      assertThat(pg.sql(query + "1")).isEqualTo("3|0|0")
      assertThat(pg.sql(query + "2")).isEqualTo(other)
    }
  }

  @Test
  fun accessUpgradePreservesExistingAccountsAndRejectsNewAddressCollisions() {
    Pg().use { pg ->
      pg.start()
      pg.legacy()
      pg.runSql("-v", "acknowledge_legacy_days=on",
          "-c", "BEGIN; CREATE TABLE redesign_schema(version integer primary key);",
          "-f", "${pg.root}/migrations/001-days.sql", "-f", "${pg.root}/migrations/002-revisions.sql",
          "-f", "${pg.root}/migrations/actions.sql", "-f", "${pg.root}/migrations/003-workflow.sql",
          "-f", "${pg.root}/migrations/004-manual.sql", "-f", "${pg.root}/migrations/005-decisions.sql",
          "-c", "INSERT INTO redesign_schema VALUES (2); COMMIT;")
      pg.sql("UPDATE users SET username=' TEST@account.COM ' WHERE id=2")
      val before = pg.legacyFacts()
      pg.migrate("-v", "rehearsal_rollback=on")
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("2")
      pg.migrate()
      pg.migrate()
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("9")
      assertThat(pg.legacyFacts()).isEqualTo(before)
      assertThat(pg.psql("-c", "UPDATE users SET username='test@account.com' WHERE id=3").exitCode)
          .isNotZero()
      pg.sql("UPDATE users SET points=0, credential_revision=55 WHERE id=1")
      assertThat(pg.sql("SELECT credential_revision FROM users WHERE id=1")).isEqualTo("0")
      pg.sql("UPDATE users SET password=repeat('x',60), changed=true WHERE id=1")
      pg.sql("UPDATE users SET enabled=false WHERE id=1")
      pg.sql("UPDATE users SET enabled=true WHERE id=1")
      assertThat(pg.sql("SELECT credential_revision FROM users WHERE id=1")).isEqualTo("3")
    }
  }

  @Test
  fun versionOneReceiptsAndHistoricalFactsSurviveWorkflowUpgrade() {
    Pg().use { pg ->
      pg.start()
      pg.legacy()
      pg.runSql("-v", "ON_ERROR_STOP=on", "-v", "acknowledge_legacy_days=on",
          "-c", "BEGIN; CREATE TABLE redesign_schema(version integer primary key);",
          "-f", "${pg.root}/migrations/001-days.sql", "-f", "${pg.root}/migrations/002-revisions.sql",
          "-f", "${pg.root}/migrations/actions.sql", "-c", """
            INSERT INTO redesign_schema VALUES (1);
            INSERT INTO submission_request_keys VALUES (1, gen_random_uuid());
            INSERT INTO submission_receipts
              (owner_id,request_id,event_id,recipient_id,event_revision,account_revision,decision,registered_at)
              SELECT owner_id,request_id,-701,-701,0,0,'APPROVE',now() FROM submission_request_keys;
            COMMIT;
          """)
      val before = pg.legacyFacts()
      val label = pg.sql("SELECT name FROM dpms WHERE dpm_id=6")
      pg.migrate("-v", "rehearsal_rollback=on")
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("1")
      pg.migrate()
      pg.migrate()
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("9")
      assertThat(pg.legacyFacts()).isEqualTo(before)
      assertThat(pg.sql("SELECT status FROM submission_receipts")).isEqualTo("REGISTERED")
      pg.sql("UPDATE dpms SET name='Edited' WHERE dpm_id=6")
      assertThat(pg.sql("SELECT type_name FROM user_dpms WHERE user_dpm_id=-701")).isEqualTo(label)
      assertThat(pg.sql("SELECT revision FROM user_dpms WHERE user_dpm_id=-701")).isEqualTo("0")
      assertThat(pg.psql("-c", "UPDATE user_dpms SET group_name='Changed'").exitCode).isNotZero()
    }
  }

  @Test
  fun cleanAndPopulatedInstallsConverge() {
    val clean = Pg().use { pg ->
      pg.start()
      pg.copy("db_scripts")
      pg.runSql("-f", "${pg.root}/init.sql")
      assertThat(pg.sql("SELECT to_regclass('redesign_schema')")).isEqualTo("redesign_schema")
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("9")
      val before = pg.legacyFacts()
      assertThat(pg.psql("-v", "ON_ERROR_STOP=0", "-f", "${pg.root}/init.sql").exitCode).isNotZero()
      assertThat(pg.legacyFacts()).isEqualTo(before)
      pg.schema()
    }
    Pg().use { pg ->
      pg.start()
      pg.legacy()
      val before = pg.legacyFacts()
      val legacy = pg.schema()
      val preflight = pg.psql("-f", pg.upgrade)
      assertThat(preflight.exitCode).isNotZero()
      assertThat(preflight.stderr).contains("2026-12-24", "2 markers", "2026-12-25",
          "unverifiable", "acknowledge_legacy_days")
      assertThat(pg.schema()).isEqualTo(legacy)
      pg.migrate("-v", "rehearsal_rollback=on")
      assertThat(pg.schema()).isEqualTo(legacy)
      assertThat(pg.legacyFacts()).isEqualTo(before)

      // Kill only the upgrading session after DDL and backfills, before the version stamp.
      val actions = "${pg.root}/migrations/actions.sql"
      assertThat(pg.execInContainer("sh", "-c",
          "echo 'SELECT pg_terminate_backend(pg_backend_pid());' >> $actions").exitCode).isZero()
      val interrupted = pg.psql("-v", "acknowledge_legacy_days=on", "-f", pg.upgrade)
      assertThat(interrupted.exitCode).isNotZero()
      assertThat(interrupted.stderr).contains("terminating connection")
      assertThat(pg.schema()).isEqualTo(legacy)
      assertThat(pg.legacyFacts()).isEqualTo(before)
      pg.copy("db_scripts/migrations/actions.sql", actions)
      pg.migrate()
      assertThat(pg.schema()).isEqualTo(clean)
      assertThat(pg.legacyFacts()).isEqualTo(before)
      assertThat(pg.sql("SELECT version FROM redesign_schema")).isEqualTo("9")
      assertThat(pg.sql("""
          SELECT count(*) FROM user_dpms WHERE source IS NULL AND original_suggestion IS NULL
            AND disposition IS NULL AND author_id = 1 AND author_name = 'Test Admin' AND revision = 0
      """)).isEqualTo("4")
      pg.restartDatabase()
      pg.runSql("-f", pg.upgrade)
      assertThat(pg.schema()).isEqualTo(clean)
      assertThat(pg.legacyFacts()).isEqualTo(before)
      assertThat(pg.sql("SELECT day, details_available FROM autogen_days ORDER BY day").lines())
          .containsExactly("2026-12-24|f", "2026-12-25|f")
      pg.sql("INSERT INTO redesign_schema VALUES (10)")
      assertThat(pg.psql("-f", pg.upgrade).exitCode).isNotZero()
    }
  }

  @Test
  fun aSingleMarkerIsStillAmbiguousAndInvalidTimesCannotBeAcknowledged() {
    Pg().use { pg ->
      pg.start()
      pg.legacy()
      pg.sql("DELETE FROM auto_submissions WHERE auto_submission_id <> 1")
      val single = pg.psql("-c", "SET client_min_messages = warning", "-f", pg.upgrade)
      assertThat(single.exitCode).isNotZero()
      assertThat(single.stderr).contains("2026-12-24", "1 marker", "unverifiable")
      pg.sql("INSERT INTO auto_submissions(submitted) VALUES ('infinity')")
      val invalid = pg.psql("-v", "acknowledge_legacy_days=on", "-f", pg.upgrade)
      assertThat(invalid.exitCode).isNotZero()
      assertThat(invalid.stderr).contains("Non-finite AutoGen timestamp")
      assertThat(pg.sql("SELECT to_regclass('redesign_schema')")).isEmpty()
    }
  }

  @Test
  fun lateLegacyWriteWaitsForBridgeAndCleanupCannotReopenADay() {
    Pg().use { pg ->
      pg.start()
      pg.legacy()
      pg.sql("INSERT INTO auto_submissions(submitted) SELECT max(submitted) FROM auto_submissions")
      DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { connection ->
        connection.autoCommit = false
        connection.createStatement().execute("LOCK TABLE users IN ACCESS SHARE MODE")
        val workers = Executor { Thread.startVirtualThread(it) }
        val migrating = CompletableFuture.runAsync({ pg.migrate() }, workers)
        await().until {
          pg.sql("""
              SELECT EXISTS (SELECT FROM pg_locks WHERE relation = 'auto_submissions'::regclass
                AND mode IN ('ShareRowExclusiveLock','AccessExclusiveLock','ExclusiveLock') AND granted)
          """) == "t"
        }
        // Even if the session default is repeatable read, a second upgrade
        // needs a fresh snapshot after acquiring the serialization lock.
        val retry = CompletableFuture.runAsync({
          pg.runSql("-c", "SET default_transaction_isolation = 'repeatable read'", "-f", pg.upgrade)
        }, workers)
        await().until {
          pg.sql("SELECT EXISTS (SELECT FROM pg_locks WHERE locktype = 'advisory' AND NOT granted)") == "t"
        }
        val late = CompletableFuture.runAsync({
          pg.sql("INSERT INTO auto_submissions(submitted) VALUES ('2027-07-01 03:59:59+00')")
        }, workers)
        await().until {
          pg.sql("""
              SELECT EXISTS (SELECT FROM pg_locks WHERE relation = 'auto_submissions'::regclass
                AND mode = 'RowExclusiveLock' AND NOT granted)
          """) == "t"
        }
        connection.commit()
        migrating.get(10, TimeUnit.SECONDS)
        retry.get(10, TimeUnit.SECONDS)
        late.get(10, TimeUnit.SECONDS)
      }
      val history = pg.sql("SELECT auto_submission_id, submitted FROM auto_submissions ORDER BY 1")
      pg.sql("DELETE FROM auto_submissions")
      pg.restartDatabase()
      pg.migrate()
      assertThat(pg.sql("SELECT auto_submission_id, submitted FROM autogen_markers ORDER BY 1"))
          .isEqualTo(history)
      assertThat(pg.sql("SELECT day, count(*) FROM autogen_markers GROUP BY day ORDER BY day").lines())
          .containsExactly("2026-12-24|2", "2026-12-25|2", "2027-06-30|1")
      assertThat(pg.psql("-c", "INSERT INTO auto_submissions(submitted) VALUES ('2027-06-30 12:00:00+00')")
          .stderr).contains("autogen_days_pkey")
      assertThat(pg.sql("SELECT count(*) FROM auto_submissions")).isEqualTo("0")
      assertThat(pg.psql("-c", "DELETE FROM autogen_markers").exitCode).isNotZero()
      // An operator bypassing the bridge must leave an observable discrepancy.
      pg.sql("""
          ALTER TABLE auto_submissions DISABLE TRIGGER reserve_autogen_day;
          INSERT INTO auto_submissions(submitted) VALUES ('2027-07-01 04:00:00+00');
      """)
      assertThat(pg.psql("-f", pg.upgrade).stderr).contains("disagree with the preserved history")
    }
  }

  @Test
  fun snapshotsSurviveReassignmentAndBulkChangesAdvanceRevisions() {
    Pg().use { pg ->
      pg.start()
      pg.legacy()
      pg.migrate()
      pg.sql("""
          UPDATE users SET points = 0;
          UPDATE users SET username = 'changed@example.invalid' WHERE id = 1;
          UPDATE dpms SET active = false;
          UPDATE dpm_groups SET active = false;
          UPDATE user_dpms SET ignored = true;
      """)
      assertThat(pg.sql("SELECT enabled, revision, address_revision FROM users WHERE id = 1"))
          .isEqualTo("t|2|1")
      assertThat(pg.sql("SELECT revision, address_revision FROM users WHERE id = 2")).isEqualTo("1|0")
      for (table in listOf("dpms", "dpm_groups", "user_dpms")) {
        assertThat(pg.sql("SELECT DISTINCT revision FROM $table")).isEqualTo("1")
      }
      pg.sql("""
          INSERT INTO user_dpms(create_id, user_id, block, date, dpm_id, points, created_at,
              start_time, end_time, source, original_suggestion)
          VALUES (1, -701, 'EB2', current_date, 3, 2, now(), '00:00', '01:00', 'manual', 0);
          UPDATE user_dpms SET create_id = 2;
          UPDATE users SET managerid = 2 WHERE managerid = 1;
          DELETE FROM users WHERE id = 1;
      """)
      assertThat(pg.sql("SELECT author_id, author_name, count(*) FROM user_dpms GROUP BY 1,2"))
          .isEqualTo("1|Test Admin|5")
      for (change in listOf("author_id=2", "author_name='New'", "source=NULL", "original_suggestion=2")) {
        assertThat(pg.psql("-c", "UPDATE user_dpms SET $change WHERE source='manual'").exitCode)
            .isNotZero()
      }
    }
  }
}
