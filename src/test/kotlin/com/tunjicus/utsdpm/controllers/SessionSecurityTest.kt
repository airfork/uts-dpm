package com.tunjicus.utsdpm.controllers

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.crypto.MACVerifier
import com.nimbusds.jwt.SignedJWT
import com.tunjicus.utsdpm.BaseIntegrationTest
import com.tunjicus.utsdpm.configs.JwtProperties
import com.tunjicus.utsdpm.entities.User
import com.tunjicus.utsdpm.enums.RoleName
import jakarta.transaction.Transactional
import java.time.Instant
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType.APPLICATION_JSON
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.*

@AutoConfigureMockMvc
@Transactional
class SessionSecurityTest : BaseIntegrationTest() {
  @Autowired private lateinit var mvc: MockMvc
  @Autowired private lateinit var encoder: PasswordEncoder
  @Autowired private lateinit var jwt: JwtProperties

  private fun account(role: RoleName = RoleName.ADMIN, changed: Boolean = true): User {
    return userRepository.save(User().apply {
      firstname = "Taylor"
      lastname = "Smith"
      username = "staff@example.org"
      password = encoder.encode("password123")
      this.role = createRole(role)
      fullTime = true
      points = 0
      this.changed = changed
    })
  }

  private fun loginRequest(password: String = "password123") =
    post("/api/auth/login").contentType(APPLICATION_JSON)
      .content("""{"username":"staff@example.org","password":"$password"}""")

  private fun login(): String {
    val result = mvc.perform(loginRequest()).andExpect(status().isOk).andReturn()
    return objectMapper.readTree(result.response.contentAsString)["token"].asText()
  }

  private fun read(path: String, token: String) =
    mvc.perform(get("/api/$path").header("Authorization", "Bearer $token"))

  private fun registerReset(token: String) =
    mvc.perform(post("/api/admin-jobs/${java.util.UUID.randomUUID()}/register")
      .header("Authorization", "Bearer $token").contentType(APPLICATION_JSON)
      .content("""{"kind":"RESET"}"""))

  @Test
  fun `login signs the numeric account and session follows the same account after rename`() {
    val user = account()
    val token = login()
    val signed = SignedJWT.parse(token)
    assertThat(signed.verify(MACVerifier(jwt.secret.encodeToByteArray()))).isTrue()
    val claims = signed.jwtClaimsSet
    assertThat(claims.getIntegerClaim("accountId")).isEqualTo(user.id)
    assertThat(claims.getLongClaim("credentialRevision")).isZero()
    assertThat(claims.subject).isEqualTo(user.username)
    assertThat(claims.getStringClaim("role")).isEqualTo("ADMIN")
    user.username = "new@example.org"
    user.firstname = "Alex"
    entityManager.flush()
    entityManager.clear()
    read("auth/session", token).andExpect(status().isOk)
      .andExpect(jsonPath("$.accountId").value(user.id))
      .andExpect(jsonPath("$.username").value("new@example.org"))
      .andExpect(jsonPath("$.name").value("Alex Smith"))
      .andExpect(jsonPath("$.role").value("ADMIN"))
      .andExpect(jsonPath("$.changeRequired").value(false))
      .andExpect(jsonPath("$.password").doesNotExist())
  }

  @Test
  fun `deleting the account permanently revokes its token even if the same email is reused`() {
    val user = account()
    val token = login()
    userRepository.delete(user)
    entityManager.flush()
    read("users/names", token).andExpect(status().isUnauthorized)
    createUser("Different", "Identity", user.username!!, user.role!!, changed = true)
    read("users/names", token).andExpect(status().isUnauthorized)
    read("auth/session", token).andExpect(status().isUnauthorized)
  }

