package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.configs.AppProperties
import com.tunjicus.utsdpm.configs.EmailProperties
import com.tunjicus.utsdpm.paired.PairedServer
import freemarker.template.Configuration
import java.net.SocketTimeoutException
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager

class ApprovalMailTest {
  private val PairedServer.db get() = context.getBean(JdbcTemplate::class.java)
  private val PairedServer.worker get() = context.getBean(ApprovalMailWorker::class.java)

  private fun PairedServer.emailWithSupport(transport: MailTransport) =
      EmailService(context.getBean(Configuration::class.java), context.environment,
          context.getBean(EmailProperties::class.java), transport, context.getBean(AppProperties::class.java),
          "support@example.invalid")

  private fun PairedServer.approve(event: Int, points: Int, agedOut: Boolean = false) {
    val createdAt = if (agedOut) "2026-06-25 15:59:59Z" else "2026-06-25 16:00:00Z"
    db.update("""
        insert into user_dpms (user_dpm_id,create_id,user_id,block,date,dpm_id,points,notes,created_at,start_time,end_time)
        values (?,7,8,'<B>','2026-06-24',3,2,'Private notes',?::timestamptz,'23:15','01:30')
    """, event, createdAt)
    val revision = requireNotNull(db.queryForObject("select revision from users where id=8", Long::class.java))
    val decisions = context.getBean(SubmissionReceiptService::class.java)
    val action = SubmissionAction(event, 8, 0, revision, Decision.APPROVE, agedOut, points)
    val id = UUID.randomUUID()
    decisions.register(4, id, action)
    assertThat(decisions.execute(4, id).status).isEqualTo(SubmissionStatus.APPLIED)
  }

  private fun PairedServer.status(event: Int) =
      db.queryForObject("select status from mail_outbox where event_id=?", String::class.java, event)

  private fun PairedServer.reverse(event: Int) {
    val accountRevision = requireNotNull(db.queryForObject("select revision from users where id=8", Long::class.java))
    val eventRevision = requireNotNull(db.queryForObject(
        "select revision from user_dpms where user_dpm_id=?", Long::class.java, event))
    val action = SubmissionAction(event, 8, eventRevision, accountRevision, Decision.REVERSE)
    val decisions = context.getBean(SubmissionReceiptService::class.java)
    val id = UUID.randomUUID()
    decisions.register(1, id, action)
    repeat(2) { assertThat(decisions.execute(1, id, action).status).isEqualTo(SubmissionStatus.APPLIED) }
  }

  @Test
  fun reversalReplacesObsoleteApprovalWithOneCorrectionAndSuppressesChangedAddresses() {
    PairedServer(port = 0).use { server ->
      server.start()
      synchronized(server.worker) {
        server.db.update("update dpms set name='Test <em> & label' where dpm_id=3")
        server.approve(780, 1)
        server.reverse(780)
        server.db.update("update dpms set name='Renamed' where dpm_id=3")
        repeat(2) { server.worker.drain() }
        val message = server.mail.single()
        assertThat(message.to).isEqualTo("driver@example.invalid")
        assertThat(message.subject).isEqualTo("A DPM has been reversed")
        assertThat(message.html.substringBefore("aria-roledescription"))
            .contains("Sign in to UTS DPM to review your updated balance.")
            .doesNotContain("Test", "−1", "Private notes")
        assertThat(message.html).contains("Test &lt;em&gt; &amp; label", "&lt;B&gt;", "href=\"http://localhost:4200/\"")
            .doesNotContain("<em>")
        assertThat(message.text).contains("Test <em> & label", "<B>", "View my DPMs http://localhost:4200/")
        for (body in listOf(message.html, message.text)) {
          assertThat(body).contains(message.subject, "This DPM no longer appears in My DPMs.",
              "Balance change", "−1 point", "Jun 24, 2026", "Morgan Brooks", "manager@example.invalid", "View my DPMs")
              .doesNotContain("Private notes", "Renamed", "−1 points", "?dpm=", "View this DPM")
        }

        server.reverse(1)
        server.db.update("update users set username='new@example.invalid' where id=8")
        server.worker.drain()
        assertThat(server.status(1)).isEqualTo("SUPPRESSED")
        assertThat(server.mail).containsExactly(message)
      }
    }
  }

