package com.tunjicus.utsdpm.dtos

import com.fasterxml.jackson.annotation.JsonInclude

// A draft omits IDs only for new entries. The ordered base travels with its
// owner so a second editor's changes can be compared even after a restart.
data class CatalogInput(val revision: Long, val groups: List<CatalogGroup>, val base: Catalog)

data class Catalog(
    val revision: Long,
    val groups: List<CatalogGroup>,
    val colors: List<CatalogColor>,
    val orphans: List<BatchMapping> = emptyList(),
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class CatalogGroup(
    val id: Int? = null,
    val name: String,
    val types: List<CatalogType>,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class CatalogType(
    val id: Int? = null,
    val name: String,
    val points: Int,
    val colorId: Int? = null,
)

data class CatalogColor(
    val id: Int,
    val name: String,
    val hex: String,
    val code: String,
    val active: Boolean,
)

data class BatchInput(val batch: Batch, val choices: List<Choice>)
data class Choice(val employeeId: String, val person: BatchPerson)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class Batch(
    val day: String,
    val state: String,
    val submittedAt: String? = null,
    val company: String,
    val revision: Long,
    val fingerprint: String,
    val rows: List<BatchRow>,
    val excluded: Excluded,
    val issues: List<String>,
    val mappings: List<BatchMapping>,
)

data class Excluded(val unpublished: Int, val nonBlock: Int, val unmapped: Int)

data class BatchMapping(
    val code: String,
    val color: String,
    val typeId: Int,
    val groupId: Int,
    val group: String,
    val type: String,
    val points: Int,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class BatchRow(
    val shiftId: String,
    val employeeId: String,
    val sourceName: String,
    val startDate: String,
    val endDate: String,
    val description: String,
    val block: String,
    val start: String,
    val end: String,
    val location: String,
    val notes: String,
    val mapping: BatchMapping,
    val issues: List<String>,
    val person: BatchPerson? = null,
    val suggestions: List<BatchPerson>,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class BatchPerson(val id: Int, val name: String, val label: String? = null)
