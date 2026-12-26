package com.tunjicus.utsdpm.dtos

data class SessionDto(
  val accountId: Int,
  val username: String,
  val name: String,
  val role: String,
  val changeRequired: Boolean
)
