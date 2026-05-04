package com.duit

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import reactor.core.publisher.Hooks

@SpringBootApplication
class DuitApplication

fun main(args: Array<String>) {
    // Enable context propagation for coroutines and reactor
    Hooks.enableAutomaticContextPropagation()
    runApplication<DuitApplication>(*args)
}
