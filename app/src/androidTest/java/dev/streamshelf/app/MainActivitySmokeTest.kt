package dev.streamshelf.app

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.hasErrorText
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MainActivitySmokeTest {
    @Test fun downloadLibraryAndSettingsTabsWork() {
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.downloadButton)).check(matches(isDisplayed()))
            onView(withId(R.id.tabLibrary)).perform(click())
            onView(withId(R.id.libraryCount)).check(matches(isDisplayed()))
            onView(withId(R.id.tabSettings)).perform(click())
            onView(withId(R.id.appSystemSettingsButton)).check(matches(isDisplayed()))
            onView(withId(R.id.skipSecondsSpinner)).check(matches(isDisplayed()))
            onView(withId(R.id.tabDownload)).perform(click())
            onView(withId(R.id.timeRangeCheckbox)).check(matches(isDisplayed()))
        }
    }

    @Test fun invalidUrlIsRejectedWithoutStartingDownload() {
        ActivityScenario.launch(MainActivity::class.java).use {
            onView(withId(R.id.urlInput)).perform(
                replaceText("not a web address"), closeSoftKeyboard()
            )
            onView(withId(R.id.downloadButton)).perform(scrollTo(), click())
            onView(withId(R.id.urlInput)).check(matches(
                hasErrorText("http 또는 https 영상 주소를 입력해 주세요")
            ))
        }
    }
}
