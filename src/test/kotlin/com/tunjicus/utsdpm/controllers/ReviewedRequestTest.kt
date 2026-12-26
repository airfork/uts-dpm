package com.tunjicus.utsdpm.controllers

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.tunjicus.utsdpm.services.ReviewKind
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class ReviewedRequestTest {
  private val parser = ReviewedRequest(ObjectMapper().findAndRegisterModules())
  private val request = """{
    "requestId":"a3a7ab02-cfe9-4c6c-8229-80f26805878d",
    "input":{"revision":1,"base":{"revision":1,"groups":[],"colors":[],"orphans":[]},
    "groups":[{"name":"A","types":[{"points":0,"name":"B"}]}]}
  }"""

  @Test
  fun requiresExactTypedNestedFields() {
    val parsed = parser.parse(ReviewKind.CATALOG, request.toByteArray())
    assertThat(parsed.requestId.toString()).isEqualTo("a3a7ab02-cfe9-4c6c-8229-80f26805878d")
    for (bad in listOf(
        request.replace("\"points\":0", "\"points\":1.5"),
        request.replace("\"points\":0", "\"points\":\"0\""),
        request.replace("\"points\":0", "\"points\":0,\"points\":0"),
        request.replace("\"points\":0", "\"points\":null"),
        request.replace("\"points\":0", "\"points\":0,\"unknown\":false"),
        request.replace("\"points\":0,", ""),
        request.replace("\"types\":[", "\"types\":[null,"),
        request.replace("\"revision\":1", "\"revision\":false"),
        request.replace("a3a7ab02-cfe9-4c6c-8229-80f26805878d", "1-1-1-1-1"),
        request.replace("\"B\"", "\"B\\u0000name\""),
        request.replace("\"B\"", "\"B\\uD800name\""),
        "   ", "null", "[]", request + "{}")) {
      assertThatThrownBy { parser.parse(ReviewKind.CATALOG, bad.toByteArray()) }
          .isInstanceOfAny(IllegalArgumentException::class.java, JsonProcessingException::class.java)
    }
  }
}
