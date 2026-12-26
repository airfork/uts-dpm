package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.tunjicus.utsdpm.paired.PairedServer
import com.tunjicus.utsdpm.services.ApprovalMailWorker
import com.tunjicus.utsdpm.services.BalanceMailWorker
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
class AdminJobControllerTest {
  private val server = PairedServer(port = 0)
  private val db get() = server.context.getBean(JdbcTemplate::class.java)
  private val mapper = ObjectMapper()
  private val client = HttpClient.newHttpClient()
  private val root = "admin-jobs"
  private val reset = """{"kind":"RESET"}"""
  private val all = """{"kind":"EMAIL","audience":"ALL"}"""
  private val delete = """{"kind":"DELETE","targetId":4,"replacementId":5}"""
  private val manager = "manager@example.invalid"
  private lateinit var admin: String

  @BeforeAll fun start() = server.start()
  @AfterAll fun stop() = server.close()
  @BeforeEach fun seed() {
    server.restart(reset = true)
    admin = token("test@account.com")
  }

  private fun http(path: String, token: String?) = HttpRequest.newBuilder(
      URI("http://127.0.0.1:${server.context.environment.getRequiredProperty("local.server.port")}/api/$path"))
      .timeout(Duration.ofSeconds(20)).apply {
        if (token != null) header("Authorization", "Bearer $token")
      }

  private fun request(path: String, body: String? = null, code: Int = 200, token: String? = admin): JsonNode {
    val builder = http(path, token)
    if (body != null) builder.header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
    val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    assertThat(response.statusCode()).describedAs(path).isEqualTo(code)
    return mapper.readTree(response.body())
  }

  private fun token(email: String) = request("auth/login",
      """{"username":"$email","password":"testAccount"}""", token = null)["token"].asText()

  private fun path() = "$root/${UUID.randomUUID()}"
  private fun register(input: String, token: String = admin) = path().also {
    val review = request("$it/register", input, token = token)
    assertThat(review["requestId"].asText()).isEqualTo(it.substringAfterLast('/'))
    assertThat(review["input"]).isEqualTo(mapper.readTree(input))
    assertThat(review["status"].asText()).isEqualTo("REGISTERED")
    assertThat(review.has("resolvedAt")).isFalse()
    assertThat(review.has("impact")).isTrue()
  }
  private fun execute(path: String, confirmation: String, code: Int = 200, token: String = admin) =
      request("$path/execute", """{"confirmation":"$confirmation"}""", code, token)
  private fun acknowledge(path: String) = request("$path/acknowledge", "", 204)
  private fun count(sql: String) = requireNotNull(db.queryForObject("select count(*) from $sql", Int::class.java))
  private fun rejected(job: JsonNode, reason: String) {
    assertThat(job["status"].asText()).isEqualTo("REJECTED")
    assertThat(job["reason"].asText()).isEqualTo(reason)
    assertThat(job.has("impact")).isFalse()
  }

  @Test
  fun readOnlyLookupCannotRefreshAReviewAndRejectionSurvivesDelayedExecution() {
    val path = register(reset)
    db.update("update users set points=points+1 where id=8")
    val lookup = request(path)
    assertThat(lookup["status"].asText()).isEqualTo("REGISTERED")
    assertThat(lookup.has("impact")).isFalse()
    val stale = request("$path/revalidate", "")
    rejected(stale, "STALE")
    db.update("update users set points=4 where id=8")
    server.restart()
    assertThat(request(path)).isEqualTo(stale)
    assertThat(execute(path, "RESET")).isEqualTo(stale)
    assertThat(request("$path/register", reset)).isEqualTo(stale)
    assertThat(count("users where points<>0")).isEqualTo(2)
    assertThat(count("reset_effects")).isZero()
  }

  private fun secondAdmin(): String {
    db.update("update user_roles set role_id=1 where user_id=2")
    return token("jane@doe.com")
  }

