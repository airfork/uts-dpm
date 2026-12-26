package com.tunjicus.utsdpm.controllers

import com.tunjicus.utsdpm.dtos.ManualInput
import com.tunjicus.utsdpm.dtos.ManualReceipt
import com.tunjicus.utsdpm.services.AuthService
import com.tunjicus.utsdpm.services.ManualSubmissionService
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/api/dpms/manual")
@PreAuthorize("hasAnyRole('ADMIN','MANAGER','SUPERVISOR','ANALYST')")
class ManualController(private val auth: AuthService, private val service: ManualSubmissionService) {
  private fun owner() = requireNotNull(auth.getCurrentUser().id)

  @PostMapping("/{id}/register")
  fun register(@PathVariable id: UUID, @RequestBody body: Map<String, Any?>) =
      service.register(owner(), id, ManualInput.parse(body))

  @PostMapping("/{id}/execute")
  fun execute(@PathVariable id: UUID, @RequestBody body: Map<String, Any?>): ManualReceipt {
    require(body.size == 1)
    return service.execute(owner(), id, requireNotNull(body["override"] as? Boolean))
  }

  @PostMapping("/{id}/cancel")
  fun cancel(@PathVariable id: UUID, @RequestBody(required = false) body: ByteArray?): ManualReceipt {
    require(body == null)
    return service.cancel(owner(), id)
  }

  @GetMapping("/outstanding")
  fun outstanding() = service.outstanding(owner())

  @GetMapping("/{id}")
  fun lookup(@PathVariable id: UUID) = service.lookup(owner(), id)

  @PostMapping("/{id}/acknowledge")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  fun acknowledge(@PathVariable id: UUID, @RequestBody(required = false) body: ByteArray?) {
    require(body == null)
    service.acknowledge(owner(), id)
  }

  // A container error dispatch would pass through session authentication again.
  @ExceptionHandler(ResponseStatusException::class)
  fun rejected(error: ResponseStatusException): ResponseEntity<Void> =
      ResponseEntity.status(error.statusCode).build()

  @ExceptionHandler(IllegalArgumentException::class, HttpMessageNotReadableException::class)
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  fun invalid() {}

  @ExceptionHandler(NoSuchElementException::class)
  @ResponseStatus(HttpStatus.NOT_FOUND)
  fun missing() {}
}
