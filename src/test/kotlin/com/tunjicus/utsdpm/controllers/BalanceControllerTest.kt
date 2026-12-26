package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.paired.PairedServer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.*
import org.springframework.jdbc.core.JdbcTemplate

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BalanceControllerTest {
  private val server = PairedServer(port = 0)
  private val db get() = server.context.getBean(JdbcTemplate::class.java)
  private val mapper = ObjectMapper()
  private val client = HttpClient.newHttpClient()
  private lateinit var admin: String

  @BeforeAll fun start() = server.start()
  @AfterAll fun stop() = server.close()
  @BeforeEach fun reset() {
    server.restart(reset = true)
    admin = token("test@account.com")
  }

  private fun request(route: String, token: String? = admin, body: String? = null, status: Int = 200,
      method: String = "POST"): JsonNode {
    val port = server.context.environment.getRequiredProperty("local.server.port")
    val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$route")).timeout(Duration.ofSeconds(20))
    if (token != null) builder.header("Authorization", "Bearer $token")
    if (body != null) builder.header("Content-Type", "application/json")
        .method(method, HttpRequest.BodyPublishers.ofString(body))
    val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    val description = if (route.endsWith("/register")) "$route $body" else route
    assertThat(response.statusCode()).describedAs(description).isEqualTo(status)
    return mapper.readTree(response.body())
  }

  private fun token(email: String) = request("auth/login", null,
      """{"username":"$email","password":"testAccount"}""")["token"].asText()
  private fun secondAdmin(): String {
    db.update("update user_roles set role_id=1 where user_id=2")
    return token("jane@doe.com")
  }

  private fun revision(id: Int) = db.queryForObject("select revision from users where id=?", Long::class.java, id)
  private fun points(id: Int = 8) = db.queryForObject("select points from users where id=?", Int::class.java, id)
  private fun eventRevision(id: Int) =
      db.queryForObject("select revision from user_dpms where user_dpm_id=?", Long::class.java, id)
  private fun input(kind: String = "ADJUST", id: Int = 8, delta: Int = 60, reason: String = "Shift correction",
      event: Int = 1): String {
    val fields = mutableMapOf<String, Any?>("kind" to kind, "recipientId" to id, "accountRevision" to revision(id))
    when (kind) {
      "ADJUST" -> fields.putAll(mapOf("delta" to delta, "reason" to reason))
      "REVERSE" -> fields.putAll(mapOf("eventId" to event, "eventRevision" to eventRevision(event)))
    }
    return mapper.writeValueAsString(fields)
  }

  private fun path() = "balances/${UUID.randomUUID()}"
  private fun state(id: Int = 8, token: String = admin) = request("balances/people/$id", token)
  private fun register(body: String, token: String = admin) = path().also {
    val receipt = request("$it/register", token, body)
    assertThat(receipt["requestId"].asText()).isEqualTo(it.substringAfterLast('/'))
    assertThat(receipt["status"].asText()).isEqualTo("REGISTERED")
    assertThat(receipt["input"]).isEqualTo(mapper.readTree(body))
  }
  private fun execute(path: String, token: String = admin) = request("$path/execute", token, "")
  private fun done(path: String) = request("$path/acknowledge", body = "", status = 204)

  @Test
  fun onlyTheOwnerRecoversOutstandingWorkWhileAllAdminsSeeTheCompletedEffect() {
    val other = secondAdmin()
    val body = input()
    val path = path()
    request("balances/people/8", null, status = 401)
    for (role in listOf("manager", "supervisor", "analyst", "driver")) {
      val user = token("$role@example.invalid")
      request("balances/people/8", user, status = 403)
      request("$path/register", user, body, 403)
      request(path, user, status = 403)
      for (operation in listOf("execute", "cancel", "acknowledge")) request("$path/$operation", user, "", 403)
    }
    request("balances/people/999", status = 404)
    request("$path/register", body = body.replace("\"recipientId\":8", "\"recipientId\":999"), status = 404)
    request("$path/execute", body = "", status = 404)
    val before = db.queryForList("select * from user_dpms order by user_dpm_id")
    val registered = request("$path/register", body = body)
    server.restart()
    assertThat(state()["outstanding"].single()).isEqualTo(registered)
    assertThat(registered["status"].asText()).isEqualTo("REGISTERED")
    assertThat(registered["preview"]["name"].asText()).isEqualTo("Ray Test")
    assertThat(registered.has("resolvedAt")).isFalse()
    assertThat(registered["preview"].has("event")).isFalse()
    assertThat(points()).isEqualTo(4)
    assertThat(state()["changes"].size()).isZero()
    assertThat(state(token = other)["outstanding"].size()).isZero()
    assertThat(state(9)["outstanding"].size()).isZero()
    request(path, other, status = 404)
    request(path, body = "{}", status = 400, method = "GET")
    request("balances/people/8", body = "{}", status = 400, method = "GET")
    for (operation in listOf("execute", "cancel", "acknowledge")) {
      request("$path/$operation", other, "", 404)
      request("$path/$operation", body = "{}", status = 400)
    }
    request("$path/acknowledge", body = "", status = 409)
    request("$path/register", body = input(delta = -1), status = 409)
    val competitor = path()
    request("$competitor/register", body = body, status = 409)
    request("$competitor/execute", body = "", status = 404)
    val applied = execute(path)
    server.restart()
    assertThat(applied["status"].asText()).isEqualTo("APPLIED")
    assertThat(applied["resolvedAt"].asText()).isEqualTo("2026-12-25T17:00:00Z")
    assertThat(applied["preview"]).isEqualTo(registered["preview"])
    assertThat(applied.has("rejection")).isFalse()
    assertThat(state()["outstanding"].single()).isEqualTo(applied)
    assertThat(state(token = other)["outstanding"].size()).isZero()
    request("$competitor/register", body = input(), status = 409)
    done(path)
    assertThat(state()["outstanding"].size()).isZero()
    assertThat(request(path)).isEqualTo(applied)
    assertThat(request("$path/register", body = body)).isEqualTo(applied)
    assertThat(execute(path)).isEqualTo(applied)
    assertThat(request("$path/cancel", body = "")).isEqualTo(applied)
    assertThat(points()).isEqualTo(64)
    val history = state()["changes"]
    assertThat(state(token = other)["changes"]).isEqualTo(history)
    assertThat(state(9)["changes"].size()).isZero()
    assertThat(history.single()).isEqualTo(mapper.readTree("""
        {"requestId":"${path.substringAfterLast('/')}","actorId":1,"kind":"ADJUST",
         "occurredAt":"2026-12-25T17:00:00Z","before":4,"delta":60,"after":64,"closed":0,"reason":"Shift correction"}
    """))
    assertThat(db.queryForList("select * from user_dpms order by user_dpm_id")).isEqualTo(before)
    assertThat(db.queryForList("select * from mail_outbox")).isEmpty()
    assertThat(request("roster/8/history", token("manager@example.invalid")).toString())
        .doesNotContain("Shift correction", "revision")
  }

  private fun assertRejected(receipt: JsonNode, reason: String) {
    assertThat(receipt["status"].asText()).isEqualTo("REJECTED")
    assertThat(receipt["rejection"].asText()).isEqualTo(reason)
    assertThat(receipt["resolvedAt"].asText()).isEqualTo("2026-12-25T17:00:00Z")
  }

  private fun rejectRegistration(body: String, reason: String) {
    val path = path()
    val rejected = request("$path/register", body = body)
    assertRejected(rejected, reason)
    assertThat(execute(path)).isEqualTo(rejected)
    assertThat(request("$path/register", body = body)).isEqualTo(rejected)
    done(path)
  }

  @Test
  fun onlyExactWholeValuesAndActionFieldsCanBeReviewedAndCancellationIsFinal() {
    val path = path()
    val adjust = input()
    val reverse = input("REVERSE")
    val conversion = input("FULL_TIME")
    val invalid = listOf("", "null", "[]", "{}", "{", "$adjust {}", adjust.replace("ADJUST", "adjust"),
        adjust.replace("ADJUST", "PART_TIME"), adjust.replace("ADJUST", "REVERSE"),
        adjust.replace("8,", "0,"), adjust.replace("8,", "8.1,"), adjust.replace("8,", "4294967304,"),
        adjust.replace("8,", "\"8\","), adjust.replace("\"accountRevision\":0,", ""),
        adjust.replace("\"accountRevision\":0", "\"accountRevision\":-1"),
        adjust.replace("\"delta\":60", "\"delta\":2,\"delta\":60"),
        input(delta = 0), input(delta = 65536), input(delta = -65536),
        input(reason = "   "), input(reason = "x".repeat(241)), input(reason = "a\u0000b"),
        adjust.replace("\"Shift correction\"", "true"), adjust.replace("60", "1e1"),
        adjust.replace("60", "1.0"), adjust.replace("60", "\"60\""), adjust.replace("60", "4294967297"),
        adjust.replace("60", "null"), adjust.replace("60", "false"), adjust.replace("60", "0.1"),
        conversion.replace("}", ",\"reason\":null}"), conversion.replace("}", ",\"preview\":{}}"),
        reverse.replace("\"eventId\":1", "\"eventId\":1.9"), reverse.replace("\"eventId\":1,", ""),
        reverse.replace("\"eventRevision\":0", "\"eventRevision\":\"0\""),
        reverse.replace("\"eventRevision\":0", "\"eventRevision\":9223372036854775808"),
        reverse.replace("}", ",\"delta\":-2}"))
    for (body in invalid) request("$path/register", body = body, status = 400)
    assertThat(state()["outstanding"].size()).isZero()
    val reason = "a".repeat(240)
    val review = request("$path/register", body = input(reason = " $reason "))
    assertThat(review["input"]["reason"].asText()).isEqualTo(reason)
    val canceled = request("$path/cancel", body = "")
    assertRejected(canceled, "CANCELED")
    assertThat(execute(path)).isEqualTo(canceled)
    assertThat(request("$path/register", body = input(reason = " $reason "))).isEqualTo(canceled)
    assertThat(state()["outstanding"].single()).isEqualTo(canceled)
    request("${path()}/register", body = adjust, status = 409)
    done(path)
    assertThat(points()).isEqualTo(4)
    assertThat(state()["changes"].size()).isZero()
  }

  private fun row(event: Int, token: String = admin) =
      request("roster/8/history", token)["rows"].single { it["id"].asInt() == event }

  private fun assertReportedStatuses(first: String, second: String) {
    val legacy = request("dpms/user/8")["content"].associate { it["block"].asText() to it["status"].asText() }
    val port = server.context.environment.getRequiredProperty("local.server.port")
    val download = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/datagen/dpms"))
        .header("Authorization", "Bearer $admin").build()
    val response = client.send(download, HttpResponse.BodyHandlers.ofByteArray())
    assertThat(response.statusCode()).isEqualTo(200)
    val exported = XSSFWorkbook(response.body().inputStream()).use { book ->
      book.getSheet("DPMs").drop(1).filter { it.getCell(0).stringCellValue == "Ray" }
          .associate { it.getCell(2).stringCellValue to it.getCell(10).stringCellValue }
    }
    val expected = mapOf("EB1" to first, "EB2" to second)
    assertThat(mapOf("legacy" to legacy, "xlsx" to exported))
        .isEqualTo(mapOf("legacy" to expected, "xlsx" to expected))
  }

  private fun assertImpact(path: String, before: Int, delta: Int, after: Int): JsonNode {
    val preview = request(path)["preview"]
    assertThat(listOf("before", "delta", "after").map { preview[it].intValue() })
        .containsExactly(before, delta, after)
    return preview
  }

  @Test
  fun conversionClosesPendingAcrossAllDatesThenReversalSubtractsFromTheNewBalanceOnce() {
    val driver = token("driver@example.invalid")
    val manager = token("manager@example.invalid")
    db.update("update user_dpms set created_at='2010-12-24 00:00Z',date='2010-12-23' where user_dpm_id=2")
    val original = row(1)
    assertReportedStatuses("Approved", "Pending")
    val conversion = register(input("FULL_TIME"))
    val impact = assertImpact(conversion, 4, -4, 0)
    assertThat(impact["pending"].intValue()).isOne()
    assertThat(impact.fieldNames().asSequence().toList())
        .containsExactlyInAnyOrder("name", "before", "delta", "after", "pending")
    assertThat(request("dpms/queue", manager)["rows"].single()["id"].intValue()).isEqualTo(2)
    assertThat(execute(conversion)["status"].asText()).isEqualTo("APPLIED")
    done(conversion)
    assertThat(points()).isZero()
    assertThat(request("roster/8/history")["person"]["fullTime"].booleanValue()).isTrue()
    assertThat(request("dpms/queue", manager)["rows"].size()).isZero()
    assertThat(row(1)).isEqualTo(original)
    assertReportedStatuses("Approved", "Closed")
    assertThat(request("dpms/history", driver)["rows"].single()["id"].intValue()).isOne()
    val closed = row(2)
    assertThat(closed["status"].asText()).isEqualTo("Closed")
    assertThat(closed["points"].intValue()).isEqualTo(-1)
    assertThat(closed["decisions"].size()).isZero()
    assertThat(closed["closure"]).isEqualTo(mapper.readTree("""{"actorId":1,"occurredAt":"2026-12-25T17:00:00Z"}"""))
    assertThat(row(2, manager)["closure"]).isEqualTo(closed["closure"])
    assertThat(row(2, manager).has("revision")).isFalse()
    assertThat(closed["revision"].longValue()).isEqualTo(eventRevision(2))
    assertThat(db.queryForList("select * from decision_effects")).isEmpty()
    assertThat(db.queryForList("select * from mail_outbox")).isEmpty()
    val change = state()["changes"].single()
    assertThat(change["kind"].asText()).isEqualTo("FULL_TIME")
    assertThat(change["closed"].intValue()).isOne()
    assertThat(change.has("reason")).isFalse()

    val body = input("REVERSE")
    val reversal = register(body)
    val preview = assertImpact(reversal, 0, -2, -2)
    assertThat(preview["event"]).isEqualTo(mapper.readTree("""
        {"id":1,"date":"2026-12-24","typeName":"Voluntary Clinic/Road Test Passed","block":"EB1","points":2}
    """))
    val result = execute(reversal)
    assertThat(result["status"].asText()).isEqualTo("APPLIED")
    assertThat(execute(reversal)).isEqualTo(result)
    done(reversal)
    assertThat(request("$reversal/register", body = body)).isEqualTo(result)
    rejectRegistration(input("REVERSE"), "IMPACT_UNAVAILABLE")
    assertThat(points()).isEqualTo(-2)
    assertThat(request("dpms/balance", driver)["points"].intValue()).isEqualTo(-2)
    assertThat(request("dpms/history", driver)["rows"].size()).isZero()
    assertThat(request("dpms/queue")["rows"].size()).isZero()
    assertThat(row(2)).isEqualTo(closed)
    val reversed = row(1, manager)
    assertThat(reversed["status"].asText()).isEqualTo("Reversed")
    assertThat(reversed["points"].intValue()).isEqualTo(2)
    assertThat(reversed["decisions"].single()["adjustment"].intValue()).isEqualTo(-2)
    assertReportedStatuses("Reversed", "Closed")
    val changes = state()["changes"]
    assertThat(changes.size()).isEqualTo(2)
    assertThat(changes.single { it["kind"].asText() == "REVERSE" }["eventId"].intValue()).isOne()
    assertThat(db.queryForList("select decision from mail_outbox", String::class.java)).containsExactly("REVERSE")
    server.drain()
    assertThat(server.mail.single().to).isEqualTo("driver@example.invalid")

    // A later rewrite of the legacy flags cannot erase the recorded reversal.
    db.update("update user_dpms set approved=true, ignored=false, disposition=null where user_dpm_id=1")
    rejectRegistration(input("REVERSE"), "IMPACT_UNAVAILABLE")
    assertThat(points()).isEqualTo(-2)
  }

  @Test
  fun partTimePreservesAllEventsAndBalanceAndIneligibleActionsDoNothing() {
    rejectRegistration(input("PART_TIME"), "IMPACT_UNAVAILABLE")
    rejectRegistration(input("REVERSE", event = 2), "IMPACT_UNAVAILABLE")
    rejectRegistration(input("REVERSE", event = 10), "IMPACT_UNAVAILABLE")
    rejectRegistration(input("REVERSE", id = 10, event = 3), "IMPACT_UNAVAILABLE")
    db.update("update users set fulltime=true where id=8")
    rejectRegistration(input("FULL_TIME"), "IMPACT_UNAVAILABLE")
    val before = db.queryForList("select * from user_dpms order by user_dpm_id")
    val part = register(input("PART_TIME"))
    assertImpact(part, 4, 0, 4)
    assertThat(execute(part)["status"].asText()).isEqualTo("APPLIED")
    assertThat(request("roster/8/history")["person"]["fullTime"].booleanValue()).isFalse()
    assertThat(points()).isEqualTo(4)
    assertThat(db.queryForList("select * from user_dpms order by user_dpm_id")).isEqualTo(before)
    assertThat(state()["changes"].single()["closed"].intValue()).isZero()
    assertThat(db.queryForList("select * from mail_outbox")).isEmpty()
  }

  @Test
  fun extremesUseWideArithmeticAndOlderApprovalsIncludingZeroRemainReversible() {
    db.update("update users set points=-32768 where id=8")
    rejectRegistration(input(delta = -1), "BALANCE_OUT_OF_RANGE")
    rejectRegistration(input("REVERSE"), "BALANCE_OUT_OF_RANGE")
    val up = register(input(delta = 65535, reason = "x"))
    assertImpact(up, -32768, 65535, 32767)
    assertThat(execute(up)["status"].asText()).isEqualTo("APPLIED")
    done(up)
    rejectRegistration(input(delta = 1), "BALANCE_OUT_OF_RANGE")
    val down = register(input(delta = -65535))
    assertThat(execute(down)["status"].asText()).isEqualTo("APPLIED")
    done(down)
    assertThat(points()).isEqualTo(-32768)
    assertThat(db.queryForList("select * from mail_outbox")).isEmpty()
    for ((event, amount) in listOf(1 to -32768, 2 to 0, 3 to 32767)) {
      db.update("""
          update user_dpms set points=?, user_id=8, approved=true, ignored=false,
              date='2011-10-09', created_at='2011-10-10 01:00Z' where user_dpm_id=?
      """, amount, event)
      val path = register(input("REVERSE", event = event))
      val before = requireNotNull(points())
      assertImpact(path, before, -amount, before - amount)
      assertThat(execute(path)["status"].asText()).isEqualTo("APPLIED")
      done(path)
      assertThat(row(event)["decisions"].single()["adjustment"].intValue()).isEqualTo(-amount)
      assertThat(row(event)["points"].intValue()).isEqualTo(amount)
      assertThat(points()).isEqualTo(before - amount)
    }
    assertThat(points()).isEqualTo(-32767)
    assertThat(db.queryForList("select * from mail_outbox")).hasSize(3)
  }

  @Test
  fun selfChangesAndDistinctAccountLabelsSurviveLossOfTheActor() {
    val other = secondAdmin()
    val self = register(input(id = 1))
    assertThat(execute(self)["status"].asText()).isEqualTo("APPLIED")
    assertThat(points(1)).isEqualTo(60)
    val collision = register(input(id = 9), other)
    assertThat(request(collision, other)["preview"]["name"].asText()).contains("Alex Kim", "Account #9")
    assertThat(execute(collision, other)["status"].asText()).isEqualTo("APPLIED")
    db.update("delete from users where id=2")
    val change = state(9)["changes"].single()
    assertThat(change["actorId"].intValue()).isEqualTo(2)
    assertThat(change["requestId"].asText()).isEqualTo(collision.substringAfterLast('/'))
    assertThat(db.queryForList("select * from balance_receipts where owner_id=2")).isEmpty()
    db.update("update users set firstname='',lastname='  ' where id=8")
    assertThat(request(register(input()))["preview"]["name"].asText()).isEqualTo("Account #8")
  }

  // Hold a real writer until PostgreSQL identifies the HTTP transaction as
  // blocked on this connection. The competing changes then commit first.
  private fun executeBehindWriter(path: String, lock: String = "select pg_advisory_xact_lock(11706,1)",
      status: Int = 200, competingWrite: () -> Unit = {}): JsonNode =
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
              check(!future.isDone && System.nanoTime() < deadline) { "Execution did not wait for the writer" }
              Thread.sleep(10)
            }
            competingWrite()
            writer.commit()
          } finally {
            writer.rollback()
          }
          future.get(10, TimeUnit.SECONDS)
        }
      }

  @Test
  fun concurrentAdminsApplyOnlyOneChangeAgainstTheSameReview() {
    val other = secondAdmin()
    val paths = listOf(register(input()) to admin, register(input(delta = -10), other) to other)
    val barrier = CyclicBarrier(2)
    val outcomes = Executors.newFixedThreadPool(2).use { pool ->
      paths.map { (path, token) -> pool.submit<JsonNode> {
        barrier.await(10, TimeUnit.SECONDS)
        execute(path, token)
      } }.map { it.get(15, TimeUnit.SECONDS) }
    }
    val winner = outcomes.single { it["status"].asText() == "APPLIED" }
    assertRejected(outcomes.single { it != winner }, "STALE_REVIEW")
    assertThat(paths.map { (path, token) -> execute(path, token) }).isEqualTo(outcomes)
    assertThat(points()).isEqualTo(winner["preview"]["after"].intValue())
    assertThat(state()["changes"].single()["requestId"]).isEqualTo(winner["requestId"])
    assertThat(revision(8)).isEqualTo(1L)
  }

  @Test
  fun waitingForAnAccountOrAnEventDoesNotRebaseTheReview() {
    val adjust = input()
    val path = register(adjust)
    val renamed = executeBehindWriter(path, "update users set firstname='New' where id=8")
    assertRejected(renamed, "STALE_REVIEW")
    assertThat(renamed["preview"]["name"].asText()).isEqualTo("Ray Test")
    done(path)
    rejectRegistration(adjust, "STALE_REVIEW")
    val reverse = input("REVERSE")
    val reversal = register(reverse)
    val edited = executeBehindWriter(reversal, "update user_dpms set notes='Revised' where user_dpm_id=1")
    assertRejected(edited, "STALE_REVIEW")
    done(reversal)
    rejectRegistration(reverse, "STALE_REVIEW")
    assertThat(row(1)["status"].asText()).isEqualTo("Approved")
    assertThat(points()).isEqualTo(4)
    assertThat(state()["changes"].size()).isZero()
    assertThat(db.queryForList("select * from mail_outbox")).isEmpty()
  }

  @Test
  fun conversionRequiresTheSamePendingIdsAndRevisionsEvenWithAnIdenticalCount() {
    val path = register(input("FULL_TIME"))
    db.update("update user_dpms set notes='Correction' where user_dpm_id=2")
    assertRejected(execute(path), "STALE_REVIEW")
    done(path)
    val second = register(input("FULL_TIME"))
    // The insert holds a foreign key lock on the recipient. After it commits
    // the pending count and revision still match. Only the event ID changed.
    val swapped = executeBehindWriter(second, """
        update user_dpms set ignored=true where user_dpm_id=2;
        insert into user_dpms (create_id, user_id, block, date, dpm_id, points, created_at, start_time, end_time, notes, revision)
        values (4, 8, 'EB2', '2026-12-24', 6, -1, '2026-12-25 00:30-05', '23:00', '00:15', 'Correction', 1)
    """)
    assertThat(revision(8)).isZero()
    val replacement = request("dpms/queue")["rows"].single()["id"].intValue()
    assertThat(replacement).isNotEqualTo(2)
    assertThat(eventRevision(replacement)).isEqualTo(1L)
    assertRejected(swapped, "STALE_REVIEW")
    assertThat(points()).isEqualTo(4)
    assertThat(request("roster/8/history")["person"]["fullTime"].booleanValue()).isFalse()
    assertThat(db.queryForList("select * from user_dpms where closed_by is not null")).isEmpty()
  }

  @Test
  fun manualEntryAndApprovalThatCommitDuringTheWaitRequireNewReviews() {
    val manualId = UUID.randomUUID()
    val manual = "dpms/manual/$manualId"
    val submission = """
        {"recipientId":8,"groupId":1,"groupRevision":0,"typeId":3,"typeRevision":0,"date":"2026-12-24",
         "block":"EB3","location":"OFF","startTime":"2315","endTime":"0015","notes":""}
    """
    assertThat(request("$manual/register", body = submission)["status"].asText()).isEqualTo("REGISTERED")
    request("balances/$manualId/register", body = input(), status = 409)
    request("balances/$manualId", status = 404)
    val conversion = register(input("FULL_TIME"))
    val changed = executeBehindWriter(conversion) {
      assertThat(request("$manual/execute", body = """{"override":false}""")["status"].asText()).isEqualTo("APPLIED")
    }
    assertRejected(changed, "STALE_REVIEW")
    done(conversion)
    assertThat(request("dpms/queue")["rows"].size()).isEqualTo(2)
    assertThat(points()).isEqualTo(4)
    val manager = token("manager@example.invalid")
    val decision = "dpms/decisions/${UUID.randomUUID()}"
    val approval = """
        {"eventId":2,"recipientId":8,"eventRevision":0,"accountRevision":0,
         "agedOut":false,"decision":"APPROVE","proposedPoints":2}
    """
    request("$decision/register", manager, approval.replace("APPROVE", "REVERSE"), 400)
    request("$decision/register", manager, approval)
    val body = input()
    val adjust = register(body)
    val stale = executeBehindWriter(adjust) {
      assertThat(request("$decision/execute", manager, "")["outcome"].asText()).isEqualTo("APPROVED")
    }
    assertRejected(stale, "STALE_REVIEW")
    assertThat(request("$adjust/register", body = body)).isEqualTo(stale)
    assertThat(points()).isEqualTo(6)
    assertThat(state()["changes"].size()).isZero()
    done(adjust)
    val reversal = register(input("REVERSE", event = 2))
    assertThat(execute(reversal)["status"].asText()).isEqualTo("APPLIED")
    assertThat(points()).isEqualTo(4)
    val reversed = row(2)
    assertThat(reversed["applied"].intValue()).isEqualTo(2)
    assertThat(reversed["decisions"].map { it["decision"].asText() }).containsExactly("APPROVE", "REVERSE")
    assertThat(state()["changes"].single()["kind"].asText()).isEqualTo("REVERSE")
  }

  @Test
  fun adminAuthorityAndCredentialsAreCheckedAfterAcquiringTheSharedWriterLock() {
    val path = register(input())
    executeBehindWriter(path, status = 403) {
      db.update("update user_roles set role_id=2 where user_id=1")
    }
    request(path, status = 403)
    request("balances/people/8", status = 403)
    db.update("update user_roles set role_id=1 where user_id=1")
    assertThat(request(path)["status"].asText()).isEqualTo("REGISTERED")
    executeBehindWriter(path, status = 403) {
      db.update("update users set changed=false where id=1")
      db.update("update users set changed=true where id=1")
    }
    admin = token("test@account.com")
    assertThat(request(path)["status"].asText()).isEqualTo("REGISTERED")
    assertThat(points()).isEqualTo(4)
    assertThat(state()["changes"].size()).isZero()
  }
}
