package com.fancywan.fabriclink.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.fancywan.fabriclink.R
import com.fancywan.fabriclink.state.CHART_SECONDS
import com.fancywan.fabriclink.state.RateSample

/** Points of one series in a [w]×[h] box, newest sample at the right edge. */
fun seriesPoints(values: List<Long>, max: Long, w: Float, h: Float, slots: Int = CHART_SECONDS): List<Offset> {
    val offset = slots - values.size
    return values.mapIndexed { i, v ->
        Offset((offset + i).toFloat() / (slots - 1) * w, h - minOf(v, max).toFloat() / max * (h - 4f))
    }
}

/** Download and upload rates over the last 60 seconds. */
@Composable
fun RateChart(samples: List<RateSample>, modifier: Modifier = Modifier) {
    val extra = LocalExtraColors.current
    val grid = MaterialTheme.colorScheme.outlineVariant
    val rx = samples.map { it.rx }
    val tx = samples.map { it.tx }
    val max = niceMax(maxOf(0L, rx.maxOrNull() ?: 0L, tx.maxOrNull() ?: 0L))
    val title = stringResource(R.string.traffic_chart)
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Legend(stringResource(R.string.traffic_down), extra.chartDown)
            Spacer(Modifier.width(12.dp))
            Legend(stringResource(R.string.traffic_up), extra.chartUp)
        }
        Box {
            Canvas(
                Modifier.fillMaxWidth().height(96.dp).testTag("rate-chart").semantics { contentDescription = title },
            ) {
                val w = size.width
                val h = size.height
                val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 10f))
                for (f in listOf(0.25f, 0.5f, 0.75f)) drawLine(grid, Offset(0f, h * f), Offset(w, h * f), 1.dp.toPx(), pathEffect = dash)
                drawLine(grid, Offset(0f, h), Offset(w, h), 1.dp.toPx())
                for ((values, color) in listOf(rx to extra.chartDown, tx to extra.chartUp)) {
                    val pts = seriesPoints(values, max, w, h)
                    if (pts.size < 2) continue
                    val line = Path().apply {
                        moveTo(pts[0].x, pts[0].y)
                        for (p in pts.drop(1)) lineTo(p.x, p.y)
                    }
                    val area = Path().apply {
                        addPath(line)
                        lineTo(pts.last().x, h)
                        lineTo(pts.first().x, h)
                        close()
                    }
                    drawPath(area, color.copy(alpha = 0.12f))
                    drawPath(line, color, style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round))
                }
            }
            Text(
                stringResource(R.string.traffic_scale, formatRate(max)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

@Composable
private fun Legend(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(color = color, shape = RoundedCornerShape(1.dp), modifier = Modifier.size(width = 12.dp, height = 2.dp)) {}
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
