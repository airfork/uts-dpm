package com.tunjicus.utsdpm.dtos

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonSetter

class UserDetailDto {
  var email: String? = null
  var addressRevision: Long? = null
  var firstname: String? = null
  var lastname: String? = null
  var revision: Long? = null
  var role: String? = null

  @JsonSetter("revision")
  fun readRevision(value: Any?) {
    revision = when (value) {
      is Int -> value.toLong()
      is Long -> value
      null -> null
      else -> throw IllegalArgumentException()
    }
  }

  // Reserve these fields for their dedicated workflows, even when sent as null.
  @JsonAnySetter
  fun unknown(field: String, @Suppress("UNUSED_PARAMETER") value: Any?) {
    require(field != "manager" && field != "managerId" && field != "points" && field != "fullTime")
  }
}
