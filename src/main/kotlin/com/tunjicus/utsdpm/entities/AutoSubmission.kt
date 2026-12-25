package com.tunjicus.utsdpm.entities

import com.tunjicus.utsdpm.services.TimeService
import java.time.ZonedDateTime
import jakarta.persistence.*

@Entity
@Table(name = "auto_submissions")
class AutoSubmission {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  @Column(name = "auto_submission_id")
  var id: Int? = null

  @Column(name = "submitted", updatable = false)
  var submitted: ZonedDateTime = TimeService.getTodayZonedDateTime()
}

// Old binaries may prune auto_submissions. The migration retains every original timestamp.
@Entity
@org.hibernate.annotations.Immutable
@Table(name = "autogen_markers")
class AutogenMarker {
  @Id @Column(name = "auto_submission_id") var id: Int? = null
  @Column(name = "submitted") var submitted: ZonedDateTime? = null
  @Column(name = "day") var day: java.time.LocalDate? = null
}
