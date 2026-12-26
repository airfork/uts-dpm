package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.BaseIntegrationTest
import com.tunjicus.utsdpm.entities.Role
import com.tunjicus.utsdpm.entities.User
import com.tunjicus.utsdpm.entities.UserDpm
import com.tunjicus.utsdpm.enums.RoleName
import com.tunjicus.utsdpm.exceptions.UserNotAuthorizedException
import jakarta.transaction.Transactional
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.whenever
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.bean.override.mockito.MockitoBean
import java.io.File
import java.time.LocalDate
import java.time.LocalTime

class UserDpmServiceTest : BaseIntegrationTest() {
  @Autowired private lateinit var userDpmService: UserDpmService
  @Autowired private lateinit var dataGenService: DataGenService
  @MockitoBean private lateinit var authService: AuthService

  @BeforeEach
  fun setUp() {
    val adminRole = roleRepository.save(Role().apply { roleName = RoleName.ADMIN })
    val managerRole = roleRepository.save(Role().apply { roleName = RoleName.MANAGER })
    val analystRole = roleRepository.save(Role().apply { roleName = RoleName.ANALYST })

    val sampleManager =
        User().apply {
          username = "manager@test.com"
          firstname = "Test"
          lastname = "Manager"
          fullTime = true
          password = "password"
          role = managerRole
        }
    userRepository.save(sampleManager)

    val driver =
        User().apply {
          username = "driver@test.com"
          firstname = "Test"
          lastname = "Driver"
          points = 0
          fullTime = true
          password = "password"
          manager = sampleManager
          role = analystRole
        }
    userRepository.save(driver)

    val adminUser =
        User().apply {
          username = "admin@test.com"
          firstname = "Admin"
          lastname = "User"
          fullTime = true
          password = "password"
          role = adminRole
        }
    userRepository.save(adminUser)

    whenever(authService.getCurrentUser()).thenReturn(adminUser)
  }

  @AfterEach
  fun cleanUp() {
    userDpmRepository.deleteAll()
    userRepository.deleteAll()
    roleRepository.deleteAll()
  }

  @Test
  @Transactional
  fun `detached submissions retain the original author in detail approvals and XLSX`() {
    val recipient = userRepository.findByUsername("driver@test.com")!!
    val author = createUser("Original", "Author", "author@test.com", recipient.role!!)
    val submission = UserDpm().apply {
      user = recipient
      createdUser = author
      dpmType = createDpm("Credit", 2, createGroup("Punctuality"))
      points = 2
      block = "EB1"
      location = "OFF"
      date = LocalDate.now()
      startTime = LocalTime.NOON
      endTime = LocalTime.NOON.plusHours(1)
      recordOrigin("MANUAL", author, TimeService.getTodayZonedDateTime())
    }
    userDpmRepository.saveAndFlush(submission)
    submission.createdUser = null
    userRepository.delete(author)
    entityManager.flush()
    entityManager.clear()

    val stored = userDpmRepository.findById(submission.id!!).orElseThrow()
    assertThat(stored.createdUser).isNull()
    assertThat(stored.authorId).isEqualTo(author.id)
    assertThat(userDpmService.getAll(recipient.id!!, 0, 10).single().createdBy).isEqualTo("Original Author")
    assertThat(userDpmService.getUnapprovedDpms(0, 10).single().createdBy).isEqualTo("Original Author")
    val export = File(dataGenService.generateDpmSpreadSheet(null, null))
    try {
      XSSFWorkbook(export).use { workbook ->
        val sheet = workbook.getSheet("DPMs")
        val by = sheet.getRow(0).single { it.stringCellValue == "Created By" }.columnIndex
        assertThat(sheet.drop(1).single().getCell(by).stringCellValue).isEqualTo("Original Author")
      }
    } finally {
      export.delete()
    }
  }

  @Test
  @Transactional
  fun `should return only DPMs from last 6 months for getCurrentDpms`() {
    val driver = userRepository.findByUsername("driver@test.com")!!
    val admin = userRepository.findByUsername("admin@test.com")!!
    whenever(authService.getCurrentUser()).thenReturn(driver)

    val dpmGroup = createGroup("Test Group")
    val dpmType = createDpm("Test DPM", 10, dpmGroup)

    createUserDpm(
        user = driver,
        createdBy = admin,
        dpmType = dpmType,
        points = 10,
        approved = true,
        createdAt = TimeService.getTodayZonedDateTime().minusMonths(5))

    createUserDpm(
        user = driver,
        createdBy = admin,
        dpmType = dpmType,
        points = 10,
        approved = true,
        createdAt = TimeService.getTodayZonedDateTime().minusMonths(7))

    entityManager.flush()
    entityManager.clear()

    val result = userDpmService.getCurrentDpms()

    assertThat(result).hasSize(1)
    assertThat(result.first().points).isEqualTo(10)
  }

  @Test
  @Transactional
  fun `should return all unapproved DPMs for admin`() {
    val admin = userRepository.findByUsername("admin@test.com")!!
    whenever(authService.getCurrentUser()).thenReturn(admin)

    val dpmGroup = createGroup("Test Group")
    val dpmType = createDpm("Test DPM", 10, dpmGroup)

    val manager1 = createUser("Manager", "One", "manager1@test.com", createRole(RoleName.MANAGER))
    val manager2 = createUser("Manager", "Two", "manager2@test.com", createRole(RoleName.MANAGER))
    val driver1 = createUser("Driver", "One", "driver1@test.com", createRole(RoleName.ANALYST), manager = manager1)
    val driver2 = createUser("Driver", "Two", "driver2@test.com", createRole(RoleName.ANALYST), manager = manager2)

    createUserDpm(user = driver1, createdBy = admin, dpmType = dpmType, approved = false)
    createUserDpm(user = driver2, createdBy = admin, dpmType = dpmType, approved = false)

    entityManager.flush()
    entityManager.clear()

    val result = userDpmService.getUnapprovedDpms(0, 10)

    assertThat(result.content).hasSize(2)
  }

  @Test
  @Transactional
  fun `should return only managed users unapproved DPMs for manager`() {
    val admin = userRepository.findByUsername("admin@test.com")!!
    val manager = userRepository.findByUsername("manager@test.com")!!
    whenever(authService.getCurrentUser()).thenReturn(manager)

    val dpmGroup = createGroup("Test Group")
    val dpmType = createDpm("Test DPM", 10, dpmGroup)

    val managedDriver =
        createUser("Managed", "Driver", "managed@test.com", createRole(RoleName.ANALYST), manager = manager)
    val otherManager = createUser("Other", "Manager", "other@test.com", createRole(RoleName.MANAGER))
    val otherDriver =
        createUser("Other", "Driver", "other_driver@test.com", createRole(RoleName.ANALYST), manager = otherManager)

    createUserDpm(user = managedDriver, createdBy = admin, dpmType = dpmType, approved = false)
    createUserDpm(user = otherDriver, createdBy = admin, dpmType = dpmType, approved = false)

    entityManager.flush()
    entityManager.clear()

    val result = userDpmService.getUnapprovedDpms(0, 10)

    assertThat(result.content).hasSize(1)
    assertThat(result.content[0].driver).isEqualTo("Managed Driver")
  }

  @Test
  @Transactional
  fun `should throw UserNotAuthorizedException for driver role`() {
    val driver = userRepository.findByUsername("driver@test.com")!!
    whenever(authService.getCurrentUser()).thenReturn(driver)

    assertThrows<UserNotAuthorizedException> { userDpmService.getUnapprovedDpms(0, 10) }
  }
}
