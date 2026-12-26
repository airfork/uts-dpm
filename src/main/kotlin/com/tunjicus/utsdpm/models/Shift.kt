package com.tunjicus.utsdpm.models

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls

data class Shift(
  @field:JsonProperty("PUBLISHED")
  val published: String,

  @field:JsonProperty("FIRST_NAME")
  val firstName: String,

  @field:JsonProperty("LAST_NAME")
  val lastName: String,

  @field:JsonProperty("START_DATE")
  val startDate: String,

  @field:JsonProperty("END_DATE")
  val endDate: String,

  @field:JsonProperty("START_TIME")
  val startTime: String,

  @field:JsonProperty("END_TIME")
  val endTime: String,

  @field:JsonProperty("DESCRIPTION")
  val description: String,

  @field:JsonProperty("COLOR_ID")
  val colorId: String,

  @field:JsonProperty("POSITION_NAME")
  val block: String,

  @field:JsonProperty("SHIFT_ID")
  @param:JsonSetter(nulls = Nulls.AS_EMPTY)
  val shiftId: String = "",

  @field:JsonProperty("W2W_EMPLOYEE_ID")
  @param:JsonSetter(nulls = Nulls.AS_EMPTY)
  val employeeId: String = "",
) {
  init {
    // Reject values PostgreSQL cannot store in a JSONB review or event.
    for (field in listOf(published, firstName, lastName, startDate, endDate, startTime, endTime,
        description, colorId, block, shiftId, employeeId)) {
      require(field.codePoints().noneMatch { it == 0 || it in 0xD800..0xDFFF })
    }
  }
}

internal val Shift.name: String get() = "${firstName.trim()} ${lastName.trim()}".trim()
