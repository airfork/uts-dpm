package com.tunjicus.utsdpm.dtos

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.JsonNode
import com.tunjicus.utsdpm.services.SubmissionStatus
import java.util.UUID

enum class BalanceKind { ADJUST, FULL_TIME, PART_TIME, REVERSE }

@JsonInclude(JsonInclude.Include.NON_NULL)
data class BalanceInput(
    val kind: BalanceKind,
    val recipientId: Int,
    val accountRevision: Long,
    val delta: Int? = null,
    val reason: String? = null,
    val eventId: Int? = null,
    val eventRevision: Long? = null,
) {
  companion object {
    fun parse(body: JsonNode): BalanceInput {
      fun integer(key: String) = body.path(key).also {
        require(it.isIntegralNumber && it.canConvertToLong())
      }.longValue()
      fun id(key: String) = integer(key).also { require(it in 1..Int.MAX_VALUE) }.toInt()
      fun revision(key: String) = integer(key).also { require(it >= 0) }
      val kind = BalanceKind.valueOf(requireNotNull(body.path("kind").textValue()))
      val base = BalanceInput(kind, id("recipientId"), revision("accountRevision"))
      // Each required field is typed below. Reject even null extra fields.
      return when (kind) {
        BalanceKind.ADJUST -> {
          require(body.size() == 5)
          val delta = integer("delta")
          require(delta != 0L && delta in -65535..65535)
          val reason = requireNotNull(body.path("reason").textValue()).trim()
          require(reason.length in 1..240 && '\u0000' !in reason && Charsets.UTF_8.newEncoder().canEncode(reason))
          base.copy(delta = delta.toInt(), reason = reason)
        }
        BalanceKind.REVERSE -> {
          require(body.size() == 5)
          base.copy(eventId = id("eventId"), eventRevision = revision("eventRevision"))
        }
        else -> base.also { require(body.size() == 3) }
      }
    }
  }
}

data class BalanceEvent(val id: Int, val date: String, val typeName: String, val block: String, val points: Int)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class BalancePreview(
    val name: String,
    val before: Int,
    val delta: Int,
    val after: Int,
    val pending: Int,
    val event: BalanceEvent? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class BalanceReceipt(
    val requestId: UUID,
    val status: SubmissionStatus,
    val input: BalanceInput,
    val preview: BalancePreview?,
    val rejection: String?,
    val resolvedAt: String?,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class BalanceChange(
    val requestId: UUID,
    val actorId: Int,
    val kind: String,
    val occurredAt: String,
    val before: Int,
    val delta: Int,
    val after: Int,
    val closed: Int,
    val reason: String?,
    val eventId: Int?,
    val hidden: Int?,
)

data class BalanceState(val outstanding: List<BalanceReceipt>, val changes: List<BalanceChange>)
