package dev.flutterlauncher.home

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import java.text.NumberFormat
import org.json.JSONObject

@Composable internal fun AgentContextGauge(state: AgentPanelState, geometry: AgentPanelGeometry, details: Boolean = false, open: () -> Unit) {
    val budget = state.budget
    val window = budget.window.takeIf { it > 0 } ?: state.model?.budget?.contextLength?.toLong() ?: 0L
    val reserved = if (budget.window > 0) budget.reserved else state.model?.budget?.maxOutputTokens?.toLong() ?: 0L
    val input = budget.input.takeIf { it >= 0 } ?: budget.estimate
    val locale = LocalConfiguration.current.locales[0]
    val percent = if (input < 0 || window <= 0) "—" else (if (budget.input < 0) "≈" else "") +
        NumberFormat.getPercentInstance(locale).format(input.toDouble()/window)
    val used = colorResource(R.color.management_used)
    val free = colorResource(R.color.management_available)
    val held = colorResource(R.color.management_reserved)
    val title = stringResource(R.string.agent_context)
    val gesture = stringResource(R.string.context_gesture)
    if (!details) Box(Modifier.size(42.dp).then(geometry.drag(true, open)).semantics { onClick { open(); true }; contentDescription = "$title · $percent · $gesture" }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(28.dp)) {
            val stroke = Stroke(3.dp.toPx())
            drawCircle(free, style = stroke)
            val usedAngle = if (window > 0) 360f*input.coerceIn(0,window)/window else 0f
            val heldAngle = if (window > 0) minOf(360f-usedAngle,360f*reserved/window) else 0f
            drawArc(used,-90f,usedAngle,false,style=stroke)
            drawArc(held,-90f+usedAngle,heldAngle,false,style=stroke)
        }
        Text(percent,fontSize=8.sp)
    }
    if (details) {
        val missing = stringResource(R.string.context_missing)
        val number = NumberFormat.getIntegerInstance(locale)
        val fmt = { n: Long -> if (n < 0) missing else number.format(n) }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row {
                Text(stringResource(R.string.agent_model), Modifier.weight(1f))
                Text(state.model?.name ?: missing, Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End)
            }
            if (input < 0) Text(stringResource(R.string.context_no_sample))
            for ((label,n) in listOf((if (budget.input >= 0) R.string.context_reported else R.string.context_estimated) to input,
                R.string.context_window to window.takeIf { it > 0 },R.string.context_reserved to reserved.takeIf { window>0 },
                R.string.context_available to (window-reserved-input).coerceAtLeast(0).takeIf { input>=0 && window>0 },
                R.string.context_output to budget.output)) {
                Row { Text(stringResource(label),Modifier.weight(1f)); Text(fmt(n ?: -1)) }
            }
            budget.total?.let { HorizontalDivider(); Text(stringResource(R.string.context_usage_totals)); Text(agentUsage(it)) }
        }
    }
}

@Composable internal fun agentUsage(data: JSONObject): String {
    val format = NumberFormat.getIntegerInstance(LocalConfiguration.current.locales[0])
    val missing = stringResource(R.string.context_missing)
    fun value(key: String) = if (data.has(key)) format.format(data.optLong(key)) else missing
    return stringResource(R.string.context_reported) + " " + value("prompt_tokens") + " · " +
        stringResource(R.string.context_output) + " " + value("completion_tokens") +
        (if (data.has("reasoning_tokens")) " · " + stringResource(R.string.agent_reason_tokens) + " " + value("reasoning_tokens") else "") +
        (if (data.has("total_tokens")) " · Σ " + value("total_tokens") else "")
}
