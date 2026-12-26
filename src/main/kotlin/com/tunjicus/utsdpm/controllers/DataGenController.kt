package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.dtos.ReportFilter
import com.tunjicus.utsdpm.dtos.ReportPreview
import com.tunjicus.utsdpm.security.UserPrincipal
import com.tunjicus.utsdpm.services.DataGenService
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.net.SocketTimeoutException
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.springframework.dao.PessimisticLockingFailureException
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/api/datagen")
@PreAuthorize("hasAnyRole('ADMIN', 'ANALYST', 'MANAGER')")
class DataGenController(private val service: DataGenService, mapper: ObjectMapper) {
  private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
      .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

  @GetMapping("/dpms", "/users")
  @ResponseStatus(HttpStatus.GONE)
  fun retired() {}

  @PostMapping("/preview", consumes = ["application/json"])
  fun preview(@AuthenticationPrincipal owner: UserPrincipal, request: HttpServletRequest): ReportPreview =
      service.preview(owner, filter(body(request)))

  @PostMapping("/download", consumes = ["application/json"])
  fun download(
      @AuthenticationPrincipal owner: UserPrincipal,
      request: HttpServletRequest,
      response: HttpServletResponse,
  ) {
    val input = body(request)
    require(input.size() == 2)
    val raw = input.text("snapshotId")
    val id = UUID.fromString(raw)
    require(raw.equals(id.toString(), ignoreCase = true))
    val token = request.getHeader(HttpHeaders.AUTHORIZATION)?.takeIf { it.startsWith("Bearer ") }
        ?.substring(7) ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
    service.download(owner, id, filter(input.path("filter")), token) { filename, bytes ->
      response.contentType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
      response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(filename).build().toString())
      response.setContentLength(bytes.size)
      // Tomcat bounds a blocked socket write. Also stop a slow, continuously
      // reading client from keeping the roster locked across successive writes.
      val start = System.nanoTime()
      val output = response.outputStream
      for (offset in bytes.indices step 8192) {
        if (System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(10)) throw SocketTimeoutException()
        output.write(bytes, offset, minOf(8192, bytes.size - offset))
      }
      response.flushBuffer()
    }
  }

  private fun body(request: HttpServletRequest): JsonNode {
    require(request.queryString == null)
    val bytes = request.inputStream.readNBytes(4097)
    require(bytes.size <= 4096)
    return reader.readTree(bytes).also { require(it.isObject) }
  }

  private fun filter(input: JsonNode): ReportFilter {
    val report = input.text("report")
    if (report == "USERS") {
      require(input.size() == 1)
      return ReportFilter(report)
    }
    require(report == "DPMS")
    val basis = input.text("basis")
    require(basis == "CREATED" || basis == "SERVICE")
    val range = input.text("range")
    if (range != "CUSTOM") {
      require(input.size() == 3 && range in setOf("LAST_30", "THIS_MONTH", "LAST_MONTH", "ALL"))
      return ReportFilter(report, basis, range)
    }
    val from = input.day("from")
    val to = input.day("to")
    require(from != null || to != null)
    require(input.size() == 3 + listOfNotNull(from, to).size)
    require(from == null || to == null || from <= to)
    return ReportFilter(report, basis, range, from, to)
  }

  private fun JsonNode.text(name: String) = requireNotNull(path(name).textValue())

  private fun JsonNode.day(name: String): String? {
    if (!has(name)) return null
    val text = text(name)
    require(text.length == 10 && LocalDate.parse(text).year > 0)
    return text
  }

  @ExceptionHandler(ResponseStatusException::class)
  fun rejected(error: ResponseStatusException): ResponseEntity<Void> =
      ResponseEntity.status(error.statusCode).build()

  @ExceptionHandler(IllegalArgumentException::class, JsonProcessingException::class, DateTimeParseException::class)
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  fun invalid() {}

  @ExceptionHandler(PessimisticLockingFailureException::class, UncategorizedSQLException::class)
  @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
  fun busy(error: RuntimeException) {
    // Spring's default translator leaves PostgreSQL lock timeouts uncategorized.
    if (error is UncategorizedSQLException && error.getSQLException()?.sqlState != "55P03") throw error
  }
}
