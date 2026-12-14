package me.weishu.kernelsu.ui.component.security

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.security.MessageDigest
import me.weishu.kernelsu.R

/** StarSU 离线卡密：一机一码。机器码由设备 ID 派生，激活码与机器码绑定。 */
object CardKey {
    private const val PREFS = "card_key"
    private const val KEY_ACTIVATED = "activated_code"

    // 密钥分段倒序存放，运行时拼回
    private val parts = listOf("bf22d1d8", "f3899afd", "91473f7c", "c295f5cf")

    private fun secret(): String = parts.joinToString("") { it.reversed() }

    private fun sha256(text: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

    private val alphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"

    private fun encode(bytes: ByteArray, length: Int): String {
        val sb = StringBuilder()
        var i = 0
        while (sb.length < length) {
            sb.append(alphabet[(bytes[i % bytes.size].toInt() and 0xFF) % alphabet.length])
            i++
        }
        return sb.toString()
    }

    fun machineCode(context: Context): String {
        val androidId = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID,
        ) ?: "unknown"
        val raw = encode(sha256("starsu-machine:$androidId"), 8)
        return "STAR-${raw.substring(0, 4)}-${raw.substring(4, 8)}"
    }

    fun expectedCode(machineCode: String): String {
        val raw = encode(sha256("starsu-activate:${secret()}:$machineCode"), 12)
        return "${raw.substring(0, 4)}-${raw.substring(4, 8)}-${raw.substring(8, 12)}"
    }

    fun normalize(code: String): String =
        code.uppercase().filter { it.isLetterOrDigit() }

    fun isActivated(context: Context): Boolean {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVATED, null) ?: return false
        return normalize(saved) == normalize(expectedCode(machineCode(context)))
    }

    fun activate(context: Context, code: String): Boolean {
        if (normalize(code) != normalize(expectedCode(machineCode(context)))) return false
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_ACTIVATED, code.trim()).apply()
        return true
    }
}

@Composable
fun CardKeyGate(onActivated: () -> Unit) {
    val context = LocalContext.current
    val machine = remember { CardKey.machineCode(context) }
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var success by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B1026))
            .pointerInput(Unit) {},
    ) {
        Image(
            painter = painterResource(R.drawable.easysu_page_bg_1),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0x660B1026), Color(0xCC0B1026)),
                    ),
                ),
        )
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Image(
                painter = painterResource(R.mipmap.ic_launcher_default),
                contentDescription = null,
                modifier = Modifier
                    .size(84.dp)
                    .clip(RoundedCornerShape(20.dp)),
            )
            Spacer(Modifier.height(16.dp))
            Text("StarSU", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
            Text("by kaer", color = Color(0xFFB9C8E8), fontSize = 14.sp)
            Spacer(Modifier.height(28.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .background(Color(0xCC101A38))
                    .padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "输入卡密激活",
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(14.dp))
                Text("你的机器码", color = Color(0xFF9FB2D8), fontSize = 13.sp)
                Text(
                    machine,
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                TextButton(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("machine", machine))
                    Toast.makeText(context, "机器码已复制", Toast.LENGTH_SHORT).show()
                }) {
                    Text("复制机器码", color = Color(0xFF7FB2FF))
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it; error = null },
                    placeholder = { Text("XXXX-XXXX-XXXX", color = Color(0xFF7E8FB5)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = Color(0xFF4D8DFF),
                        unfocusedBorderColor = Color(0xFF3A4A73),
                        cursorColor = Color(0xFF7FB2FF),
                    ),
                )
                if (error != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(error!!, color = Color(0xFFFF8A8A), fontSize = 13.sp)
                }
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = {
                        if (CardKey.activate(context, input)) {
                            success = true
                            onActivated()
                        } else {
                            error = "卡密不对，检查一下再输"
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (success) Color(0xFF2FBF71) else Color(0xFF2F6BFF),
                    ),
                ) {
                    Text(
                        if (success) "激活成功 ✓" else "激活",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    "把机器码发给 kaer，拿到激活码填进来",
                    color = Color(0xFF9FB2D8),
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
