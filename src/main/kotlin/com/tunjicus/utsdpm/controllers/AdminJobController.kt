package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.dtos.AdminInput
import com.tunjicus.utsdpm.dtos.AdminRetry
import com.tunjicus.utsdpm.security.UserPrincipal
import com.tunjicus.utsdpm.services.AdminJobService
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/api/admin-jobs")
@PreAuthorize("hasRole('ADMIN')")
class AdminJobController(private val service: AdminJobService, mapper: ObjectMapper) {
  private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
      .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

  @GetMapping
  fun list(@AuthenticationPrincipal owner: UserPrincipal, @RequestBody(required = false) body: ByteArray?) =
      noBody(body) { service.list(owner) }

  @GetMapping("/{id}")
  fun lookup(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: String,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { service.lookup(owner, uuid(id)) }

  @PostMapping("/{id}/register", consumes = ["application/json"])
  fun register(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: String,
      @RequestBody body: ByteArray) = service.register(owner, uuid(id), input(reader.readTree(body)))

  @PostMapping("/{id}/execute", consumes = ["application/json"])
  fun execute(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: String, @RequestBody body: ByteArray) =
      service.execute(owner, uuid(id), reader.readTree(body).exact(1).text("confirmation"))

  @PostMapping("/{id}/retry", consumes = ["application/json"])
  fun retry(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: String, @RequestBody body: ByteArray) =
      reader.readTree(body).exact(2).let {
        service.retry(owner, uuid(id), AdminRetry(uuid(it.text("reference")), it.positiveInt("attempt")))
      }

  @PostMapping("/{id}/cancel")
  fun cancel(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: String,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { service.cancel(owner, uuid(id)) }

  @PostMapping("/{id}/revalidate")
  fun revalidate(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: String,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { service.revalidate(owner, uuid(id)) }

  @PostMapping("/{id}/acknowledge")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  fun acknowledge(@AuthenticationPrincipal owner: UserPrincipal, @PathVariable id: String,
      @RequestBody(required = false) body: ByteArray?) = noBody(body) { service.acknowledge(owner, uuid(id)) }

  // UUID.fromString also accepts abbreviated groups, e.g. "1-1-1-1-1".
  private fun uuid(value: String) = UUID.fromString(value).also {
    require(value.equals(it.toString(), ignoreCase = true))
  }

  private fun input(body: JsonNode): AdminInput {
    val kind = body.text("kind")
    return when (kind) {
      "RESET" -> AdminInput(kind).also { body.exact(1) }
      "DELETE" -> {
        val replacement = if (body.has("replacementId")) body.positiveInt("replacementId") else null
        body.exact(if (replacement == null) 2 else 3)
        AdminInput(kind, targetId = body.positiveInt("targetId"), replacementId = replacement)
      }
      "EMAIL" -> when (val audience = body.text("audience")) {
        "INDIVIDUAL" -> AdminInput(kind, audience, body.exact(3).positiveInt("targetId"))
        "ALL", "PART_TIME", "FULL_TIME" -> AdminInput(kind, audience).also { body.exact(2) }
        else -> throw IllegalArgumentException()
      }
      else -> throw IllegalArgumentException()
    }
  }

  private fun JsonNode.exact(count: Int) = also { require(isObject && size() == count) }
  private fun JsonNode.text(key: String) = requireNotNull(path(key).textValue())
  private fun JsonNode.positiveInt(key: String) = path(key).also {
    require(it.isIntegralNumber && it.canConvertToInt() && it.intValue() > 0)
  }.intValue()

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
