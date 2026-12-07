package io.github.ccch1mneyyy.dsh_app.launch

import io.github.ccch1mneyyy.dsh_app.icons.LauncherIcons
import org.junit.Assert.assertEquals
import org.junit.Test

class LaunchThemesHostTest {
    @Test
    fun readingIconsDoNotSelectADifferentDshSplashIcon() {
        for (id in listOf("ic_launcher", "launcher1", "launcher6")) {
            assertEquals(LaunchThemes.BLANK, LaunchThemes.next(null, false) { id })
        }
    }

    @Test
    fun dshIconsAndCustomLaunchBackgroundRetainTheirThemes() {
        for (id in LauncherIcons.variants) {
            assertEquals(LaunchThemes.forIcon(id), LaunchThemes.next(null, false) { id })
        }
        assertEquals(LaunchThemes.WHITE,
            LaunchThemes.next(LaunchThemes.Custom("white", null), true) { "launcher1" })
    }
}
