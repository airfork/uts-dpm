package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.BaseIntegrationTest
import com.tunjicus.utsdpm.dtos.CreateUserDto
import com.tunjicus.utsdpm.dtos.UserDetailDto
import com.tunjicus.utsdpm.enums.RoleName
import com.tunjicus.utsdpm.entities.User
import com.tunjicus.utsdpm.security.UserPrincipal
import com.tunjicus.utsdpm.exceptions.*
import jakarta.transaction.Transactional
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito.`when`
import org.mockito.kotlin.any
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.web.server.ResponseStatusException

class UserServiceTest : BaseIntegrationTest() {
  @Autowired private lateinit var userService: UserService
  @MockitoBean private lateinit var emailService: EmailService
  @MockitoBean private lateinit var accessService: AccessService

  private fun signInAsAdmin(user: User = createUser(
      "Profile", "Admin", "profile-admin@test.com", createRole(RoleName.ADMIN), changed = true)) {
    val principal = UserPrincipal.fromUser(user)
    SecurityContextHolder.getContext().authentication =
        UsernamePasswordAuthenticationToken(principal, null, principal.authorities)
  }

  @AfterEach
  fun cleanUp() {
    SecurityContextHolder.clearContext()
    try {
      userDpmRepository.deleteAll()
      val users = userRepository.findAll()
      users.forEach { it.manager = null }
      userRepository.saveAll(users)
      userRepository.deleteAll()
      roleRepository.deleteAll()
    } catch (e: Exception) {
      // Ignore cleanup errors
    }
  }

  @Test
  @Transactional
  fun `getAllUserNames should return sorted list with formatted names`() {
    val role = createRole(RoleName.ANALYST)
    createUser("John", "Doe", "john@test.com", role)
    createUser("Alice", "Smith", "alice@test.com", role)

    val result = userService.getAllUserNames()

    assertThat(result).hasSize(2)
    val names = result.map { it.name }
    assertThat(names).contains("Alice Smith", "John Doe")
  }

  @Test
  @Transactional
  fun `findById should return GetUserDetailDto for existing user`() {
    signInAsAdmin()
    val managerRole = createRole(RoleName.MANAGER)
    val analystRole = createRole(RoleName.ANALYST)
    val manager = createUser("Manager", "User", "manager@test.com", managerRole)
    val analyst = createUser("Test", "Analyst", "analyst@test.com", analystRole, manager, fullTime = true, points = 5, changed = true)

    entityManager.flush()
    entityManager.clear()

    val result = userService.findById(analyst.id!!)

    assertThat(result.email).isEqualTo("analyst@test.com")
    assertThat(result.firstname).isEqualTo("Test")
    assertThat(result.lastname).isEqualTo("Analyst")
    assertThat(result.points).isEqualTo(5)
    assertThat(result.manager).isEqualTo("Manager User")
    assertThat(result.role).isEqualTo("Analyst")
    assertThat(result.fullTime).isTrue()
    assertThat(result.accessKind).isEqualTo("RESET")
  }

  @Test
  fun `findById should throw UserNotFoundException for missing user`() {
    signInAsAdmin()
    assertThrows<UserNotFoundException> {
      userService.findById(999)
    }
  }

  @Test
  @Transactional
  fun `updateUser should update individual fields`() {
    signInAsAdmin()
    val role = createRole(RoleName.ANALYST)
    val managerRole = createRole(RoleName.MANAGER)
    val manager = createUser("Manager", "User", "manager@test.com", managerRole)
    val user = createUser("Test", "User", "test@test.com", role, manager, points = 10)

    val dto = UserDetailDto().apply {
      addressRevision = user.addressRevision
      email = "newemail@test.com"
      firstname = "NewFirst"
      lastname = "NewLast"
    }

    userService.updateUser(dto, user.id!!)
    entityManager.flush()
    entityManager.clear()

    val updatedUser = userRepository.findById(user.id!!).get()
    assertThat(updatedUser.username).isEqualTo("newemail@test.com")
    assertThat(updatedUser.firstname).isEqualTo("NewFirst")
    assertThat(updatedUser.lastname).isEqualTo("NewLast")
    assertThat(updatedUser.points).isEqualTo(10)
  }

  @Test
  @Transactional
  fun `current reviewers must use transfers even without reports`() {
    signInAsAdmin()
    val manager = createUser("Manager", "User", "manager@test.com", createRole(RoleName.MANAGER))
    val dto = UserDetailDto().apply {
      role = "Driver"
      revision = manager.revision
    }
    val error = assertThrows<ResponseStatusException> { userService.updateUser(dto, manager.id!!) }
    assertThat(error.statusCode.value()).isEqualTo(409)
  }

  @Test
  @Transactional
  fun `cannot assign a new account to a non reviewer`() {
    signInAsAdmin()
    val analyst = createUser("Not", "Manager", "notmanager@test.com", createRole(RoleName.ANALYST))
    val dto = CreateUserDto().apply { managerId = analyst.id }
    val error = assertThrows<ResponseStatusException> { userService.createUser(dto) }
    assertThat(error.statusCode.value()).isEqualTo(400)
    verifyNoInteractions(accessService)
  }

  @Test
  @Transactional
  fun `getManagers should return manager names`() {
    val managerRole = createRole(RoleName.MANAGER)
    val adminRole = createRole(RoleName.ADMIN)
    createUser("Manager", "One", "manager1@test.com", managerRole)
    createUser("Admin", "User", "admin@test.com", adminRole)

    val result = userService.getManagers()

    assertThat(result).isNotEmpty()
  }

