package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.paired.PairedServer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.*
import org.springframework.jdbc.core.JdbcTemplate

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TransferControllerTest {
  private val server = PairedServer(port = 0)
  private val db get() = server.context.getBean(JdbcTemplate::class.java)
  private val mapper = ObjectMapper()
  private val client = HttpClient.newHttpClient()
  private val root = "roster/transfers"
  private lateinit var admin: String

  @BeforeAll fun start() = server.start()
  @AfterAll fun stop() = server.close()
  @BeforeEach fun reset() {
    server.restart(reset = true)
    admin = token("test@account.com")
  }

  private fun request(route: String, token: String? = admin, body: String? = null, status: Int = 200): JsonNode {
    val port = server.context.environment.getRequiredProperty("local.server.port")
    val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$route"))
    if (token != null) builder.header("Authorization", "Bearer $token")
    if (body != null) builder.header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
    val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    assertThat(response.statusCode()).describedAs(route).isEqualTo(status)
    return mapper.readTree(response.body())
  }

  private fun token(email: String) = request("auth/login", null,
      """{"username":"$email","password":"testAccount"}""")["token"].asText()
  private fun revision(id: Int) = db.queryForObject("select revision from users where id=?", Long::class.java, id)
  private fun reports(id: Int) =
      db.queryForList("select id from users where managerid=? order by id", Int::class.javaObjectType, id).filterNotNull()
  private fun input(source: Int = 4, replacement: Int? = 5, all: Boolean = false,
      role: String? = null, ids: List<Int> = listOf(8)) = mapper.writeValueAsString(mapOf(
          "sourceId" to source, "sourceRevision" to revision(source),
          "replacementId" to replacement, "replacementRevision" to replacement?.let(::revision),
          "all" to all, "role" to role, "rows" to ids.map {
            mapOf("id" to it, "revision" to revision(it), "pending" to if (it == 8) 1 else 0)
          }))
  private fun path() = "$root/${UUID.randomUUID()}"
  private fun register(body: String) = path().also {
    val result = request("$it/register", body = body)
    assertThat(result["status"].asText()).isEqualTo("REGISTERED")
    assertThat(result["input"]).isEqualTo(mapper.readTree(body))
  }
  private fun execute(path: String) = request("$path/execute", body = "")["status"].asText()

  @Test
  fun blankLegacyNameHasARecoverableAccountLabel() {
    db.update("update users set firstname='', lastname='  ' where id=8")
    val row = request("roster")["rows"].single { it["id"].asInt() == 8 }
    val receipt = register(input())
    server.restart()
    val recovered = request("$root/outstanding").single()
    assertThat(recovered["labels"]["8"].asText()).isEqualTo("Account #8")
    assertThat(row["name"].asText()).isEqualTo("Account #8")
    assertThat(execute(receipt)).isEqualTo("APPLIED")
  }

  @Test
  fun freshManagerDownloadsFollowTheTransferIncludingEarlierRecords() {
    val old = token("manager@example.invalid")
    val next = token("manager2@example.invalid")
    fun countRay(token: String, resource: String, firstNameColumn: Int): Int {
      val port = server.context.environment.getRequiredProperty("local.server.port")
      val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/datagen/$resource"))
          .header("Authorization", "Bearer $token").build()
      val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
      assertThat(response.statusCode()).isEqualTo(200)
      return XSSFWorkbook(response.body().inputStream()).use { book ->
        book.getSheetAt(0).drop(1).count { it.getCell(firstNameColumn).stringCellValue == "Ray" }
      }
    }
    fun checkScope(current: String, other: String) {
      assertThat(countRay(current, "users", 1)).isEqualTo(1)
      assertThat(countRay(other, "users", 1)).isZero()
      assertThat(countRay(current, "dpms", 0)).isEqualTo(2)
      assertThat(countRay(other, "dpms", 0)).isZero()
    }
    checkScope(old, next)
    assertThat(execute(register(input()))).isEqualTo("APPLIED")
    checkScope(next, old)
  }

  @Test
  fun lostRepliesRecoverOwnerScopedLabelsAndResultsAcrossRestarts() {
    val manager = token("manager@example.invalid")
    db.update("update user_roles set role_id=1 where user_id=2")
    val other = token("jane@doe.com")
    val path = path()
    val body = input(ids = listOf(9, 8), all = true)
    request("$root/outstanding", null, status = 401)
    request("$root/outstanding", manager, status = 403)
    request("$path/register", manager, body, 403)
    request("$path/execute", body = "", status = 404)
    request("$path/register", body = body)
    server.restart()
    val registered = request("$root/outstanding").single()
    assertThat(registered["requestId"].asText()).isEqualTo(path.substringAfterLast('/'))
    assertThat(registered["status"].asText()).isEqualTo("REGISTERED")
    assertThat(registered["input"]).isEqualTo(mapper.readTree(body))
    assertThat(registered["labels"]["9"].asText()).contains("Alex Kim", "Account #9")
    assertThat(registered["labels"]["4"].asText()).isEqualTo("Morgan Brooks")
    assertThat(registered["labels"]["5"].asText()).isEqualTo("Robin Patel")
    assertThat(registered.toString()).doesNotContain("@", "ownerId")
    assertThat(request("$root/outstanding", other).size()).isZero()
    request(path, other, status = 404)
    for (operation in listOf("cancel", "execute", "acknowledge")) {
      request("$path/$operation", other, "", 404)
      request("$path/$operation", body = body, status = 400)
    }
    request("$path/acknowledge", body = "", status = 409)
    assertThat(reports(4)).containsExactly(8, 9)
    request("$path/execute", body = "")
    server.restart()
    val applied = request("$root/outstanding").single()
    assertThat(applied["status"].asText()).isEqualTo("APPLIED")
    assertThat(applied["count"].asInt()).isEqualTo(2)
    assertThat(applied["pending"].asInt()).isOne()
    assertThat(reports(4)).isEmpty()
    assertThat(reports(5)).containsExactly(8, 9, 10, 11)
    assertThat(db.queryForObject("select points from users where id=8", Int::class.java)).isEqualTo(4)
    assertThat(db.queryForObject("select author_id from user_dpms where user_dpm_id=2", Int::class.java)).isEqualTo(4)
    db.update("update users set firstname='Renamed' where id=9")
    request("$path/acknowledge", body = "", status = 204)
    assertThat(request("$root/outstanding").size()).isZero()
    assertThat(request(path)).isEqualTo(applied)
    assertThat(request("$path/register", body = body)).isEqualTo(applied)
    request("$path/register", body = input(), status = 409)
    assertThat(request("$path/execute", body = "")).isEqualTo(applied)
    assertThat(request("$path/cancel", body = "")).isEqualTo(applied)
  }

  @Test
  fun cancellationIsFinalAndConversionNeverTruncatesReviewedFields() {
    val path = path()
    val body = input()
    for (bad in listOf("null", "[]", body.replace(":4,", ":4.5,"), body.replace(":4,", ":4294967300,"),
        body.replace("false", "0"), body.replace("\"role\":null,", ""),
        body.replace("\"pending\":1", "\"pending\":\"1\""), body.replace("\"pending\":1", "\"pending\":1,\"extra\":0"))) {
      request("$path/register", body = bad, status = 400)
    }
    request("$path/register", body = body)
    val cancelled = request("$path/cancel", body = "")
    assertThat(cancelled["status"].asText()).isEqualTo("REJECTED")
    assertThat(request("$path/register", body = body)).isEqualTo(cancelled)
    assertThat(request("$path/execute", body = "")).isEqualTo(cancelled)
    assertThat(reports(4)).containsExactly(8, 9)
  }

  @Test
  fun simultaneousCompetingExecutionsMoveOneReportOnce() {
    val paths = listOf(register(input()), register(input(replacement = 1)))
    val barrier = CyclicBarrier(2)
    val outcomes = Executors.newFixedThreadPool(2).use { pool ->
      paths.map { path -> pool.submit<String> {
        barrier.await(10, TimeUnit.SECONDS)
        execute(path)
      } }.map { it.get(15, TimeUnit.SECONDS) }
    }
    assertThat(outcomes).containsExactlyInAnyOrder("APPLIED", "REJECTED")
    assertThat(paths.map(::execute)).isEqualTo(outcomes)
    assertThat(reports(4)).containsExactly(9)
    assertThat(revision(8)).isEqualTo(1L)
  }
  private fun role(id: Int) = db.queryForList("""
      select name from user_roles join roles using (role_id) where user_id=?
  """, String::class.java, id).singleOrNull() ?: "DRIVER"

  @Test
  fun demotionCoversEveryAccountIncludingSelfAndAllowsAnEligibleReportAsReplacement() {
    db.update("update users set managerid=4 where id in (4, 5)")
    fun demotion(replacement: Int = 5, ids: List<Int> = reports(4)) =
        input(replacement = replacement, ids = ids, role = "Supervisor", all = true)
    for (invalid in listOf(demotion(4), demotion(6), demotion(ids = listOf(5, 8, 9)),
        input(role = "Driver"), input(ids = listOf(8, 8)),
        input(source = 1, role = "Analyst", all = true, ids = reports(1)),
        input(replacement = null, ids = emptyList(), all = true, role = "Driver"))) {
      val path = path()
      assertThat(request("$path/register", body = invalid)["status"].asText()).isEqualTo("REJECTED")
      assertThat(execute(path)).isEqualTo("REJECTED")
    }
    val stale = register(demotion())
    db.update("update users set managerid=4 where id=6")
    assertThat(execute(stale)).isEqualTo("REJECTED")
    assertThat(role(4)).isEqualTo("MANAGER")
    assertThat(reports(4)).containsExactly(4, 5, 6, 8, 9)
    assertThat(execute(register(demotion()))).isEqualTo("APPLIED")
    assertThat(role(4)).isEqualTo("SUPERVISOR")
    assertThat(reports(4)).isEmpty()
    assertThat(reports(5)).containsExactly(4, 5, 6, 8, 9, 10, 11)
    val empty = input(source = 2, replacement = null, all = true, role = "Driver", ids = emptyList())
    assertThat(execute(register(empty))).isEqualTo("APPLIED")
    assertThat(role(2)).isEqualTo("DRIVER")
  }

  @Test
  fun reviewedChangesRejectTheEntireSubsetEvenAfterAnEligibilityRoundTrip() {
    for (sql in listOf("update users set firstname='New' where id=9",
        "update users set lastname='New' where id=4",
        "update user_roles set role_id=3 where user_id=5; update user_roles set role_id=2 where user_id=5",
        "update user_dpms set ignored=true where user_dpm_id=2",
        "update user_dpms set ignored=false where user_dpm_id=2")) {
      val body = input(ids = listOf(8, 9)).let {
        if (sql.contains("ignored=false")) it.replace("\"pending\":1", "\"pending\":0") else it
      }
      val path = register(body)
      db.execute(sql)
      assertThat(execute(path)).describedAs(sql).isEqualTo("REJECTED")
      assertThat(reports(4)).containsExactly(8, 9)
    }
    db.update("update users set enabled=false where id=5")
    assertThat(request("${path()}/register", body = input())["status"].asText()).isEqualTo("REJECTED")
  }

  // Let a competing transaction hold its lock until PostgreSQL confirms
  // that the HTTP request is waiting on this exact connection.
  private fun executeBehindWriter(path: String, lock: String, update: String? = null, status: Int = 200): JsonNode =
      db.dataSource!!.connection.use { writer ->
        writer.autoCommit = false
        writer.createStatement().execute(lock)
        val pid = writer.createStatement().executeQuery("select pg_backend_pid()").use {
          it.next()
          it.getInt(1)
        }
        Executors.newSingleThreadExecutor().use { pool ->
          val future = pool.submit<JsonNode> { request("$path/execute", body = "", status = status) }
          try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (db.queryForObject("""
                select count(*) from pg_stat_activity where ? = any(pg_blocking_pids(pid))
            """, Int::class.java, pid) == 0) {
              check(!future.isDone && System.nanoTime() < deadline) { "Transfer did not wait for the writer" }
              Thread.sleep(10)
            }
            if (update != null) writer.createStatement().execute(update)
            writer.commit()
          } finally {
            writer.rollback()
          }
          future.get(10, TimeUnit.SECONDS)
        }
      }

  @Test
  fun anUncommittedNewEventIsCountedAfterTheRecipientLockIsAcquired() {
    val path = register(input(all = true, ids = listOf(8, 9)))
    val result = executeBehindWriter(path, """
        insert into user_dpms (create_id, user_id, block, date, dpm_id, points, created_at, start_time, end_time)
        values (7, 9, 'EB3', '2026-12-24', 3, 2, '2026-12-24 17:00Z', '21:00', '23:00')
    """)
    assertThat(result["status"].asText()).isEqualTo("REJECTED")
    assertThat(reports(4)).containsExactly(8, 9)
  }

  @Test
  fun adminAuthorityIsCheckedAgainAfterWaitingForTheSharedWriterLock() {
    val path = register(input())
    executeBehindWriter(path, "select pg_advisory_xact_lock(11706,1)",
        "update user_roles set role_id=2 where user_id=1", 403)
    request(path, status = 403)
    request("$root/outstanding", status = 403)
    assertThat(reports(4)).containsExactly(8, 9)
    db.update("update user_roles set role_id=1 where user_id=1")
    assertThat(request(path)["status"].asText()).isEqualTo("REGISTERED")
  }
}
