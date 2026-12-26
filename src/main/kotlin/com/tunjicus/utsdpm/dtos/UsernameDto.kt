package com.tunjicus.utsdpm.dtos

import com.fasterxml.jackson.annotation.JsonInclude

@JsonInclude(JsonInclude.Include.NON_NULL)
data class UsernameDto(val id: Int, val name: String, val distinguishingLabel: String? = null)
