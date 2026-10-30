package com.relos.personalfinance.data

/** 批量改分类的聚合投影（Room 直接映射 SQLite 聚合列）。 */
data class CategoryBulkPreviewRow(
    val affectedCount: Int = 0,
    val manualCount: Int? = null,
    val earliest: String? = null,
    val latest: String? = null,
)

/**
 * 审计 D-05 / D-07：批量操作前的影响面预览。
 * 只展示"会影响多少笔、跨哪些月份、其中多少笔会被覆盖"，不代替二次确认。
 */
data class CategoryBulkPreview(
    val affectedCount: Int = 0,
    val manualCount: Int = 0,
    val earliest: String? = null,
    val latest: String? = null,
) {
    /** 形如「2026年09月–2026年10月」；只有一个月时只显示一个月。 */
    val spanLabel: String
        get() {
            val from = monthLabel(earliest)
            val to = monthLabel(latest)
            return when {
                from == null && to == null -> "期间未知"
                from == to -> from ?: "期间未知"
                from == null -> to ?: "期间未知"
                to == null -> from
                else -> "$from–$to"
            }
        }

    companion object {
        val EMPTY = CategoryBulkPreview()

        fun from(row: CategoryBulkPreviewRow?): CategoryBulkPreview = if (row == null) {
            EMPTY
        } else {
            CategoryBulkPreview(
                affectedCount = row.affectedCount.coerceAtLeast(0),
                manualCount = (row.manualCount ?: 0).coerceAtLeast(0),
                earliest = row.earliest,
                latest = row.latest,
            )
        }

        private fun monthLabel(raw: String?): String? {
            val text = raw?.trim().orEmpty()
            if (text.length < 7) return null
            val year = text.substring(0, 4)
            val month = text.substring(5, 7)
            return if (year.all { it.isDigit() } && month.all { it.isDigit() }) "${year}年${month}月" else null
        }
    }
}
