package me.weishu.kernelsu.ui.util.module

import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.weishu.kernelsu.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShortcutIconTest {
    @Test
    fun fallbackUsesTheStarSuIcon() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fallback = Shortcut.defaultIconBitmap(context)
        val star = checkNotNull(ContextCompat.getDrawable(context, R.mipmap.ic_launcher_default))

        assertTrue(fallback.sameAs(star.toBitmap(fallback.width, fallback.height)))
    }
}
