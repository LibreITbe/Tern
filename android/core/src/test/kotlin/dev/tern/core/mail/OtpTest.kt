package dev.tern.core.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OtpTest {
    @Test
    fun findsCodes() {
        assertEquals("482913", oneTimeCode("Your verification code", "Use 482913 to sign in."))
        assertEquals("482913", oneTimeCode("482913 is your Login code", ""))
        assertEquals("123456", oneTimeCode("Inloggen", "Je eenmalige code: 123 456. Deel hem met niemand."))
        assertEquals("A7K9QX", oneTimeCode("Sign-in attempt", "Enter the code A7K9QX in the app."))
        assertEquals("0042", oneTimeCode("Security alert", "Your security code is 0042."))
    }

    @Test
    fun referencesAndOtherCodesAreNotOneTimeCodes() {
        assertNull(oneTimeCode("Your booking RXJ34P: Amsterdam - Barcelona", "Booking RXJ34P is confirmed."))
        assertNull(oneTimeCode("Delivery", "Postcode 1234 AB, shipping 4 days"))
        assertNull(oneTimeCode("Discount code inside", "Use SAVE20 at checkout"))
        assertNull(oneTimeCode("Order confirmation", "Order 5551234 is confirmed."))
        assertEquals("774411", oneTimeCode("Je inlogcode", "Gebruik 774411 om in te loggen."))
        assertEquals("3391", oneTimeCode("Confirm your sign-in", "Enter 3391 to continue."))
    }

    @Test
    fun ignoresWhatIsntACode() {
        // Years, amounts, times, phone numbers, links, order numbers without a keyword.
        assertNull(oneTimeCode("Invoice 2024", "Total €1250 due on 12:30."))
        assertNull(oneTimeCode("Order shipped", "Order 55512345 is on its way."))
        assertNull(oneTimeCode("Confirm your address", "Click https://x.example/confirm?code=123456 now"))
        assertNull(oneTimeCode("Your code", "In 2025 we changed. Call +3212345678."))
        assertNull(oneTimeCode("Discount code", "Save 15% with SUMMER"))
        assertNull(oneTimeCode("Meeting", "See you at 1430 tomorrow"))
        assertNull(oneTimeCode("Code review", "The amount is 3.500,00 euro."))
    }
}