  @Test
  fun onlyTheOwningAdminCanReadResolveOrRetryAJob() {
    val other = secondAdmin()
    val path = register(reset)
    val actions = mapOf("revalidate" to "", "cancel" to "", "acknowledge" to "",
        "execute" to """{"confirmation":"RESET"}""",
        "retry" to """{"reference":"${UUID.randomUUID()}","attempt":1}""")
    request(root, code = 401, token = null)
    for (account in listOf("manager", "supervisor", "analyst", "driver")) {
      val role = token("$account@example.invalid")
      request(root, code = 403, token = role)
      request("$path/register", reset, 403, role)
      request(path, code = 403, token = role)
      for ((action, body) in actions) request("$path/$action", body, 403, role)
    }
    assertThat(request(root, token = other).size()).isZero()
    request(path, code = 404, token = other)
    for ((action, body) in actions) request("$path/$action", body, 404, other)
    assertThat(request(path)["status"].asText()).isEqualTo("REGISTERED")
    assertThat(count("reset_effects")).isZero()
  }

  @Test
  fun exactInputsAndOwnerScopedReservationsPreventUnreviewedActions() {
    val path = path()
    for (invalid in listOf("short", "1-1-1-1-1")) {
      request("$root/$invalid", code = 400)
      request("$root/$invalid/register", reset, 400)
    }
    for (bad in listOf("", "  ", "null", "[]", "{}", "$reset {}", """{"kind":"RESET","targetId":null}""",
        """{"kind":"RESET","kind":"RESET"}""", """{"kind":"DELETE"}""",
        """{"kind":"EMAIL"}""", """{"kind":"EMAIL","audience":"INDIVIDUAL"}""",
        """{"kind":"EMAIL","audience":"ALL","targetId":4}""",
        """{"kind":"EMAIL","audience":"ALL","subject":"override"}""",
        delete.replace(":4,", ":4.2,"), delete.replace(":4,", ":4294967300,"),
        delete.replace(":4,", ":\"4\","))) {
      request("$path/register", bad, 400)
    }
    request("$path/register", """{"kind":"DELETE","targetId":999}""", 404)
    for (bad in listOf("""{"kind":"DELETE","targetId":1}""", """{"kind":"DELETE","targetId":4}""",
        delete.replace(":5}", ":4}"), delete.replace(":5}", ":6}"))) {
      request("$path/register", bad, 422)
    }
    val review = request("$path/register", delete)
    assertThat(request("$path/revalidate", "")).isEqualTo(review)
    request("$path/acknowledge", "", 409)
    request("$path/register", reset, 409)
    val alternative = delete.replace(":5}", ":1}")
    request("${path()}/register", alternative, 409)
    for (action in listOf("revalidate", "acknowledge", "cancel")) request("$path/$action", "{}", 400)
    for (bad in listOf("RESET", manager.uppercase(), " $manager", "$manager ")) execute(path, bad, 400)
    request("$path/execute", """{"confirmation":"$manager","replacementId":1}""", 400)
    val canceled = request("$path/cancel", "")
    rejected(canceled, "CANCELED")
    request("${path()}/register", alternative, 409)
    val resetPath = register(reset)
    val emailPath = register(all)
    val summary = request(root)
    assertThat(summary.map { it["requestId"].asText() })
        .isEqualTo(listOf(emailPath, resetPath, path).map { it.substringAfterLast('/') })
    assertThat(summary.toString()).doesNotContain("impact", "messages", "@")
    acknowledge(path)
    acknowledge(path)
    val delayed = execute(path, manager)
    rejected(delayed, "CANCELED")
    assertThat(delayed["acknowledged"].booleanValue()).isTrue()
    register(alternative)
    assertThat(count("users where managerid=4")).isEqualTo(2)
  }

  private fun <T> race(vararg calls: () -> T): List<T> {
    val barrier = CyclicBarrier(calls.size)
    return Executors.newFixedThreadPool(calls.size).use { pool ->
      calls.map { call -> pool.submit<T> {
        barrier.await(10, TimeUnit.SECONDS)
        call()
      } }.map { it.get(25, TimeUnit.SECONDS) }
    }
  }