  @Test
  fun `only signed sessions with complete strictly typed claims authenticate`() {
    val user = account()
    val now = Instant.now().epochSecond
    val claims = mapOf("sub" to user.username, "accountId" to user.id, "credentialRevision" to 0,
      "role" to "ADMIN", "iat" to now, "exp" to now + 60)
    fun signed(payload: Map<String, Any?>, key: String = jwt.secret): String {
      val header = JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build()
      return JWSObject(header, Payload(objectMapper.writeValueAsString(payload)))
        .apply { sign(MACSigner(key.encodeToByteArray())) }.serialize()
    }

    read("users/names", signed(claims)).andExpect(status().isOk)
    for (name in claims.keys) {
      read("users/names", signed(claims - name)).andExpect(status().isUnauthorized)
    }
    val invalid = listOf(
      "accountId" to user.id.toString(), "accountId" to user.id!! + 0.5,
      "accountId" to 0, "accountId" to Int.MAX_VALUE.toLong() + 1,
      "credentialRevision" to "0", "credentialRevision" to 0.0, "credentialRevision" to -1,
      "credentialRevision" to 1, "credentialRevision" to Long.MAX_VALUE.toBigInteger().inc(),
      "exp" to now, "exp" to (now + 60).toString(), "exp" to now + 60.5,
      "iat" to now.toString(), "iat" to now + 30, "nbf" to now + 30, "nbf" to now.toString(),
      "role" to false, "sub" to 42, "sub" to " "
    )
    for (claim in invalid) {
      read("auth/session", signed(claims + claim)).andExpect(status().isUnauthorized)
    }
    read("auth/session", signed(claims, "x".repeat(32))).andExpect(status().isUnauthorized)
    read("auth/session", signed(claims).substringBeforeLast('.') + ".").andExpect(status().isUnauthorized)
    read("auth/session", "a.b.c.d.e").andExpect(status().isUnauthorized)
    read("auth/session", "malformed").andExpect(status().isUnauthorized)
    mvc.perform(get("/api/auth/session")).andExpect(status().isUnauthorized)
    val expired = signed(claims + ("exp" to 0))
    mvc.perform(loginRequest().header("Authorization", "Bearer $expired"))
      .andExpect(status().isOk).andExpect(jsonPath("$.token").isString)
  }

  @Test
  fun `disabled accounts cannot login or keep using old tokens`() {
    val user = account()
    val token = login()
    entityManager.flush()
    entityManager.clear()
    assertThat(entityManager.createNativeQuery(
      "select column_name from information_schema.columns where table_name = 'users'"
    ).resultList.map { it.toString() }).contains("enabled", "revision", "address_revision", "credential_revision")
    entityManager.createNativeQuery("update users set enabled = false where id = :id")
      .setParameter("id", user.id).executeUpdate()
    read("users/names", token).andExpect(status().isUnauthorized)
    read("auth/session", token).andExpect(status().isUnauthorized)
    mvc.perform(loginRequest()).andExpect(status().isUnauthorized)
  }

  @Test
  fun `live role loss revokes direct admin access and lookup even with a signed admin claim`() {
    val user = account()
    val token = login()
    read("users/managers", token).andExpect(status().isOk)
    user.role = null
    entityManager.flush()
    entityManager.clear()
    read("users/managers", token).andExpect(status().isForbidden)
    read("admin-jobs", token).andExpect(status().isForbidden)
    registerReset(token).andExpect(status().isForbidden)
    mvc.perform(patch("/api/users/${user.id}").header("Authorization", "Bearer $token")
      .contentType(APPLICATION_JSON).content("""{"firstname":"Changed"}"""))
      .andExpect(status().isForbidden)
    assertThat(userRepository.findById(user.id!!).get().firstname).isEqualTo("Taylor")
    mvc.perform(post("/api/balances/${java.util.UUID.randomUUID()}/register")
      .header("Authorization", "Bearer $token").contentType(APPLICATION_JSON)
      .content("""{"kind":"ADJUST","recipientId":${user.id},"accountRevision":0,"delta":99,"reason":"Correction"}"""))
      .andExpect(status().isForbidden)
    assertThat(userRepository.findById(user.id!!).get().points).isZero()
    read("users/names", token).andExpect(status().isForbidden)
    read("auth/session", token).andExpect(status().isOk)
      .andExpect(jsonPath("$.role").value("DRIVER"))
  }

