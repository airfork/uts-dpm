package com.tunjicus.utsdpm.dtos

// Do not generate toString implementations that include credentials.
class AccessRequest(val email: String)
class AccessResend(val email: String, val kind: String)
class AccessCheck(val token: String)
class AccessSave(val token: String, val password: String)

data class AccessPurpose(val kind: String)
