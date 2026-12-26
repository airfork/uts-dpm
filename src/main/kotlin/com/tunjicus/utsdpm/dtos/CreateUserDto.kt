package com.tunjicus.utsdpm.dtos

import com.fasterxml.jackson.annotation.JsonSetter
import jakarta.validation.constraints.Email
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Positive
import jakarta.validation.constraints.NotBlank

class CreateUserDto {
  @NotBlank(message = "email cannot be empty")
  @Email(message = "email must be a valid email address")
  var email: String? = null

  @NotBlank(message = "first name cannot be empty") var firstname: String? = null

  @NotBlank(message = "last name cannot be empty") var lastname: String? = null

  @NotNull(message = "managerId is required")
  @Positive
  var managerId: Int? = null

  // Jackson's ordinary integer binding can silently truncate a fractional ID.
  @JsonSetter("managerId")
  fun readManagerId(value: Any?) {
    managerId = requireNotNull(value as? Int)
  }

  @NotBlank(message = "role cannot be empty") var role: String? = null

  var fullTime: Boolean = false
}
