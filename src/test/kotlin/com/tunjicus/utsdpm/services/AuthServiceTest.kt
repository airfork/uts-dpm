package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.BaseIntegrationTest
import com.tunjicus.utsdpm.auth.IAuthenticationFacade
import com.tunjicus.utsdpm.dtos.ChangePasswordDto
import com.tunjicus.utsdpm.dtos.LoginDto
import com.tunjicus.utsdpm.entities.User
import com.tunjicus.utsdpm.enums.RoleName
import com.tunjicus.utsdpm.exceptions.PasswordChangeException
import com.tunjicus.utsdpm.exceptions.UserAuthFailedException
import com.tunjicus.utsdpm.security.JwtProvider
import com.tunjicus.utsdpm.security.UserPrincipal
import jakarta.transaction.Transactional
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.security.authentication.AuthenticationManager
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.userdetails.UsernameNotFoundException
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.bean.override.mockito.MockitoBean

class AuthServiceTest : BaseIntegrationTest() {
  @Autowired private lateinit var authService: AuthService

  @Autowired private lateinit var txManager: PlatformTransactionManager
  @Autowired private lateinit var db: JdbcTemplate

  @MockitoBean private lateinit var authenticationManager: AuthenticationManager
  @MockitoBean private lateinit var jwtProvider: JwtProvider
  @MockitoBean private lateinit var authenticationFacade: IAuthenticationFacade
  @MockitoBean private lateinit var passwordEncoder: PasswordEncoder

  private fun authenticate(user: User) {
    val principal = UserPrincipal.fromUser(user)
    val auth = UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
    `when`(authenticationFacade.getAuthentication()).thenReturn(auth)
  }

  private fun withCommittedDriver(test: (Int, TransactionTemplate) -> Unit) {
    val tx = TransactionTemplate(txManager).apply {
      propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }
    val id = tx.execute {
      userRepository.save(User().apply {
        firstname = "Pat"
        lastname = "Driver"
        username = "race@example.org"
        password = "original"
        fullTime = false
        points = 0
      }).id!!
    }!!
    try {
      test(id, tx)
    } finally {
      userRepository.deleteById(id)
    }
  }

