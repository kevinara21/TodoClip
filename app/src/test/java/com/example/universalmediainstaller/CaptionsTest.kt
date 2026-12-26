package com.example.universalmediainstaller

import com.example.universalmediainstaller.core.Captions.compose
import org.junit.Assert.assertEquals
import org.junit.Test

class CaptionsTest {
    @Test fun textsAreNotRepeated() {
        assertEquals("Mi título\n\nDe qué va\n\nCanal", compose("Mi título", "De qué va", "Canal"))
        assertEquals("Lluvia en Piura #lluvia #piura\n\nana", compose("Lluvia en  Piura #llu...", "Lluvia en Piura #lluvia #piura", "ana"))
        assertEquals("Hola\n\nana", compose("Video by ana", "Hola", "ana"))
        assertEquals("Hola", compose("4.7K views · 93 reactions | Hola", "Hola", ""))
        assertEquals("Video by ana", compose("Video by ana", "", ""))
        assertEquals("", compose("", "", ""))
    }
}
