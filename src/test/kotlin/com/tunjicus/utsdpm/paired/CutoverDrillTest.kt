package com.tunjicus.utsdpm.paired

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.Filter
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.TaskScheduler
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.MountableFile

// Test-only stand-ins for external admission and scheduler controls. Neither is
// available to the paired launcher or the deployed application.
@TestConfiguration(proxyBeanMethods = false)
internal class CutoverControls {
  @Bean fun gate() = Gate()

  class Gate {
    val skipped = ConcurrentHashMap.newKeySet<String>()
    private var writes = false
    private var workers = false

    // Taking the same monitor waits for any admitted request or poll to finish.
    @Synchronized fun allow(writes: Boolean, workers: Boolean) {
      this.writes = writes
      this.workers = workers
      skipped.clear()
    }

    @Synchronized fun admit(read: Boolean, request: Runnable, reject: Runnable) {
      if (writes || read) request.run() else reject.run()
    }

    fun guarded(task: Runnable): Runnable {
      // Spring's outcome tracking wrapper forwards the scheduled method's display name.
      val name = task.toString().substringAfterLast("services.")
      return Runnable {
        synchronized(this) {
          if (workers) task.run() else skipped.add(name)
        }
      }
    }
  }

  @Bean fun admission(gate: Gate) = Filter { request, response, chain ->
    val http = request as HttpServletRequest
    val read = when (http.method) {
      "POST" -> http.requestURI == "/api/auth/login"
      "GET" -> http.requestURI == "/api/dpms/queue" ||
          http.requestURI.matches(Regex("/api/(admin-jobs|balances)/[0-9a-f-]{36}"))
      else -> false
    }
    gate.admit(read, { chain.doFilter(request, response) }, { (response as HttpServletResponse).status = 503 })
  }

  @Bean fun taskScheduler(gate: Gate): TaskScheduler = object : ThreadPoolTaskScheduler() {
    override fun scheduleWithFixedDelay(task: Runnable, delay: Duration) =
        super.scheduleWithFixedDelay(gate.guarded(task), delay)
    override fun scheduleWithFixedDelay(task: Runnable, startTime: Instant, delay: Duration) =
        super.scheduleWithFixedDelay(gate.guarded(task), startTime, delay)
  }
}

// Include sequences and every table. Ignore only pg_dump's randomized psql guards.
internal fun PostgreSQLContainer<*>.dataSnapshot(): ByteArray {
  val dump = execInContainer("pg_dump", "--data-only", "-U", username, databaseName)
  check(dump.exitCode == 0) { dump.stderr }
  val stable = dump.stdout.lines().filterNot { it.startsWith("\\restrict ") || it.startsWith("\\unrestrict ") }
  check(stable.any { it.startsWith("COPY public.user_dpms ") })
  return MessageDigest.getInstance("SHA-256").digest(stable.joinToString("\n").encodeToByteArray())
}

class CutoverDrillTest {
  private val mapper = ObjectMapper()
  private val client = HttpClient.newBuilder().proxy(LoopbackOnly).build()
  private var token: String? = null
  private lateinit var pg: PostgreSQLContainer<*>
  private lateinit var upgraded: ByteArray

  private fun upgrade(database: PostgreSQLContainer<*>) {
    pg = database
    val root = "/docker-entrypoint-initdb.d"
    fun copy(source: String, destination: String) {
      pg.copyFileToContainer(MountableFile.forHostPath(File(source).absolutePath), destination)
    }
    copy("src/test/resources/legacy/35e9444/db_scripts", root)
    copy("src/test/resources/legacy/records.sql", "/tmp/records.sql")
    copy("db_scripts/migrations", "$root/migrations")
    val hash = BCryptPasswordEncoder().encode("testAccount")
    val seeded = pg.execInContainer("psql", "-X", "-v", "ON_ERROR_STOP=1", "-U", pg.username, "-d", pg.databaseName,
        "-f", "$root/init.sql", "-f", "/tmp/records.sql",
        "-c", "UPDATE users SET password='$hash' WHERE id=1; UPDATE users SET username='alex-a@example.invalid' WHERE id=2;",
        "-v", "acknowledge_legacy_days=on", "-f", "$root/migrations/upgrade.sql",
        "-c", "CREATE TABLE paired_fixture(version integer PRIMARY KEY); INSERT INTO paired_fixture VALUES(8);")
    check(seeded.exitCode == 0) { seeded.stderr }
    upgraded = pg.dataSnapshot()
  }

