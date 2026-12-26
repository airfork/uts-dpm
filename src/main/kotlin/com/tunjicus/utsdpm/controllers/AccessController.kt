package com.tunjicus.utsdpm.controllers

import com.tunjicus.utsdpm.dtos.AccessCheck
import com.tunjicus.utsdpm.dtos.AccessPurpose
import com.tunjicus.utsdpm.dtos.AccessRequest
import com.tunjicus.utsdpm.dtos.AccessResend
import com.tunjicus.utsdpm.dtos.AccessSave
import com.tunjicus.utsdpm.services.AccessService
import com.tunjicus.utsdpm.services.ResendResult
import com.tunjicus.utsdpm.services.SaveResult
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.*

@RestController
@RequestMapping("/api")
class AccessController(private val access: AccessService) {
  @PostMapping("/auth/access/request")
  @ResponseStatus(HttpStatus.ACCEPTED)
  fun request(@RequestBody body: AccessRequest, http: HttpServletRequest) =
      // Tomcat resolves this from the entry Heroku's router appends. Never read
      // X-Forwarded-For here: only entries supplied by the caller remain in it.
      access.request(body.email, http.remoteAddr)

  @PostMapping("/auth/access/check")
  fun check(@RequestBody body: AccessCheck): ResponseEntity<AccessPurpose> =
      access.check(body.token)?.let { ResponseEntity.ok(AccessPurpose(it)) }
          ?: ResponseEntity.status(HttpStatus.GONE).build()

  @PostMapping("/auth/access/save")
  fun save(@RequestBody body: AccessSave): ResponseEntity<Void> =
      when (access.save(body.token, body.password)) {
        SaveResult.SAVED -> ResponseEntity.noContent().build()
        SaveResult.GONE -> ResponseEntity.status(HttpStatus.GONE).build()
        SaveResult.INVALID_PASSWORD -> ResponseEntity.unprocessableContent().build()
      }

  @PreAuthorize("hasRole('ADMIN')")
  @PostMapping("/users/{id}/access")
  fun resend(@PathVariable id: Int, @RequestBody body: AccessResend): ResponseEntity<Void> =
      when (access.resend(id, body.email, body.kind)) {
        ResendResult.QUEUED -> ResponseEntity.accepted().build()
        ResendResult.STALE -> ResponseEntity.status(HttpStatus.CONFLICT).build()
        ResendResult.LIMITED -> ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).build()
      }

  // Do not let a JSON parsing exception echo the password or token into logs.
  @ExceptionHandler(HttpMessageNotReadableException::class)
  @ResponseStatus(HttpStatus.BAD_REQUEST)
  fun invalidBody() {}
}
