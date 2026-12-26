package com.tunjicus.utsdpm.dtos

import com.fasterxml.jackson.annotation.JsonInclude
import java.util.UUID

@JsonInclude(JsonInclude.Include.NON_NULL)
data class AdminInput(
    val kind: String,
    val audience: String? = null,
    val targetId: Int? = null,
    val replacementId: Int? = null,
)

data class AdminRetry(val reference: UUID, val attempt: Int)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class AdminRow(
    val id: Int,
    val name: String,
    val points: Int,
    val email: String? = null,
    val hidden: Int = 0,
    val recent: Int = 0,
    val pending: Int = 0,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class AdminImpact(
    val rows: List<AdminRow> = emptyList(),
    val total: Int = 0,
    val changed: Int = 0,
    val zero: Int = 0,
    val hidden: Int = 0,
    val recent: Int = 0,
    val pending: Int = 0,
    val deleted: Int = 0,
    val surviving: Int = 0,
    val target: AdminRow? = null,
    val replacement: AdminRow? = null,
)

data class AdminMessage(
    val reference: UUID,
    val recipientId: Int,
    val status: String,
    val attempt: Int,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class AdminJob(
    val requestId: UUID,
    val input: AdminInput,
    val status: String,
    val createdAt: String,
    val resolvedAt: String? = null,
    val reason: String? = null,
    val impact: AdminImpact? = null,
    val messages: List<AdminMessage>? = null,
    val acknowledged: Boolean = false,
)
