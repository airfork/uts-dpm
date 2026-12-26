package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.configs.AppProperties
import com.tunjicus.utsdpm.configs.EmailProperties
import com.tunjicus.utsdpm.dtos.AdminInput
import com.tunjicus.utsdpm.dtos.AdminRetry
import com.tunjicus.utsdpm.paired.PairedServer
import com.tunjicus.utsdpm.repositories.UserRepository
import com.tunjicus.utsdpm.security.UserPrincipal
import freemarker.template.Configuration
import java.net.SocketTimeoutException
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.web.server.ResponseStatusException

class BalanceMailWorkerTest {
  private val PairedServer.db get() = context.getBean(JdbcTemplate::class.java)
  private val PairedServer.worker get() = context.getBean(BalanceMailWorker::class.java)
  private val PairedServer.jobs get() = context.getBean(AdminJobService::class.java)
  private val PairedServer.owner get() = UserPrincipal.fromUser(
      requireNotNull(context.getBean(UserRepository::class.java).findByIdAndEnabledTrue(1)))

  private fun PairedServer.queue(): UUID {
    val id = UUID.randomUUID()
    jobs.register(owner, id, AdminInput("EMAIL", "ALL"))
    assertThat(jobs.execute(owner, id, "SEND").status).isEqualTo("APPLIED")
    return id
  }

  private fun PairedServer.recording(transport: MailTransport): BalanceMailWorker {
    val email = EmailService(context.getBean(Configuration::class.java), context.environment,
        context.getBean(EmailProperties::class.java), transport, context.getBean(AppProperties::class.java),
        "support@example.invalid")
    return BalanceMailWorker(db, context.getBean(PlatformTransactionManager::class.java), email)
  }

  @Test
  fun scheduledPollYieldsAfterOneMessageAndManualDrainFinishesTheQueue() {
    PairedServer(port = 0).use { server ->
      server.start()
      synchronized(server.worker) {
        val id = server.queue()
        server.worker.poll()
        val partial = server.jobs.lookup(server.owner, id).messages.orEmpty()
        assertThat(partial.filter { it.status == "ACCEPTED" }).hasSize(1)
        assertThat(partial.filter { it.status == "UNATTEMPTED" }).hasSize(partial.size - 1)
        assertThat(server.mail).hasSize(1)

        server.worker.drain()
        assertThat(server.mail.map { it.to }).hasSize(partial.size).doesNotHaveDuplicates()
        assertThat(server.jobs.lookup(server.owner, id).messages.orEmpty().map { it.status })
            .containsOnly("ACCEPTED")
      }
    }
  }

  private class ProcessLoss : Error()

