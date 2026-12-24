package com.duit.privacy

import io.mockk.every
import io.mockk.mockk
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

/** For tests about something else: a user who has given every permission. */
fun grantedConsents(): ConsentService = mockk {
    every { require(any(), any()) } returns Mono.empty()
    every { isGranted(any(), any()) } returns Mono.just(true)
    every { withdraw(any(), any()) } returns Mono.empty()
    every { activity(any()) } returns Flux.empty()
}

/** A user who never gave a permission, or took it back. */
fun refusedConsents(): ConsentService = mockk {
    every { require(any(), any()) } answers { Mono.error(ConsentRequiredException(secondArg())) }
    every { isGranted(any(), any()) } returns Mono.just(false)
}