  @Test
  fun concurrentAdminsCannotBothResetTheSameReview() {
    val other = secondAdmin()
    val first = register(reset)
    val second = register(reset, other)
    val outcomes = race({ execute(first, "RESET") }, { execute(second, "RESET", token = other) })
    assertThat(outcomes.single { it["status"].asText() == "APPLIED" }["impact"]["changed"].asInt()).isEqualTo(2)
    rejected(outcomes.single { it["status"].asText() == "REJECTED" }, "STALE")
    assertThat(count("reset_effects")).isEqualTo(10)
    assertThat(execute(first, "RESET")).isEqualTo(outcomes.first())
    assertThat(execute(second, "RESET", token = other)).isEqualTo(outcomes.last())
  }

  @Test
  fun resetHidesOnlyVisibleApprovalsAndPendingCanStillBeApprovedAgainstTheNewBalance() {
    db.update("update users set points=-9 where id=3") // full time
    db.update("update user_dpms set created_at='2026-06-25 12:00-04' where user_dpm_id=1")
    db.update("update user_dpms set created_at='2026-06-25 11:59:59.999999-04' where user_dpm_id=10")
    db.update("update user_dpms set user_id=3 where user_dpm_id=11")
    val untouched = "select * from user_dpms where user_dpm_id in (2,3,11) order by user_dpm_id"
    val before = db.queryForList(untouched)
    val ray = token("driver@example.invalid")
    assertThat(request("dpms/history", token = ray)["rows"].single()["id"].asInt()).isOne()
    val path = register(reset)
    val impact = request("$path/revalidate", "")["impact"]
    assertThat(impact["rows"].map { it["id"].asInt() }.sorted()).isEqualTo((1..11).filter { it != 3 })
    assertThat(listOf("total", "changed", "zero", "hidden", "recent", "pending").map { impact[it].intValue() })
        .containsExactly(10, 2, 8, 12, 11, 1)
    val zero = impact["rows"].single { it["id"].asInt() == 10 }
    assertThat(listOf("points", "hidden", "recent").map { zero[it].intValue() }).containsExactly(0, 11, 10)
    assertThat(impact["rows"].single { it["id"].asInt() == 8 }["recent"].intValue()).isOne()
    execute(path, "reset", 400)
    assertThat(count("reset_effects")).isZero()
    val result = execute(path, "RESET")
    assertThat(result["status"].asText()).isEqualTo("APPLIED")
    assertThat(result["impact"]).isEqualTo(impact.deepCopy<ObjectNode>().apply { putArray("rows") })
    assertThat(execute(path, "RESET")).isEqualTo(result)
    assertThat(count("users where not fulltime and points<>0")).isZero()
    assertThat(count("users where id=3 and points=-9")).isOne()
    assertThat(db.queryForList(untouched)).isEqualTo(before)
    assertThat(count("reset_effects where actor_id=1 and request_id='${path.substringAfterLast('/')}'")).isEqualTo(10)
    assertThat(count("user_dpms where disposition='HIDDEN' and ignored and approved and reset_by=1")).isEqualTo(12)
    assertThat(request("dpms/history", token = ray)["rows"].size()).isZero()
    val hidden = request("roster/8/history", token = token(manager))["rows"].single { it["id"].asInt() == 1 }
    assertThat(hidden["status"].asText()).isEqualTo("Hidden")
    assertThat(hidden["reset"]).isEqualTo(mapper.readTree("""{"actorId":1,"occurredAt":"2026-12-25T17:00:00Z"}"""))
    val history = request("balances/people/8")["changes"].single()
    assertThat(history["kind"].asText()).isEqualTo("RESET")
    assertThat(history["requestId"]).isEqualTo(result["requestId"])
    assertThat(history["actorId"].intValue()).isOne()
    assertThat(history["occurredAt"]).isEqualTo(result["resolvedAt"])
    assertThat(listOf("before", "delta", "after", "hidden").map { history[it].intValue() }).containsExactly(4, -4, 0, 1)
    acknowledge(path)
    rejected(request("${path()}/register", reset), "NO_CHANGE")
    assertThat(count("reset_effects")).isEqualTo(10)
    assertThat(count("mail_outbox")).isZero()
    assertThat(count("balance_messages")).isZero()
    approvePending()
    assertThat(request("dpms/balance", token = ray)["points"].intValue()).isEqualTo(2)
    assertThat(request("dpms/history", token = ray)["rows"].single()["id"].asInt()).isEqualTo(2)
  }

