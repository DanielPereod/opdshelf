package io.github.danielpereod.opdshelf.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateTest {
    private val app = "io.github.danielpereod.opdshelf"

    @Test
    fun offersOnlyNewerBuildsOfTheSameApp() {
        assertTrue(isNewer(OfferedApp(1_500_000, "2026.12.04", app), 1_400_000, app))
        assertFalse(isNewer(OfferedApp(1_400_000, "", app), 1_400_000, app))
        assertFalse(isNewer(OfferedApp(1_300_000, "", app), 1_400_000, app))
        // The test app and the real one are different apps: one never updates the other
        assertFalse(isNewer(OfferedApp(1_500_000, "", "$app.test"), 1_400_000, app))
        assertFalse(isNewer(OfferedApp(1_500_000, "", app), 1_400_000, "$app.test"))
        // A server that does not say the package
        assertTrue(isNewer(OfferedApp(1_500_000), 1_400_000, app))
        // Unknown version, or a development build
        assertFalse(isNewer(OfferedApp(null), 1_400_000, app))
        assertFalse(isNewer(null, 1_400_000, app))
        assertFalse(isNewer(OfferedApp(1_500_000), 1, app))
    }

    @Test
    fun laterWaitsSomeDays() {
        val day = 24 * 60 * 60 * 1000L
        val now = 100 * day
        assertTrue(shouldAsk(0, now))
        assertFalse(shouldAsk(now - day, now))
        assertTrue(shouldAsk(now - 4 * day, now))
        // A clock put back does not silence it for good
        assertTrue(shouldAsk(now + day, now))
    }

    @Test
    fun readsTheServersVersions() {
        val versions = json.decodeFromString(
            AppVersions.serializer(),
            """{"koreader":{"version":202612041200},"android":{"version":1745123,"name":"2026.12.04-beta.abc1234","package":"$app"}}""",
        )
        assertEquals(OfferedApp(1745123, "2026.12.04-beta.abc1234", app), versions.android)
        assertEquals(OfferedApp(null), json.decodeFromString(AppVersions.serializer(), """{"android":{"version":null}}""").android)
        assertEquals(null, json.decodeFromString(AppVersions.serializer(), """{"koreader":{"version":1}}""").android)
    }
}
