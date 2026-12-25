package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.BaseIntegrationTest
import com.tunjicus.utsdpm.dtos.CreateUserDto
import com.tunjicus.utsdpm.dtos.UserDetailDto
import com.tunjicus.utsdpm.enums.RoleName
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
import java.time.LocalTime

class UserServiceTest : BaseIntegrationTest() {
  @Autowired private lateinit var userService: UserService
  @MockitoBean private lateinit var emailService: EmailService
  @MockitoBean private lateinit var accessService: AccessService
  @MockitoBean private lateinit var authService: AuthService

  @AfterEach
  fun cleanUp() {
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
    assertThrows<UserNotFoundException> {
      userService.findById(999)
    }
  }

  @Test
  @Transactional
  fun `updateUser should update individual fields`() {
    val role = createRole(RoleName.ANALYST)
    val managerRole = createRole(RoleName.MANAGER)
    val manager = createUser("Manager", "User", "manager@test.com", managerRole)
    val user = createUser("Test", "User", "test@test.com", role, manager, points = 10)

    val dto = UserDetailDto().apply {
      addressRevision = user.addressRevision
      email = "newemail@test.com"
      firstname = "NewFirst"
      lastname = "NewLast"
      points = 20
    }

    userService.updateUser(dto, user.id!!)
    entityManager.flush()
    entityManager.clear()

    val updatedUser = userRepository.findById(user.id!!).get()
    assertThat(updatedUser.username).isEqualTo("newemail@test.com")
    assertThat(updatedUser.firstname).isEqualTo("NewFirst")
    assertThat(updatedUser.lastname).isEqualTo("NewLast")
    assertThat(updatedUser.points).isEqualTo(20)
  }

  @Test
  @Transactional
  fun `updateUser fullTime transition should reset points and ignore DPMs`() {
    val role = createRole(RoleName.ANALYST)
    val managerRole = createRole(RoleName.MANAGER)
    val manager = createUser("Manager", "User", "manager@test.com", managerRole)
    val user = createUser("Test", "User", "test@test.com", role, manager, fullTime = false, points = 15)
    val adminUser = createUser("Admin", "User", "admin@test.com", managerRole)

    val dpmGroup = createGroup("Test Group")
    val dpm = createDpm("Test DPM", 10, dpmGroup)
    userDpmRepository.save(com.tunjicus.utsdpm.entities.UserDpm().apply {
      this.user = user
      this.dpmType = dpm
      this.createdUser = adminUser
      this.approved = false
      this.points = 10
      this.startTime = LocalTime.of(10, 0)
      this.endTime = LocalTime.of(11, 0)
    })

    val dto = UserDetailDto().apply {
      fullTime = true
    }

    userService.updateUser(dto, user.id!!)
    entityManager.flush()
    entityManager.clear()

    val updatedUser = userRepository.findById(user.id!!).get()
    assertThat(updatedUser.fullTime).isTrue()
    assertThat(updatedUser.points).isEqualTo(0)

    val userDpms = userDpmRepository.findAll().filter { it.user?.id == user.id }
    assertThat(userDpms).hasSize(1)
    assertThat(userDpms.first().ignored).isTrue()
  }

  @Test
  @Transactional
  fun `updateUser with invalid manager should throw ManagerNotFoundException`() {
    val role = createRole(RoleName.ANALYST)
    val managerRole = createRole(RoleName.MANAGER)
    val manager = createUser("Manager", "User", "manager@test.com", managerRole)
    val user = createUser("Test", "User", "test@test.com", role, manager)

    val dto = UserDetailDto().apply {
      this.manager = "Nonexistent Manager"
    }

    assertThrows<ManagerNotFoundException> {
      userService.updateUser(dto, user.id!!)
    }
  }

  @Test
  @Transactional
  fun `updateUser with non-manager role should throw ManagerNotFoundException`() {
    val role = createRole(RoleName.ANALYST)
    val managerRole = createRole(RoleName.MANAGER)
    val analystRole2 = createRole(RoleName.ANALYST)
    val manager = createUser("Manager", "User", "manager@test.com", managerRole)
    val nonManager = createUser("Not", "Manager", "notmanager@test.com", analystRole2)
    val user = createUser("Test", "User", "test@test.com", role, manager)

    val dto = UserDetailDto().apply {
      this.manager = "Not Manager"
    }

    assertThrows<ManagerNotFoundException> {
      userService.updateUser(dto, user.id!!)
    }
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
    val managerRole = createRole(RoleName.MANAGER)
    createUser("Manager", "User", "manager@test.com", managerRole)

    val dto = CreateUserDto().apply {
      email = "newuser@test.com"
      firstname = "New"
      lastname = "User"
      this.manager = "Manager User"
      role = "Analyst"
      fullTime = true
    }

    userService.createUser(dto)

    val createdUser = userRepository.findByUsername("newuser@test.com")
    assertThat(createdUser).isNotNull()
    assertThat(createdUser!!.firstname).isEqualTo("New")
    assertThat(createdUser.lastname).isEqualTo("User")
    assertThat(createdUser.points).isEqualTo(0)
    assertThat(createdUser.password).isNotNull()
    assertThat(createdUser.password).isNotEqualTo("newuser@test.com")
    assertThat(createdUser.changed).isFalse()
    assertThat(userService.findById(createdUser.id!!).accessKind).isEqualTo("SETUP")
    verify(accessService).enqueueSetup(createdUser.id!!)
    verifyNoInteractions(emailService)
  }

