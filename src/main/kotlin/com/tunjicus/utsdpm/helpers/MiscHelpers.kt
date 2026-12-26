package com.tunjicus.utsdpm.helpers

object MiscHelpers {
  fun generateDpmStatusMessage(approved: Boolean, ignored: Boolean, disposition: String?): String {
    return when {
      disposition == "DENIED" -> "Denied"
      disposition == "REVERSED" -> "Reversed"
      disposition == "CLOSED" -> "Closed"
      disposition == "HIDDEN" || (ignored && approved) -> "Hidden"
      !ignored && approved && (disposition == null || disposition == "APPROVED") -> "Approved"
      !ignored && !approved && (disposition == null || disposition == "PENDING") -> "Pending"
      else -> "Closed · reason unavailable"
    }
  }
}
