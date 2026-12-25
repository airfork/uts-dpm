package com.tunjicus.utsdpm.controllers

import com.tunjicus.utsdpm.BaseIntegrationTest
import com.tunjicus.utsdpm.configs.JwtProperties
import com.tunjicus.utsdpm.entities.User
import com.tunjicus.utsdpm.enums.RoleName
import io.jsonwebtoken.Jwts
import io.jsonwebtoken.security.Keys
import jakarta.transaction.Transactional
import java.util.Date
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
    val user = createUser("Taylor", "Smith", "staff@example.org", createRole(role), changed = changed)
    user.password = encoder.encode("password123")
    return user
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

  @Test
  fun `login signs the numeric account and session follows the same account after rename`() {
    val user = account()
    val token = login()
    val key = Keys.hmacShaKeyFor(jwt.secret.encodeToByteArray())
    val claims = Jwts.parser().verifyWith(key).build().parseSignedClaims(token).payload
    assertThat(claims["accountId"]).isEqualTo(user.id)
    assertThat(claims.subject).isEqualTo(user.username)
    assertThat(claims["role"]).isEqualTo("ADMIN")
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
  fun `legacy and expired tokens cannot read the roster`() {
    val user = account()
    val key = Keys.hmacShaKeyFor(jwt.secret.encodeToByteArray())
    val legacy = Jwts.builder().subject(user.username).claim("role", "ADMIN")
      .expiration(Date(System.currentTimeMillis() + 60000)).signWith(key).compact()
    val expired = Jwts.builder().subject(user.username).claim("accountId", user.id)
      .claim("role", "ADMIN").expiration(Date(0)).signWith(key).compact()
    read("users/names", legacy).andExpect(status().isUnauthorized)
    read("users/names", expired).andExpect(status().isUnauthorized)
    mvc.perform(get("/api/auth/session")).andExpect(status().isUnauthorized)
  }

  @Test
  fun `malformed IDs or missing expiration cannot authenticate and stale bearer does not block login`() {
    val user = account()
    val key = Keys.hmacShaKeyFor(jwt.secret.encodeToByteArray())
    val deadline = Date(System.currentTimeMillis() + 60000)
    fun signed(id: Any, expires: Date?) = Jwts.builder().subject(user.username)
      .claim("accountId", id).claim("role", "ADMIN").expiration(expires).signWith(key).compact()

    read("auth/session", signed(user.id.toString(), deadline)).andExpect(status().isUnauthorized)
    read("auth/session", signed(user.id!! + 0.5, deadline)).andExpect(status().isUnauthorized)
    read("auth/session", signed(user.id!!, null)).andExpect(status().isUnauthorized)
    read("auth/session", "malformed").andExpect(status().isUnauthorized)
    mvc.perform(loginRequest().header("Authorization", "Bearer ${signed(user.id!!, Date(0))}"))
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
    ).resultList.map { it.toString() }).contains("enabled", "revision", "address_revision")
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
    mvc.perform(patch("/api/users/${user.id}").header("Authorization", "Bearer $token")
      .contentType(APPLICATION_JSON).content("""{"points":99}"""))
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
    read("users/names", token).andExpect(status().isOk)
    read("auth/session", token).andExpect(jsonPath("$.changeRequired").value(false))
  }
}
