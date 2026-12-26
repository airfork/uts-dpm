package com.tunjicus.utsdpm.dtos

import com.fasterxml.jackson.annotation.JsonInclude

data class RosterDirectory(val rows: List<RosterPerson>)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class RosterPerson(
    val id: Int,
    val name: String,
    val distinguishingLabel: String?,
    @get:JsonInclude(JsonInclude.Include.ALWAYS) val points: Int?,
    val pending: Int,
    val role: String,
    val managerId: Int,
    val assignedToMe: Boolean,
    val fullTime: Boolean,
    val email: String?,
    val revision: Long?,
    val eligible: Boolean?,
)

data class RosterHistory(val person: RosterPerson, val rows: List<RosterEvent>)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class RosterEvent(
    val id: Int,
    val typeName: String,
    val groupName: String,
    @get:JsonInclude(JsonInclude.Include.ALWAYS) val points: Int?,
    val date: String,
    val createdAt: String,
    val block: String,
    val location: String,
    val startTime: String,
    val endTime: String,
    val notes: String?,
    val authorName: String?,
    val source: String?,
    val status: String,
    val suggestion: Int?,
    @get:JsonInclude(JsonInclude.Include.ALWAYS) val applied: Int?,
    val decisions: List<RosterDecision>,
    val revision: Long?,
    val closure: RosterClosure?,
    val reset: RosterClosure?,
    val authorId: Int?,
)

data class RosterClosure(val actorId: Int, val occurredAt: String)

data class RosterDecision(
    val actorId: Int,
    val decision: String,
    val decidedAt: String,
    val adjustment: Int,
)
