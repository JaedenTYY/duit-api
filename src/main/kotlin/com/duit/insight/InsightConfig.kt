package com.duit.insight

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

@Configuration
class InsightConfig {
    @Bean
    fun insightClock(): Clock = Clock.systemUTC()
}
