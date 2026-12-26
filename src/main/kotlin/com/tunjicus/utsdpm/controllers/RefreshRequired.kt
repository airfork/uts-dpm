package com.tunjicus.utsdpm.controllers

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity

// Return directly so an error dispatch cannot turn the refresh response into a login challenge.
internal fun refreshRequired() =
    ResponseEntity.status(HttpStatus.GONE).body(mapOf("message" to "Refresh UTS DPM to continue."))
