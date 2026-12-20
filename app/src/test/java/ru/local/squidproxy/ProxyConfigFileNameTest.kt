package ru.local.squidproxy

import org.junit.Assert.assertEquals
import org.junit.Test

class ProxyConfigFileNameTest {
    @Test
    fun usesTheProfileNameWithJsonExtension() {
        assertEquals("Домашний профиль.json", proxyConfigFileName(" Домашний профиль "))
    }

    @Test
    fun replacesCharactersThatCannotAppearInFileNames() {
        assertEquals("Работа_личное.json", proxyConfigFileName("Работа/личное"))
    }
}
