package com.relos.personalfinance

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.TransactionCategory

/** All marks share a 24-unit grid. Paths are parsed once, even in a long ledger. */
internal enum class LedgerGlyph(data: String) {
    Tag("M3 3H12L21 12L12 21L3 12ZM8 7A1 1 0 1 1 6 7A1 1 0 1 1 8 7"),
    Book("M7 3H18Q21 3 21 6V18Q21 21 18 21H6Q3 21 3 18V6Q3 3 7 3ZM8 3V21M12 10H17M12 14H16"),
    Stats("M4 20V14M10 20V9M16 20V5Q16 3 18 3Q20 3 20 5V20"),
    Layers("M2 7L12 2L22 7L12 12ZM2 12L12 17L22 12M2 17L12 22L22 17"),
    Import("M12 3V15M7 10L12 15L17 10M3 14V18Q3 21 6 21H18Q21 21 21 18V14"),
    History("M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM12 6.5V12L16 14.5"),
    Settings("M9.7 4L10.4 2H13.6L14.3 4L17 5.5L19 5L21 8.5L19.5 10V14L21 15.5L19 19L17 18.5L14.3 20L13.6 22H10.4L9.7 20L7 18.5L5 19L3 15.5L4.5 14V10L3 8.5L5 5L7 5.5ZM15.5 12A3.5 3.5 0 1 1 8.5 12A3.5 3.5 0 1 1 15.5 12Z"),
    Search("M17.5 10.5A7 7 0 1 1 3.5 10.5A7 7 0 1 1 17.5 10.5ZM15.5 15.5L21 21"),
    Folder("M2.5 6Q2.5 4 4.5 4H9L12 7H19.5Q21.5 7 21.5 9V18Q21.5 20 19.5 20H4.5Q2.5 20 2.5 18Z"),
    File("M5 5Q5 3 7 3H14L19 8V19Q19 21 17 21H7Q5 21 5 19ZM14 3V8H19"),
    Files("M7 4Q7 2 9 2H16L21 7V16Q21 18 19 18H9Q7 18 7 16ZM16 2V7H21M3 7V19Q3 22 6 22H16"),
    Mail("M2.5 7Q2.5 5 4.5 5H19.5Q21.5 5 21.5 7V17Q21.5 19 19.5 19H4.5Q2.5 19 2.5 17ZM3 6L12 13L21 6"),
    Down("M6 9L12 15L18 9"),
    Up("M6 15L12 9L18 15"),
    Right("M9 6L15 12L9 18"),
    Plus("M4 12H20M12 4V20"),
    Food("M3 3V8Q3 11 6.5 11Q10 11 10 8V3M6.5 3V8M6.5 11V21M19 21V3Q14 6 14 14H19"),
    Groceries("M2 4H5L8 16H19L22 7H6M10 20H10.5M17 20H17.5"),
    Shopping("M5 8H19L21 21H3ZM9 10V6A3 3 0 0 1 15 6V10"),
    Transport("M5 17V6Q5 3 8 3H16Q19 3 19 6V17Q19 19 17 19H7Q5 19 5 17ZM5 13H19M8 16H8.5M15.5 16H16M8 19L6 22M16 19L18 22"),
    Housing("M2 11L12 3L22 11M5 9V21H10V15H14V21H19V9"),
    Utilities("M14 2L4 14H11L10 22L20 10H13Z"),
    Health("M9 3H15V9H21V15H15V21H9V15H3V9H9Z"),
    Education("M2 9L12 4L22 9L12 14ZM6 11V17Q12 22 18 17V11M22 9V16"),
    Entertainment("M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM10 8L16 12L10 16Z"),
    Wallet("M3 9Q3 7 5 7H19Q21 7 21 9V18Q21 20 19 20H5Q3 20 3 18V7Q3 5 5 5L16 3V7M21 11H17A2.5 2.5 0 0 0 17 16H21"),
    Transfer("M3 7H20L16 3M21 17H4L8 21"),
    Refund("M8 5L3 10L8 15M3 10H14Q20 10 20 16V19"),
    Investment("M3 18L10 11L14 15L21 6M14 6H21V13"),
    Uncategorized("M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12ZM9 9A3 3 0 1 1 13 12Q12 12.5 12 14M12 17V17.3"),
    Other("M4 12H5M11.5 12H12.5M19 12H20");

    val path by lazy { PathParser().parsePathString(data).toPath() }
}

internal fun TransactionCategory.glyph(): LedgerGlyph = when (this) {
    TransactionCategory.UNCATEGORIZED -> LedgerGlyph.Uncategorized
    TransactionCategory.FOOD -> LedgerGlyph.Food
    TransactionCategory.GROCERIES -> LedgerGlyph.Groceries
    TransactionCategory.SHOPPING -> LedgerGlyph.Shopping
    TransactionCategory.TRANSPORT -> LedgerGlyph.Transport
    TransactionCategory.HOUSING -> LedgerGlyph.Housing
    TransactionCategory.UTILITIES -> LedgerGlyph.Utilities
    TransactionCategory.HEALTH -> LedgerGlyph.Health
    TransactionCategory.EDUCATION -> LedgerGlyph.Education
    TransactionCategory.ENTERTAINMENT -> LedgerGlyph.Entertainment
    TransactionCategory.INCOME -> LedgerGlyph.Wallet
    TransactionCategory.TRANSFER -> LedgerGlyph.Transfer
    TransactionCategory.REFUND -> LedgerGlyph.Refund
    TransactionCategory.INVESTMENT -> LedgerGlyph.Investment
    TransactionCategory.OTHER -> LedgerGlyph.Other
}

/** The parent owns the accessible label and the touch target. */
@Composable
internal fun LedgerIcon(
    glyph: LedgerGlyph,
    color: Color = LocalContentColor.current,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier.size(24.dp)) {
        scale(size.minDimension / 24f, pivot = Offset.Zero) {
            drawPath(glyph.path, color, style = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
