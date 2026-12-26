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
import jakarta.persistence.EntityManager
import java.security.SecureRandom
import java.util.Base64
import org.hibernate.exception.ConstraintViolationException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Service
class UserService(
  private val userRepository: UserRepository,
  private val roleRepository: RoleRepository,
  private val userDpmRepository: UserDpmRepository,
  private val authService: AuthService,
  private val passwordEncoder: PasswordEncoder,
  private val emailService: EmailService,
  private val entityManager: EntityManager,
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

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  fun findById(id: Int): GetUserDetailDto {
    freshAdmin()
    val user = userRepository.findById(id).orElseThrow { UserNotFoundException(id) }
    return GetUserDetailDto.from(user, userRepository.countByManagerId(id))
  }

  // The request session may already contain profiles read before authentication
  // or a lock wait. Revalidate the principal, credentials and role from the DB.
  private fun freshAdmin(): User {
    entityManager.clear()
    return authService.getCurrentUser().takeIf { it.changed == true && it.hasAnyRole(RoleName.ADMIN) }
        ?: throw UserNotAuthorizedException()
  }

  private fun lockProfile(target: Int): User {
    userRepository.lockProfileWrites()
    val actor = requireNotNull(authService.getCurrentUser().id)
    userRepository.lockAccounts(actor, target)
    return freshAdmin()
  }

  private fun roleFor(label: String) = if (label.equals("Driver", ignoreCase = true)) null else {
    RoleName.from(label)?.let(roleRepository::findByRoleName)
        ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  fun updateUser(dto: UserDetailDto, id: Int) {
    val admin = lockProfile(id)
    val user = userRepository.findById(id).orElseThrow { UserNotFoundException(id) }

    val email = dto.email?.trim()
    if (email != null) {
      if (dto.addressRevision != user.addressRevision) {
        throw StaleAddressException()
      }
      if (email != user.username) requireAvailable(email, id)
    }
    dto.role?.let {
      val role = roleFor(it)
      if (role?.roleName != user.role?.roleName) {
        if (admin.id == id) throw UserNotAuthorizedException()
        if (user.revision != dto.revision ||
            (user.hasAnyRole(RoleName.MANAGER, RoleName.ADMIN) &&
                role?.roleName !in setOf(RoleName.MANAGER, RoleName.ADMIN))) {
          throw ResponseStatusException(HttpStatus.CONFLICT)
        }
        user.role = role
      }
    }
    if (dto.firstname?.isBlank() == true || dto.lastname?.isBlank() == true) {
      throw ResponseStatusException(HttpStatus.BAD_REQUEST)
    }
    dto.firstname?.let { user.firstname = it.trim() }
    dto.lastname?.let { user.lastname = it.trim() }

    // Assign last so no intervening query can flush a competing address change.
    if (email != null) user.username = email
    saveProfile(user)
  }

  fun getManagers(): Collection<String> = userRepository.findAllManagers()

  @Transactional(isolation = Isolation.READ_COMMITTED)
  fun createUser(userDto: CreateUserDto) {
    val managerId = userDto.managerId ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
    lockProfile(managerId)
    val manager = userRepository.findByIdAndEnabledTrue(managerId)
        ?.takeIf { it.hasAnyRole(RoleName.MANAGER, RoleName.ADMIN) }
        ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
    val email = requireNotNull(userDto.email).trim()
    requireAvailable(email, null)

    val role = roleFor(userDto.role.orEmpty())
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

  @Transactional(isolation = Isolation.READ_COMMITTED)
  fun resetPointBalances() {
    // Keep the same employment scope for both updates. Lock in approval order
    // and recheck the actor after any wait for accounts or credentials.
    userRepository.lockProfileWrites()
    val actor = requireNotNull(authService.getCurrentUser().id)
    entityManager.createNativeQuery("SELECT id FROM users WHERE id = :actor OR fulltime = false ORDER BY id FOR UPDATE")
        .setParameter("actor", actor).resultList
    freshAdmin()
    LOGGER.info("Resetting part-timer point balances")
    userRepository.resetPartTimerPoints()
    userDpmRepository.ignorePartTimerDpms()
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  fun deleteUser(id: Int) {
    val currentUser = lockProfile(id)
    val deletedUser = userRepository.findById(id).orElseThrow { UserNotFoundException(id) }
    if (currentUser.id == deletedUser.id) throw SelfDeleteException()
    if (userRepository.countByManagerId(id) != 0L) throw ResponseStatusException(HttpStatus.CONFLICT)

    userDpmRepository.deleteByUser(deletedUser)
    userDpmRepository.changeCreatedUser(currentUser, deletedUser)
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
