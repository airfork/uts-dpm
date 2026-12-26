package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.security.UserPrincipal
import com.tunjicus.utsdpm.services.ReviewKind
import com.tunjicus.utsdpm.services.ReviewedCommands
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/dpms/catalog")
@PreAuthorize("hasRole('ADMIN')")
class CatalogController(commands: ReviewedCommands, mapper: ObjectMapper) :
    ReviewedController(ReviewKind.CATALOG, commands, mapper) {
  @GetMapping
  fun catalog(@AuthenticationPrincipal owner: UserPrincipal,
      @RequestBody(required = false) body: ByteArray?) = current(owner, body)
}
