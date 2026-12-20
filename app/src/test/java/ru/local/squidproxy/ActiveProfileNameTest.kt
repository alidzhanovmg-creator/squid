package ru.local.squidproxy

import org.junit.Assert.assertEquals
import org.junit.Test

class ActiveProfileNameTest {
    @Test
    fun infersTheProfileMatchingSavedProxySettings() {
        val settings = ProxySettings(host = "proxy.example", port = 3128)
        val saved = SavedSettings(
            proxy = settings,
            profiles = listOf(ProxyProfile("Work", settings))
        )

        assertEquals("Work", saved.resolveActiveProfileName())
    }

    @Test
    fun explicitActiveProfileTakesPriorityOverMatchingProfiles() {
        val settings = ProxySettings(host = "proxy.example", port = 3128)
        val saved = SavedSettings(
            proxy = settings,
            profiles = listOf(
                ProxyProfile("Work", settings),
                ProxyProfile("Personal", settings)
            ),
            activeProfileName = "personal"
        )

        assertEquals("Personal", saved.resolveActiveProfileName())
    }
}
