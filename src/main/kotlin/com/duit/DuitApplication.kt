package com.duit

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling
import reactor.core.publisher.Hooks

@SpringBootApplication
@EnableScheduling
class DuitApplication

fun main(args: Array<String>) {
    // Enable context propagation for coroutines and reactor
    Hooks.enableAutomaticContextPropagation()
    runApplication<DuitApplication>(*args)
}