  @Test
  fun `an unrelated stale save cannot re-enable an account disabled on a second connection`() {
    withCommittedDriver { id, tx ->
      tx.executeWithoutResult {
        val user = userRepository.findById(id).get()
        assertThat(user.enabled).isTrue()
        tx.executeWithoutResult {
          assertThat(db.update("update users set enabled=false where id=?", id)).isOne()
        }
        user.points = 8
        userRepository.save(user)
      }
      val persisted = userRepository.findById(id).get()
      assertThat(persisted.points).isEqualTo(8)
      assertThat(persisted.enabled).isFalse()
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = [true, false])
  fun `password setup rejects disable or credential change after credential verification`(disable: Boolean) {
    withCommittedDriver { id, tx ->
      val request = ChangePasswordDto().apply {
        currentPassword = "original"
        newPassword = "newPassword"
        confirmPassword = newPassword
      }
      `when`(passwordEncoder.matches("original", "original")).thenReturn(true)
      `when`(passwordEncoder.encode("newPassword")).thenAnswer {
        // Hibernate create-drop has no revision trigger, so exercise each guard separately.
        tx.executeWithoutResult {
          val update = if (disable) "enabled=false" else "credential_revision=credential_revision+1"
          assertThat(db.update("update users set $update where id=?", id)).isOne()
        }
        "newHash"
      }
      assertThrows<UsernameNotFoundException> {
        tx.executeWithoutResult {
          authenticate(userRepository.findById(id).get())
          authService.changePassword(request)
        }
      }
      val persisted = userRepository.findById(id).get()
      assertThat(persisted.enabled).isEqualTo(!disable)
      assertThat(persisted.password).isEqualTo("original")
      assertThat(persisted.changed).isFalse()
    }
  }

  @Test
  fun `password setup survives a balance edit after credential verification`() {
    withCommittedDriver { id, tx ->
      `when`(passwordEncoder.matches("original", "original")).thenReturn(true)
      `when`(passwordEncoder.encode("newPassword")).thenAnswer {
        tx.executeWithoutResult {
          assertThat(db.update("update users set points=points+2, revision=revision+1 where id=?", id)).isOne()
        }
        "newHash"
      }
      tx.executeWithoutResult {
        authenticate(userRepository.findById(id).get())
        authService.changePassword(ChangePasswordDto().apply {
          currentPassword = "original"
          newPassword = "newPassword"
          confirmPassword = newPassword
        })
      }
      val persisted = userRepository.findById(id).get()
      assertThat(persisted.password).isEqualTo("newHash")
      assertThat(persisted.changed).isTrue()
      assertThat(persisted.points).isEqualTo(2)
    }
  }

  @Test
  @Transactional
  fun `current account cannot be resolved from a username alone`() {
    val user = createUser("Test", "User", "test@example.org", createRole(RoleName.ADMIN))
    val auth = UsernamePasswordAuthenticationToken(user.username!!, null, emptyList())
    `when`(authenticationFacade.getAuthentication()).thenReturn(auth)
    assertThrows<UsernameNotFoundException> { authService.getCurrentUser() }
  }

  @Test
  @Transactional
  fun `current account rechecks credential revision after authentication`() {
    val user = createUser("Test", "User", "test@example.org", createRole(RoleName.ADMIN))
    authenticate(user)
    entityManager.flush()
    entityManager.clear()
    db.update("UPDATE users SET credential_revision = credential_revision + 1 WHERE id = ?", user.id)
    assertThrows<UsernameNotFoundException> { authService.getCurrentUser() }
  }

  @Test
  @Transactional
  fun `current account rechecks authority after authentication`() {
    val user = createUser("Test", "User", "test@example.org", createRole(RoleName.ADMIN))
    authenticate(user)
    user.role = null
    entityManager.flush()
    entityManager.clear()
    assertThrows<UsernameNotFoundException> { authService.getCurrentUser() }
  }

  @Test
  @Transactional
  fun `should return JWT token on successful authentication`() {
    val loginDto = LoginDto("testuser", "password123")
    val mockAuth =
        UsernamePasswordAuthenticationToken(
            "testuser", "password123", listOf(SimpleGrantedAuthority("ROLE_ADMIN")))

    `when`(authenticationManager.authenticate(any())).thenReturn(mockAuth)
    `when`(jwtProvider.generateToken(mockAuth)).thenReturn("mock-jwt-token")

    val result = authService.authenticateUser(loginDto)

    assertThat(result.token).isEqualTo("mock-jwt-token")
    verify(authenticationManager).authenticate(any())
    verify(jwtProvider).generateToken(mockAuth)
  }

  @Test
  fun `should throw UserAuthFailedException on failed authentication`() {
    val loginDto = LoginDto("testuser", "wrongpassword")

    `when`(authenticationManager.authenticate(any()))
        .thenThrow(UserAuthFailedException())

    assertThrows<UserAuthFailedException> { authService.authenticateUser(loginDto) }
  }

  @Test
  @Transactional
  fun `should return user on getCurrentUser with valid authentication`() {
    val role = createRole(RoleName.ADMIN)
    val user = createUser("Test", "User", "testuser@test.com", role)
    authenticate(user)

    val result = authService.getCurrentUser()

    assertThat(result.username).isEqualTo("testuser@test.com")
    assertThat(result.firstname).isEqualTo("Test")
    assertThat(result.lastname).isEqualTo("User")
  }

  @Test
  fun `should throw UsernameNotFoundException when no authentication found`() {
    `when`(authenticationFacade.getAuthentication()).thenReturn(null)

    assertThrows<UsernameNotFoundException> { authService.getCurrentUser() }
  }

  @Test
  @Transactional
  fun `should return ChangeRequiredDto with required=true when user changed=false`() {
    val role = createRole(RoleName.ADMIN)
    val user = createUser("Test", "User", "testuser@test.com", role, changed = false)
    authenticate(user)

    val result = authService.changeRequired()

    assertThat(result.required).isTrue()
  }

  @Test
  @Transactional
  fun `should return ChangeRequiredDto with required=false when user changed=true`() {
    val role = createRole(RoleName.ADMIN)
    val user = createUser("Test", "User", "testuser2@test.com", role, changed = true)
    authenticate(user)

    val result = authService.changeRequired()

    assertThat(result.required).isFalse()
  }

  @Test
  @Transactional
  fun `legacy setup uses the same character and byte limits as emailed links`() {
    val user = createUser("Test", "User", "length@test.com", createRole(RoleName.ADMIN), changed = false)
    authenticate(user)
    `when`(passwordEncoder.matches("currentPass", "password")).thenReturn(true)
    for (value in listOf(" ".repeat(8), "😀".repeat(7), "é".repeat(37))) {
      assertThrows<PasswordChangeException> {
        authService.changePassword(ChangePasswordDto().apply {
          currentPassword = "currentPass"
          newPassword = value
          confirmPassword = value
        })
      }
    }
  }

  @Test
  @Transactional
  fun `should update password and set changed=true on successful password change`() {
    val role = createRole(RoleName.ADMIN)
    val user = createUser("Test", "User", "testuser3@test.com", role, changed = false)
    authenticate(user)
    `when`(passwordEncoder.matches("currentPass", "password")).thenReturn(true)
    `when`(passwordEncoder.encode("newPass123")).thenReturn("encodedNewPass")

    val changePasswordDto =
        ChangePasswordDto().apply {
          currentPassword = "currentPass"
          newPassword = "newPass123"
          confirmPassword = "newPass123"
        }

    authService.changePassword(changePasswordDto)

    entityManager.flush()
    entityManager.clear()

    val updatedUser = userRepository.findById(user.id!!).get()
    assertThat(updatedUser.changed).isTrue()
    verify(passwordEncoder).encode("newPass123")
  }

  @Test
  @Transactional
  fun `should throw PasswordChangeException when current password is wrong`() {
    val role = createRole(RoleName.ADMIN)
    val user = createUser("Test", "User", "testuser4@test.com", role, changed = false)
    authenticate(user)
    `when`(passwordEncoder.matches("wrongPass", "password")).thenReturn(false)

    val changePasswordDto =
        ChangePasswordDto().apply {
          currentPassword = "wrongPass"
          newPassword = "newPass123"
          confirmPassword = "newPass123"
        }

    assertThrows<PasswordChangeException> { authService.changePassword(changePasswordDto) }
  }

  @Test
  @Transactional
  fun `should throw PasswordChangeException when new and confirm passwords do not match`() {
    val role = createRole(RoleName.ADMIN)
    val user = createUser("Test", "User", "testuser5@test.com", role, changed = false)
    authenticate(user)
    `when`(passwordEncoder.matches("currentPass", "password")).thenReturn(true)

    val changePasswordDto =
        ChangePasswordDto().apply {
          currentPassword = "currentPass"
          newPassword = "newPass123"
          confirmPassword = "differentPass"
        }

    assertThrows<PasswordChangeException> { authService.changePassword(changePasswordDto) }
  }

  @Test
  @Transactional
  fun `should throw PasswordChangeException when new password matches current password`() {
    val role = createRole(RoleName.ADMIN)
    val user = createUser("Test", "User", "testuser6@test.com", role, changed = false)
    authenticate(user)
    `when`(passwordEncoder.matches("currentPass", "password")).thenReturn(true)

    val changePasswordDto =
        ChangePasswordDto().apply {
          currentPassword = "currentPass"
          newPassword = "currentPass"
          confirmPassword = "currentPass"
        }

    assertThrows<PasswordChangeException> { authService.changePassword(changePasswordDto) }
  }

  @Test
  @Transactional
  fun `should throw PasswordChangeException when user changed=true`() {
    val role = createRole(RoleName.ADMIN)
    val user = createUser("Test", "User", "testuser7@test.com", role, changed = true)
    authenticate(user)

    val changePasswordDto =
        ChangePasswordDto().apply {
          currentPassword = "currentPass"
          newPassword = "newPass123"
          confirmPassword = "newPass123"
        }

    assertThrows<PasswordChangeException> { authService.changePassword(changePasswordDto) }
  }
}
