package com.relos.personalfinance.data.ledger

data class CandidateSearchRequest(
    val anchorId: String,
    val searchedText: String = "",
    val limit: Int = 50,
    val cursor: String? = null,
    val includeRejected: Boolean = false,
)

data class LedgerCandidate(
    val candidateId: String,
    val parts: List<CandidatePart>,
    val evidenceCodes: Set<String>,
    val reasonCodes: Set<String>,
    val score: Int,
    val rejected: Boolean = false,
)

data class CandidateSearchResult(
    val candidates: List<LedgerCandidate>,
    val examined: Int,
    val omitted: Int,
    val coverageGaps: List<String> = emptyList(),
    val truncated: Boolean = false,
)

/** 纯内存的分页候选器；实际 DAO 可按同一顺序分段供它消费，绝不静默 LIMIT 5000。 */
object CandidateEngine {
    fun search(request: CandidateSearchRequest, source: Sequence<LedgerCandidate>): CandidateSearchResult {
        val pageSize = request.limit.coerceIn(1, 200)
        val sourceList = source.toList()
        var examined = 0
        // A stale cursor must not hide the entire ledger. If it is not present in this
        // source page, start from the beginning and report the complete searchable page.
        var skippedByCursor = request.cursor != null
        var cursorSeen = request.cursor == null
        val candidates = ArrayList<LedgerCandidate>()
        var omitted = 0
        sourceList.forEach { candidate ->
            if (skippedByCursor) {
                if (candidate.candidateId == request.cursor) {
                    skippedByCursor = false
                    cursorSeen = true
                }
                return@forEach
            }
            examined++
            if (request.searchedText.isNotBlank() && candidate.reasonCodes.none { it.contains(request.searchedText, true) } &&
                candidate.evidenceCodes.none { it.contains(request.searchedText, true) }
            ) return@forEach
            if (candidate.rejected && !request.includeRejected) return@forEach
            if (candidates.size < pageSize) candidates += candidate else omitted++
        }
        if (!cursorSeen && request.cursor != null) {
            return search(request.copy(cursor = null), sourceList.asSequence())
        }
        return CandidateSearchResult(
            candidates = candidates,
            examined = examined,
            omitted = omitted,
            truncated = omitted > 0,
        )
    }
}
