package com.taocrypt.micmask.ui2

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.taocrypt.micmask.tr
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog
import kotlin.math.roundToInt

/** 按 [step] 取整（0.1 / 0.5 …），避免 0.30000001 这类浮点尾巴 */
internal fun snapTo(v: Float, step: Float): Float = ((v / step).roundToInt() * step).let { (it * 1000f).roundToInt() / 1000f }

/** 半音 / dB 的显示：整数不带小数，否则 1 位（0.5 步长也是 1 位） */
internal fun fmtSigned(v: Float): String {
    val r = (v * 10f).roundToInt() / 10f
    val s = if (r == r.roundToInt().toFloat()) r.roundToInt().toString() else "%.1f".format(r)
    return if (r > 0f) "+$s" else s
}

/**
 * 点数值直接输入（第 6 轮）：音高、音调、文件变调、音量增益共用。输入按 [step] 取整并限制在 [min]..[max]；
 * 非法输入不关闭对话框，提示范围。
 */
@Composable
internal fun NumberInputDialog(title: String, unit: String, value: Float, min: Float, max: Float, step: Float, onDismiss: () -> Unit, onOk: (Float) -> Unit) {
    var text by remember { mutableStateOf(fmtSigned(value).removePrefix("+")) }
    var err by remember { mutableStateOf(false) }
    WindowDialog(show = true, title = title, onDismissRequest = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            TextField(value = text, onValueChange = { text = it.take(8); err = false }, label = tr("数值（{0}）", unit), singleLine = true, modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
            Text(tr("范围 {0} ~ {1}，步长 {2}", fmtSigned(min), fmtSigned(max), if (step < 1f) "%.1f".format(step) else step.roundToInt().toString()), fontSize = 13.sp,
                color = if (err) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary)
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(tr("取消"), onClick = onDismiss, modifier = Modifier.weight(1f))
                TextButton(tr("确定"), onClick = {
                    val v = text.trim().replace('，', '.').replace(',', '.').removePrefix("+").toFloatOrNull()
                    if (v == null || v.isNaN() || v < min - 1e-4f || v > max + 1e-4f) err = true
                    else { onOk(snapTo(v.coerceIn(min, max), step)); onDismiss() }
                }, modifier = Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }
    }
}
