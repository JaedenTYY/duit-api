package com.duit.anomaly

import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration

@Configuration
@EnableConfigurationProperties(AnomalyProperties::class)
class AnomalyConfiguration