  private fun PairedServer.request(path: String, body: String? = null, code: Int = 200): JsonNode {
    val port = context.environment.getRequiredProperty("local.server.port")
    val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$path")).timeout(Duration.ofSeconds(20))
    token?.let { builder.header("Authorization", "Bearer $it") }
    if (body != null) builder.header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(body))
    val response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    assertThat(response.statusCode()).describedAs(path).isEqualTo(code)
    return mapper.readTree(response.body())
  }

  private fun PairedServer.gate() = context.getBean(CutoverControls.Gate::class.java).also {
    await().untilAsserted {
      assertThat(it.skipped).contains("BalanceMailWorker.poll", "AccessMailWorker.poll",
          "ApprovalMailWorker.poll", "DataGenService.prune")
    }
  }

  private fun PairedServer.closeDuringDelivery(controls: CutoverControls.Gate, db: JdbcTemplate) {
    // The worker commits its claim before locking the recipient for dispatch.
    // Hold that row so the admitted poll cannot reach the sink until we release it.
    val close = FutureTask { controls.allow(writes = false, workers = false) }
    checkNotNull(db.dataSource).connection.use { connection ->
      connection.autoCommit = false
      try {
        connection.createStatement().use { it.execute("SELECT id FROM users WHERE id=2 FOR UPDATE") }
        controls.allow(writes = true, workers = true)
        await().until {
          db.queryForObject("SELECT status FROM balance_messages", String::class.java) == "UNCONFIRMED"
        }
        val closer = Thread.ofPlatform().start(close)
        await().until { close.isDone || closer.state == Thread.State.BLOCKED }
        assertThat(close.isDone).isFalse()
        assertThat(mail).isEmpty()
      } finally {
        connection.rollback()
      }
    }
    close.get(10, TimeUnit.SECONDS)
    assertThat(mail).hasSize(1)
  }

  @Test
  fun holdUpgradeResumeAndPreserveAcceptedWork() {
    PairedServer(0, CutoverControls::class.java, upgradeOnPg17 = ::upgrade).use { server ->
      server.start()
      val controls = server.gate()
      token = server.request("auth/login", """{"username":"admin@example.invalid","password":"testAccount"}""")["token"].asText()
      val pending = server.request("dpms/queue")["rows"].single()
      assertThat(pending["id"].asInt()).isEqualTo(-701)
      assertThat(pending["balance"].asInt()).isEqualTo(4)
      val correctionId = UUID.randomUUID()
      val balance = "balances/$correctionId"
      val correction = """{"kind":"ADJUST","recipientId":2,"accountRevision":0,"delta":3,"reason":"Correction"}"""
      val job = "admin-jobs/${UUID.randomUUID()}"
      val input = """{"kind":"EMAIL","audience":"INDIVIDUAL","targetId":2}"""
      val send = """{"confirmation":"SEND"}"""
      server.request("$balance/register", correction, 503)
      server.request("$job/register", input, 503)
      assertThat(pg.dataSnapshot()).isEqualTo(upgraded)
      // Explicit drain runs workers directly. Verify even that finds no legacy mail to send.
      server.drain()
      assertThat(pg.dataSnapshot()).isEqualTo(upgraded)
      assertThat(server.mail).isEmpty()

      controls.allow(writes = true, workers = false)
      server.request("$balance/register", correction)
      val receipt = server.request("$balance/execute", "")
      assertThat(receipt["status"].asText()).isEqualTo("APPLIED")
      assertThat(receipt["preview"]["after"].asInt()).isEqualTo(3)
      server.mail.simulateMixedResults()
      server.request("$job/register", input)
      server.request("$job/execute", send)
      // Real eligible work stays queued across a suppressed tick.
      controls.skipped.clear()
      await().until { "BalanceMailWorker.poll" in controls.skipped }
      assertThat(server.request(job)["messages"].single()["status"].asText()).isEqualTo("UNATTEMPTED")
      assertThat(server.mail).isEmpty()

      val db = server.context.getBean(JdbcTemplate::class.java)
      server.closeDuringDelivery(controls, db)
      server.drain()
      assertThat(server.request(balance)).isEqualTo(receipt)
      assertThat(db.queryForObject("SELECT points FROM users WHERE id=2", Int::class.java)).isEqualTo(3)
      assertThat(db.queryForList("""
          SELECT recipient_id FROM balance_effects WHERE request_id=?
      """, Int::class.javaObjectType, correctionId)).containsExactly(2)
      val applied = server.request(job)
      assertThat(applied["status"].asText()).isEqualTo("APPLIED")
      val message = applied["messages"].single()
      assertThat(message["attempt"].asInt()).isEqualTo(1)
      assertThat(message["status"].asText()).isEqualTo("UNCONFIRMED")
      assertThat(server.mail.single().to).isEqualTo("alex-a@example.invalid")
      val accepted = pg.dataSnapshot()
      server.restart()
      val restarted = server.gate()
      server.request("$job/execute", send, 503)
      assertThat(server.request("dpms/queue")["rows"].single()).isEqualTo(pending)
      assertThat(server.request(balance)).isEqualTo(receipt)
      assertThat(server.request(job)).isEqualTo(applied)
      assertThat(server.mail).hasSize(1)
      assertThat(pg.dataSnapshot()).isEqualTo(accepted)

      // Once reopened, replay handling and refusal to retry uncertainty are native.
      restarted.allow(writes = true, workers = true)
      assertThat(server.request("$balance/execute", "")).isEqualTo(receipt)
      assertThat(server.request("$job/execute", send)).isEqualTo(applied)
      server.request("$job/retry", """{"reference":${message["reference"]},"attempt":1}""", 409)
      server.drain()
      assertThat(pg.dataSnapshot()).isEqualTo(accepted)
      assertThat(server.mail).hasSize(1)
    }
  }
}
