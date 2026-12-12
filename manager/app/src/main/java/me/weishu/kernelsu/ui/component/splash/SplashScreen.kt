package me.weishu.kernelsu.ui.component.splash

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.weishu.kernelsu.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

private const val EXIT_DURATION_MS = 360

/** StarSU 启动动画版本：A 星轨照片+流星，B 拼图图标+文字。改这里切换。 */
enum class EasySuSplashVariant { A_STAR_TRAILS, B_COLLAGE_ICON }

object EasySuSplashConfig {
    val variant: EasySuSplashVariant = EasySuSplashVariant.A_STAR_TRAILS
}

@Composable
fun SplashScreen(
    isReady: Boolean,
    minDurationMs: Long = 1050L,
    onDismissed: () -> Unit = {},
) {
    var exitTriggered by remember { mutableStateOf(false) }
    var splashDismissed by remember { mutableStateOf(false) }
    val currentOnDismissed by rememberUpdatedState(onDismissed)

    LaunchedEffect(isReady) {
        if (isReady) {
            delay(minDurationMs.milliseconds)
            exitTriggered = true
            delay((EXIT_DURATION_MS.toLong() + 20L).milliseconds)
            splashDismissed = true
            currentOnDismissed()
        }
    }

    if (splashDismissed) return

    AnimatedVisibility(
        visible = !exitTriggered,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(EXIT_DURATION_MS, easing = FastOutSlowInEasing)) +
            scaleOut(
                targetScale = 1.05f,
                animationSpec = tween(EXIT_DURATION_MS, easing = FastOutSlowInEasing),
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {},
        ) {
            when (EasySuSplashConfig.variant) {
                EasySuSplashVariant.A_STAR_TRAILS -> SplashVariantA()
                EasySuSplashVariant.B_COLLAGE_ICON -> SplashVariantB()
            }
        }
    }
}

/** A：星轨照片全屏缓慢缩放 + 星光闪烁 + 流星划过 + StarSU/by kaer 淡入。 */
@Composable
private fun SplashVariantA() {
    val bgScale = remember { Animatable(1.14f) }
    val textAlpha = remember { Animatable(0f) }
    val textRise = remember { Animatable(28f) }
    LaunchedEffect(Unit) {
        launch { bgScale.animateTo(1.02f, tween(1500, easing = FastOutSlowInEasing)) }
        launch {
            delay(350.milliseconds)
            launch { textAlpha.animateTo(1f, tween(600, easing = FastOutSlowInEasing)) }
            textRise.animateTo(0f, tween(600, easing = FastOutSlowInEasing))
        }
    }
    val transition = rememberInfiniteTransition(label = "splash_a")
    val twinkle by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(1600, easing = LinearEasing), RepeatMode.Restart),
        label = "twinkle",
    )
    val meteor by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1400, easing = LinearEasing), RepeatMode.Restart),
        label = "meteor",
    )
    val stars = remember {
        val random = Random(42)
        List(90) { Triple(random.nextFloat(), random.nextFloat(), random.nextFloat()) }
    }

    Box(modifier = Modifier.fillMaxSize().background(Color(0xFF06122E))) {
        Image(
            painter = painterResource(R.drawable.easysu_page_bg_1),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { scaleX = bgScale.value; scaleY = bgScale.value },
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color(0xFF06122E).copy(alpha = 0.55f)),
                    ),
                ),
        )
        Canvas(modifier = Modifier.fillMaxSize()) {
            stars.forEachIndexed { index, (x, y, phase) ->
                val alpha = 0.25f + 0.75f * ((sin(twinkle + phase * 6.28f + index) + 1f) / 2f)
                drawCircle(
                    color = Color.White.copy(alpha = alpha),
                    radius = 1.2f + phase * 1.8f,
                    center = Offset(x * size.width, y * size.height),
                )
            }
            // 流星：右上向左下划过，带渐变尾巴
            if (meteor in 0.15f..0.75f) {
                val p = (meteor - 0.15f) / 0.6f
                val head = Offset(
                    size.width * (0.95f - 0.65f * p),
                    size.height * (0.08f + 0.38f * p),
                )
                val tail = Offset(head.x + size.width * 0.22f, head.y - size.height * 0.13f)
                drawLine(
                    brush = Brush.linearGradient(
                        listOf(Color.White, Color.Transparent),
                        start = head,
                        end = tail,
                    ),
                    start = head,
                    end = tail,
                    strokeWidth = 3.5f,
                )
                drawCircle(Color.White, radius = 4f, center = head)
            }
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(bottom = 72.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Bottom,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.graphicsLayer {
                    alpha = textAlpha.value
                    translationY = textRise.value
                },
            ) {
                Text(
                    text = stringResource(id = R.string.app_name),
                    color = Color.White,
                    fontSize = 34.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "by kaer",
                    color = Color.White.copy(alpha = 0.65f),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

/** B：深紫渐变底 + 拼图图标缩放淡入 + StarSU/by kaer 文字上浮。 */
@Composable
private fun SplashVariantB() {
    var contentVisible by remember { mutableStateOf(false) }
    val logoScale = remember { Animatable(0.6f) }
    val logoAlpha = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        contentVisible = true
        launch { logoAlpha.animateTo(1f, tween(420, easing = FastOutSlowInEasing)) }
        launch {
            logoScale.animateTo(
                targetValue = 1f,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioLowBouncy,
                    stiffness = Spring.StiffnessLow,
                ),
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF2A1745), Color(0xFF4B2A72), Color(0xFF7A4A9E)),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(vertical = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Spacer(modifier = Modifier.height(16.dp))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Image(
                    painter = painterResource(R.drawable.easysu_splash),
                    contentDescription = stringResource(id = R.string.app_name),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .graphicsLayer {
                            scaleX = logoScale.value
                            scaleY = logoScale.value
                            alpha = logoAlpha.value
                        }
                        .size(132.dp)
                        .shadow(18.dp, shape = RoundedCornerShape(32.dp), clip = false)
                        .clip(RoundedCornerShape(32.dp)),
                )
                Spacer(modifier = Modifier.height(24.dp))
                AnimatedVisibility(
                    visible = contentVisible,
                    enter = fadeIn(tween(450, delayMillis = 260, easing = FastOutSlowInEasing)) +
                        slideInVertically(
                            animationSpec = tween(450, delayMillis = 260, easing = FastOutSlowInEasing),
                        ) { it / 3 },
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = stringResource(id = R.string.app_name),
                            color = Color.White,
                            fontSize = 30.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.sp,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "by kaer",
                            color = Color.White.copy(alpha = 0.65f),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
            AnimatedVisibility(
                visible = contentVisible,
                enter = fadeIn(tween(450, delayMillis = 420, easing = FastOutSlowInEasing)),
            ) {
                Text(
                    text = "StarSU",
                    color = Color.White.copy(alpha = 0.35f),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}
