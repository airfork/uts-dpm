package com.tunjicus.utsdpm.services

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

@Configuration(proxyBeanMethods = false)
class TimeService {
  @Bean
  fun serviceClock(): Clock = Clock.system(ZONE_ID)

  companion object {
    val ZONE_ID: ZoneId = ZoneId.of("America/New_York")
    fun getTodayDate(): LocalDate = LocalDate.now(ZONE_ID)
    fun getTodayZonedDateTime(): ZonedDateTime = ZonedDateTime.now(ZONE_ID)
  }
}