  @Test
  fun deletionRequiresFreshReportsReplacementAndEventMembership() {
    val path = register(delete)
    db.update("update users set managerid=4 where id=6")
    rejected(execute(path, manager), "STALE")
    acknowledge(path)
    val next = register(delete)
    db.update("update users set enabled=false where id=5")
    rejected(request("$next/revalidate", ""), "STALE")
    db.update("update users set enabled=true where id=5")
    rejected(execute(next, manager), "STALE")
    acknowledge(next)
    val last = register(delete)
    db.update("update user_dpms set notes='changed' where user_dpm_id=2")
    rejected(execute(last, manager), "STALE")
    assertThat(count("users where id=4")).isOne()
    assertThat(count("users where managerid=4")).isEqualTo(3)
  }

  private fun approvePending(actor: String = admin, requestId: UUID = UUID.randomUUID()) {
    val decision = "dpms/decisions/$requestId"
    request("$decision/register", """
        {"eventId":2,"recipientId":8,"eventRevision":0,"accountRevision":${revision(8)},
         "agedOut":false,"decision":"APPROVE","proposedPoints":2}
    """, token = actor)
    assertThat(request("$decision/execute", "", token = actor)["outcome"].asText()).isEqualTo("APPROVED")
  }

  // Pause scheduled polling while checking the state before dispatch. Explicit
  // drains on the same thread can still run after the assertions.
  private fun withMailPaused(test: () -> Unit) = synchronized(server.context.getBean(BalanceMailWorker::class.java)) {
    synchronized(server.context.getBean(ApprovalMailWorker::class.java)) { test() }
  }

  private fun revision(id: Int) = db.queryForObject("select revision from users where id=?", Long::class.java, id)

  @Test
  fun deletionRemovesPrivateDataTransfersReportsAndPreservesAttributionForSurvivingEvents() = withMailPaused {
    val former = token(manager)
    val replacement = token("manager2@example.invalid")
    db.update("update users set managerid=4 where id=4")
    db.update("update user_dpms set user_id=4 where user_dpm_id=3")
    val adjustment = "balances/${UUID.randomUUID()}"
    request("$adjustment/register", """
        {"kind":"ADJUST","recipientId":4,"accountRevision":${revision(4)},"delta":3,"reason":"Private note"}
    """)
    assertThat(request("$adjustment/execute", "")["status"].asText()).isEqualTo("APPLIED")
    val transfer = "roster/transfers/${UUID.randomUUID()}"
    request("$transfer/register", """
        {"sourceId":4,"sourceRevision":${revision(4)},"replacementId":5,"replacementRevision":${revision(5)},
         "all":false,"role":null,"rows":[{"id":8,"revision":${revision(8)},"pending":1}]}
    """)
    approvePending(former)
    val mail = register("""{"kind":"EMAIL","audience":"INDIVIDUAL","targetId":4}""")
    execute(mail, "SEND")
    db.update("""
        insert into access_links(user_id,address_revision,credential_revision,kind,expires_at,status,token_digest)
        values(4,0,0,'RESET','2026-12-25 18:00Z','ACCEPTED',decode(repeat('ab', 32),'hex'))
    """)
    val path = register(delete)
    val impact = request("$path/revalidate", "")["impact"]
    assertThat(impact["target"]["email"].asText()).isEqualTo(manager)
    assertThat(impact["replacement"]["id"].intValue()).isEqualTo(5)
    assertThat(impact["rows"].map { it["id"].intValue() }).containsExactlyInAnyOrder(8, 9)
    assertThat(listOf("total", "deleted", "surviving").map { impact[it].intValue() }).containsExactly(2, 1, 2)
    val result = execute(path, manager)
    assertThat(result["status"].asText()).isEqualTo("APPLIED")
    assertThat(result["impact"]["rows"].size()).isZero()
    assertThat(result["impact"].toString()).doesNotContain("target", "replacement", "@", "Brooks", "Patel")
    assertThat(execute(path, manager)).isEqualTo(result)
    assertThat(request("$path/register", delete)).isEqualTo(result)
    assertThat(count("users where id=4 or managerid=4")).isZero()
    assertThat(count("users where managerid=5 and ((id=8 and points=6) or (id=9 and points=7))")).isEqualTo(2)
    for (table in listOf("user_dpms where user_id=4", "access_links where user_id=4",
        "balance_effects where recipient_id=4", "submission_request_keys where owner_id=4",
        "balance_receipts", "transfer_receipts")) {
      assertThat(count(table)).describedAs(table).isZero()
    }
    request(transfer, code = 404)
    request(adjustment, code = 404)
    request("roster", code = 401, token = former)
    assertThat(request(mail)["messages"].single()["status"].asText()).isEqualTo("HELD")
    assertThat(count("balance_messages where recipient_id=4 and points is null")).isOne()
    assertThat(count("user_dpms where create_id is null and author_id=4 and author_name='Morgan Brooks'")).isEqualTo(2)
    val history = request("roster/8/history", token = replacement)["rows"]
    assertThat(history.map { it["authorId"].intValue() }).containsExactly(4, 4)
    assertThat(history.map { it["authorName"].asText() }).containsExactly("Morgan Brooks", "Morgan Brooks")
    assertThat(history.single { it["id"].intValue() == 2 }["decisions"].single()["actorId"].intValue()).isEqualTo(4)
    val xlsx = client.send(http("datagen/dpms", replacement).build(), HttpResponse.BodyHandlers.ofByteArray())
    assertThat(xlsx.statusCode()).isEqualTo(200)
    XSSFWorkbook(xlsx.body().inputStream()).use { book ->
      val rows = book.getSheet("DPMs").drop(1).filter { it.getCell(0).stringCellValue == "Ray" }
      assertThat(rows.map { it.getCell(12).stringCellValue }).containsExactly("Morgan Brooks", "Morgan Brooks")
    }
    server.drain()
    assertThat(server.mail.map { it.to }).doesNotContain(manager)
  }

