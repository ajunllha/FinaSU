package me.weishu.kernelsu.ui.component.bottombar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BottomBarBadgeTest {
    @Test
    fun `superuser destination shows the superuser count`() {
        val state = NavigationBadgeState(superuserCount = 3)

        val badge = badgeFor(BottomBarDestination.SuperUser, state)

        assertEquals(NavBadge(3, BadgeTone.Accent), badge)
    }

    @Test
    fun `superuser destination has no badge when the count is zero`() {
        val state = NavigationBadgeState(superuserCount = 0, moduleEnabledCount = 4)

        assertNull(badgeFor(BottomBarDestination.SuperUser, state))
    }

    @Test
    fun `terminal destination never shows a badge`() {
        val state = NavigationBadgeState(
            superuserCount = 3,
            pluginEnabledCount = 3,
            moduleEnabledCount = 4,
            moduleUpdatableCount = 1,
        )

        assertNull(badgeFor(BottomBarDestination.Terminal, state))
    }

    @Test
    fun `home and setting destinations never show a badge`() {
        val state = NavigationBadgeState(
            superuserCount = 3,
            moduleEnabledCount = 4,
            moduleUpdatableCount = 1,
        )

        assertNull(badgeFor(BottomBarDestination.Home, state))
        assertNull(badgeFor(BottomBarDestination.Setting, state))
    }

    @Test
    fun `plugin count does not change the module badge`() {
        val state = NavigationBadgeState(
            pluginEnabledCount = 3,
            moduleEnabledCount = 4,
            moduleUpdatableCount = 1,
        )

        assertEquals(
            NavBadge(1, BadgeTone.Alert),
            badgeFor(BottomBarDestination.Module, state),
        )
    }

    @Test
    fun `module destination shows the enabled count when nothing is updatable`() {
        val state = NavigationBadgeState(moduleEnabledCount = 4)

        assertEquals(
            NavBadge(4, BadgeTone.Accent),
            badgeFor(BottomBarDestination.Module, state),
        )
    }

    @Test
    fun `module destination has no badge when every module is disabled`() {
        val state = NavigationBadgeState(moduleEnabledCount = 0)

        assertNull(badgeFor(BottomBarDestination.Module, state))
    }
}
