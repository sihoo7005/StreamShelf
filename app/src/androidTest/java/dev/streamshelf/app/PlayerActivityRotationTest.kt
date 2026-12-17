package dev.streamshelf.app

import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.media3.ui.PlayerView
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlayerActivityRotationTest {
    @Test fun rotatingKeepsPlayerAndHidesLandscapeChrome() {
        val app = ApplicationProvider.getApplicationContext<android.content.Context>()
        val intent = Intent(app, PlayerActivity::class.java).apply {
            data = Uri.parse("file:///data/local/tmp/nonexistent.mp4")
        }
        ActivityScenario.launch<PlayerActivity>(intent).use { scenario ->
            var original: androidx.media3.common.Player? = null
            scenario.onActivity {
                original = it.findViewById<PlayerView>(R.id.playerView).player
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
            androidx.test.espresso.Espresso.onView(
                androidx.test.espresso.matcher.ViewMatchers.withId(R.id.playerTitle)
            ).check(androidx.test.espresso.assertion.ViewAssertions.matches(
                androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility(
                    androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE)))
            scenario.onActivity {
                assertSame(original, it.findViewById<PlayerView>(R.id.playerView).player)
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            androidx.test.espresso.Espresso.onView(
                androidx.test.espresso.matcher.ViewMatchers.withId(R.id.speedRow)
            ).check(androidx.test.espresso.assertion.ViewAssertions.matches(
                androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility(
                    androidx.test.espresso.matcher.ViewMatchers.Visibility.VISIBLE)))
        }
    }
}
