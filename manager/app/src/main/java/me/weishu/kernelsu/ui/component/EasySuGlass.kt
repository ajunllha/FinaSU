package me.weishu.kernelsu.ui.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.paint
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.weishu.kernelsu.R
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.delay

/**
 * StarSU star-trail night theme: deep-blue glass over the user's
 * star-trail photo, violet -> pink accents. Token names kept stable.
 */
object EasySuGlass {
    val Cream = Color(0xFF061233)
    val Lavender = Color(0xFF0A1E52)
    val CardWhite = Color(0x2E16306E)
    val Ink = Color(0xFFFFFFFF)
    val Muted = Color(0xFFB9C8F2)
    val Violet = Color(0xFF8B5CF6)
    val Pink = Color(0xFFEC7FB8)
    val SoftBorder = Color(0x4D8CAAFF)

    val gradient: Brush
        get() = Brush.linearGradient(listOf(Violet, Pink))

    val backgroundBrush: Brush
        get() = Brush.verticalGradient(listOf(Cream, Lavender))

    val borderBrush: Brush
        get() = Brush.linearGradient(
            listOf(Violet.copy(alpha = 0.7f), Pink.copy(alpha = 0.55f))
        )

    val cardShape = RoundedCornerShape(28.dp)
    val capsuleShape = RoundedCornerShape(999.dp)
}

/**
 * Per-page photos: five pictures shuffled once per app launch and dealt to
 * the five main pages (home / superuser / module / terminal / settings)
 * without repeats. MainScreen remembers the shuffle and provides each
 * page's drawable through [LocalEasySuPageBackground].
 */
val EasySuPageBackgrounds = listOf(
    R.drawable.easysu_page_bg_1, // deep-blue star trails
    R.drawable.easysu_page_bg_2, // milky way + meteors outside the window
    R.drawable.easysu_page_bg_3, // black, "No one can replace you"
    R.drawable.easysu_page_bg_4, // black-and-white milky way with text
    R.drawable.easysu_page_bg_5, // black, "Connection Lost"
)

val LocalEasySuPageBackground = staticCompositionLocalOf { R.drawable.easysu_banner }

/** Shuffled once per process (app launch), dealt to pages by ordinal modulo. */
val EasySuShuffledBackgrounds: List<Int> by lazy { EasySuPageBackgrounds.shuffled() }

/** Photos carrying baked-in text: show whole (Fit on black), never Crop. */
val EasySuTextBackgrounds = setOf(
    R.drawable.easysu_page_bg_3,
    R.drawable.easysu_page_bg_4,
    R.drawable.easysu_page_bg_5,
)

/** Full-page photo background with a dark scrim so text stays readable. */
@Composable
fun EasySuPageBackground(modifier: Modifier = Modifier) {
    val resId = LocalEasySuPageBackground.current
    val isTextPhoto = resId in EasySuTextBackgrounds
    Box(modifier.fillMaxSize().background(Color.Black)) {
        Image(
            painter = painterResource(resId),
            contentDescription = null,
            contentScale = if (isTextPhoto) ContentScale.Fit else ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFF04102E).copy(alpha = 0.62f),
                        Color(0xFF04102E).copy(alpha = 0.45f),
                        Color(0xFF04102E).copy(alpha = 0.72f),
                    )
                )
            )
        )
    }
}

/** Staggered fade + rise entrance. */
@Composable
fun Modifier.easySuEntrance(index: Int = 0): Modifier {
    val progress = remember(index) { Animatable(0f) }
    LaunchedEffect(index) {
        delay((index * 70).toLong())
        progress.animateTo(1f, tween(520, easing = FastOutSlowInEasing))
    }
    return this.graphicsLayer {
        alpha = progress.value
        translationY = (1f - progress.value) * 36f
        scaleX = 0.97f + 0.03f * progress.value
        scaleY = 0.97f + 0.03f * progress.value
    }
}

/** Violet -> pink gradient border, used around the dark terminal panel. */
fun Modifier.easySuGradientBorder(shape: RoundedCornerShape): Modifier =
    this.border(1.4.dp, EasySuGlass.borderBrush, shape)

/**
 * Seaside anime photo card background: user's seaside picture (different
 * crops per card) under a dark gradient scrim, hairline bright border and
 * soft shadow. Apply to a transparent Surface/AppCard.
 */
@Composable
fun Modifier.easySuSeaCard(
    resId: Int,
    shape: RoundedCornerShape,
    scrimTop: Float = 0.10f,
    scrimBottom: Float = 0.42f,
    photoAlpha: Float = 1f,
): Modifier =
    this
        .shadow(
            16.dp, shape, clip = false,
            ambientColor = Color(0xFF0B3B6E).copy(alpha = 0.45f),
            spotColor = EasySuGlass.Violet.copy(alpha = 0.30f),
        )
        .clip(shape)
        .paint(painterResource(resId), contentScale = ContentScale.Crop, alpha = photoAlpha)
        .background(
            Brush.verticalGradient(
                listOf(
                    Color(0xFF04102E).copy(alpha = scrimTop),
                    Color(0xFF04102E).copy(alpha = scrimBottom),
                )
            )
        )
        .border(1.dp, Color.White.copy(alpha = 0.35f), shape)

