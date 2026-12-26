package com.tunjicus.utsdpm.dtos

import com.tunjicus.utsdpm.services.SubmissionStatus
import java.util.UUID

data class TransferRow(val id: Int, val revision: Long, val pending: Int)

data class TransferInput(
    val sourceId: Int,
    val sourceRevision: Long,
    val replacementId: Int?,
    val replacementRevision: Long?,
    val all: Boolean,
    val role: String?,
    val rows: List<TransferRow>,
) {
  fun accountIds() = rows.mapTo(mutableSetOf(sourceId)) { it.id }.apply {
    replacementId?.let(::add)
  }

  companion object {
    // Require all nullable fields explicitly and reject scalar coercion. An
    // omitted flag, fractional revision or truncated ID is a different review.
    fun parse(body: Map<String, Any?>): TransferInput {
      fun id(value: Any?) = requireNotNull(value as? Int).also { require(it > 0) }
      fun revision(value: Any?) = when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> throw IllegalArgumentException()
      }.also { require(it >= 0) }

      require(body.keys == setOf("sourceId", "sourceRevision", "replacementId",
          "replacementRevision", "all", "role", "rows"))
      val role = body["role"]
      require(role == null || role == "Driver" || role == "Analyst" || role == "Supervisor")
      val rows = requireNotNull(body["rows"] as? List<*>).map { item ->
        val row = requireNotNull(item as? Map<*, *>)
        require(row.size == 3)
        TransferRow(id(row["id"]), revision(row["revision"]),
            requireNotNull(row["pending"] as? Int).also { require(it >= 0) })
      }
      return TransferInput(id(body["sourceId"]), revision(body["sourceRevision"]),
          body["replacementId"]?.let(::id), body["replacementRevision"]?.let(::revision),
          requireNotNull(body["all"] as? Boolean), role as String?, rows)
    }
  }
}

data class TransferReceipt(
    val requestId: UUID,
    val status: SubmissionStatus,
    val input: TransferInput,
    val labels: Map<Int, String>,
) {
  val count get() = input.rows.size
  val pending get() = input.rows.sumOf { it.pending.toLong() }
}
