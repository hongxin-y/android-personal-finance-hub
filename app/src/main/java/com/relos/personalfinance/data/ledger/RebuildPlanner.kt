package com.relos.personalfinance.data.ledger

data class RebuildDiff(
    val dataVersion: Long,
    val addedAllocationIds: List<String>,
    val removedAllocationIds: List<String>,
    val preservedManualCount: Int,
)

object RebuildPlanner {
    fun preview(currentVersion: Long, before: List<String>, after: List<String>, preservedManualCount: Int): RebuildDiff =
        RebuildDiff(
            dataVersion = currentVersion,
            addedAllocationIds = after.filter { it !in before },
            removedAllocationIds = before.filter { it !in after },
            preservedManualCount = preservedManualCount,
        )

    fun requireCurrentVersion(preview: RebuildDiff, currentVersion: Long) {
        if (preview.dataVersion != currentVersion) throw LedgerValidationException("STALE_PREVIEW")
    }
}
