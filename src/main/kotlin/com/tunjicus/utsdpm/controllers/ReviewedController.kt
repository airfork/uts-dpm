package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.security.UserPrincipal
import com.tunjicus.utsdpm.services.ReviewKind
import com.tunjicus.utsdpm.services.ReviewedCommands
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

private fun uuid(value: String) = UUID.fromString(value).also {
  require(value.equals(it.toString(), ignoreCase = true))
}

internal class ReviewedRequest(private val mapper: ObjectMapper) {
  data class Registration(val requestId: UUID, val input: Any)

  private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
      .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

  fun parse(kind: ReviewKind, body: ByteArray): Registration {
    val json = reader.readTree(body)
    require(json.isObject && json.size() == 2)
    val id = uuid(requireNotNull(json.path("requestId").textValue()))
    val raw = json.path("input")
    require(raw.isObject)
    checkValues(raw)
    val input = mapper.treeToValue(raw, kind.inputType)
    // The application's general mapper accepts coercions and unknown fields.
    // Only accept the exact JSON shape of the typed DTO, at every nesting level.
    // Normalize Int vs Long node widths so small revisions round-trip.
    require(raw == mapper.readTree(mapper.writeValueAsBytes(input)))
    return Registration(id, input)
  }

  private fun checkValues(node: JsonNode, depth: Int = 0) {
    require(depth < 20 && !node.isNull && !node.isFloatingPointNumber)
    // PostgreSQL jsonb cannot persist NUL or unpaired surrogate code units.
    if (node.isTextual) require(node.textValue().codePoints().noneMatch { it == 0 || it in 0xD800..0xDFFF })
    node.forEach { checkValues(it, depth + 1) }
  }
}

abstract class ReviewedController(
    private val kind: ReviewKind,
    private val commands: ReviewedCommands,
    mapper: ObjectMapper,
) {
  private val parser = ReviewedRequest(mapper)

  @GetMapping
  open fun current(@AuthenticationPrincipal owner: UserPrincipal,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { commands.current(owner, kind) }

  @GetMapping("/requests")
  open fun list(@AuthenticationPrincipal owner: UserPrincipal,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { commands.list(owner, kind) }

  @GetMapping("/requests/{id}")
  open fun lookup(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: String,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { commands.lookup(owner, kind, uuid(id)) }

  @PostMapping("/requests", consumes = ["application/json"])
  open fun register(@AuthenticationPrincipal owner: UserPrincipal, @RequestBody body: ByteArray) =
      parser.parse(kind, body).let { commands.register(owner, kind, it.requestId, it.input) }

  @PostMapping("/requests/{id}/execute")
  open fun execute(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: String,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { commands.execute(owner, kind, uuid(id)) }

  @PostMapping("/requests/{id}/cancel")
  open fun cancel(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: String,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { commands.cancel(owner, kind, uuid(id)) }

  @PostMapping("/requests/{id}/ack")
  open fun acknowledge(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: String,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { commands.acknowledge(owner, kind, uuid(id)) }

  private inline fun <T> noBody(body: ByteArray?, call: () -> T): T {
    require(body == null)
    return call()
  }

  @ExceptionHandler(ResponseStatusException::class)
  open fun rejected(error: ResponseStatusException): ResponseEntity<Void> =
      ResponseEntity.status(error.statusCode).build()

  @ExceptionHandler(IllegalArgumentException::class, HttpMessageNotReadableException::class, JsonProcessingException::class)
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  open fun invalid() {}

  @ExceptionHandler(NoSuchElementException::class)
  @ResponseStatus(HttpStatus.NOT_FOUND)
  open fun missing() {}
}
