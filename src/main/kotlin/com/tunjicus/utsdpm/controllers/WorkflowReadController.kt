package com.tunjicus.utsdpm.controllers

import com.tunjicus.utsdpm.services.AuthService
import com.tunjicus.utsdpm.services.WorkflowReadService
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/dpms")
class WorkflowReadController(private val auth: AuthService, private val reads: WorkflowReadService) {
  private fun accountId() = requireNotNull(auth.getCurrentUser().id)

  @PreAuthorize("hasAnyRole('ADMIN', 'MANAGER')")
  @GetMapping("/queue")
  fun queue() = reads.queue(accountId())

  @GetMapping("/history")
  fun history() = reads.history(accountId())

  @GetMapping("/balance")
  fun balance() = reads.balance(accountId())
}
