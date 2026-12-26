package com.tunjicus.utsdpm.services

import com.mailgun.api.v3.MailgunMessagesApi
import com.mailgun.client.MailgunClient
import com.mailgun.enums.YesNoHtml
import com.mailgun.model.message.Message
import com.tunjicus.utsdpm.configs.AppProperties
import com.tunjicus.utsdpm.configs.EmailProperties
import com.tunjicus.utsdpm.models.AccessEmail
import com.tunjicus.utsdpm.models.DpmReceivedEmail
import com.tunjicus.utsdpm.models.PointsBalanceEmail
import feign.Request
import feign.Retryer
import freemarker.template.Configuration
import java.net.URI
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Lazy
import org.springframework.context.annotation.Profile
import org.springframework.core.env.Environment
import org.springframework.scheduling.annotation.Async
import org.springframework.stereotype.Service
import org.springframework.ui.freemarker.FreeMarkerTemplateUtils

fun interface MailTransport {
  fun send(to: String, subject: String, html: String, text: String?)
  fun sendAccess(to: String, subject: String, html: String, text: String) =
      send(to, subject, html, text)
}

// A provider redirect would disclose the token fragment to its tracking server.
internal fun mailgunAccessMessage(from: String, to: String, subject: String, html: String, text: String): Message =
    Message.builder().from(from).to(to).subject(subject).html(html).text(text)
        .tracking(false).trackingClicks(YesNoHtml.NO).trackingOpens(false).build()

@Lazy
@Profile("!paired")
@Service
class MailgunTransport(
    appProperties: AppProperties,
    private val emailProperties: EmailProperties,
) : MailTransport {
  private val mailgunClient: MailgunMessagesApi =
      MailgunClient.config(appProperties.mailgunKey)
          // A timeout may follow provider acceptance. Never repeat that POST automatically.
          .retryer(Retryer.NEVER_RETRY)
          .options(Request.Options(5, TimeUnit.SECONDS, 10, TimeUnit.SECONDS, false))
          .createApi(MailgunMessagesApi::class.java)

  override fun send(to: String, subject: String, html: String, text: String?) {
    val message = Message.builder().from(emailProperties.from).to(to).subject(subject).html(html)
    if (text != null) message.text(text)
    deliver(message.build())
  }

  override fun sendAccess(to: String, subject: String, html: String, text: String) =
      deliver(mailgunAccessMessage(emailProperties.from, to, subject, html, text))

  private fun deliver(message: Message) {
    val acceptance = mailgunClient.sendMessage(emailProperties.domain, message)
    check(!acceptance?.id.isNullOrBlank()) { "Mail acceptance unconfirmed" }
  }
}

@Service
class EmailService(
    private val fmConfiguration: Configuration,
    private val environment: Environment,
    private val emailProperties: EmailProperties,
    private val transport: MailTransport,
    app: AppProperties,
    @param:Value("\${app.email.support:}") private val support: String,
) {
  private val home = app.baseUrl.trimEnd('/') + "/"
  private val dateFormat = DateTimeFormatter.ofPattern("MMM d, uuuu", Locale.US)
  private val address = Regex("""[^@,;<>\s]+@[^@,;<>\s]+""")

  // The outbox holds its locks until this synchronous transport confirms acceptance.
  fun sendDecision(notice: MailNotice) {
    check(notice.address.matches(address)) { "A single recipient address is required" }
    val manager = notice.managerEmail?.takeIf(address::matches)
    val contact = if (manager != null) {
      listOfNotNull(notice.managerName, manager).joinToString(" · ")
    } else {
      check(support.matches(address)) { "No manager or staffed support address available" }
      support
    }
    val reversal = notice.decision == Decision.REVERSE
    val detail = !reversal && !notice.agedOut
    val amount = notice.adjustment
    val signed = if (amount > 0) "+$amount" else amount.toString().replace('-', '−')
    val model = DpmReceivedEmail(
        subject = when {
          reversal -> "A DPM has been reversed"
          detail -> "A new DPM is available"
          else -> "A DPM was approved"
        },
        explanation = when {
          reversal -> "This DPM no longer appears in My DPMs."
          notice.agedOut -> "This entry predates your recent history. Your balance includes this change."
          else -> ""
        },
        typeName = notice.typeName,
        change = if (amount == 1 || amount == -1) "$signed point" else "$signed points",
        shiftDate = notice.date.format(dateFormat),
        block = notice.block,
        contact = contact,
        action = if (detail) "View this DPM" else "View my DPMs",
        url = if (detail) "$home?dpm=${notice.eventId}" else home)
    val template = if (reversal) "dpm-reversed.ftlh" else "dpm-received.ftlh"
    val html = FreeMarkerTemplateUtils.processTemplateIntoString(fmConfiguration.getTemplate(template), model)
    transport.send(recipient(notice.address), model.subject, html, model.plainText())
  }

  @Async
  fun sendPointsEmail(to: String, model: PointsBalanceEmail): CompletableFuture<Void> =
      sendEmail(to, generatePointsBalanceEmail(model), "DPM Points Balance")

  // Return only when the provider confirms acceptance, under the access worker's locks.
  fun sendAccess(to: String, setup: Boolean, token: String) {
    check(to.matches(address)) { "A single recipient address is required" }
    val origin = URI(home)
    val loopback = origin.scheme == "http" && origin.host in setOf("localhost", "127.0.0.1", "[::1]")
    check((origin.scheme == "https" || loopback) && origin.host != null && origin.userInfo == null &&
        origin.query == null && origin.fragment == null && origin.path == "/") {
      "Invalid application origin"
    }
    val contact = support.takeIf(address::matches) ?: "your manager"
    val model = AccessEmail(setup, "${home}access#token=$token", contact)
    val html = FreeMarkerTemplateUtils.processTemplateIntoString(
        fmConfiguration.getTemplate("access.ftlh"), model)
    transport.sendAccess(recipient(to), model.subject, html, model.plainText())
  }

  private fun recipient(to: String) =
      if (environment.activeProfiles.contains("local")) emailProperties.override else to

  private fun sendEmail(to: String, html: String, subject: String): CompletableFuture<Void> {
    transport.send(recipient(to), subject, html, null)
    return CompletableFuture.completedFuture(null)
  }

  private fun generatePointsBalanceEmail(model: PointsBalanceEmail): String =
      FreeMarkerTemplateUtils.processTemplateIntoString(
          fmConfiguration.getTemplate("points-balance.ftlh"), model.toMap())
}
