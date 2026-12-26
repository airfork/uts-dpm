package com.tunjicus.utsdpm.controllers

import com.tunjicus.utsdpm.dtos.RosterHistory
import com.tunjicus.utsdpm.security.UserPrincipal
import com.tunjicus.utsdpm.services.RosterReadService
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/roster")
@PreAuthorize("hasAnyRole('ADMIN', 'MANAGER')")
class RosterReadController(private val reads: RosterReadService) {
  @GetMapping
  fun directory(@AuthenticationPrincipal caller: UserPrincipal) = reads.directory(caller)

  @GetMapping("/{id}/history")
  fun history(@AuthenticationPrincipal caller: UserPrincipal, @PathVariable id: Int): ResponseEntity<RosterHistory> =
      ResponseEntity.ofNullable(reads.history(caller, id))
}