  @Test
  @Transactional
  fun `createUser should queue optional setup without sending a password`() {
    signInAsAdmin()
    val managerRole = createRole(RoleName.MANAGER)
    val manager = createUser("Manager", "User", "manager@test.com", managerRole)
    createRole(RoleName.ANALYST)

    val dto = CreateUserDto().apply {
      email = "newuser@test.com"
      firstname = "New"
      lastname = "User"
      managerId = manager.id
      role = "Analyst"
      fullTime = true
    }

    userService.createUser(dto)

    val createdUser = userRepository.findByUsername("newuser@test.com")
    assertThat(createdUser).isNotNull()
    assertThat(createdUser!!.firstname).isEqualTo("New")
    assertThat(createdUser.lastname).isEqualTo("User")
    assertThat(createdUser.points).isEqualTo(0)
    assertThat(createdUser.fullTime).isTrue()
    assertThat(createdUser.password).isNotNull()
    assertThat(createdUser.password).isNotEqualTo("newuser@test.com")
    assertThat(createdUser.changed).isFalse()
    assertThat(userService.findById(createdUser.id!!).accessKind).isEqualTo("SETUP")
    verify(accessService).enqueueSetup(createdUser.id!!)
    verifyNoInteractions(emailService)
  }

  @Test
  fun `setup queue failure rolls back account creation`() {
    signInAsAdmin()
    val manager = createUser("Manager", "User", "manager@test.com", createRole(RoleName.MANAGER))
    val dto = CreateUserDto().apply {
      email = "newuser@test.com"
      firstname = "New"
      lastname = "User"
      managerId = manager.id
      role = "Driver"
    }
    `when`(accessService.enqueueSetup(any())).thenThrow(IllegalStateException("queue unavailable"))
    assertThrows<IllegalStateException> { userService.createUser(dto) }
    assertThat(userRepository.findByUsername("newuser@test.com")).isNull()
    verifyNoInteractions(emailService)
  }

  @Test
  @Transactional
  fun `createUser with duplicate email should throw UserAlreadyExistsException`() {
    signInAsAdmin()
    val managerRole = createRole(RoleName.MANAGER)
    val manager = createUser("Manager", "User", "manager@test.com", managerRole)
    val analystRole = createRole(RoleName.ANALYST)
    val existing = createUser("Existing", "User", "  Existing@test.com  ", analystRole, manager)
    entityManager.createNativeQuery("UPDATE users SET enabled=false WHERE id=:id")
        .setParameter("id", existing.id).executeUpdate()

    val dto = CreateUserDto().apply {
      email = "existing@test.com"
      firstname = "New"
      lastname = "User"
      managerId = manager.id
      role = "Analyst"
      fullTime = true
    }

    assertThrows<UserAlreadyExistsException> {
      userService.createUser(dto)
    }
  }

  @Test
  fun `createUser with nonexistent manager should reject the request`() {
    signInAsAdmin()
    val dto = CreateUserDto().apply {
      email = "newuser@test.com"
      firstname = "New"
      lastname = "User"
      managerId = 99999
      role = "Analyst"
      fullTime = true
    }

    val error = assertThrows<ResponseStatusException> { userService.createUser(dto) }
    assertThat(error.statusCode.value()).isEqualTo(400)
  }

  @Test
  @Transactional
  fun `profile changes reject empty and whitespace only email addresses`() {
    signInAsAdmin()
    val user = createUser("Test", "Driver", "driver@test.com", createRole(RoleName.ANALYST))
    for (blank in listOf("", "  ", "\t\n", "\u00a0")) {
      val dto = UserDetailDto().apply {
        email = blank
        addressRevision = user.addressRevision
        firstname = "Changed"
      }
      val error = assertThrows<ResponseStatusException> { userService.updateUser(dto, user.id!!) }
      assertThat(error.statusCode.value()).isEqualTo(400)
    }
    val unchanged = userRepository.findById(user.id!!).orElseThrow()
    assertThat(unchanged.username).isEqualTo("driver@test.com")
    assertThat(unchanged.firstname).isEqualTo("Test")
  }

  @Test
  @Transactional
  fun `account creation rejects empty and whitespace only email addresses before setup`() {
    signInAsAdmin()
    val manager = createUser("Test", "Manager", "manager@test.com", createRole(RoleName.MANAGER))
    for (blank in listOf("", "  ", "\t\n", "\u00a0", null)) {
      val dto = CreateUserDto().apply {
        email = blank
        firstname = "New"
        lastname = "Driver"
        managerId = manager.id
        role = "Driver"
      }
      val error = assertThrows<ResponseStatusException> { userService.createUser(dto) }
      assertThat(error.statusCode.value()).isEqualTo(400)
    }
    verifyNoInteractions(accessService)
  }

  @Test
  @Transactional
  fun `profile edit cannot claim another account's email ignoring case and spaces`() {
    signInAsAdmin()
    val role = createRole(RoleName.ANALYST)
    val user = createUser("Test", "User", "user@test.com", role)
    createUser("Other", "User", "other@test.com", role)
    userService.updateUser(UserDetailDto().apply { addressRevision = user.addressRevision; email = " USER@test.com " }, user.id!!)
    assertThrows<UserAlreadyExistsException> {
      userService.updateUser(UserDetailDto().apply { addressRevision = user.addressRevision; email = " OTHER@test.com " }, user.id!!)
    }
  }
}