  @ParameterizedTest
  @EnumSource(RoleName::class)
  fun `entry roles see distinguishing labels only for name collisions and never email`(role: RoleName) {
    val staff = account(role)
    val a = createUser("Alex", "Doe", "a@example.org", staff.role!!)
    val b = createUser("Alex", "Doe", "b@example.org", staff.role!!)
    val result = read("users/names", login()).andExpect(status().isOk).andReturn()
    val names = objectMapper.readTree(result.response.contentAsString).associateBy { it["id"].asInt() }
    assertThat(names.keys).containsExactlyInAnyOrder(staff.id!!, a.id!!, b.id!!)
    assertThat(names[staff.id]!!.fieldNames().asSequence().toList()).containsExactlyInAnyOrder("id", "name")
    for (user in listOf(a, b)) {
      val match = names[user.id]!!
      assertThat(match.fieldNames().asSequence().toList()).containsExactlyInAnyOrder("id", "name", "distinguishingLabel")
      assertThat(match["name"].asText()).isEqualTo("Alex Doe")
      assertThat(match["distinguishingLabel"].asText()).isEqualTo("Account #${user.id}")
    }
    assertThat(result.response.contentAsString).doesNotContain("@")
  }

  @Test
  fun `forced change only permits exact setup routes and distinguishes a bad current password from expiry`() {
    account(changed = false)
    val token = login()
    read("users/names", token).andExpect(status().isSeeOther)
    read("admin-jobs", token).andExpect(status().isSeeOther)
    registerReset(token).andExpect(status().isSeeOther)
    read("users/changePassword", token).andExpect(status().isSeeOther)
    read("users/changeCheck", token).andExpect(status().isSeeOther)
    read("auth/changePassword", token).andExpect(status().isSeeOther)
    read("auth/changeCheck", token).andExpect(status().isOk)
      .andExpect(jsonPath("$.required").value(true))
    read("auth/session", token).andExpect(status().isOk)
      .andExpect(jsonPath("$.changeRequired").value(true))
    mvc.perform(loginRequest("incorrect").header("Authorization", "Bearer $token"))
      .andExpect(status().isUnauthorized)
    fun change(current: String) = patch("/api/auth/changePassword").contentType(APPLICATION_JSON)
      .content("""{"currentPassword":"$current","newPassword":"changed123","confirmPassword":"changed123"}""")
    mvc.perform(change("incorrect")).andExpect(status().isUnauthorized)
    mvc.perform(change("incorrect").header("Authorization", "Bearer $token"))
      .andExpect(status().`is`(422))
      .andExpect(jsonPath("$.message").value("Current password is incorrect"))
    mvc.perform(change("password123").header("Authorization", "Bearer $token"))
      .andExpect(status().isOk)
    mvc.perform(loginRequest()).andExpect(status().isUnauthorized)
    val fresh = mvc.perform(loginRequest("changed123")).andExpect(status().isOk).andReturn()
    val signedIn = objectMapper.readTree(fresh.response.contentAsString)["token"].asText()
    read("users/names", signedIn).andExpect(status().isOk)
    read("auth/session", signedIn).andExpect(jsonPath("$.changeRequired").value(false))
  }

  @Test
  fun `profile writes cannot restore stale credentials`() {
    val user = account()
    val hash = user.password
    user.password = encoder.encode("badPassword")
    user.changed = false
    user.firstname = "Alex"
    entityManager.flush()
    entityManager.clear()
    val stored = userRepository.findById(user.id!!).get()
    assertThat(stored.firstname).isEqualTo("Alex")
    assertThat(stored.password).isEqualTo(hash)
    assertThat(stored.changed).isTrue()
  }

  @Test
  fun `only the three public access posts bypass the forced-change gate`() {
    account(changed = false)
    val token = login()
    for (path in listOf("request", "check", "save")) {
      val route = "/api/auth/access/$path"
      mvc.perform(post(route).header("Authorization", "Bearer $token").contentType(APPLICATION_JSON))
        .andExpect(status().isBadRequest)
      mvc.perform(get(route)).andExpect(status().isUnauthorized)
      mvc.perform(post("$route/extra")).andExpect(status().isUnauthorized)
      mvc.perform(post("$route/extra").header("Authorization", "Bearer $token"))
        .andExpect(status().isSeeOther)
    }
  }
}
