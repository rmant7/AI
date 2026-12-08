package ai.localstudio.app

import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The travel guide opens: the bundled city data parses on the device, the
 * city picker and example questions are filled in, and the model status row
 * says something (no model is downloaded on CI, so it offers the download).
 */
@RunWith(AndroidJUnit4::class)
class TravelGuideScreenTest {

    @Test
    fun the_travel_guide_opens_with_its_cities() {
        ActivityScenario.launch(TravelGuideActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val city = activity.findViewById<TextView>(R.id.travelCityInput).text.toString()
                assertTrue("no city selected", city.isNotBlank())
                val examples = activity.findViewById<com.google.android.material.chip.ChipGroup>(R.id.travelExamples).childCount
                assertEquals(4, examples)
                assertTrue("ask button disabled", activity.findViewById<View>(R.id.travelAskButton).isEnabled)
                val status = activity.findViewById<TextView>(R.id.travelModelStatus).text.toString()
                assertTrue("empty model status", status.isNotBlank())
            }
        }
    }
}
