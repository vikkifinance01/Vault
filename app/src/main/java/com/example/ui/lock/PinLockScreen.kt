package com.example.ui.lock

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.CalcBackdrop
import com.example.ui.theme.CalcKeyDigit
import com.example.ui.theme.CalcKeyOperator
import com.example.ui.theme.CalcKeyUtility
import com.example.ui.theme.CalcTextLight
import com.example.ui.theme.CalcTextMuted
import com.example.ui.theme.TabularMetricStyle
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.security.MessageDigest

private object PinVerifier {
    private const val SALT = "loopvault_local_pin_v1:"
    private const val EXPECTED_HASH = "bdbe048f3b56605b553084a6591c5abf3cfa335e22a4fe7987bf35ae3d25eb66"

    fun matches(input: String): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((SALT + input).toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return hex == EXPECTED_HASH
    }
}

private enum class CalcOp(val symbol: String) {
    DIVIDE("÷"),
    MULTIPLY("×"),
    SUBTRACT("−"),
    ADD("+")
}

private enum class CalcKeyStyle { DIGIT, UTILITY, OPERATOR }

@Composable
fun PinLockScreen(
    onUnlocked: () -> Unit,
    modifier: Modifier = Modifier
) {
    var display by remember { mutableStateOf("0") }
    var expression by remember { mutableStateOf("") }
    var storedOperand by remember { mutableStateOf<BigDecimal?>(null) }
    var pendingOp by remember { mutableStateOf<CalcOp?>(null) }
    var resetOnNextDigit by remember { mutableStateOf(false) }

    fun resetAll() {
        display = "0"
        expression = ""
        storedOperand = null
        pendingOp = null
        resetOnNextDigit = false
    }

    fun formatDecimal(value: BigDecimal): String {
        val normalized = value.stripTrailingZeros()
        if (normalized.compareTo(BigDecimal.ZERO) == 0) return "0"
        val plain = normalized.toPlainString()
        return if (plain.length <= 12) {
            plain
        } else {
            value.round(MathContext(8, RoundingMode.HALF_UP))
                .stripTrailingZeros()
                .toPlainString()
                .let { if (it.length > 12) value.round(MathContext(6, RoundingMode.HALF_UP)).toString() else it }
        }
    }

    fun parseDisplay(): BigDecimal? = try {
        if (display == "Error") null else BigDecimal(display)
    } catch (_: Exception) {
        null
    }

    fun compute(a: BigDecimal, b: BigDecimal, op: CalcOp): BigDecimal? = try {
        when (op) {
            CalcOp.ADD -> a.add(b, MathContext.DECIMAL64)
            CalcOp.SUBTRACT -> a.subtract(b, MathContext.DECIMAL64)
            CalcOp.MULTIPLY -> a.multiply(b, MathContext.DECIMAL64)
            CalcOp.DIVIDE -> if (b.compareTo(BigDecimal.ZERO) == 0) null else a.divide(b, 10, RoundingMode.HALF_UP)
        }
    } catch (_: Exception) {
        null
    }

    fun onDigit(digit: String) {
        val next = if (resetOnNextDigit || display == "0" || display == "Error") {
            resetOnNextDigit = false
            digit
        } else {
            if (display.replace("-", "").replace(".", "").length >= 12) return
            display + digit
        }
        display = next
        if (pendingOp == null && storedOperand == null && PinVerifier.matches(next)) {
            resetAll()
            onUnlocked()
        }
    }

    fun onDecimal() {
        if (resetOnNextDigit || display == "Error") {
            resetOnNextDigit = false
            display = "0."
            return
        }
        if (!display.contains(".")) {
            display += "."
        }
    }

    fun onBackspace() {
        if (resetOnNextDigit || display == "Error") {
            display = "0"
            resetOnNextDigit = false
            return
        }
        display = if (display.length <= 1 || (display.length == 2 && display.startsWith("-"))) {
            "0"
        } else {
            display.dropLast(1)
        }
    }

    fun onToggleSign() {
        val value = parseDisplay() ?: return
        if (value.compareTo(BigDecimal.ZERO) == 0) return
        display = formatDecimal(value.negate())
    }

    fun onPercent() {
        val value = parseDisplay() ?: return
        display = formatDecimal(value.divide(BigDecimal(100), MathContext.DECIMAL64))
        resetOnNextDigit = true
    }

    fun onOperator(op: CalcOp) {
        val current = parseDisplay() ?: return
        val prev = storedOperand
        val activeOp = pendingOp
        if (prev != null && activeOp != null && !resetOnNextDigit) {
            val result = compute(prev, current, activeOp)
            if (result == null) {
                display = "Error"
                expression = ""
                storedOperand = null
                pendingOp = null
                resetOnNextDigit = true
                return
            }
            storedOperand = result
            display = formatDecimal(result)
            expression = "${formatDecimal(result)} ${op.symbol}"
        } else {
            storedOperand = current
            expression = "${formatDecimal(current)} ${op.symbol}"
        }
        pendingOp = op
        resetOnNextDigit = true
    }

    fun onEquals() {
        if (pendingOp == null && storedOperand == null && PinVerifier.matches(display)) {
            resetAll()
            onUnlocked()
            return
        }
        val prev = storedOperand ?: return
        val op = pendingOp ?: return
        val current = parseDisplay() ?: return
        val result = compute(prev, current, op)
        if (result == null) {
            expression = "${formatDecimal(prev)} ${op.symbol} ${formatDecimal(current)}"
            display = "Error"
        } else {
            expression = "${formatDecimal(prev)} ${op.symbol} ${formatDecimal(current)} ="
            display = formatDecimal(result)
        }
        storedOperand = null
        pendingOp = null
        resetOnNextDigit = true
    }

    val displayFontSize = when {
        display.length <= 6 -> 68.sp
        display.length <= 8 -> 56.sp
        display.length <= 10 -> 46.sp
        else -> 38.sp
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(CalcBackdrop)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp, vertical = 20.dp),
        contentAlignment = Alignment.BottomCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Display area
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.Bottom
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(30.dp),
                    contentAlignment = Alignment.CenterEnd
                ) {
                    Text(
                        text = expression,
                        style = TabularMetricStyle.copy(
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Normal,
                            color = CalcTextMuted
                        ),
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Text(
                    text = display,
                    style = TabularMetricStyle.copy(
                        fontSize = displayFontSize,
                        fontWeight = FontWeight.Light,
                        color = CalcTextLight
                    ),
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("calc_display")
                )
            }

            // Keypad rows
            val gap = 12.dp

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                CalcKey(
                    label = if (display == "0" && expression.isEmpty()) "AC" else "C",
                    style = CalcKeyStyle.UTILITY,
                    onClick = ::resetAll,
                    testTag = "calc_key_clear",
                    modifier = Modifier.weight(1f)
                )
                CalcKey(
                    label = "+/−",
                    style = CalcKeyStyle.UTILITY,
                    onClick = ::onToggleSign,
                    testTag = "calc_key_sign",
                    modifier = Modifier.weight(1f)
                )
                CalcKey(
                    label = "%",
                    style = CalcKeyStyle.UTILITY,
                    onClick = ::onPercent,
                    testTag = "calc_key_percent",
                    modifier = Modifier.weight(1f)
                )
                CalcKey(
                    label = CalcOp.DIVIDE.symbol,
                    style = CalcKeyStyle.OPERATOR,
                    highlighted = pendingOp == CalcOp.DIVIDE && resetOnNextDigit,
                    onClick = { onOperator(CalcOp.DIVIDE) },
                    testTag = "calc_key_divide",
                    modifier = Modifier.weight(1f)
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                listOf("7", "8", "9").forEach { d ->
                    CalcKey(
                        label = d,
                        style = CalcKeyStyle.DIGIT,
                        onClick = { onDigit(d) },
                        testTag = "calc_key_$d",
                        modifier = Modifier.weight(1f)
                    )
                }
                CalcKey(
                    label = CalcOp.MULTIPLY.symbol,
                    style = CalcKeyStyle.OPERATOR,
                    highlighted = pendingOp == CalcOp.MULTIPLY && resetOnNextDigit,
                    onClick = { onOperator(CalcOp.MULTIPLY) },
                    testTag = "calc_key_multiply",
                    modifier = Modifier.weight(1f)
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                listOf("4", "5", "6").forEach { d ->
                    CalcKey(
                        label = d,
                        style = CalcKeyStyle.DIGIT,
                        onClick = { onDigit(d) },
                        testTag = "calc_key_$d",
                        modifier = Modifier.weight(1f)
                    )
                }
                CalcKey(
                    label = CalcOp.SUBTRACT.symbol,
                    style = CalcKeyStyle.OPERATOR,
                    highlighted = pendingOp == CalcOp.SUBTRACT && resetOnNextDigit,
                    onClick = { onOperator(CalcOp.SUBTRACT) },
                    testTag = "calc_key_subtract",
                    modifier = Modifier.weight(1f)
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                listOf("1", "2", "3").forEach { d ->
                    CalcKey(
                        label = d,
                        style = CalcKeyStyle.DIGIT,
                        onClick = { onDigit(d) },
                        testTag = "calc_key_$d",
                        modifier = Modifier.weight(1f)
                    )
                }
                CalcKey(
                    label = CalcOp.ADD.symbol,
                    style = CalcKeyStyle.OPERATOR,
                    highlighted = pendingOp == CalcOp.ADD && resetOnNextDigit,
                    onClick = { onOperator(CalcOp.ADD) },
                    testTag = "calc_key_add",
                    modifier = Modifier.weight(1f)
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                CalcKey(
                    label = "0",
                    style = CalcKeyStyle.DIGIT,
                    onClick = { onDigit("0") },
                    testTag = "calc_key_0",
                    modifier = Modifier.weight(1f)
                )
                CalcKey(
                    label = ".",
                    style = CalcKeyStyle.DIGIT,
                    onClick = ::onDecimal,
                    testTag = "calc_key_dot",
                    modifier = Modifier.weight(1f)
                )
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .aspectRatio(1f)
                        .clip(CircleShape)
                        .clickable(onClick = ::onBackspace)
                        .semantics { contentDescription = "Backspace" }
                        .testTag("calc_key_backspace"),
                    shape = CircleShape,
                    color = CalcKeyDigit
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.Backspace,
                            contentDescription = "Backspace",
                            tint = CalcTextLight,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                }
                CalcKey(
                    label = "=",
                    style = CalcKeyStyle.OPERATOR,
                    onClick = ::onEquals,
                    testTag = "calc_key_equals",
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun CalcKey(
    label: String,
    style: CalcKeyStyle,
    onClick: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false
) {
    val bg: Color
    val fg: Color
    when (style) {
        CalcKeyStyle.DIGIT -> {
            bg = CalcKeyDigit
            fg = CalcTextLight
        }
        CalcKeyStyle.UTILITY -> {
            bg = CalcKeyUtility
            fg = CalcTextLight
        }
        CalcKeyStyle.OPERATOR -> {
            bg = if (highlighted) CalcTextLight else CalcKeyOperator
            fg = if (highlighted) CalcKeyOperator else CalcTextLight
        }
    }

    val shape = RoundedCornerShape(percent = 50)
    Surface(
        modifier = modifier
            .aspectRatio(1f)
            .clip(shape)
            .clickable(onClick = onClick)
            .testTag(testTag),
        shape = shape,
        color = bg
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                fontSize = if (style == CalcKeyStyle.OPERATOR) 34.sp else if (label.length > 2) 22.sp else 28.sp,
                fontWeight = if (style == CalcKeyStyle.OPERATOR) FontWeight.Medium else FontWeight.Normal,
                color = fg,
                maxLines = 1
            )
        }
    }
}
