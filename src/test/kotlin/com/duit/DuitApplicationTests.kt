package com.duit

import com.duit.support.PostgresIntegrationTest
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles

@SpringBootTest
@ActiveProfiles("test")
class DuitApplicationTests : PostgresIntegrationTest() {
    @Autowired
    private lateinit var flyway: Flyway

    @Test
    fun contextLoads() {
    }

    @Test
    fun `applies migrations through version 7`() {
        assertEquals("7", flyway.info().current().version.version)
    }
}
