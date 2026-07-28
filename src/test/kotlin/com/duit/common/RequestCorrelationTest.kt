package com.duit.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class RequestCorrelationTest {

    @Test
    fun `canonical UUIDv4 is accepted`() {
        val value = "ab85580b-15ff-4a40-96ed-604531f410ec"
        assertEquals(value, RequestCorrelation.parseOrGenerate(value).toString())
    }

    @Test
    fun `canonical UUIDv7 is accepted`() {
        val value = "01890f8a-7b3c-7cc1-98ab-1234567890ab"
        assertEquals(value, RequestCorrelation.parseOrGenerate(value).toString())
    }

    @Test
    fun `uppercase canonical UUID is accepted and normalized to lowercase`() {
        val value = "AB85580B-15FF-4A40-96ED-604531F410EC"
        assertEquals(value.lowercase(), RequestCorrelation.parseOrGenerate(value).toString())
    }

    @Test
    fun `nil malformed non-RFC missing and oversized IDs are replaced with generated UUIDv4 values`() {
        val rejected = listOf(
            "00000000-0000-0000-0000-000000000000",
            "not-a-uuid",
            "ab85580b-15ff-4a40-06ed-604531f410ec",
            null,
            "ab85580b-15ff-4a40-96ed-604531f410ec-extra"
        )

        rejected.forEach { value ->
            val generated = RequestCorrelation.parseOrGenerate(value)
            assertNotEquals(value, generated.toString())
            assertEquals(4, generated.version())
            assertTrue(generated != UUID(0, 0))
        }
    }
}
