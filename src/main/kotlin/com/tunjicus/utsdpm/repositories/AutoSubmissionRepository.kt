package com.tunjicus.utsdpm.repositories

import com.tunjicus.utsdpm.entities.AutoSubmission
import java.time.ZonedDateTime
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.CrudRepository

interface AutoSubmissionRepository : CrudRepository<AutoSubmission, Int> {

  @Query(
      """
      select * from (
        select auto_submission_id, submitted from auto_submissions
        union all
        select auto_submission_id, submitted from autogen_markers
      ) marks
      where submitted >= :startAt and submitted < :endAt
      order by submitted desc, auto_submission_id desc limit 1
      """,
      nativeQuery = true)
  fun latestInDay(startAt: ZonedDateTime, endAt: ZonedDateTime): AutoSubmission?
}
