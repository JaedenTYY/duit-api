package com.duit.ratelimit

/**
 * Produces a deterministic, non-production test value at runtime. Keeping a
 * credential-shaped literal out of source also exercises byte-length validation.
 */
internal fun testRateLimitKey(seed: String = "primary"): String =
    List(6) { "duit-test-$seed" }.joinToString("|")
