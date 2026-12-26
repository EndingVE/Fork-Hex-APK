package ly.anoma.hex.speech

import org.junit.Assert.assertEquals
import org.junit.Test

class SpokenPunctuationEsTest {
    @Test fun explicitSpanishAndEnglishCommandsIgnoreGlobalFollowers() {
        assertEquals("Hola, qué tal", SpokenPunctuation.format("Hola coma qué tal", "es"))
        assertEquals(
            "¿qué hora es?",
            SpokenPunctuation.format("Abrir interrogación qué hora es cerrar interrogación", "es"),
        )
        assertEquals(
            "¿Qué hora es?",
            SpokenText.style(
                "Abrir interrogación qué hora es cerrar interrogación",
                LocalFormat.Prose,
                "es",
                punctuation = true,
            ),
        )
        assertEquals(
            "“es genial”",
            SpokenPunctuation.format("Abrir comillas es genial cerrar comillas", "es"),
        )
        assertEquals("Lista: leche y pan", SpokenPunctuation.format("Lista dos puntos leche y pan", "es"))
        assertEquals("¿Es este?", SpokenPunctuation.format("¿Es este cerrar interrogación", "es"))
        assertEquals("¡La misma!", SpokenPunctuation.format("¡La misma cerrar exclamación", "es"))
        assertEquals("¿El otro?", SpokenPunctuation.format("¿El otro cerrar interrogación", "es"))
        assertEquals("¡El último!", SpokenPunctuation.format("¡El último cerrar exclamación", "es"))

        assertEquals(
            "Hello, is this working",
            SpokenPunctuation.format("Hello comma is this working", "en"),
        )
        assertEquals(
            "“are you sure”",
            SpokenPunctuation.format("Open quote are you sure close quote", "en"),
        )
    }

    @Test fun spanishNounAndNumericGuardsRemainIntact() {
        for (prose in listOf(
            "el punto",
            "un coma",
            "dos coma cinco",
            "punto medio",
            "a dos puntos",
        )) {
            assertEquals(prose, SpokenPunctuation.format(prose, "es"))
        }
    }

    @Test fun explicitMultiWordCommandsWorkBeforeFormerFollowerWords() {
        assertEquals("hola; es verdad", SpokenPunctuation.format("hola punto y coma es verdad", "es"))
        assertEquals("Hola.\n\nEs otro párrafo", SpokenPunctuation.format("Hola punto y aparte es otro párrafo", "es"))
        assertEquals("Hello; is it?", SpokenPunctuation.format("Hello semicolon is it question mark", "en"))
    }

    @Test fun dosPuntosArrobaAndForeignNounGuardsStayProse() {
        for (prose in listOf(
            "necesito dos puntos para aprobar",
            "sacó dos puntos en el examen",
            "conseguir dos puntos es clave",
            "falta dos puntos de ventaja",
        )) {
            assertEquals(prose, SpokenPunctuation.format(prose, "es"))
        }
        assertEquals("Lista: leche y pan", SpokenPunctuation.format("Lista dos puntos leche y pan", "es"))

        for (prose in listOf(
            "símbolo arroba de",
            "tecla arroba es importante",
            "pon el símbolo arroba aquí",
            "escribe arroba de nuevo",
        )) {
            assertEquals(prose, SpokenPunctuation.format(prose, "es"))
        }
        assertEquals("usuario juan@hex", SpokenPunctuation.format("usuario juan arroba hex", "es"))

        assertEquals("Wir treffen uns punkt zehn Uhr", SpokenPunctuation.format("Wir treffen uns punkt zehn Uhr", "de"))
        assertEquals("Das war punkt ist wichtig", SpokenPunctuation.format("Das war punkt ist wichtig", "de"))
        assertEquals("Ich komme morgen. Bis bald", SpokenPunctuation.format("Ich komme morgen punkt Bis bald", "de"))
        assertEquals("Falei ponto Principal", SpokenPunctuation.format("Falei ponto Principal", "pt"))
        assertEquals("Cheguei ponto Alto", SpokenPunctuation.format("Cheguei ponto Alto", "pt"))
        assertEquals("Falei ponto De vista", SpokenPunctuation.format("Falei ponto De vista", "pt"))
        assertEquals("Eu chego amanhã. Obrigado", SpokenPunctuation.format("Eu chego amanhã ponto Obrigado", "pt"))

        for (prose in listOf(
            "escribe arroba tecla",
            "escribe arroba símbolo",
            "escribe arroba carácter",
            "escribe arroba letra",
        )) {
            assertEquals(prose, SpokenPunctuation.format(prose, "es"))
        }
        for (prose in listOf(
            "escreve arroba símbolo",
            "digita arroba tecla",
            "use arroba sinal",
            "escreve arroba caractere",
        )) {
            assertEquals(prose, SpokenPunctuation.format(prose, "pt"))
        }
        assertEquals("símbolo arroba de", SpokenPunctuation.format("símbolo arroba de", "pt"))
        assertEquals("usuario joao@hex", SpokenPunctuation.format("usuario joao arroba hex", "pt"))
    }
}
