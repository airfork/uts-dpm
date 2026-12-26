package com.tunjicus.utsdpm.dtos

import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonSetter

class UserDetailDto {
  var email: String? = null
  var addressRevision: Long? = null
  var firstname: String? = null
  var lastname: String? = null
  var points: Int? = null
  var revision: Long? = null
  var role: String? = null
  var fullTime: Boolean? = null

  @JsonSetter("revision")
  fun readRevision(value: Any?) {
    revision = when (value) {
      is Int -> value.toLong()
      is Long -> value
      null -> null
      else -> throw IllegalArgumentException()
    }
  }

  // Explicitly reject legacy assignment attempts, even alongside valid edits.
  @JsonAnySetter
  fun unknown(field: String, @Suppress("UNUSED_PARAMETER") value: Any?) {
    require(field != "manager" && field != "managerId")
  }
}
