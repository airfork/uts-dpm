package com.tunjicus.utsdpm.models

// Avoid a generated toString that would expose the link.
class AccessEmail(setup: Boolean, val url: String, val contact: String) {
  val subject = if (setup) "Welcome to UTS DPM" else "Reset your UTS DPM password"
  val action = if (setup) "Set up my account" else "Reset my password"
  val explanation = if (setup)
      "Setting up your account is optional. You’ll continue to receive DPM emails even if you skip setup."
    else
      "Your current password still works until you save a new one. If you don’t need to reset it, ignore this email."
  val expiry = if (setup) "This link expires in seven days." else "This link expires in one hour."

  fun plainText() = buildString {
    appendLine("UTS DPM")
    appendLine(subject)
    appendLine()
    appendLine(explanation)
    appendLine(expiry)
    appendLine()
    appendLine(action)
    appendLine(url)
    appendLine()
    appendLine("Questions? Contact $contact.")
  }
}
