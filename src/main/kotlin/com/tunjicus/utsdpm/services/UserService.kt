package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.CreateUserDto
import com.tunjicus.utsdpm.dtos.GetUserDetailDto
import com.tunjicus.utsdpm.dtos.UserDetailDto
import com.tunjicus.utsdpm.dtos.UsernameDto
import com.tunjicus.utsdpm.entities.User
import com.tunjicus.utsdpm.enums.RoleName
import com.tunjicus.utsdpm.exceptions.*
import com.tunjicus.utsdpm.models.PointsBalanceEmail
import com.tunjicus.utsdpm.repositories.UserDpmRepository
import com.tunjicus.utsdpm.repositories.RoleRepository
import com.tunjicus.utsdpm.repositories.UserRepository
import java.security.SecureRandom
import java.util.Base64
import org.hibernate.exception.ConstraintViolationException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class UserService(
  private val userRepository: UserRepository,
  private val roleRepository: RoleRepository,
  private val userDpmRepository: UserDpmRepository,
  private val authService: AuthService,
  private val passwordEncoder: PasswordEncoder,
  private val emailService: EmailService,
  private val accessService: AccessService
) {

  fun getAllUserNames(): Collection<UsernameDto> {
    val users = userRepository.findAllSorted()
    val counts = users.groupingBy { it.displayName().lowercase() }.eachCount()
    return users.map { user ->
      val name = user.displayName()
      val id = requireNotNull(user.id)
      val label = if (counts.getValue(name.lowercase()) > 1) "Account #$id" else null
      UsernameDto(id, name, label)
    }
  }

  fun findById(id: Int): GetUserDetailDto {
    val user = userRepository.findById(id).orElseThrow { UserNotFoundException(id) }
    return GetUserDetailDto.from(user, userRepository.findAllManagers().map { it.trim() })
  }

  @Transactional
  fun updateUser(dto: UserDetailDto, id: Int) {
    val user = userRepository.findById(id).orElseThrow { UserNotFoundException(id) }

    val email = dto.email?.trim()
    if (email != null) {
      if (dto.addressRevision != user.addressRevision || userRepository.lockAddressRevision(id) != dto.addressRevision) {
        throw StaleAddressException()
      }
      if (email != user.username) requireAvailable(email, id)
    }
    dto.firstname?.let { user.firstname = it.trim() }
    dto.lastname?.let { user.lastname = it.trim() }
    dto.points?.let { user.points = it }
    dto.role?.let {
      val role = RoleName.from(it)
      user.role = if (role != null) roleRepository.findByRoleName(role) else null
    }

    // If user is becoming a fulltimer, set their point balance to 0, and ignore unapproved dpms
    dto.fullTime?.let {
      if (it && user.fullTime != true) {
        user.points = 0
        userDpmRepository.ignoreUnapproved(user)
      }
      user.fullTime = it
    }

    dto.manager?.let {
      val manager = userRepository.findByFullName(it.trim()) ?: throw ManagerNotFoundException(it)
      if (!manager.hasAnyRole(RoleName.MANAGER, RoleName.ADMIN)) throw ManagerNotFoundException(it)
      user.manager = manager
    }

    // Assign last so no intervening query can flush a competing address change.
    if (email != null) user.username = email
    saveProfile(user)
  }

  fun getManagers(): Collection<String> = userRepository.findAllManagers()

  @Transactional
  fun createUser(userDto: CreateUserDto) {
    val manager =
      userRepository.findByFullName(userDto.manager ?: "")
        ?: throw NameNotFoundException(userDto.manager ?: "")
    val email = requireNotNull(userDto.email).trim()
    requireAvailable(email, null)

    val roleName = RoleName.from(userDto.role ?: "")
    val role = if (roleName != null) roleRepository.findByRoleName(roleName) else null
    // Discard the random credential. Only completing setup grants access.
    val unknown = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

    val user =
      User().apply {
        username = email
        firstname = userDto.firstname?.trim()
        lastname = userDto.lastname?.trim()
        points = 0
        this.manager = manager
        this.role = role
        fullTime = userDto.fullTime
        password = passwordEncoder.encode(unknown)
        changed = false
      }

    val saved = saveProfile(user)
    accessService.enqueueSetup(requireNotNull(saved.id))
  }

  private fun requireAvailable(email: String, exceptId: Int?) {
    if (userRepository.addressTaken(email, exceptId)) throw UserAlreadyExistsException()
  }

  // The database trigger serializes writers that passed the same availability check.
  private fun saveProfile(user: User): User = try {
    userRepository.saveAndFlush(user)
  } catch (error: DataIntegrityViolationException) {
    val violation = error.cause as? ConstraintViolationException
    if (violation?.sqlState == "23505" && violation.constraintName == "users_username_canonical") {
      throw UserAlreadyExistsException()
    }
    throw error
  }

  // resets points of part-timers to 0
  // ignores all approved DPMs of part-timers
  @Transactional
  fun resetPointBalances() {
    LOGGER.info("Resetting part-timer point balances")
    userRepository.resetPartTimerPoints()
    userDpmRepository.ignorePartTimerDpms()
  }

  @Transactional
  fun deleteUser(id: Int) {
    val deletedUser = userRepository.findById(id).orElseThrow { UserNotFoundException(id) }
    val currentUser = authService.getCurrentUser()
    if (currentUser.id == deletedUser.id) throw SelfDeleteException()

    userDpmRepository.deleteByUser(deletedUser)
    userDpmRepository.changeCreatedUser(currentUser, deletedUser)
    userRepository.changeManager(currentUser, deletedUser)
    userRepository.delete(deletedUser)
  }

  fun sendPointsEmail(id: Int) {
    val user = userRepository.findById(id).orElseThrow { UserNotFoundException(id) }
    val manager = user.manager!!
    emailService
      .sendPointsEmail(
        user.username!!,
        PointsBalanceEmail(
          user.firstname!!,
          "${manager.firstname!!} ${manager.lastname!!}",
          user.points!!
        )
      )
      .thenRun { LOGGER.info("Points email sent to ${user.username!!}") }
  }

  fun sendPointsEmailAll() = userRepository.findAll().forEach { sendPointsEmail(it.id!!) }

  companion object {
    private val LOGGER = LoggerFactory.getLogger(UserService::class.java)
    private val random = SecureRandom()
  }
}
