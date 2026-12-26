package com.tunjicus.utsdpm.services

import com.tunjicus.utsdpm.dtos.AutogenDpmDto
import com.tunjicus.utsdpm.dtos.AutogenWrapperDto
import com.tunjicus.utsdpm.entities.AutoSubmission
import com.tunjicus.utsdpm.exceptions.AutoSubmitAlreadyCalledException
import com.tunjicus.utsdpm.exceptions.AutogenException
import com.tunjicus.utsdpm.helpers.BlockComparator
import com.tunjicus.utsdpm.helpers.FormatHelpers
import com.tunjicus.utsdpm.models.AutogenDpm
import com.tunjicus.utsdpm.models.Shift
import com.tunjicus.utsdpm.repositories.AutoSubmissionRepository
import com.tunjicus.utsdpm.repositories.UserRepository
import com.tunjicus.utsdpm.repositories.W2WColorRepository
import java.time.Clock
import java.time.LocalDate
import java.time.ZonedDateTime
import org.hibernate.exception.ConstraintViolationException
import org.slf4j.LoggerFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class AutogenService(
    private val users: UserRepository,
    private val autoSubmissionRepository: AutoSubmissionRepository,
    private val userDpmService: UserDpmService,
    private val authService: AuthService,
    private val w2wColorRepository: W2WColorRepository,
    private val clock: Clock,
    private val shiftProvider: ShiftProvider
) {
  fun autogenDtos(): AutogenWrapperDto {
    val existing = submissionOn(today())
    // A timestamp is evidence of a submission, never of what was in the batch.
    if (existing != null) {
      return AutogenWrapperDto(FormatHelpers.submittedAt(existing.submitted), emptyList())
    }
    return AutogenWrapperDto(dpms = autogen().map(AutogenDpmDto::from))
  }

  @Transactional
  fun autoSubmit() {
    val day = today()
    if (submissionOn(day) != null) throw AutoSubmitAlreadyCalledException()
    val dpms = autogen()
    if (dpms.isEmpty()) throw AutogenException("No eligible shifts to submit")
    // Finish the provider call before serializing with roster transfers.
    // Event foreign keys can otherwise take account locks in shift order.
    users.lockProfileWrites()
    val currentUser = authService.getCurrentUser()
    for (dpm in dpms) userDpmService.newDpm(dpm, currentUser)

    val at = ZonedDateTime.now(clock.withZone(TimeService.ZONE_ID))
    if (at.toLocalDate() != day) throw AutogenException("Service day changed. Refresh the batch.")
    // The SQL bridge reserves this day in the same transaction as the new rows.
    try {
      autoSubmissionRepository.save(AutoSubmission().apply { submitted = at })
    } catch (error: DataIntegrityViolationException) {
      val violation = error.cause as? ConstraintViolationException
      if (violation?.sqlState == "23505" && violation.constraintName == "autogen_days_pkey") {
        throw AutoSubmitAlreadyCalledException()
      }
      throw error
    }
  }

  private fun today(): LocalDate = LocalDate.now(clock.withZone(TimeService.ZONE_ID))

  private fun submissionOn(day: LocalDate): AutoSubmission? =
      autoSubmissionRepository.latestInDay(
          day.atStartOfDay(TimeService.ZONE_ID), day.plusDays(1).atStartOfDay(TimeService.ZONE_ID))

  private fun autogen(): List<AutogenDpm> {
    LOGGER.debug("Building DPM color map from active W2W colors")
    val dpmColorMap =
        w2wColorRepository
            .findAllActiveWithDpms()
            .associate {
              it.colorCode to
                  it.dpms?.filter { dpm -> dpm.active }?.maxByOrNull { dpm -> dpm.updatedAt }
            }
            .filterValues { it != null }
            .mapValues { it.value!! }

    LOGGER.debug("DPM color map built with {} entries: {}",
        dpmColorMap.size, dpmColorMap.keys)

    LOGGER.debug("Fetching assigned shifts from provider")
    val allShifts = getAssignedShifts()
    LOGGER.debug("Retrieved {} total shifts", allShifts.size)

    val filteredByColor = allShifts.filter { it.colorId in dpmColorMap }
    LOGGER.debug("After color filter: {} shifts (filtered {} without matching color)",
        filteredByColor.size, allShifts.size - filteredByColor.size)

    val filteredByBlock = filteredByColor.filter { it.block.startsWith("[") }
    LOGGER.debug("After block filter: {} shifts (filtered {} without '[' prefix)",
        filteredByBlock.size, filteredByColor.size - filteredByBlock.size)

    val filteredByPublished = filteredByBlock.filter { "Y".equals(it.published, true) }
    LOGGER.debug("After published filter: {} shifts (filtered {} not published)",
        filteredByPublished.size, filteredByBlock.size - filteredByPublished.size)

    val result = filteredByPublished
        .mapNotNull { AutogenDpm.from(it, dpmColorMap) }
        .sortedWith(BlockComparator())

    LOGGER.debug("Final autogen result: {} DPMs after sorting", result.size)
    return result
  }

  fun getAssignedShifts(): List<Shift> {
    return shiftProvider.getAssignedShifts()
  }

  companion object {
    private val LOGGER = LoggerFactory.getLogger(AutogenService::class.java)
  }
}
