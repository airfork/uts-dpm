package com.tunjicus.utsdpm.dtos

import com.fasterxml.jackson.annotation.JsonUnwrapped

data class PersonalBalance(val points: Int, val managerName: String?, val managerEmail: String?)

data class PersonalHistory(val cutoff: String, val rows: List<HistoryRow>)

data class HistoryRow(
    val id: Int,
    val typeName: String,
    val groupName: String,
    val points: Int?,
    val date: String,
    val createdAt: String,
    val block: String,
    val location: String,
    val startTime: String,
    val endTime: String,
    val notes: String?,
    val authorName: String?,
    val source: String?,
)

data class ReviewQueue(val now: String, val rows: List<ReviewRow>)

data class ReviewRow(
    @get:JsonUnwrapped val event: HistoryRow,
    val recipientId: Int,
    val driver: String,
    val distinguishingLabel: String?,
    val suggestion: Int?,
    val balance: Int?,
    val eventRevision: Long,
    val accountRevision: Long,
    val assignedToMe: Boolean,
    val agedOut: Boolean,
)