  @Test
  fun legacyReversalsShowTheActualAdjustmentAndStaffedFallback() {
    PairedServer(port = 0).use { server ->
      server.start()
      val context = server.context
      val email = server.emailWithSupport(context.getBean(MailTransport::class.java))
      val worker = ApprovalMailWorker(context.getBean(MailOutboxService::class.java), email)
      synchronized(server.worker) {
        server.db.update("update users set enabled=false where id=4")
        val amounts = listOf(-32768 to "+32768 points", 32767 to "−32767 points", 0 to "0 points", -1 to "+1 point")
        amounts.forEachIndexed { index, (points, change) ->
          val event = 790 + index
          server.db.update("update users set points=? where id=8", points)
          server.db.update("""
              insert into user_dpms
                (user_dpm_id,create_id,user_id,block,date,dpm_id,points,created_at,approved,start_time,end_time)
              values (?,7,8,'EB3','2025-06-24',3,?,'2025-06-25 16:00:00Z',true,'23:15','01:30')
          """, event, points)
          server.reverse(event)
          worker.drain()
          assertThat(server.status(event)).isEqualTo("ACCEPTED")
          val message = server.mail[index]
          for (body in listOf(message.html, message.text)) {
            assertThat(body).contains("This DPM no longer appears in My DPMs.", change, "support@example.invalid",
                "Jun 24, 2025", "EB3", "View my DPMs", "http://localhost:4200/")
                .doesNotContain("manager@example.invalid", "predates your recent history", "?dpm=", "+1 points", "+0 points")
          }
        }
      }
    }
  }

  @Test
  fun paddedLegacyAddressesStillReceiveNoticesAndNameTheirManager() {
    PairedServer(port = 0).use { server ->
      server.start()
      synchronized(server.worker) {
        server.db.update("update users set username=' driver@example.invalid ' where id=8")
        server.db.update("update users set username='manager@example.invalid ' where id=4")
        server.approve(781, 1)
        server.worker.drain()
        assertThat(server.status(781)).isEqualTo("ACCEPTED")
        val message = server.mail.single()
        assertThat(message.to).isEqualTo("driver@example.invalid")
        assertThat(message.text).contains("Morgan Brooks · manager@example.invalid.")
      }
    }
  }

