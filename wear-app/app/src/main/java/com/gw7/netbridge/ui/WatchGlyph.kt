package com.gw7.netbridge.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.LocalContentColor

/** Original 24-unit strokes. The surrounding control owns the spoken label. */
internal enum class WatchGlyph(val path: String) {
    Health("M12 20C9 18 2 13 2 8Q2 3 7 3Q10 3 12 6Q14 3 17 3Q22 3 22 8C22 13 15 18 12 20Z M9 11H15M12 8V14"),
    Heart("M12 21C9 18 2 13 2 8C2 2 9 1 12 6C15 1 22 2 22 8C22 13 15 18 12 21Z"),
    Pulse("M2 12H6L9 5L13 19L16 10L18 12H22"),
    Stress("M3 9C7 2 13 16 21 9M3 15C7 8 13 22 21 15"),
    Sleep("M18 16C11 17 7 11 10 4C1 6 1 19 11 20Q16 20 18 16Z M17 3V9M14 6H20"),
    Oxygen("M12 2C9 7 5 10 5 14A7 7 0 0 0 19 14Q19 10 12 2Z M9 14Q9 17 12 17"),
    Temperature("M9 13V5A3 3 0 1 1 15 5V13A5 5 0 1 1 9 13Z M12 10V17M18 6H21M18 10H20"),
    Steps("M4 11C1 1 11 1 9 11Z M5 15H9V16A2 2 0 0 1 5 16Z M15 15C13 5 23 5 20 15Z M15 19H19V20A2 2 0 0 1 15 20Z"),
    Workout("M13 2L4 14H11L10 22L20 9H13Z"),
    Walk("M13 3A1.5 1.5 0 1 0 16 3A1.5 1.5 0 1 0 13 3M5 13L7 9L13 7L11 14L15 17L16 22M13 8L16 12H20M9 16L6 21"),
    Run("M15 4A1.5 1.5 0 1 0 18 4A1.5 1.5 0 1 0 15 4M5 10L8 7L13 8L10 14L15 16L13 22M13 8L16 12L21 10M8 15L6 18H2"),
    Cycle("M9 16A3.5 3.5 0 1 1 2 16A3.5 3.5 0 1 1 9 16M22 16A3.5 3.5 0 1 1 15 16A3.5 3.5 0 1 1 22 16M12 17V13L8 10L13 5L16 9H20M16 3L16 4"),
    Strength("M3 10V14M6 7V17M9 10V14M9 12H15M15 10V14M18 7V17M21 10V14"),
    Chart("M4 19V12M9 19V5M14 19V10M19 19V3"),
    Settings("M4 7H9M13 7H20M4 17H13M17 17H20 M8 7A2.5 2.5 0 1 0 13 7A2.5 2.5 0 1 0 8 7M12 17A2.5 2.5 0 1 0 17 17A2.5 2.5 0 1 0 12 17"),
    Tools("M4 4H10V10H4ZM14 4H20V10H14ZM4 14H10V20H4ZM17 14V20M14 17H20"),
    Files("M3 7Q3 5 5 5H10L12 8H19Q21 8 21 10V17Q21 19 19 19H5Q3 19 3 17ZM3 10H11"),
    People("M5 8A3.5 3.5 0 1 0 12 8A3.5 3.5 0 1 0 5 8M2 19C2 13 15 13 15 19M16 5Q21 8 16 11M17 15Q21 16 21 19"),
    Reminders("M5 4H19Q21 4 21 6V18Q21 20 19 20H5Q3 20 3 18V6Q3 4 5 4ZM7 11L11 15L17 9"),
    Reconnect("M20 10A8 8 0 1 0 19 16M20 5V10H15"),
    Sync("M3 10A9 9 0 0 1 19 7L21 10M15 10H21V4M21 14A9 9 0 0 1 5 17L3 14M9 14H3V20"),
    Diagnostics("M4 10A6 6 0 1 0 16 10A6 6 0 1 0 4 10M15 15L21 21M7 10H9L10 8L11 12L12 10H13"),
    Send("M3 10L21 3L14 21L11 13Z M11 13L20 4"),
    Check("M4 12L10 18L20 6"),
    FindPhone("M9 3H15Q17 3 17 5V19Q17 21 15 21H9Q7 21 7 19V5Q7 3 9 3ZM11 17H13M3 8Q1 12 3 16M21 8Q23 12 21 16"),
    Phone("M4 4L8 3L11 8L8 11Q10 14 13 16L16 13L21 16L20 20Q17 23 9 16Q2 10 4 4Z"),
    Stop("M7 5H17Q19 5 19 7V17Q19 19 17 19H7Q5 19 5 17V7Q5 5 7 5Z"),
    Play("M7 4L20 12L7 20Z"),
    Pause("M8 5V19M16 5V19"),
    Shield("M12 2L20 6V11Q20 18 12 22Q4 18 4 11V6ZM8 12L11 15L16 9"),
    Clock("M3 12A9 9 0 1 0 21 12A9 9 0 1 0 3 12M12 7V12L16 14"),
    Info("M3 12A9 9 0 1 0 21 12A9 9 0 1 0 3 12M12 11V16M12 7V7.4"),
    Delete("M3 6H21M9 6V3H15V6M6 6L7 21H17L18 6M10 10V17M14 10V17"),
    Back("M20 12H4M11 5L4 12L11 19"),
    Music("M10 17A3.5 3 0 1 1 3 17A3.5 3 0 1 1 10 17V6L20 4V15A3.5 3 0 1 1 13 15A3.5 3 0 1 1 20 15"),
    Bell("M4 17Q6 15 6 10A6 6 0 1 1 18 10Q18 15 20 17ZM10 20Q12 22 14 20"),
    History("M3 5V10H8M3 10A9 9 0 1 1 5 18M12 7V12L15 14"),
    Battery("M4 6H17Q19 6 19 8V16Q19 18 17 18H4Q2 18 2 16V8Q2 6 4 6ZM22 10V14M6 10V14M10 10V14"),
    Palette("M12 21A9 9 0 1 1 21 12Q21 15 17 15H15Q13 15 14 18Q15 21 12 21ZM7 11V11.5M11 7V7.5M16 9V9.5"),
    Link("M9 8L11 6A5 5 0 0 1 18 13L16 15M15 16L13 18A5 5 0 0 1 6 11L8 9M9 15L15 9"),
    Clipboard("M8 5H5V21H19V5H16M9 3H15V7H9ZM9 12H15M9 16H13")
}

@Composable
internal fun WatchIcon(glyph: WatchGlyph, tint: Color = LocalContentColor.current, modifier: Modifier = Modifier.size(22.dp)) {
    val path = remember(glyph) { PathParser().parsePathString(glyph.path).toPath() }
    Canvas(modifier) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            drawPath(path, tint, style = Stroke(width = 2.05f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
