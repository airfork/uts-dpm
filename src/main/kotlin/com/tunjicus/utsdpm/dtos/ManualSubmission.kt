package com.tunjicus.utsdpm.dtos

import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

data class ManualInput(
    val recipientId: Int,
    val groupId: Int,
    val groupRevision: Long,
    val typeId: Int,
    val typeRevision: Long,
    val date: String,
    val block: String,
    val location: String,
    val startTime: String,
    val endTime: String,
    val notes: String,
) {
  companion object {
    private val time = Regex("(?:[01][0-9]|2[0-3])[0-5][0-9]")

    // Reject scalar coercions (e.g. a fractional account ID) and missing
    // revisions. A missing revision must never default to revision zero.
    fun parse(body: Map<String, Any?>): ManualInput {
      // PostgreSQL cannot keep a NUL or a lone surrogate, so an identical retry would not match.
      fun text(key: String) = requireNotNull(body[key] as? String).also {
        require('\u0000' !in it && Charsets.UTF_8.newEncoder().canEncode(it))
      }
      fun code(key: String) = text(key).trim().also { require(it.length in 1..5) }
      fun id(key: String) = requireNotNull(body[key] as? Int).also { require(it > 0) }
      fun revision(key: String) = when (val number = body[key]) {
        is Int -> number.toLong()
        is Long -> number
        else -> throw IllegalArgumentException()
      }.also { require(it >= 0) }

      val date = text("date")
      try {
        require(date.length == 10 && LocalDate.parse(date).year > 0)
      } catch (_: DateTimeParseException) {
        throw IllegalArgumentException()
      }
      require(body.size == 11)
      return ManualInput(
          id("recipientId"), id("groupId"), revision("groupRevision"), id("typeId"),
          revision("typeRevision"), date, code("block"), code("location"),
          text("startTime").also { require(time.matches(it)) },
          text("endTime").also { require(time.matches(it)) },
          text("notes").also { require(it.length <= 250) })
    }
  }
}

enum class ManualStatus { REGISTERED, DUPLICATE, REJECTED, APPLIED }

data class ManualReceipt(
    val requestId: UUID,
    val status: ManualStatus,
    val input: ManualInput,
    val driver: String,
    val distinguishingLabel: String?,
    val typeName: String,
    val groupName: String,
    val suggestion: Int?,
    val eventId: Int? = null,
    val reason: String? = null,
)