  @Test
  fun emailScopesIncludeZeroExcludeDisabledAndRejectMembershipDrift() {
    db.update("update users set enabled=false where id=6")
    fun recipients(path: String) = request("$path/revalidate", "")["impact"]["rows"].map { it["id"].intValue() }.sorted()
    val everyone = register(all)
    val part = register(all.replace("ALL", "PART_TIME"))
    val full = register(all.replace("ALL", "FULL_TIME"))
    val single = """{"kind":"EMAIL","audience":"INDIVIDUAL","targetId":6}"""
    request("${path()}/register", single, 404)
    val person = register(single.replace(":6}", ":10}"))
    assertThat(recipients(everyone)).isEqualTo((1..11).filter { it != 6 })
    assertThat(recipients(part)).isEqualTo((1..11).filter { it != 6 && it != 3 })
    assertThat(recipients(full)).containsExactly(3)
    assertThat(recipients(person)).containsExactly(10)
    assertThat(count("balance_messages")).isZero()
    db.update("update users set fulltime=true where id=10")
    for (path in listOf(everyone, part, full, person)) rejected(execute(path, "SEND"), "STALE")
    assertThat(count("balance_messages")).isZero()
  }

  @Test
  fun repeatedSendAndRetryPreserveSnapshotsAndOnlyCurrentConfirmedFailuresCanBeRequeued() = withMailPaused {
    val path = register(all)
    execute(path, "send", 400)
    val sent = race({ execute(path, "SEND") }, { execute(path, "SEND") })
    assertThat(sent.first()).isEqualTo(sent.last())
    val messages = sent.first()["messages"]
    assertThat(messages.size()).isEqualTo(11)
    assertThat(messages.map { it["reference"].asText() }.distinct()).hasSize(11)
    assertThat(messages.all { it["status"].asText() == "UNATTEMPTED" && it["attempt"].intValue() == 1 }).isTrue()
    assertThat(messages.toString()).doesNotContain("points", "@")
    assertThat(request(root).single().has("messages")).isFalse()
    fun retry(id: Int, attempt: Int = 1): String {
      val reference = messages.single { it["recipientId"].intValue() == id }["reference"].asText()
      return """{"reference":"$reference","attempt":$attempt}"""
    }
    // Simulate the committed outcomes of transport attempts. BalanceMailWorkerTest
    // independently drives the worker through success, rejection and uncertainty.
    for ((id, state) in mapOf(1 to "HELD", 2 to "ACCEPTED", 3 to "UNCONFIRMED", 8 to "FAILED")) {
      db.update("update balance_messages set status=? where recipient_id=?", state, id)
    }
    db.update("update users set points=27 where id=8")
    for (id in listOf(1, 2, 3, 4)) request("$path/retry", retry(id), 409)
    request("$path/retry", retry(8, 2), 409)
    request("$path/retry", retry(8).replace(":1}", ":1.5}"), 400)
    request("$path/retry", """{"reference":"1-1-1-1-1","attempt":1}""", 400)
    request("$path/retry", """{"reference":"${UUID.randomUUID()}","attempt":1}""", 404)
    val next = request("$path/retry", retry(8))
    val queued = next["messages"].single { it["recipientId"].intValue() == 8 }
    assertThat(queued["status"].asText()).isEqualTo("UNATTEMPTED")
    assertThat(queued["attempt"].intValue()).isEqualTo(2)
    assertThat(queued["reference"]).isEqualTo(messages.single { it["recipientId"].intValue() == 8 }["reference"])
    db.update("update balance_messages set status='FAILED' where recipient_id=8")
    request("$path/retry", retry(8), 409)
    assertThat(count("balance_messages where recipient_id=8 and points=4 and address_revision=0 " +
        "and captured_at='2026-12-25 17:00Z' and attempt=2 and status='FAILED'")).isOne()
    assertThat(count("balance_messages")).isEqualTo(11)
  }

