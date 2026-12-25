package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.configs.AppProperties
import com.tunjicus.utsdpm.configs.EmailProperties
import com.tunjicus.utsdpm.paired.Delivery
import com.tunjicus.utsdpm.paired.Sink
import freemarker.template.Configuration
import java.net.SocketTimeoutException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.env.MockEnvironment

class AccessEmailTest {
  private val to = "driver@example.invalid"
  private val token = "a-_".repeat(14) + "A"
  private val link = "https://example.invalid/access#token=$token"
  private val records = Sink()
  private val recording = MailTransport { address, subject, html, text ->
    records.add(Delivery(address, subject, html, text))
  }

  private fun service(
      baseUrl: String = "https://example.invalid/",
      support: String = "",
      transport: MailTransport = recording,
  ) = EmailService(
      Configuration(Configuration.VERSION_2_3_32).apply {
        setClassForTemplateLoading(AccessEmailTest::class.java, "/templates")
      },
      MockEnvironment(),
      EmailProperties("sender@example.invalid", "example.invalid", "local@example.invalid"),
      transport,
      AppProperties(baseUrl, "", "", "", ""),
      support)

  @Test
  fun welcomeExplainsOptionalSetupAndContinuedMail() {
    service().sendAccess(to, true, token)
    val mail = records.single()
    assertThat(mail.to).isEqualTo(to)
    assertThat(mail.subject).isEqualTo("Welcome to UTS DPM")
    assertThat(mail.html).contains("href=\"$link\"", "#232D4B", "#E57200", "viewport")
    for (body in listOf(mail.html, mail.text)) {
      assertThat(body).contains("Set up my account", "optional", "DPM emails", "seven days",
          "Contact your manager").containsOnlyOnce(link).doesNotContain("temporary password", "?token=")
    }
  }

  @Test
  fun resetExplainsPasswordStillWorksWithoutAssumingWhoInitiatedIt() {
    service(support = "support@example.invalid").sendAccess(to, false, token)
    val mail = records.single()
    assertThat(mail.subject).isEqualTo("Reset your UTS DPM password")
    for (body in listOf(mail.html, mail.text)) {
      assertThat(body).contains("Reset my password", "current password still works", "one hour",
          "support@example.invalid").containsOnlyOnce(link)
          .doesNotContain("You requested", "temporary password", "Set up my account")
    }
    val message = mailgunAccessMessage("sender@example.invalid", to, mail.subject, mail.html, mail.text!!)
    assertThat(message.trackingClicks).isEqualTo("no")
    assertThat(message.tracking).isEqualTo("no")
    assertThat(message.html).isEqualTo(mail.html)
    assertThat(message.text).isEqualTo(mail.text)
  }

  @Test
  fun rejectsMultipleRecipientsAndInsecureExternalOriginsBeforeSending() {
    assertThrows<IllegalStateException> { service().sendAccess("$to,$to", true, token) }
    assertThrows<IllegalStateException> { service("http://example.invalid").sendAccess(to, true, token) }
    assertThat(records).isEmpty()
  }

  @Test
  fun dispatchIsSynchronousAndLeavesUncertainAcceptanceToWorker() {
    val failing = MailTransport { _, _, _, _ -> throw SocketTimeoutException() }
    assertThrows<SocketTimeoutException> { service(transport = failing).sendAccess(to, true, token) }
  }
}
