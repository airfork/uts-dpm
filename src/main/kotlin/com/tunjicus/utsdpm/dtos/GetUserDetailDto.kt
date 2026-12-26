package com.tunjicus.utsdpm.dtos

import com.tunjicus.utsdpm.entities.User

data class GetUserDetailDto(
  val email: String,
  val addressRevision: Long,
  val firstname: String,
  val lastname: String,
  val points: Int,
  val manager: String,
  val role: String,
  val fullTime: Boolean,
  val accessKind: String,
  val managerId: Int,
  val revision: Long,
  val reportCount: Long
) {
  companion object {
    fun from(user: User, reportCount: Long) =
      GetUserDetailDto(
        email = user.username ?: "",
        addressRevision = user.addressRevision,
        firstname = user.firstname ?: "",
        lastname = user.lastname ?: "",
        points = user.points ?: 0,
        manager = ((user.manager?.firstname ?: "") + " " + (user.manager?.lastname ?: "")).trim(),
        role = user.role?.roleName?.label ?: "Driver",
        fullTime = user.fullTime ?: false,
        accessKind = if (user.changed == true) "RESET" else "SETUP",
        managerId = requireNotNull(user.manager?.id),
        revision = user.revision,
        reportCount = reportCount
      )
  }
}