  @Test
  fun scheduledDeliveryUsesFrozenTypeAndResumesPendingWorkAfterRestart() {
    PairedServer(port = 0).use { server ->
      server.start()
      assertThat(server.context.getBeansOfType(MailgunTransport::class.java)).isEmpty()
      server.db.update("update dpms set name='Test <em> & label' where dpm_id=3")
      synchronized(server.worker) {
        server.approve(770, -1)
        server.db.update("update dpms set name='Renamed' where dpm_id=3")
      }
      await().atMost(10, TimeUnit.SECONDS).untilAsserted {
        assertThat(server.status(770)).isEqualTo("ACCEPTED")
      }
      val message = server.mail.single()
      assertThat(message.to).isEqualTo("driver@example.invalid")
      assertThat(message.subject).isEqualTo("A new DPM is available")
      assertThat(message.html.substringBefore("aria-roledescription"))
          .contains("Sign in to UTS DPM").doesNotContain("Test", "−1")
      assertThat(message.html)
          .contains("Test &lt;em&gt; &amp; label", "&lt;B&gt;", "−1 point", "manager@example.invalid",
              "Jun 24, 2026", "View this DPM", "http://localhost:4200/?dpm=770")
          .doesNotContain("Private notes", "Renamed", "<em>", "−1 points")
      assertThat(message.text)
          .contains("Test <em> & label", "<B>", "−1 point", "Morgan Brooks", "manager@example.invalid",
              "Jun 24, 2026", "View this DPM", "http://localhost:4200/?dpm=770")
          .doesNotContain("Private notes", "Renamed", "−1 points")

      // A separate database connection holds the committed row across shutdown.
      // The old process must skip this claim, even when the launcher drains mail.
      fun config(name: String) = server.context.environment.getRequiredProperty("spring.datasource.$name")
      DriverManager.getConnection(config("url"), config("username"), config("password")).use { connection ->
        connection.autoCommit = false
        synchronized(server.worker) {
          server.approve(771, 0, agedOut = true)
          connection.createStatement().use { statement ->
            statement.executeQuery("select * from mail_outbox where event_id=771 for update").use {
              assertThat(it.next()).isTrue()
            }
          }
        }
        server.restart()
        assertThat(server.status(771)).isEqualTo("PENDING")
        assertThat(server.mail).containsExactly(message)
        connection.commit()
      }
      await().atMost(10, TimeUnit.SECONDS).untilAsserted {
        assertThat(server.status(771)).isEqualTo("ACCEPTED")
      }
      server.drain()
      assertThat(server.mail).hasSize(2)
      val late = server.mail.last()
      assertThat(late.subject).isEqualTo("A DPM was approved")
      for (body in listOf(late.html, late.text)) {
        assertThat(body).contains("Renamed", "0 points", "predates your recent history",
            "View my DPMs", "http://localhost:4200/").doesNotContain("Private notes", "?dpm=", "View this DPM")
      }
    }
  }

  @Test
  fun staleOrUnconfirmedMailIsNeverRetriedAndOnlyConfirmedSendsBecomeAccepted() {
    PairedServer(port = 0).use { server ->
      server.start()
      val context = server.context
      val outbox = context.getBean(MailOutboxService::class.java)
      val calls = mutableListOf<String>()
      val recording = MailTransport { to, subject, html, _ ->
        calls.add(to)
        if (calls.size == 1) {
          assertThat(html).contains("+1 point").doesNotContain("+1 points")
          throw SocketTimeoutException()
        }
        assertThat(server.status(775)).isEqualTo("UNCONFIRMED")
        assertThat(subject).isEqualTo("A DPM was approved")
        assertThat(html).contains("+3 points", "support@example.invalid")
            .doesNotContain("manager@example.invalid", "?dpm=")
      }
      val email = server.emailWithSupport(recording)
      synchronized(server.worker) {
        server.approve(772, 1)
        server.db.update("update users set username='new@example.invalid' where id=8")
        server.approve(773, 1)
        server.db.update("update user_dpms set ignored=true where user_dpm_id=773")
        server.worker.drain()
        assertThat(server.status(772)).isEqualTo("SUPPRESSED")
        assertThat(server.status(773)).isEqualTo("SUPPRESSED")
        server.approve(774, 1)
        ApprovalMailWorker(outbox, email).poll()
        assertThat(server.status(774)).isEqualTo("UNCONFIRMED")

        // Approved at the inclusive boundary, then dispatched one second later.
        server.approve(775, 3)
        server.db.update("update users set enabled=false where id=4")
        val later = Clock.offset(context.getBean(Clock::class.java), Duration.ofSeconds(1))
        val delayed = MailOutboxService(server.db, context.getBean(PlatformTransactionManager::class.java), later)
        ApprovalMailWorker(delayed, email).drain()
        assertThat(server.status(775)).isEqualTo("ACCEPTED")

        // No configured fallback in the paired environment. Never invent a contact.
        server.db.update("update users set enabled=true where id=4")
        server.approve(776, 4)
        server.db.update("update users set enabled=false where id=4")
        server.worker.poll()
        server.worker.drain()
        assertThat(server.status(776)).isEqualTo("UNCONFIRMED")
        assertThat(server.mail).isEmpty()
        assertThat(calls).containsExactly("new@example.invalid", "new@example.invalid")
      }
    }
  }
}
