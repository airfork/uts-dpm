package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.*
import com.tunjicus.utsdpm.entities.User
import com.tunjicus.utsdpm.enums.RoleName
import com.tunjicus.utsdpm.exceptions.NameNotFoundException
import com.tunjicus.utsdpm.exceptions.UserNotAuthorizedException
import com.tunjicus.utsdpm.exceptions.UserNotFoundException
import com.tunjicus.utsdpm.models.AutogenDpm
import java.time.Clock
import java.time.ZonedDateTime
import com.tunjicus.utsdpm.repositories.UserDpmRepository
import com.tunjicus.utsdpm.repositories.UserRepository
import jakarta.transaction.Transactional
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service

@Service
class UserDpmService(
    private val userRepository: UserRepository,
    private val userDpmRepository: UserDpmRepository,
    private val clock: Clock,
    private val authService: AuthService,
) {
  @Transactional
  fun newDpm(autogenDpm: AutogenDpm, createdBy: User) {
    val driver =
        userRepository.findByFullName(autogenDpm.name)
            ?: throw NameNotFoundException(autogenDpm.name)
    val now = now()
    val dpm = autogenDpm.toDpm(now.toLocalDate())
    dpm.recordOrigin("AUTOGEN", createdBy, now)

    dpm.user = driver
    dpm.createdUser = createdBy
    userDpmRepository.save(dpm)
  }

  private fun now(): ZonedDateTime = clock.instant().atZone(TimeService.ZONE_ID)

  fun getCurrentDpms(): Collection<HomeDpmDto> {
    val currentUser = authService.getCurrentUser()
    val sixMonthsAgo = now().minusMonths(6)

    return userDpmRepository.getCurrentDpms(currentUser.id!!, sixMonthsAgo).map(HomeDpmDto::from)
  }

  // If manager, get unapproved dpms for managed users
  // Get all if admin
  fun getUnapprovedDpms(page: Int, size: Int): Page<ApprovalDpmDto> {
    val pageRequest = PageRequest.of(maxOf(page, 0), size)
    val currentUser = authService.getCurrentUser()

    return when (currentUser.role?.roleName) {
      RoleName.ADMIN -> userDpmRepository.getUnapprovedDpms(pageRequest).map(ApprovalDpmDto::from)
      RoleName.MANAGER ->
          userDpmRepository
              .getUnapprovedDpms(currentUser.id!!, pageRequest)
              .map(ApprovalDpmDto::from)
      else -> throw UserNotAuthorizedException()
    }
  }

  fun getAll(id: Int, page: Int, size: Int): Page<DpmDetailDto> {
    val user = userRepository.findById(id).orElseThrow { UserNotFoundException(id) }
    val pageNumber = maxOf(page, 0)

    return userDpmRepository
        .findAllByUserOrderByCreatedAtDesc(user, PageRequest.of(pageNumber, size))
        .map(DpmDetailDto::from)
  }
}
