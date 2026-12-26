package com.tunjicus.utsdpm.models

data class PointsBalanceEmail(
    val balance: String,
    val snapshot: String,
    val contact: String,
    val url: String,
) {
  val subject = "Your UTS point balance"
  val action = "View recent DPMs"

  fun plainText() = buildString {
    appendLine("UTS DPM")
    appendLine(subject)
    appendLine()
    appendLine(balance)
    appendLine("As of $snapshot")
    appendLine()
    appendLine("$action $url")
    appendLine("Questions? Contact $contact.")
  }
}