  @Test
  fun committedClaimsSurviveProcessLossAndOnlyAnExplicitRejectionCanBeRetriedOnce() {
    PairedServer(port = 0).use { server ->
      server.start()
      fun config(name: String) = server.context.environment.getRequiredProperty("spring.datasource.$name")
      val calls = mutableListOf<String>()
      val addresses = server.db.query("select id, username from users") { row, _ ->
        row.getInt(1) to row.getString(2)
      }.toMap()
      val id: UUID
      DriverManager.getConnection(config("url"), config("username"), config("password")).use { observer ->
        observer.autoCommit = false
        synchronized(server.worker) {
          id = server.queue()
          val interrupted = server.recording { to, _, _, _ ->
            calls.add(to)
            // A different connection sees the durable claim, and cannot edit the
            // destination while the provider's response is still outstanding.
            observer.prepareStatement("""
                select m.status from balance_messages m join users u on u.id=m.recipient_id where u.username=?
            """).use { statement ->
              statement.setString(1, to)
              statement.executeQuery().use {
                assertThat(it.next()).isTrue()
                assertThat(it.getString(1)).isEqualTo("UNCONFIRMED")
              }
            }
            observer.prepareStatement("select id from users where username=? for update skip locked").use { statement ->
              statement.setString(1, to)
              statement.executeQuery().use { assertThat(it.next()).isFalse() }
            }
            when (calls.size) {
              2 -> throw BalanceMailRejected()
              3 -> throw SocketTimeoutException()
              4 -> throw ProcessLoss()
            }
          }
          assertThrows<ProcessLoss> { interrupted.drain() }
          val mixed = server.jobs.lookup(server.owner, id).messages.orEmpty()
          assertThat(mixed.map { it.status }).contains("ACCEPTED", "FAILED", "UNCONFIRMED", "UNATTEMPTED")
          assertThat(mixed.filter { it.status == "UNCONFIRMED" }.map { addresses[it.recipientId] })
              .containsExactlyInAnyOrder(calls[2], calls[3])
          // Keep the old process from draining outstanding rows during shutdown.
          observer.createStatement().use {
            it.executeQuery("select reference from balance_messages where status='UNATTEMPTED' for update").close()
          }
        }
        server.restart()
        assertThat(server.mail).isEmpty()
        observer.commit()
      }
      await().atMost(15, TimeUnit.SECONDS).untilAsserted {
        assertThat(server.mail.map { it.to }).containsExactlyInAnyOrderElementsOf(addresses.values - calls.toSet())
      }
      synchronized(server.worker) {
        val resumed = server.jobs.lookup(server.owner, id).messages.orEmpty()
        val failure = resumed.single { it.status == "FAILED" }
        assertThat(addresses[failure.recipientId]).isEqualTo(calls[1])
        val retry = AdminRetry(failure.reference, 1)
        val queued = server.jobs.retry(server.owner, id, retry).messages.orEmpty()
        assertThat(queued).contains(failure.copy(status = "UNATTEMPTED", attempt = 2))
        for (message in resumed) {
          val error = assertThrows<ResponseStatusException> {
            server.jobs.retry(server.owner, id, AdminRetry(message.reference, 1))
          }
          assertThat(error.statusCode.value()).isEqualTo(409)
        }
        repeat(2) { server.worker.drain() }
        assertThat(server.mail.last().to).isEqualTo(calls[1])
        assertThat(server.mail).hasSize(addresses.size - 3)
        val final = server.jobs.lookup(server.owner, id).messages.orEmpty()
        assertThat(final).containsExactlyElementsOf(resumed.map {
          if (it == failure) it.copy(status = "ACCEPTED", attempt = 2) else it
        })
      }
    }
  }

  @Test
  fun staleDisabledAndAmbiguousDestinationsAreHeldAndEligibleMailKeepsTheOriginalSnapshot() {
    PairedServer(port = 0).use { server ->
      server.start()
      synchronized(server.worker) {
        val id = server.queue()
        server.advanceHour()
        server.db.update("update users set points=90 where id=8")
        server.db.update("update users set enabled=false where id in (6,9)")
        server.db.update("update users set username='changed@example.invalid' where id=10")
        server.db.update("update users set username='alex-b@example.invalid' where id=10")
        // Model a pre-migration canonical collision, even with a disabled account.
        server.db.execute("alter table users disable trigger guard_account_access")
        server.db.update("update users set username=' FORCED@example.invalid ' where id=9")
        server.db.execute("alter table users enable trigger guard_account_access")
        server.worker.drain()
        val messages = server.jobs.lookup(server.owner, id).messages.orEmpty()
        assertThat(messages.filter { it.status == "HELD" }.map { it.recipientId }).containsExactlyInAnyOrder(6, 9, 10, 11)
        assertThat(server.mail.map { it.to }).doesNotContain("alex-a@example.invalid", "alex-b@example.invalid",
            "FORCED@example.invalid", "forced@example.invalid", "analyst@example.invalid")
        val mail = server.mail.single { it.to == "driver@example.invalid" }
        for (body in listOf(mail.text, mail.html)) {
          assertThat(body).contains("+4 points", "Dec 25, 2026", "12:00 PM EST", "manager@example.invalid")
              .doesNotContain("+90 points", "1:00 PM")
        }
      }
    }
  }
}
