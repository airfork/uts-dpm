package com.tunjicus.utsdpm.dtos

import com.tunjicus.utsdpm.services.Decision
import com.tunjicus.utsdpm.services.DecisionSnapshot
import com.tunjicus.utsdpm.services.SubmissionAction
import com.tunjicus.utsdpm.services.SubmissionReceipt
import com.tunjicus.utsdpm.services.SubmissionStatus
import java.util.UUID

// Accept only the wire types. In particular Jackson's ordinary integer
// conversion can silently truncate a proposed amount or a reviewed revision.
fun parseDecision(body: Map<String, Any?>): SubmissionAction {
  fun revision(key: String) = when (val value = body[key]) {
    is Int -> value.toLong()
    is Long -> value
    else -> throw IllegalArgumentException()
  }.also { require(it >= 0) }

  val decision = when (body["decision"]) {
    "APPROVE" -> Decision.APPROVE
    "DENY" -> Decision.DENY
    else -> throw IllegalArgumentException()
  }
  val proposal = if (body.containsKey("proposedPoints")) requireNotNull(body["proposedPoints"] as? Int) else null
  require(body.size == if (proposal == null) 6 else 7)
  return SubmissionAction(
      requireNotNull(body["eventId"] as? Int), requireNotNull(body["recipientId"] as? Int),
      revision("eventRevision"), revision("accountRevision"), decision,
      requireNotNull(body["agedOut"] as? Boolean), proposal)
}

data class DecisionReceipt(
    val requestId: UUID,
    val status: SubmissionStatus,
    val action: SubmissionAction,
    val balanceAfter: Int?,
    val reason: String?,
    val resolvedAt: String?,
    val outcome: String?,
    val finalPoints: Int?,
    val snapshot: DecisionSnapshot?,
) {
  companion object {
    fun from(receipt: SubmissionReceipt): DecisionReceipt {
      if (receipt.action.decision == Decision.REVERSE) throw NoSuchElementException()
      return DecisionReceipt(receipt.requestId, receipt.status, receipt.action, receipt.balanceAfter,
          receipt.reason, receipt.resolvedAt?.toString(), receipt.outcome, receipt.finalPoints, receipt.snapshot)
    }
  }
}
