package ly.anoma.hex.productivity

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OtpDetectorTest {

    @Test
    fun extractsStandalone4To8DigitCodesAndGoogleCodes() {
        assertEquals("482910", OtpDetector.extractOtp("482910"))
        assertEquals("482910", OtpDetector.extractOtp("  482910 \n"))
        assertEquals("123456", OtpDetector.extractOtp("123-456"))
        assertEquals("482910", OtpDetector.extractOtp("482 910"))
        assertEquals("G-492018", OtpDetector.extractOtp("G-492018"))
        assertEquals("G-492018", OtpDetector.extractOtp("g-492018"))
        assertEquals("7391", OtpDetector.extractOtp("7391"))
        assertEquals("12345678", OtpDetector.extractOtp("12345678"))
    }

    @Test
    fun rejectsObviousYearsAndTooShortOrLongStandaloneNumbers() {
        assertNull(OtpDetector.extractOtp("1900"))
        assertNull(OtpDetector.extractOtp("1999"))
        assertNull(OtpDetector.extractOtp("2024"))
        assertNull(OtpDetector.extractOtp("2026"))
        assertNull(OtpDetector.extractOtp("2099"))

        assertNull(OtpDetector.extractOtp("123"))
        assertNull(OtpDetector.extractOtp("123456789"))
        assertNull(OtpDetector.extractOtp(""))
        assertNull(OtpDetector.extractOtp("   "))
    }

    @Test
    fun extractsCodesFromSpanishAndEnglishSmsWithCues() {
        assertEquals(
            "482910",
            OtpDetector.extractOtp("Tu código de verificación es 482910. No lo compartas."),
        )
        assertEquals(
            "123456",
            OtpDetector.extractOtp("<#> Tu codigo de WhatsApp: 123-456"),
        )
        assertEquals(
            "G-492018",
            OtpDetector.extractOtp("G-492018 is your Google verification code."),
        )
        assertEquals(
            "482910",
            OtpDetector.extractOtp("Your security code is 482 910"),
        )
        assertEquals(
            "884210",
            OtpDetector.extractOtp("Banco: tu clave de acceso es 884210, válida por 3 min"),
        )
        assertEquals(
            "904215",
            OtpDetector.extractOtp("OTP de confirmación: 904215"),
        )
        assertEquals(
            "7391",
            OtpDetector.extractOtp("PIN temporal para autenticación: 7391"),
        )
        assertEquals(
            "654321",
            OtpDetector.extractOtp("2FA token: 654321"),
        )
        assertEquals(
            "314159",
            OtpDetector.extractOtp("MFA login token 314159"),
        )
        assertEquals(
            "482910",
            OtpDetector.extractOtp("Your code is 482910"),
        )
        assertEquals(
            "482910",
            OtpDetector.extractOtp("código:482910"),
        )
        assertEquals(
            "2026",
            OtpDetector.extractOtp("Your verification code is 2026"),
        )
        assertNull(OtpDetector.extractOtp("Your code at 12:3456"))
        assertNull(OtpDetector.extractOtp("Your code +58 412 1234"))
    }

    @Test
    fun rejectsNumbersWithoutVerificationCues() {
        assertNull(OtpDetector.extractOtp("Hola, el número de orden es 482910"))
        assertNull(OtpDetector.extractOtp("Factura 123456 emitida hoy"))
        assertNull(OtpDetector.extractOtp("Shipping #482910 arrived"))
    }

    @Test
    fun rejectsPricesPhonesCreditCardsAndUrls() {
        // Standalone & cued prices
        assertNull(OtpDetector.extractOtp("$1234"))
        assertNull(OtpDetector.extractOtp("1234.50"))
        assertNull(OtpDetector.extractOtp("USD 500"))
        assertNull(OtpDetector.extractOtp("Banco: monto $1234"))
        assertNull(OtpDetector.extractOtp("Banco: total USD 1500"))
        assertNull(OtpDetector.extractOtp("Banco: transferencia por 1234.50 Bs"))

        // Phone numbers
        assertNull(OtpDetector.extractOtp("+58 412 1234567"))
        assertNull(OtpDetector.extractOtp("0412-1234567"))
        assertNull(OtpDetector.extractOtp("WhatsApp soporte: +58 412 1234567"))
        assertNull(OtpDetector.extractOtp("Acceso WhatsApp tel: 0412-5551234"))
        assertNull(OtpDetector.extractOtp("Banco llama al 0414-8899"))

        // Credit card numbers (13-19 digits)
        assertNull(OtpDetector.extractOtp("4111111111111111"))
        assertNull(OtpDetector.extractOtp("Banco tarjeta 4532 1234 5678 9012"))

        // URLs (both standalone and digits inside URL paths)
        assertNull(OtpDetector.extractOtp("https://banco.com/login/482910"))
        assertNull(OtpDetector.extractOtp("www.google.com/auth/482910"))
        assertNull(OtpDetector.extractOtp("Tu código está en https://app.com/otp/482910"))

        // Cued SMS with phone or URL alongside a real OTP still returns the real OTP
        assertEquals(
            "482910",
            OtpDetector.extractOtp("Banco: tu código es 482910. Dudas al +58 412 5551234"),
        )
        assertEquals(
            "482910",
            OtpDetector.extractOtp("Tu clave de acceso es 482910. Entra a https://app.com/login/999999"),
        )
    }
}
