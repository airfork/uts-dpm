package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.configs.AppProperties
import com.tunjicus.utsdpm.configs.EmailProperties
import com.tunjicus.utsdpm.paired.Delivery
import com.tunjicus.utsdpm.paired.Sink
import feign.FeignException
import feign.Request
import feign.Response
import freemarker.template.Configuration
import java.net.SocketTimeoutException
import java.time.Instant
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.env.MockEnvironment

class BalanceMailTest {
  private val notice = BalanceNotice("driver@example.invalid", -1, Instant.parse("2026-06-25T01:05:00Z"),
      "Morgan <em> & Lee", "manager@example.invalid")
  private val records = Sink()
  private val recording = MailTransport { address, subject, html, text ->
    records.add(Delivery(address, subject, html, text))
  }

  private fun service(support: String = "", transport: MailTransport = recording) =
      EmailService(Configuration(Configuration.VERSION_2_3_32).apply {
        setClassForTemplateLoading(BalanceMailTest::class.java, "/templates")
      }, MockEnvironment(), EmailProperties("sender@example.invalid", "example.invalid", "local@example.invalid"),
          transport, AppProperties("https://example.invalid/", "", "", "", ""), support)

  @Test
  fun neutralEnvelopeWithSignedAmountEasternSnapshotContactAndListLinkInBothFormats() {
    assertThat(service("support@example.invalid").sendBalance(notice)).isTrue()
    val mail = records.single()
    assertThat(mail.to).isEqualTo(notice.address)
    assertThat(mail.subject).isEqualTo("Your UTS point balance")
    assertThat(mail.html.substringBefore("aria-roledescription")).contains("Sign in to UTS DPM")
        .doesNotContain("−1", "Morgan")
    assertThat(mail.html).contains("href=\"https://example.invalid/\"", "#232D4B", "#E57200",
        "viewport", "Morgan &lt;em&gt; &amp; Lee").doesNotContain("<em>")
    assertThat(mail.text).contains("Morgan <em> & Lee")
    for (body in listOf(mail.html, mail.text)) {
      assertThat(body).contains(mail.subject, "−1 point", "Jun 24, 2026", "9:05 PM EDT",
          "manager@example.invalid", "View recent DPMs").containsOnlyOnce("https://example.invalid/")
          .doesNotContain("−1 points", "support@example.invalid", "?dpm=")
    }
  }

  @Test
  fun includesZeroAndUsesStaffedFallbackWhenManagerIsUnavailable() {
    val service = service("support@example.invalid")
    for ((points, label) in listOf(0 to "0 points", 1 to "+1 point", 2 to "+2 points")) {
      assertThat(service.sendBalance(notice.copy(points = points, managerEmail = null))).isTrue()
      val mail = records.last()
      for (body in listOf(mail.html, mail.text)) {
        assertThat(body).contains(label, "support@example.invalid")
            .doesNotContain("+0 points", "+1 points", "Morgan")
      }
    }
  }

  @Test
  fun refusesMultipleRecipientsOrMissingContactAndPropagatesAmbiguitySynchronously() {
    assertThat(service().sendBalance(notice.copy(address = "a@example.invalid,b@example.invalid"))).isFalse()
    assertThat(service().sendBalance(notice.copy(managerEmail = null))).isFalse()
    assertThat(records).isEmpty()
    val failing = MailTransport { _, _, _, _ -> throw SocketTimeoutException() }
    assertThrows<SocketTimeoutException> { service(transport = failing).sendBalance(notice) }
  }

  @Test
  fun onlyDefiniteProviderRejectionsAllowManualRetry() {
    val request = Request.create(Request.HttpMethod.POST, "https://example.invalid", emptyMap(), null, null, null)
    fun failure(status: Int) = MailTransport { _, _, _, _ ->
      throw FeignException.errorStatus("send", Response.builder().request(request).status(status).build())
    }
    for (status in listOf(400, 401, 403, 404, 413, 422, 429)) {
      assertThrows<BalanceMailRejected> { service(transport = failure(status)).sendBalance(notice) }
    }
    for (status in listOf(408, 409, 500, 502, 503, 504)) {
      assertThrows<FeignException> { service(transport = failure(status)).sendBalance(notice) }
    }
  }
}
