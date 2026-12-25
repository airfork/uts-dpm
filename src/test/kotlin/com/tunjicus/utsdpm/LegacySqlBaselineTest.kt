package com.tunjicus.utsdpm

import java.io.File
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.MountableFile

class LegacySqlBaselineTest {
  private class Pg : PostgreSQLContainer<Pg>("postgres:16-alpine")

  @Test
  fun currentCleanInstall() = bootstrap(File("db_scripts"), legacy = false)

  @Test
  fun bootstrapAndRetainLegacyFacts() =
      bootstrap(File("src/test/resources/legacy/35e9444/db_scripts"), legacy = true)

  private fun bootstrap(source: File, legacy: Boolean) {
    Pg().use { pg ->
      pg.start()
      fun copy(file: File, destination: String) {
        pg.copyFileToContainer(MountableFile.forHostPath(file.absolutePath), destination)
      }
      fun psql(vararg args: String): String {
        val result = pg.execInContainer(
            "psql", "-X", "-qAt", "-v", "ON_ERROR_STOP=1",
            "-U", pg.username, "-d", pg.databaseName, *args)
        assertThat(result.exitCode).withFailMessage("%s", result.stderr).isZero()
        return result.stdout.trim()
      }

      val root = "/docker-entrypoint-initdb.d"
      assertThat(pg.execInContainer("mkdir", "-p", "$root/scripts").exitCode).isZero()
      copy(source.resolve("init.sql"), "$root/init.sql")
      source.resolve("scripts").listFiles().orEmpty().filter { it.extension == "sql" }.forEach {
        copy(it, "$root/scripts/${it.name}")
      }
      psql("-f", "$root/init.sql")
      assertThat(psql("-c", "SELECT count(*) > 0 FROM dpm_order")).isEqualTo("t")
      if (!legacy) return

      // A populated upgrade must start from the timestamp-only submission model.
      assertThat(psql("-c", """
          SELECT column_name FROM information_schema.columns
          WHERE table_schema = 'public' AND table_name = 'auto_submissions'
          ORDER BY ordinal_position
      """.trimIndent()).lines()).containsExactly("submitted", "auto_submission_id")
      copy(File("src/test/resources/legacy/records.sql"), "/tmp/records.sql")
      psql("-f", "/tmp/records.sql")
      val projection = """
          SELECT d.user_dpm_id, d.user_id, d.create_id, d.dpm_id, u.points,
                 d.points, d.approved, d.ignored, d.date, d.created_at AT TIME ZONE 'UTC'
          FROM user_dpms d JOIN users u ON u.id = d.user_id
          WHERE d.user_id = -701 ORDER BY d.user_dpm_id
      """.trimIndent()
      assertThat(psql("-c", projection).lines()).containsExactly(
          "-704|-701|1|3|4|120|t|t|2023-01-01|2023-01-02 05:00:00",
          "-703|-701|1|6|4|-1|f|t|2023-01-01|2023-01-02 05:00:00",
          "-702|-701|1|3|4|2|t|f|2023-01-01|2023-01-02 05:00:00",
          "-701|-701|1|6|4|-1|f|f|2023-01-01|2023-01-02 05:00:00")
      assertThat(psql("-c", """
          SELECT (submitted AT TIME ZONE 'America/New_York')::date AS day, count(*)
          FROM auto_submissions GROUP BY 1 ORDER BY 1
      """.trimIndent()).lines()).containsExactly("2026-12-24|2", "2026-12-25|1")
    }
  }
}