  @Test
  fun `setup queue failure rolls back account creation`() {
    createUser("Manager", "User", "manager@test.com", createRole(RoleName.MANAGER))
    val dto = CreateUserDto().apply {
      email = "newuser@test.com"
      firstname = "New"
      lastname = "User"
      manager = "Manager User"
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
      this.manager = "Manager User"
      role = "Analyst"
      fullTime = true
    }

    assertThrows<UserAlreadyExistsException> {
      userService.createUser(dto)
    }
  }

  @Test
  fun `createUser with invalid manager should throw NameNotFoundException`() {
    val dto = CreateUserDto().apply {
      email = "newuser@test.com"
      firstname = "New"
      lastname = "User"
      manager = "Nonexistent Manager"
      role = "Analyst"
      fullTime = true
    }

    assertThrows<NameNotFoundException> {
      userService.createUser(dto)
    }
  }

  @Test
  @Transactional
  fun `deleteUser self-delete should throw SelfDeleteException`() {
    val role = createRole(RoleName.ADMIN)
    val user = createUser("Test", "User", "test@test.com", role)

    `when`(authService.getCurrentUser()).thenReturn(user)

    assertThrows<SelfDeleteException> {
      userService.deleteUser(user.id!!)
    }
  }

  @Test
  @Transactional
  fun `resetPointBalances should reset part-timer points`() {
    val role = createRole(RoleName.ANALYST)
    val managerRole = createRole(RoleName.MANAGER)
    val manager = createUser("Manager", "User", "manager@test.com", managerRole)
    val partTimer = createUser("Part", "Timer", "parttimer@test.com", role, manager, fullTime = false, points = 20)
    val fullTimer = createUser("Full", "Timer", "fulltimer@test.com", role, manager, fullTime = true, points = 20)

    userService.resetPointBalances()
    entityManager.flush()
    entityManager.clear()

    val updatedPartTimer = userRepository.findById(partTimer.id!!).get()
    val updatedFullTimer = userRepository.findById(fullTimer.id!!).get()

    assertThat(updatedPartTimer.points).isEqualTo(0)
    assertThat(updatedFullTimer.points).isEqualTo(20)
  }

  @Test
  @Transactional
  fun legacyBalancePaths() {
    val admin = createUser("Test", "Admin", "admin@example.invalid", createRole(RoleName.ADMIN))
    val role = createRole(RoleName.SUPERVISOR)
    val group = createGroup("Balance paths")
    val credit = createDpm("Credit", 2, group)
    val debit = createDpm("Debit", -1, group)

    data class Supervisor(val id: Int, val approvedId: Int, val pendingId: Int)

    fun seedSupervisor(email: String): Supervisor {
      val user = createUser("Test", "Supervisor", email, role, admin, fullTime = false, points = 4)
      val approved = createUserDpm(user, admin, credit, points = 2, approved = true)
      val pending = createUserDpm(user, admin, debit, points = -1, approved = false)
      return Supervisor(user.id!!, approved.id!!, pending.id!!)
    }

    fun flushAndClear() {
      entityManager.flush()
      entityManager.clear()
    }

    fun assertBalance(supervisor: Supervisor, points: Int, fullTime: Boolean) {
      val user = userRepository.findById(supervisor.id).orElseThrow()
      assertThat(user.points).isEqualTo(points)
      assertThat(user.fullTime).isEqualTo(fullTime)
    }

    fun assertFlags(id: Int, approved: Boolean, ignored: Boolean) {
      val dpm = userDpmRepository.findById(id).orElseThrow()
      assertThat(dpm.approved).isEqualTo(approved)
      assertThat(dpm.ignored).isEqualTo(ignored)
    }

    val converted = seedSupervisor("converted@example.invalid")
    val partTimer = seedSupervisor("parttimer@example.invalid")
    flushAndClear()

    userService.updateUser(UserDetailDto().apply { fullTime = true }, converted.id)
    flushAndClear()

    assertBalance(converted, points = 0, fullTime = true)
    assertFlags(converted.approvedId, approved = true, ignored = false)
    assertFlags(converted.pendingId, approved = false, ignored = true)
    assertBalance(partTimer, points = 4, fullTime = false)
    assertFlags(partTimer.approvedId, approved = true, ignored = false)
    assertFlags(partTimer.pendingId, approved = false, ignored = false)

    flushAndClear()
    userService.resetPointBalances()
    flushAndClear()

    assertBalance(partTimer, points = 0, fullTime = false)
    assertFlags(partTimer.approvedId, approved = true, ignored = true)
    assertFlags(partTimer.pendingId, approved = false, ignored = false)
    assertBalance(converted, points = 0, fullTime = true)
    assertFlags(converted.approvedId, approved = true, ignored = false)
    assertFlags(converted.pendingId, approved = false, ignored = true)
  }

  @Test
  @Transactional
  fun `sendPointsEmail should trigger email service`() {
    val managerRole = createRole(RoleName.MANAGER)
    val analystRole = createRole(RoleName.ANALYST)
    val manager = createUser("Manager", "User", "manager@test.com", managerRole)
    val user = createUser("Test", "User", "test@test.com", analystRole, manager, points = 10)

    entityManager.flush()
    entityManager.clear()

    userService.sendPointsEmail(user.id!!)

    verify(emailService).sendPointsEmail(any(), any())
  }

  @Test
  @Transactional
  fun `profile edit cannot claim another account's email ignoring case and spaces`() {
    val role = createRole(RoleName.ANALYST)
    val user = createUser("Test", "User", "user@test.com", role)
    createUser("Other", "User", "other@test.com", role)
    userService.updateUser(UserDetailDto().apply { addressRevision = user.addressRevision; email = " USER@test.com " }, user.id!!)
    assertThrows<UserAlreadyExistsException> {
      userService.updateUser(UserDetailDto().apply { addressRevision = user.addressRevision; email = " OTHER@test.com " }, user.id!!)
    }
  }
}
