package com.tunjicus.utsdpm.dtos

data class GetDpmGroupDto(
    val groupName: String,
    val dpms: List<GetDpmTypeDto>,
    val id: Int? = null,
    val active: Boolean = true,
    val revision: Long = 0
)
