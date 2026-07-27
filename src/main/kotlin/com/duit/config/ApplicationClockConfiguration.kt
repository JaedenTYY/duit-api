package com.duit.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

@Configuration
class ApplicationClockConfiguration {
    @Bean
    fun applicationClock(): Clock = Clock.systemUTC()
}
