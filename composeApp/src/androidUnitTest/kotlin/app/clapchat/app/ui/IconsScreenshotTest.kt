package app.clapchat.app.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The whole icon set and every picture on one sheet each, so a change to one icon is seen next to all the
 * others: one stroke, one corner, one soft tone. Icons are drawn at 24 dp (white) and 20 dp (accent).
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w360dp-h1000dp-xhdpi")
class IconsScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun shot(name: String) = rule.onRoot().captureRoboImage("src/androidUnitTest/screenshots/$name.png")

    @OptIn(ExperimentalLayoutApi::class)
    @Test fun iconSheet() {
        rule.setContent {
            ClapchatTheme {
                FlowRow(Modifier.fillMaxWidth().background(Palette.background).padding(8.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icons.all.forEach { (name, icon) ->
                        Column(Modifier.width(52.dp).padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(icon, null, tint = Palette.text, modifier = Modifier.size(24.dp))
                                Spacer(Modifier.width(2.dp))
                                Icon(icon, null, tint = Palette.accent, modifier = Modifier.size(20.dp))
                            }
                            Text(name, style = Type.caption.copy(fontSize = 8.sp), textAlign = TextAlign.Center, maxLines = 1)
                        }
                    }
                }
            }
        }
        shot("icon_sheet")
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Test fun pictureSheet() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            ClapchatTheme {
                Column(Modifier.fillMaxWidth().background(Palette.background).padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        AgentAvatar(size = 48.dp)
                        AgentAvatar(size = 48.dp, asleep = true)
                        AgentAvatar(size = 28.dp)
                        AgentAvatar(size = 18.dp)
                        Icon(Icons.Agent, null, tint = Palette.accent, modifier = Modifier.size(24.dp))
                        Icon(Icons.Agent, null, tint = Palette.text, modifier = Modifier.size(20.dp))
                    }
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(Art.NoProjects, Art.ChatEmpty, Art.Offline, Art.NotSetUp).forEach { EmptyArt(it, width = 160.dp) }
                    }
                }
            }
        }
        rule.mainClock.advanceTimeBy(2_000)
        shot("picture_sheet")
    }
}
