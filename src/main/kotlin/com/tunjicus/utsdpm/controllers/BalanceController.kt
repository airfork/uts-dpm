package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.dtos.BalanceInput
import com.tunjicus.utsdpm.security.UserPrincipal
import com.tunjicus.utsdpm.services.BalanceService
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/api/balances")
@PreAuthorize("hasRole('ADMIN')")
class BalanceController(private val service: BalanceService, mapper: ObjectMapper) {
  private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
      .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

  @PostMapping("/{id}/register", consumes = ["application/json"])
  fun register(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: UUID,
      @RequestBody body: ByteArray) =
      service.register(owner, id, BalanceInput.parse(reader.readTree(body)))

  @GetMapping("/people/{recipientId}")
  fun state(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable recipientId: Int,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { service.state(owner, recipientId) }

  @GetMapping("/{id}")
  fun lookup(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: UUID,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { service.lookup(owner, id) }

  @PostMapping("/{id}/execute")
  fun execute(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: UUID,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { service.execute(owner, id) }

  @PostMapping("/{id}/cancel")
  fun cancel(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: UUID,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { service.cancel(owner, id) }

  @PostMapping("/{id}/acknowledge")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  fun acknowledge(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: UUID,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { service.acknowledge(owner, id) }

  private inline fun <T> noBody(body: ByteArray?, call: () -> T): T {
    require(body == null)
    return call()
  }

  @ExceptionHandler(ResponseStatusException::class)
  fun rejected(error: ResponseStatusException): ResponseEntity<Void> =
      ResponseEntity.status(error.statusCode).build()

  @ExceptionHandler(IllegalArgumentException::class, HttpMessageNotReadableException::class, JsonProcessingException::class)
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  fun invalid() {}

  @ExceptionHandler(NoSuchElementException::class)
  @ResponseStatus(HttpStatus.NOT_FOUND)
  fun missing() {}
}
