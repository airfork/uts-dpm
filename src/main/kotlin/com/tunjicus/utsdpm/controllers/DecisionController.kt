package com.tunjicus.utsdpm.controllers

import com.tunjicus.utsdpm.dtos.DecisionReceipt
import com.tunjicus.utsdpm.dtos.parseDecision
import com.tunjicus.utsdpm.services.AuthService
import com.tunjicus.utsdpm.services.Decision
import com.tunjicus.utsdpm.services.SubmissionReceiptService
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api/dpms/decisions")
@PreAuthorize("hasAnyRole('ADMIN','MANAGER')")
class DecisionController(private val auth: AuthService, private val service: SubmissionReceiptService) {
  private fun owner() = requireNotNull(auth.getCurrentUser().id)

  @PostMapping("/{id}/register")
  fun register(@PathVariable id: UUID, @RequestBody body: Map<String, Any?>) =
      DecisionReceipt.from(service.register(owner(), id, parseDecision(body)))

  @PostMapping("/{id}/execute")
  fun execute(@PathVariable id: UUID, @RequestBody(required = false) body: ByteArray?): DecisionReceipt {
    require(body == null)
    return DecisionReceipt.from(service.execute(owner(), id))
  }

  @GetMapping("/outstanding")
  fun outstanding() = service.outstanding(owner())
      .filter { it.action.decision != Decision.REVERSE }.map(DecisionReceipt::from)

  @GetMapping("/{id}")
  fun lookup(@PathVariable id: UUID) =
      DecisionReceipt.from(service.lookup(owner(), id) ?: throw NoSuchElementException())

  @PostMapping("/{id}/acknowledge")
  fun acknowledge(@PathVariable id: UUID): ResponseEntity<Void> =
      if (service.acknowledge(owner(), id, allowReversal = false)) ResponseEntity.noContent().build()
      else ResponseEntity.status(HttpStatus.CONFLICT).build()

  @ExceptionHandler(IllegalArgumentException::class, HttpMessageNotReadableException::class)
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  fun invalid() {}

  @ExceptionHandler(NoSuchElementException::class)
  @ResponseStatus(HttpStatus.NOT_FOUND)
  fun missing() {}
}
