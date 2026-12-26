package com.tunjicus.utsdpm.services

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.paired.PairedServer
import java.lang.reflect.UndeclaredThrowableException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.measureTimeMillis
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

class AccessTest {
  private val client = HttpClient.newHttpClient()
  private val mapper = ObjectMapper()
  private val driver = "driver@example.invalid"
  private val forced = "forced@example.invalid"
  private val PairedServer.db get() = context.getBean(JdbcTemplate::class.java)
  private val PairedServer.access get() = context.getBean(AccessService::class.java)
  private val PairedServer.transactions get() = context.getBean(PlatformTransactionManager::class.java)
  private val PairedServer.latestToken get() =
      Regex("""/access#token=([a-zA-Z0-9_-]{43})""").find(mail.last().text!!)!!.groupValues[1]

  private fun PairedServer.later(by: Duration) = AccessService(
      db, transactions, Clock.offset(context.getBean(Clock::class.java), by),
      context.getBean(PasswordEncoder::class.java), context.getBean(EmailService::class.java))

  private fun PairedServer.post(
      path: String, body: String, bearer: String = "invalid", forwarded: String? = null,
  ): HttpResponse<String> {
    val port = context.environment.getRequiredProperty("local.server.port")
    val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/$path"))
        .header("Content-Type", "application/json").header("Authorization", "Bearer $bearer")
        .POST(HttpRequest.BodyPublishers.ofString(body))
    forwarded?.let { request.header("X-Forwarded-For", it) }
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
  }

  private fun PairedServer.requestFrom(forwarded: String, email: String) =
      assertThat(post("auth/access/request", """{"email":"$email"}""", forwarded = forwarded).statusCode())
          .isEqualTo(202)

  private fun PairedServer.charged() =
      requireNotNull(db.queryForObject("select count(*) from access_requests", Int::class.java))

  private fun PairedServer.login(email: String, password: String = "testAccount"): String {
    val result = post("auth/login", """{"username":"$email","password":"$password"}""")
    assertThat(result.statusCode()).isEqualTo(200)
    return mapper.readTree(result.body())["token"].asText()
  }

  private fun PairedServer.request(email: String) {
    val elapsed = measureTimeMillis {
      val result = post("auth/access/request", """{"email":"$email"}""")
      assertThat(result.statusCode()).isEqualTo(202)
      assertThat(result.body()).isEmpty()
    }
    assertThat(elapsed).isGreaterThanOrEqualTo(70L)
  }

  private fun PairedServer.visit(token: String) = post("auth/access/check", """{"token":"$token"}""")
  private fun PairedServer.save(token: String, password: String) =
      post("auth/access/save", """{"token":"$token","password":"$password"}""")

  @Test
  fun requestLeavesOldPasswordUsableAndOnlyOneOfTwoLinksCanWin() {
    PairedServer(port = 0).use { server ->
      server.start()
      with(server) {
        val originalSession = login(driver)
        val admin = login("test@account.com")
        fun resend(email: String, kind: String, session: String = admin) =
            post("users/8/access", """{"email":"$email","kind":"$kind"}""", session).statusCode()
        assertThat(resend(driver, "RESET", originalSession)).isEqualTo(403)
        assertThat(resend("wrong@example.invalid", "RESET")).isEqualTo(409)
        assertThat(resend(driver, "SETUP")).isEqualTo(409)

        synchronized(access) {
          request("  DRIVER@example.invalid ")
          assertThat(mail).isEmpty()
        }
        drain()
        assertThat(mail.single().to).isEqualTo(driver)
        val first = latestToken
        login(driver)
        assertThat(resend(driver, "RESET")).isEqualTo(202)
        drain()
        val second = latestToken
        assertThat(second).isNotEqualTo(first)
        for (token in listOf(first, second, first)) {
          val visit = visit(token)
          assertThat(visit.statusCode()).isEqualTo(200)
          assertThat(visit.body()).isEqualTo("""{"kind":"RESET"}""")
        }
        assertThat(later(Duration.ofSeconds(3599)).check(first)).isNotNull()
        assertThat(later(Duration.ofHours(1)).check(first)).isNull()
        assertThat(save(first, "1234567").statusCode()).isEqualTo(422)
        assertThat(save(first, "😀".repeat(7)).statusCode()).isEqualTo(422)
        assertThat(save(first, "é".repeat(37)).statusCode()).isEqualTo(422)

        assertThat(save(first, " ".repeat(8)).statusCode()).isEqualTo(422)
        val start = CountDownLatch(1)
        val password = "é".repeat(36)
        Executors.newFixedThreadPool(2).use { pool ->
          val attempts = listOf(first, second).map { token ->
            pool.submit<Int> {
              start.await()
              save(token, password).statusCode()
            }
          }
          start.countDown()
          assertThat(attempts.map { it.get(10, TimeUnit.SECONDS) }).containsExactlyInAnyOrder(204, 410)
        }
        assertThat(save(first, "different").statusCode()).isEqualTo(410)
        assertThat(visit(second).statusCode()).isEqualTo(410)
        assertThat(post("auth/login", """{"username":"$driver","password":"testAccount"}""").statusCode())
            .isEqualTo(401)
        login(driver, password)
        assertThat(db.queryForObject("select credential_revision from users where id=8", Long::class.java))
            .isEqualTo(1)
      }
    }
  }

