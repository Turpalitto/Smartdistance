package com.remotedroid.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import com.remotedroid.BuildConfig
import com.remotedroid.R

@Composable
internal fun BrandHeader() {
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(40.dp).background(Ink, RoundedCornerShape(13.dp)), contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.ic_launcher_fg), null, Modifier.requiredSize(48.dp))
        }
        Text("Smartdistance", Modifier.weight(1f), fontSize = 21.sp, fontWeight = FontWeight.Bold, letterSpacing = (-.65).sp)
        Text(BuildConfig.VERSION_NAME, Modifier.background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
            .padding(horizontal = 9.dp, vertical = 5.dp), color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun Choices(labels: List<String>, index: Int, enabled: (Int) -> Boolean, select: (Int) -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().selectableGroup().background(c.surfaceVariant, RoundedCornerShape(18.dp)).padding(4.dp)) {
        labels.forEachIndexed { i, label ->
            val selected = index == i
            Box(Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                .background(if (selected) c.surface else Color.Transparent)
                .selectable(selected, enabled = enabled(i), role = Role.Tab) { select(i) }
                .heightIn(min = 48.dp).padding(horizontal = 3.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center) {
                Text(label, color = when {
                    selected -> c.primary
                    !enabled(i) -> c.onSurfaceVariant.copy(alpha = .55f)
                    else -> c.onSurfaceVariant
                }, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
            }
        }
    }
}

// Vector illustration, independent of screen density. No external images or network loads.
@Composable
internal fun ConnectionBanner(host: Boolean = false) {
    BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(25.dp))
        .background(Brush.linearGradient(listOf(Ink, Color(0xFF173E62), Color(0xFF07575C))))) {
        val artwork = maxWidth >= 304.dp && androidx.compose.ui.platform.LocalDensity.current.fontScale <= 1.25f
        Canvas(Modifier.matchParentSize()) {
            val center = Offset(size.width - 48.dp.toPx(), size.height * .5f)
            for (i in 1..5) drawCircle(Mint.copy(alpha = .11f), (i*29).dp.toPx(), center, style = Stroke(1.dp.toPx()))
            if (!artwork) return@Canvas
            translate(size.width - 124.dp.toPx(), size.height / 2 - 60.dp.toPx()) {
                scale(density, density, Offset.Zero) {
                    fun phone(x: Float, y: Float, angle: Float, color: Color) {
                        rotate(angle, Offset(x+23, y+39)) {
                            val radius = CornerRadius(10f)
                            drawRoundRect(Color(0x55020D20), Offset(x+3,y+6), Size(46f,78f), radius)
                            drawRoundRect(Ink, Offset(x,y), Size(46f,78f), radius)
                            drawRoundRect(color, Offset(x,y), Size(46f,78f), radius, Stroke(2f))
                            drawRoundRect(Brush.linearGradient(listOf(color.copy(alpha=.42f), color.copy(alpha=.04f)),
                                Offset(x,y),Offset(x+40,y+70)), Offset(x+4,y+4),Size(38f,70f),CornerRadius(7f))
                            drawLine(color, Offset(x+18,y+8), Offset(x+28,y+8), 3f, StrokeCap.Round)
                            drawLine(color, Offset(x+16,y+69), Offset(x+30,y+69), 2f, StrokeCap.Round)
                        }
                    }
                    phone(10f,14f,-12f, Color(0xFF97B9FF))
                    phone(54f,28f,11f, Mint)
                    drawCircle(Ink, 17f, Offset(55f,61f))
                    drawCircle(Mint, 14f, Offset(55f,61f))
                    val direction = if (host) -1 else 1
                    drawLine(Ink, Offset(48f,61f), Offset(62f,61f), 2.5f, StrokeCap.Round)
                    for (dy in listOf(-5f,5f)) drawLine(Ink, Offset(55f+direction*2,61f+dy),
                        Offset(55f+direction*7,61f), 2.5f, StrokeCap.Round)
                }
            }
        }
        Column(Modifier.padding(start=20.dp, top=20.dp, bottom=20.dp, end=if (artwork) 122.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (host) "НА ЭТОМ ТЕЛЕФОНЕ" else "УДАЛЁННАЯ ПОМОЩЬ", color = Mint,
                fontSize = 10.sp, letterSpacing = 1.sp, fontWeight = FontWeight.Bold)
            Text(if (host) "Показать экран" else "Подключение", color = Color.White, fontSize = 23.sp,
                lineHeight = 28.sp, letterSpacing = (-.6).sp, fontWeight = FontWeight.Bold)
            Text(if (host) "Вы решаете, кто увидит экран и когда завершить сеанс."
                 else "Попросите владельца открыть «Получить помощь».", color = Color(0xFFDEEBF9),
                 style = MaterialTheme.typography.bodyMedium)
        }
    }
}