  @Test
  fun waitingExecutionRechecksAdminAccessAfterTheCompetingWriterCommits() {
    val path = register(reset)
    db.dataSource!!.connection.use { writer ->
      writer.autoCommit = false
      val pid = writer.createStatement().executeQuery("select pg_backend_pid(),pg_advisory_xact_lock(11706,1)").use {
        it.next()
        it.getInt(1)
      }
      Executors.newSingleThreadExecutor().use { pool ->
        val delayed = pool.submit<JsonNode> { execute(path, "RESET", 403) }
        try {
          val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
          while (count("pg_stat_activity where $pid = any(pg_blocking_pids(pid))") == 0) {
            check(!delayed.isDone && System.nanoTime() < deadline) { "Execution did not wait for the writer" }
            Thread.sleep(10)
          }
          writer.createStatement().execute("update user_roles set role_id=2 where user_id=1")
          writer.commit()
        } finally {
          writer.rollback()
        }
        delayed.get(10, TimeUnit.SECONDS)
      }
    }
    request(path, code = 403)
    db.update("update user_roles set role_id=1 where user_id=1")
    assertThat(request(path)["status"].asText()).isEqualTo("REGISTERED")
    assertThat(count("reset_effects")).isZero()
  }

  @Test
  fun deletingARecipientErasesTheirResetAndApprovalMailWithoutReleasingRequestIds() = withMailPaused {
    val decisionId = UUID.randomUUID()
    approvePending(requestId = decisionId)
    assertThat(count("mail_outbox where recipient_id=8")).isOne()
    request("$root/$decisionId/register", reset, 409)
    execute(register(reset), "RESET")
    assertThat(count("reset_effects where recipient_id=8 and balance_before=6 and hidden=2")).isOne()
    val path = register("""{"kind":"DELETE","targetId":8}""")
    val review = request("$path/revalidate", "")["impact"]
    assertThat(review.has("replacement")).isFalse()
    assertThat(review["rows"].size()).isZero()
    assertThat(review["deleted"].intValue()).isEqualTo(2)
    assertThat(execute(path, "driver@example.invalid")["status"].asText()).isEqualTo("APPLIED")
    assertThat(count("reset_effects")).isEqualTo(9)
    for (table in listOf("reset_effects", "mail_outbox", "submission_receipts", "decision_effects")) {
      assertThat(count("$table where recipient_id=8")).describedAs(table).isZero()
    }
    request("$root/$decisionId/register", all, 409)
    server.drain()
    assertThat(server.mail).isEmpty()
  }
}