  @Test
  fun bindingChangesAmbiguityAndUncertainDeliveryFailClosed() {
    PairedServer(port = 0).use { server ->
      server.start()
      with(server) {
        synchronized(access) {
          fun status() = db.queryForObject("select status from access_links order by id desc limit 1", String::class.java)
          // Simulate duplicates inherited from before the canonical address guard.
          fun collision() = TransactionTemplate(transactions).executeWithoutResult {
            db.execute("alter table users disable trigger guard_account_access")
            db.update("update users set username='  DRIVER@example.invalid ',enabled=false where id=9")
            db.execute("alter table users enable trigger guard_account_access")
          }
          fun resolve() = db.update("update users set username='alex-a@example.invalid' where id=9")

          TransactionTemplate(transactions).executeWithoutResult {
            access.enqueueSetup(11)
            it.setRollbackOnly()
          }
          request("unknown@example.invalid")
          db.update("update users set enabled=false where id=10")
          request("alex-b@example.invalid")
          collision()
          request(driver)
          assertThat(db.queryForObject("select count(*) from access_links", Int::class.java)).isZero()
          resolve()
          access.request(driver, "203.0.113.1")
          collision()
          drain()
          assertThat(status()).isEqualTo("SUPPRESSED")
          assertThat(mail).isEmpty()
          resolve()
          access.request(driver, "203.0.113.1")
          drain()
          val reset = latestToken
          collision()
          assertThat(visit(reset).statusCode()).isEqualTo(410)
          assertThat(save(reset, "different").statusCode()).isEqualTo(410)
          resolve()
          db.update("update users set username='other@example.invalid' where id=8")
          db.update("update users set username=? where id=8", driver)
          assertThat(visit(reset).statusCode()).isEqualTo(410)

          access.request(forced, "203.0.113.1")
          db.update("update users set enabled=false where id=11")
          db.update("update users set enabled=true where id=11")
          drain()
          assertThat(status()).isEqualTo("SUPPRESSED")
          assertThat(mail).hasSize(1)
          access.request(forced, "203.0.113.1")
          drain()
          val setup = latestToken
          assertThat(visit(setup).body()).isEqualTo("""{"kind":"SETUP"}""")
          assertThat(later(Duration.ofDays(7).minusSeconds(1)).check(setup)).isNotNull()
          assertThat(later(Duration.ofDays(7)).check(setup)).isNull()
          val session = login(forced)
          val port = context.environment.getRequiredProperty("local.server.port")
          val change = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/api/auth/changePassword"))
              .header("Content-Type", "application/json").header("Authorization", "Bearer $session")
              .method("PATCH", HttpRequest.BodyPublishers.ofString(
                  """{"currentPassword":"testAccount","newPassword":"another12","confirmPassword":"another12"}"""))
              .build()
          assertThat(client.send(change, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200)
          assertThat(visit(setup).statusCode()).isEqualTo(410)

          access.request("manager@example.invalid", "203.0.113.1")
          var uncertain = ""
          val failure = assertThrows<UndeclaredThrowableException> {
            access.dispatchNext { _, _, token ->
              uncertain = token
              Executors.newSingleThreadExecutor().use { pool ->
                val observer = pool.submit<String> {
                  assertThat(db.queryForList("select id from users where id=4 for update skip locked")).isEmpty()
                  assertThat(db.queryForList("select id from access_links where user_id=4 for update skip locked"))
                      .isEmpty()
                  status()
                }
                assertThat(observer.get(5, TimeUnit.SECONDS)).isEqualTo("UNCONFIRMED")
              }
              throw SocketTimeoutException()
            }
          }
          assertThat(failure.cause).isInstanceOf(SocketTimeoutException::class.java)
          drain()
          assertThat(status()).isEqualTo("UNCONFIRMED")
          assertThat(visit(uncertain).statusCode()).isEqualTo(200)
          assertThat(mail).hasSize(2)
        }
      }
    }
  }

  @Test
  fun waitingRequestLeavesUnrelatedExpiredLinksUnlockedForAccountRemoval() {
    PairedServer(port = 0).use { server ->
      server.start()
      with(server) {
        // Keep the scheduled worker on the fixture clock from delivering the seed link.
        synchronized(access) {
          access.request("alex-a@example.invalid", "203.0.113.1")
          val later = later(Duration.ofHours(1))
          val waiting = TransactionTemplate(transactions).execute {
            db.queryForList("select id from users order by id for update")
            val request = CompletableFuture.runAsync { later.request(driver, "203.0.113.1") }
            await().pollInSameThread().atMost(10, TimeUnit.SECONDS).until {
              request.isDone || db.queryForObject("""
                  select exists(select from pg_locks where locktype='transactionid' and not granted
                      and transactionid=pg_current_xact_id()::xid)
              """, Boolean::class.java) == true
            }
            assertThat(request).isNotDone()
            // A cascade must be able to take this lock while the request waits for user 8.
            assertThat(db.queryForList("select id from access_links where user_id=9 for update skip locked"))
                .hasSize(1)
            request
          }
          waiting!!.get(10, TimeUnit.SECONDS)
          later.drain()
          assertThat(mail.single().to).isEqualTo(driver)
          assertThat(db.queryForList("select user_id from access_links", Int::class.javaObjectType))
              .containsExactly(8)
        }
      }
    }
  }

  @Test
  fun adminResendWaitsForProfileEditBeforeChargingQuotaOrQueuing() {
    PairedServer(port = 0).use { server ->
      server.start()
      with(server) {
        val result = TransactionTemplate(transactions).execute {
          db.update("update users set username='other@example.invalid' where id=8")
          val resend = CompletableFuture.supplyAsync { access.resend(8, driver, "RESET") }
          await().pollInSameThread().atMost(10, TimeUnit.SECONDS).until {
            resend.isDone || db.queryForObject("""
                select exists(select from pg_locks where locktype='transactionid' and not granted
                    and transactionid=pg_current_xact_id()::xid)
            """, Boolean::class.java) == true
          }
          resend
        }
        assertThat(result!!.get(10, TimeUnit.SECONDS)).isEqualTo(ResendResult.STALE)
        assertThat(db.queryForObject("select count(*) from access_requests", Int::class.java)).isZero()
        assertThat(db.queryForObject("select count(*) from access_links", Int::class.java)).isZero()
      }
    }
  }

  @Test
  fun limitsAreDurableBoundedAndReserveAdminCapacity() {
    PairedServer(port = 0).use { server ->
      server.start()
      with(server) {
        request("\\ud800@example.invalid")
        request("bad\\u0000@example.invalid")
        assertThat(db.queryForObject("select count(*) from access_requests", Int::class.java)).isZero()
        repeat(3) { request(driver) }
        restart()
        request(driver.uppercase())
        val admin = login("test@account.com")
        drain()
        assertThat(mail).hasSize(3)
        // Fill most of the shared backstop directly, then race distinct clients across its edge.
        db.update("""
            insert into access_requests (admin,address_digest,requested_at)
            select false, sha256(n::text::bytea), (select max(requested_at) from access_requests)
            from generate_series(1,990) n
        """)
        Executors.newFixedThreadPool(8).use { pool ->
          val jobs = (1..20).map { n -> pool.submit { requestFrom("198.51.100.$n", "other$n@example.invalid") } }
          jobs.forEach { it.get(10, TimeUnit.SECONDS) }
        }
        requestFrom("198.51.100.99", forced)
        drain()
        assertThat(mail).hasSize(3)
        assertThat(charged()).isEqualTo(1000)
        fun resend() = post("users/8/access", """{"email":"$driver","kind":"RESET"}""", admin)
        repeat(3) { assertThat(resend().statusCode()).isEqualTo(202) }
        assertThat(resend().statusCode()).isEqualTo(429)
        drain()
        assertThat(mail).hasSize(6)
        synchronized(access) {
          later(Duration.ofHours(1)).request(forced, "203.0.113.1")
          assertThat(db.queryForObject("select count(*) from access_requests", Int::class.java)).isEqualTo(1)
          assertThat(db.queryForObject("select count(*) from access_links", Int::class.java)).isEqualTo(1)
          later(Duration.ofDays(8)).drain()
          assertThat(mail).hasSize(6)
        }
      }
    }
  }

  @Test
  fun oneClientCannotSpendAnotherClientsRequestsOrEscapeByForgingItsAddress() {
    PairedServer(port = 0).use { server ->
      server.start()
      with(server) {
        // The router appends the real peer. Everything before it is supplied by the caller.
        Executors.newFixedThreadPool(8).use { pool ->
          val jobs = (1..25).map { n ->
            pool.submit { requestFrom("192.0.2.$n, 203.0.113.7", "other$n@example.invalid") }
          }
          jobs.forEach { it.get(10, TimeUnit.SECONDS) }
        }
        assertThat(charged()).isEqualTo(20)
        requestFrom("203.0.113.7", forced)
        drain()
        assertThat(mail).isEmpty()
        assertThat(charged()).isEqualTo(20)

        requestFrom("203.0.113.8", driver)
        drain()
        assertThat(mail.single().to).isEqualTo(driver)
      }
    }
  }

  @Test
  fun oneIpv6NetworkCountsAsOneClient() {
    PairedServer(port = 0).use { server ->
      server.start()
      with(server) {
        repeat(21) { n -> requestFrom("2001:db8:1:2::${n + 1}", "other$n@example.invalid") }
        assertThat(charged()).isEqualTo(20)
        requestFrom("2001:db8:1:3::1", driver)
        assertThat(charged()).isEqualTo(21)
      }
    }
  }
}
