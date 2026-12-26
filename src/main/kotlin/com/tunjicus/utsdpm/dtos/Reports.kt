package com.tunjicus.utsdpm.dtos

import com.fasterxml.jackson.annotation.JsonInclude
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ReportFilter(
    val report: String,
    val basis: String? = null,
    val range: String? = null,
    val from: String? = null,
    val to: String? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ReportSample(
    val name: String,
    val id: Int? = null,
    val points: Int?,
    val service: String? = null,
    val created: String? = null,
    val type: String? = null,
    val status: String? = null,
    val manager: String? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ReportPreview(
    val snapshotId: UUID,
    val filter: ReportFilter,
    val from: String? = null,
    val to: String? = null,
    val scope: String,
    val asOf: String,
    val expiresAt: String,
    val count: Int,
    val filename: String,
    val columns: List<String>,
    val sample: List<ReportSample>,
)

// Server-only values. Do not expose the full match list, roster or revisions
// on the wire, or keep mutable ORM entities in a user's report snapshot.
data class ReportRow(
    val id: Int,
    val firstName: String,
    val lastName: String,
    val points: Int?,
    val manager: String? = null,
    val block: String? = null,
    val location: String? = null,
    val start: String? = null,
    val end: String? = null,
    val service: LocalDate? = null,
    val type: String? = null,
    val notes: String? = null,
    val status: String? = null,
    val created: Instant? = null,
    val submitter: String? = null,
    val submitterId: Int? = null,
)

data class ReportData(
    val preview: ReportPreview,
    val rows: List<ReportRow>,
    val role: String,
    val members: Map<Int, Long>,
    val ownerRevision: Long,
    val weight: Long,
)
