package com.tunjicus.utsdpm.controllers

import com.tunjicus.utsdpm.dtos.TransferInput
import com.tunjicus.utsdpm.dtos.TransferReceipt
import com.tunjicus.utsdpm.security.UserPrincipal
import com.tunjicus.utsdpm.services.TransferService
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/api/roster/transfers")
@PreAuthorize("hasRole('ADMIN')")
class TransferController(private val service: TransferService) {
  @PostMapping("/{id}/register")
  fun register(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: UUID,
      @RequestBody body: Map<String, Any?>) = service.register(owner, id, TransferInput.parse(body))

  @GetMapping("/outstanding")
  fun outstanding(@AuthenticationPrincipal owner: UserPrincipal) = service.outstanding(owner)

  @GetMapping("/{id}")
  fun lookup(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: UUID) =
      service.lookup(owner, id)

  @PostMapping("/{id}/execute")
  fun execute(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: UUID,
      @RequestBody(required = false) body: ByteArray?): TransferReceipt {
    require(body == null)
    return service.execute(owner, id)
  }

  @PostMapping("/{id}/cancel")
  fun cancel(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: UUID,
      @RequestBody(required = false) body: ByteArray?): TransferReceipt {
    require(body == null)
    return service.cancel(owner, id)
  }

  @PostMapping("/{id}/acknowledge")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  fun acknowledge(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: UUID,
      @RequestBody(required = false) body: ByteArray?) {
    require(body == null)
    service.acknowledge(owner, id)
  }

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
