package dev.nightjar.mast.hook.payload.ipc

import org.junit.Test
import kotlin.test.assertEquals

class AppReachTest {
    private val system = 1000
    private val phone = 1001
    private val app = 10_326

    @Test
    fun aLockedUserBlocksEveryProcessEvenWhenTheLookupFindsNothing() {
        assertEquals(AppReach.USER_LOCKED, AppReachRules.decide(system, userUnlocked = false, serviceResolves = false))
        assertEquals(AppReach.USER_LOCKED, AppReachRules.decide(phone, userUnlocked = false, serviceResolves = true))
        assertEquals(AppReach.USER_LOCKED, AppReachRules.decide(app, userUnlocked = false, serviceResolves = null))
    }

    @Test
    fun anUnlockedUserWithAResolvingServiceIsReachable() {
        assertEquals(AppReach.REACHABLE, AppReachRules.decide(system, userUnlocked = true, serviceResolves = true))
        assertEquals(AppReach.REACHABLE, AppReachRules.decide(app, userUnlocked = true, serviceResolves = true))
    }

    @Test
    fun aFailedLookupOrAnUnknownUnlockStateStillTriesTheBind() {
        assertEquals(AppReach.REACHABLE, AppReachRules.decide(app, userUnlocked = true, serviceResolves = null))
        assertEquals(AppReach.REACHABLE, AppReachRules.decide(system, userUnlocked = null, serviceResolves = true))
        assertEquals(AppReach.REACHABLE, AppReachRules.decide(system, userUnlocked = null, serviceResolves = null))
    }

    @Test
    fun aMissingServiceInASystemProcessMeansTheAppIsNotInstalled() {
        // A system UID is never filtered by package visibility.
        assertEquals(AppReach.NOT_INSTALLED, AppReachRules.decide(system, userUnlocked = true, serviceResolves = false))
        assertEquals(AppReach.NOT_INSTALLED, AppReachRules.decide(phone, userUnlocked = true, serviceResolves = false))
        assertEquals(AppReach.NOT_INSTALLED, AppReachRules.decide(9_999, userUnlocked = null, serviceResolves = false))
    }

    @Test
    fun aMissingServiceInANormalAppProcessMeansPackageVisibilityHidesIt() {
        assertEquals(AppReach.HIDDEN_BY_VISIBILITY, AppReachRules.decide(10_000, userUnlocked = true, serviceResolves = false))
        assertEquals(AppReach.HIDDEN_BY_VISIBILITY, AppReachRules.decide(app, userUnlocked = null, serviceResolves = false))
    }

    @Test
    fun theSystemServerGetsItsNameWhenAndroidGivesNone() {
        // Application.getProcessName() is empty in the system server. The app refuses an empty name.
        assertEquals("system_server", ProcessNameRules.resolve(listOf("", null), uid = 1000))
        assertEquals("system_server", ProcessNameRules.resolve(listOf("  ", ""), uid = 1000))
    }

    @Test
    fun aNameFromAndroidWinsAndAnOtherUidKeepsAnEmptyName() {
        assertEquals("com.oplus.subsys", ProcessNameRules.resolve(listOf("com.oplus.subsys"), uid = 1000))
        assertEquals("com.android.phone", ProcessNameRules.resolve(listOf("", "com.android.phone"), uid = 1001))
        assertEquals("", ProcessNameRules.resolve(listOf(null, ""), uid = 1001))
        assertEquals("", ProcessNameRules.resolve(emptyList(), uid = 10_326))
    }
}
