package io.exempale.xmp

import org.junit.Assert.*
import org.junit.Test

class TelegramProofTest {
    @Test fun signedBotResponseIsBoundToOneLogin() {
        val proof = "XMP1.WyJhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYWFhYSIsMTIzLCJAdGVzdCIsMTc5NzkzNjQ5N10.MEQCIFIcB3MtDMyRsBrS0_GBqL2jNhL2a-2wKEWiCxbq8rQcAiAngQY0c5wt5Gc8lO_JipAfNtAGtBsOLN7KOvVbz4T_aQ"
        val nonce = "a".repeat(32)
        val now = 1797936497L
        assertEquals(TelegramIdentity(123, "@test"), verifyTelegramProof(proof, nonce, now, now))
        assertNull(verifyTelegramProof(proof, "b".repeat(32), now, now))
        assertNull(verifyTelegramProof(proof, null, now, now))
        assertNull(verifyTelegramProof(proof, nonce, now, now + 310))
        assertNull(verifyTelegramProof(proof.dropLast(5), nonce, now, now))
    }
}