/** Deep-blue translucent glass card with hairline starlight border. */
@Composable
fun EasySuGlassCard(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 28.dp,
    contentPadding: Dp = 18.dp,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(cornerRadius)
    Box(
        modifier = modifier
            .shadow(
                14.dp, shape, clip = false,
                ambientColor = Color(0xFF1D4ED8).copy(alpha = 0.35f),
                spotColor = EasySuGlass.Violet.copy(alpha = 0.30f),
            )
            .clip(shape)
            .background(EasySuGlass.CardWhite)
            .border(1.dp, EasySuGlass.SoftBorder, shape)
            .padding(contentPadding)
    ) { content() }
}

/**
 * Animated star-trail background: slow Ken Burns pan/zoom (18s round trip)
 * on the user's photo, twinkling star overlay and an occasional meteor.
 * Pure graphicsLayer + Canvas, no per-frame allocations beyond draw.
 */
@Composable
fun EasySuAnimatedBackground(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "easysu-bg")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(18_000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "kenburns",
    )
    val twinkle by transition.animateFloat(
        initialValue = 0f,
        targetValue = (Math.PI * 2).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(4_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "twinkle",
    )
    val stars = remember {
        val rnd = Random(7)
        List(90) { Triple(rnd.nextFloat(), rnd.nextFloat(), rnd.nextFloat() * 6.28f) }
    }
    val resId = LocalEasySuPageBackground.current
    val isTextPhoto = resId in EasySuTextBackgrounds
    Box(modifier.clip(RoundedCornerShape(0.dp)).background(Color.Black)) {
        Image(
            painter = painterResource(resId),
            contentDescription = null,
            contentScale = if (isTextPhoto) ContentScale.Fit else ContentScale.Crop,
            modifier = Modifier
                .matchParentSize()
                .graphicsLayer {
                    // Floor stays >1 and pan stays inside the overscan
                    // margin, so edges never show. Text photos don't move.
                    val scale = if (isTextPhoto) 1f else 1.16f - 0.08f * phase
                    scaleX = scale
                    scaleY = scale
                    translationX = if (isTextPhoto) 0f else (phase - 0.5f) * 16f
                    translationY = if (isTextPhoto) 0f else (0.5f - phase) * 8f
                },
        )
        Canvas(Modifier.matchParentSize()) {
            stars.forEach { (x, y, p) ->
                val a = 0.25f + 0.75f * kotlin.math.abs(sin(twinkle + p))
                drawCircle(
                    color = Color.White.copy(alpha = a * 0.85f),
                    radius = 1.6f + a * 1.4f,
                    center = Offset(x * size.width, y * size.height),
                )
            }
            // Meteor sweeping across roughly every other twinkle cycle.
            val mt = (twinkle / (Math.PI * 2).toFloat() * 2f) % 1f
            if (mt < 0.5f) {
                val mx = size.width * (0.15f + mt * 1.3f)
                val my = size.height * (0.08f + mt * 0.55f)
                for (k in 0 until 12) {
                    drawLine(
                        color = Color(0xFFC8E1FF).copy(alpha = (0.9f - k * 0.07f).coerceAtLeast(0f)),
                        start = Offset(mx - k * 16f, my - k * 5.5f),
                        end = Offset(mx - (k + 1) * 16f, my - (k + 1) * 5.5f),
                        strokeWidth = 3f,
                    )
                }
            }
        }
    }
}

/** Home hero: animated star-trail photo with white title. */
@Composable
fun EasySuHero(modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(32.dp)
    Box(
        modifier = modifier
            .easySuEntrance(0)
            .shadow(
                18.dp, shape, clip = false,
                ambientColor = Color(0xFF1D4ED8).copy(alpha = 0.45f),
                spotColor = EasySuGlass.Violet.copy(alpha = 0.35f),
            )
            .clip(shape)
            .border(1.dp, Color.White.copy(alpha = 0.28f), shape)
    ) {
        EasySuAnimatedBackground(Modifier.matchParentSize())
        Box(
            Modifier.matchParentSize().background(
                Brush.horizontalGradient(
                    listOf(
                        Color(0xFF04102E).copy(alpha = 0.68f),
                        Color.Transparent,
                    )
                )
            )
        )
        Column(Modifier.padding(horizontal = 22.dp, vertical = 20.dp)) {
            Text(
                text = "StarSU",
                color = Color.White,
                fontSize = 34.sp,
                fontWeight = FontWeight.Black,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "by kaer",
                color = EasySuGlass.Muted,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(12.dp))
            Box(
                Modifier
                    .clip(EasySuGlass.capsuleShape)
                    .background(EasySuGlass.gradient)
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text(
                    text = "StarSU",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}
