package com.tunjicus.utsdpm.models

data class DpmReceivedEmail(
    val subject: String,
    val explanation: String,
    val typeName: String,
    val change: String,
    val shiftDate: String,
    val block: String,
    val contact: String,
    val action: String,
    val url: String,
) {
  fun plainText() = buildString {
    appendLine("UTS DPM")
    appendLine(subject)
    if (explanation.isNotEmpty()) appendLine(explanation)
    appendLine()
    appendLine(typeName)
    appendLine("Balance change $change")
    appendLine("Shift date $shiftDate")
    if (block.isNotBlank()) appendLine("Block $block")
    appendLine()
    appendLine("$action $url")
    appendLine("Questions? Contact $contact.")
  }
}
