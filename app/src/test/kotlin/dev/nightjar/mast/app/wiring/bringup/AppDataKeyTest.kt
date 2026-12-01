package dev.nightjar.mast.app.wiring.bringup

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.Test

class AppDataKeyTest {

    @Test
    fun theBundledKeyTextGivesTheRawKeyAsHex() {
        assertEquals(
            "e22bcf73ab1f5fb0dd89a6dc64888f0df9cd4416f68d1549c546ad08474eae00",
            AppDataKey.hexOf("MCowBQYDK2VwAyEA4ivPc6sfX7DdiabcZIiPDfnNRBb2jRVJxUatCEdOrgA=\r\n"),
        )
    }

    @Test
    fun textThatIsNotAnEd25519KeyGivesNothing() {
        assertNull(AppDataKey.hexOf("not base64 !"))
        assertNull(AppDataKey.hexOf("AAAA"))
        // The right length with another algorithm identifier is refused.
        assertNull(AppDataKey.hexOf("MCowBQYDK2VxAyEA4ivPc6sfX7DdiabcZIiPDfnNRBb2jRVJxUatCEdOrgA="))
        assertNull(AppDataKey.hexOf("A".repeat(2000)))
    }
}
