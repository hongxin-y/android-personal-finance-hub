package com.relos.personalfinance.data

/**
 * 账本筛选 SQL 的**唯一一套**谓词（审计 §9.1 / P0-02 / P0-10 的落地点）。
 *
 * 背景：交易列表、匹配笔数、收支汇总、统计页原本各自复制了一份 200 多行的 `WHERE`，
 * 一旦某处漏改就会出现「列表看不到但笔数算进去」「统计排除互转但列表没排除」这类
 * 自相矛盾的界面。现在四类查询共用同一份字符串常量：
 *
 * - 别名约定：外层事件必须写作 `e`；
 * - 参数约定：`providerId` / `categoryId` / `month` / `search` / `merchant` /
 *   `direction` / `dateFrom` / `dateTo` / `refundVisibility`（Int，见
 *   [RefundVisibility.sqlMode]）/ `selfTransferOnly` / `excludeSelfTransfers` /
 *   `excludeInvalid`（Int 0/1，见 [VALIDITY_MODES]）。
 *
 * **禁止**在 Kotlin 展示层再叠加一层过滤：`LIMIT` 之后过滤会让「前 200 笔全被隐藏」
 * 时无法继续加载（P0-10）。
 */
internal const val LEDGER_EVENT_JOINS: String = """
        LEFT JOIN raw_records r ON r.rawId = e.rawId
        LEFT JOIN source_documents d ON d.documentId = COALESCE(e.documentId, r.documentId)
        LEFT JOIN event_categories m ON m.eventId = e.eventId
        LEFT JOIN event_transfers t ON t.eventId = e.eventId
        LEFT JOIN event_links sl ON sl.kind = 'SAME_TRANSACTION' AND sl.primaryEventId = e.eventId
        LEFT JOIN normalized_events fp ON fp.eventId = sl.secondaryEventId
        LEFT JOIN event_validity iv ON iv.eventId = e.eventId
        LEFT JOIN duplicate_source_decisions ds ON ds.duplicateEventId = e.eventId
"""

/**
 * 无搜索词（`search == ""`）时的紧凑联表：只联接汇总/统计/计数真正用到的 4 张辅助表，
 * 跳过 `raw_records`、`source_documents` 与跨来源展示联表 `sl`/`fp`（它们仅在 `:search != ''`
 * 或列表富投影中使用），语义与 [LEDGER_EVENT_JOINS] 在 `search == ""` 下完全等价。
 */
internal const val LEDGER_EVENT_JOINS_NO_SEARCH: String = """
        LEFT JOIN event_categories m ON m.eventId = e.eventId
        LEFT JOIN event_transfers t ON t.eventId = e.eventId
        LEFT JOIN event_validity iv ON iv.eventId = e.eventId
        LEFT JOIN duplicate_source_decisions ds ON ds.duplicateEventId = e.eventId
"""

/**
 * 无效交易可见性（v0.13.4）。
 *
 * `excludeInvalid = 0`：全部显示（默认，含被标为无效的记录，让用户找回）；
 * `excludeInvalid = 1`：只显示有效记录；
 * `excludeInvalid = 2`：只看被标为无效的记录（配合「退款匹配」页的核对）。
 */
internal const val VALIDITY_MODE_ALL: Int = 0
internal const val VALIDITY_MODE_EXCLUDE_INVALID: Int = 1
internal const val VALIDITY_MODE_ONLY_INVALID: Int = 2

/**
 * 本人互转识别（手动决定优先，未决定时才看摘要语义）。
 * 与 [SelfTransferProjection] 保持同一套规则；这里只是把它下推到 SQL 以便分页准确。
 */
private const val LEDGER_SELF_TRANSFER_MATCH: String = """
                    COALESCE(t.decision, '') = 'SELF' OR
                    (COALESCE(t.decision, '') = '' AND (
                        instr(e.transactionType, '朝朝宝转入') > 0 OR instr(e.transactionType, '转入朝朝宝') > 0 OR
                        instr(e.transactionType, '朝朝宝转出') > 0 OR instr(e.transactionType, '转出朝朝宝') > 0 OR
                        instr(e.product, '朝朝宝转入') > 0 OR instr(e.product, '转入朝朝宝') > 0 OR
                        instr(e.product, '朝朝宝转出') > 0 OR instr(e.product, '转出朝朝宝') > 0 OR
                        (instr(e.product, '朝朝宝') > 0 AND (instr(e.transactionType, '转入') > 0 OR instr(e.transactionType, '转出') > 0)) OR
                        ((instr(lower(COALESCE(e.merchant, '')), '蚂蚁财富') > 0 OR instr(lower(COALESCE(e.merchant, '')), '蚂蚁基金') > 0) AND
                         (instr(e.merchant, '购买基金') > 0 OR instr(e.merchant, '基金申购') > 0 OR instr(e.product, '购买基金') > 0 OR
                          instr(e.product, '基金申购') > 0 OR instr(e.transactionType, '购买基金') > 0 OR instr(e.transactionType, '基金申购') > 0 OR
                          instr(e.transactionType, '申购基金') > 0 OR instr(e.transactionType, '基金认购') > 0 OR instr(e.transactionType, '认购基金') > 0 OR
                          instr(e.transactionType, '买入基金') > 0))
                    ))
"""

/**
 * 事件筛选条件（每个子句以 `AND (` 开头，调用方自己写 `WHERE …`）。
 *
 * 关键语义：三个可见性参数取默认值（`refundVisibility = 0`、`selfTransferOnly = 0`、
 * `excludeSelfTransfers = 0`）时所有子句都是空操作，因此「全部笔数」与「当前显示笔数」
 * 可以复用同一个函数、同一套谓词，只是参数不同 —— 这保证了两个数字永远同源。
 */
private const val LEDGER_EVENT_FILTER_BEFORE_SEARCH: String = """
          AND (:providerId IS NULL OR :providerId = '' OR e.providerId = :providerId
               OR EXISTS (
                   SELECT 1 FROM event_links pl
                   JOIN normalized_events pn ON pn.eventId = pl.secondaryEventId
                   WHERE pl.kind = 'SAME_TRANSACTION' AND pl.primaryEventId = e.eventId
                     AND pn.providerId = :providerId))
          AND (:categoryId IS NULL OR :categoryId = ''
               OR EXISTS (
                   SELECT 1 FROM event_amount_splits s
                   WHERE s.eventId = e.eventId AND s.categoryId = :categoryId)
               -- v0.13.3：金额守恒的拆分是分类维度的事实来源，所以「原始分类」只在
               -- **没有**完整拆分时才参与筛选。否则把「待分类」拆成「宠物 / 餐饮」之后，
               -- 在「待分类」里仍然能筛到它（统计也把它算进待分类），与统计口径自相矛盾。
               OR (COALESCE(m.categoryId, e.suggestedCategory) = :categoryId
                   AND NOT EXISTS (
                       SELECT 1 FROM event_amount_splits sv
                       WHERE sv.eventId = e.eventId
                       GROUP BY sv.eventId
                       HAVING COUNT(*) >= 2
                          AND SUM(CAST(ROUND(CAST(sv.amountDecimal AS REAL) * 100) AS INTEGER))
                              = CAST(ROUND(CAST(e.amountDecimal AS REAL) * 100) AS INTEGER))))
          AND (:month IS NULL OR :month = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 7)
               END = :month)
"""

private const val LEDGER_EVENT_SEARCH_CLAUSE: String = """
          AND (:search = '' OR instr(
                   lower(e.merchant || ' ' || e.product || ' ' || e.note || ' ' ||
                         e.paymentMethod || ' ' || e.transactionType || ' ' || e.sourceCategory || ' ' ||
                         e.eventType || ' ' || e.status || ' ' || e.providerId || ' ' ||
                         e.amountDecimal || ' ' || COALESCE(e.nativeId, '') || ' ' ||
                         COALESCE(d.fileName, '') || ' ' ||
                         COALESCE(fp.merchant, '') || ' ' || COALESCE(fp.product, '') || ' ' ||
                         COALESCE(fp.note, '') || ' ' || COALESCE(fp.paymentMethod, '') || ' ' ||
                         COALESCE(fp.providerId, '')),
                   lower(:search)) > 0)
"""

private const val LEDGER_EVENT_FILTER_AFTER_SEARCH: String = """
          AND (:merchant IS NULL OR :merchant = '' OR
               instr(lower(COALESCE(e.merchant, '')), lower(:merchant)) > 0)
          AND (:direction IS NULL OR :direction = '' OR e.direction = :direction)
          AND (:dateFrom IS NULL OR :dateFrom = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2) || '-' || substr(e.occurredAtText, 7, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 10)
               END >= :dateFrom)
          AND (:dateTo IS NULL OR :dateTo = '' OR
               CASE
                   WHEN e.occurredAtText GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'
                        AND substr(e.occurredAtText, 5, 1) <> '-'
                   THEN substr(e.occurredAtText, 1, 4) || '-' || substr(e.occurredAtText, 5, 2) || '-' || substr(e.occurredAtText, 7, 2)
                   ELSE substr(replace(replace(replace(e.occurredAtText, '/', '-'), '年', '-'), '月', '-'), 1, 10)
               END <= :dateTo)
          AND (
               :refundVisibility = 0 OR (
                   :refundVisibility = 1 AND NOT EXISTS (
                       -- 净额折叠：只有「累计退款盖满原付款」的**整组**（原消费 + 全部退款行）才隐藏；
                       -- 部分退款一组照旧显示，原消费由汇总器按净支出计。金额一律用整数分比较，
                       -- 避免 TEXT 小数相减出现 0.0000000001 类的判定漂移。
                       SELECT 1 FROM event_links rg
                       JOIN normalized_events pe ON pe.eventId = rg.primaryEventId
                       WHERE rg.kind = 'REFUND'
                         AND (rg.primaryEventId = e.eventId OR rg.secondaryEventId = e.eventId)
                         AND pe.currency = e.currency
                         AND (
                             SELECT SUM(CAST(ROUND(CAST(se.amountDecimal AS REAL) * 100) AS INTEGER))
                             FROM event_links sx
                             JOIN normalized_events se ON se.eventId = sx.secondaryEventId
                             WHERE sx.kind = 'REFUND' AND sx.primaryEventId = rg.primaryEventId
                               AND se.currency = pe.currency
                         ) >= CAST(ROUND(CAST(pe.amountDecimal AS REAL) * 100) AS INTEGER)
                   )
               ) OR (
                   :refundVisibility = 2 AND EXISTS (
                       SELECT 1 FROM event_links ro
                       WHERE ro.kind = 'REFUND' AND ro.secondaryEventId = e.eventId)
               )
          )
          AND (
               :selfTransferOnly = 0 OR $LEDGER_SELF_TRANSFER_MATCH
          )
          AND (
               :excludeSelfTransfers = 0 OR NOT ($LEDGER_SELF_TRANSFER_MATCH)
          )
          AND (
               :excludeInvalid = 0
               OR (:excludeInvalid = 1 AND COALESCE(iv.decision, '') <> 'INVALID')
               OR (:excludeInvalid = 2 AND COALESCE(iv.decision, '') = 'INVALID')
          )
          AND (:excludeSelfTransfers = 0 OR NOT (
               COALESCE(t.decision, '') = '' AND
               instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '基金') > 0 AND
               (instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '购买') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '申购') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '认购') > 0 OR
                instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '买入') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '定投') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '赎回') > 0 OR
                instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '卖出') > 0 OR instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '转换') > 0) AND
               instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '收益') = 0 AND instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '分红') = 0 AND instr(lower(COALESCE(e.merchant, '') || ' ' || COALESCE(e.product, '') || ' ' || COALESCE(e.note, '') || ' ' || COALESCE(e.paymentMethod, '') || ' ' || COALESCE(e.transactionType, '') || ' ' || COALESCE(e.sourceCategory, '')), '利息') = 0
          ))
"""

internal const val LEDGER_EVENT_FILTER: String =
    LEDGER_EVENT_FILTER_BEFORE_SEARCH + LEDGER_EVENT_SEARCH_CLAUSE + LEDGER_EVENT_FILTER_AFTER_SEARCH

internal const val LEDGER_EVENT_FILTER_NO_SEARCH: String =
    LEDGER_EVENT_FILTER_BEFORE_SEARCH + LEDGER_EVENT_FILTER_AFTER_SEARCH

/**
 * 「列表可见性」的两种隐藏维度（v0.15，规格「列表可见性」第 5/6 条）。
 *
 * 这是一个**独立于**交易有效性、本人互转、统计口径的显示维度：
 *
 * - 手动隐藏（`event_display_flags`）只影响列表显示，不影响任何金额；
 * - 「隐藏不计入个人收支的交易」是显示规则，判定来自统计器同一套口径
 *   （[AccountingContributionResolver]），不是在 SQL 里按商户名硬匹配 ——
 *   调用方把判定结果拼成 `|eventId|eventId|` 形式的 CSV 传进来，
 *   一条文本参数即可，不受 SQLite 绑定变量上限影响。
 *
 * `hiddenMode` 与 [HiddenVisibility.sqlMode] 一一对应。
 */
internal const val HIDDEN_MODE_ALL: Int = 0
internal const val HIDDEN_MODE_EXCLUDE_HIDDEN: Int = 1
internal const val HIDDEN_MODE_ONLY_HIDDEN: Int = 2

/**
 * 列表可见性谓词：只挂在**列表**与**列表条数**两条查询上。
 *
 * 汇总 / 统计 / 历史重算不追加这段谓词 —— 隐藏一条记录绝不能让账本金额变化
 * （规格第 4 条），这是「列表可见性」与「统计口径」的边界。
 *
 * v0.15.1：隐藏标记同时认「事件 id」和「业务身份」（`providerId|nativeId`）。
 * 重新导入同一批账单时事件 id 会重新生成，但单号不变，所以人工隐藏仍能命中；
 * 用 `EXISTS` 而不是 `LEFT JOIN`，避免同一个业务身份有多条旧标记时把列表行数放大。
 */
internal const val LEDGER_DISPLAY_MATCH: String = """
               df."hidden" = 1 AND (
                   df.eventId = e.eventId
                   OR (df.nativeKey <> '' AND df.nativeKey = e.providerId || '|' || COALESCE(e.nativeId, ''))
               )
"""

internal const val LEDGER_DISPLAY_FILTER: String = """
          AND (
               :hiddenMode = 0
               OR (:hiddenMode = 1 AND NOT EXISTS (SELECT 1 FROM event_display_flags df WHERE $LEDGER_DISPLAY_MATCH))
               OR (:hiddenMode = 2 AND EXISTS (SELECT 1 FROM event_display_flags df WHERE $LEDGER_DISPLAY_MATCH))
          )
          AND (:nonContributingCsv = '' OR instr(:nonContributingCsv, '|' || e.eventId || '|') = 0)
"""

/** 共用的排序：金额排序时用 REAL 只做排序键（展示/累加仍走 BigDecimal）。 */
internal const val LEDGER_EVENT_ORDER: String = """
        ORDER BY
          CASE WHEN :sort = 'AMOUNT_DESC' THEN CAST(e.amountDecimal AS REAL) END DESC,
          CASE WHEN :sort = 'AMOUNT_ASC' THEN CAST(e.amountDecimal AS REAL) END ASC,
          CASE WHEN :sort = 'TIME_ASC' THEN e.occurredAtText END ASC,
          CASE WHEN :sort = 'TIME_DESC' OR :sort = '' THEN e.occurredAtText END DESC,
          e.eventId ASC
"""

/** 列表/计数/汇总共用的投影（不含 LIMIT 与排序）。 */
internal const val LEDGER_LIST_SELECT: String = """
        SELECT e.eventId AS eventId, e.providerId AS providerId, e.occurredAtText AS occurredAtText,
               e.direction AS direction, e.amountDecimal AS amountDecimal, e.currency AS currency,
               e.status AS status, e.eventType AS eventType, e.quality AS quality,
               e.nativeId AS nativeId,
               COALESCE(e.documentId, r.documentId) AS documentId,
               COALESCE(e.sourceRowNumber, r.rowIndex) AS sourceRowNumber,
               d.fileName AS fileName, d.sha256 AS fileSha256, r.parserVersion AS rowParserVersion,
               e.merchant AS merchant, e.product AS product, e.note AS note,
               e.paymentMethod AS paymentMethod, e.transactionType AS transactionType,
               e.sourceCategory AS sourceCategory, e.suggestedCategory AS suggestedCategory,
               e.categoryOrigin AS categoryOrigin, e.metadataVersion AS metadataVersion,
               m.categoryId AS manualCategory,
               COALESCE(m.categoryId, e.suggestedCategory) AS effectiveCategory,
               CASE WHEN m.categoryId IS NOT NULL THEN 'MANUAL' ELSE e.categoryOrigin END
                   AS effectiveCategoryOrigin,
               t.decision AS selfTransferDecision,
               fp.providerId AS fundingProviderId, fp.eventId AS fundingEventId,
               sl.linkId AS sameTransactionLinkId,
               '0.00' AS refundTotalDecimal, NULL AS netExpenseDecimal,
               NULL AS refundParentEventId,
               iv.decision AS validityDecision,
               iv.origin AS validityOrigin,
               t.origin AS selfTransferOrigin,
               'DUPLICATE' AS duplicateSourceDecision,
               ds.canonicalEventId AS duplicateSourceCanonicalId
"""

/** 汇总投影（紧凑字段，避免把富文本全部读进内存）。 */
internal const val LEDGER_SUMMARY_SELECT: String = """
        SELECT e.eventId AS eventId, e.providerId AS providerId,
               e.amountDecimal AS amountDecimal, e.currency AS currency,
               e.direction AS direction, e.status AS status, e.eventType AS eventType,
               e.quality AS quality, e.occurredAtText AS occurredAtText,
               e.nativeId AS nativeId,
               t.decision AS selfTransferDecision,
               e.merchant AS merchant, e.product AS product, e.note AS note,
               e.transactionType AS transactionType, e.sourceCategory AS sourceCategory,
               e.paymentMethod AS paymentMethod,
               COALESCE(m.categoryId, e.suggestedCategory) AS effectiveCategory,
               iv.decision AS validityDecision,
               iv.origin AS validityOrigin,
               t.origin AS selfTransferOrigin,
               'DUPLICATE' AS duplicateSourceDecision,
               ds.canonicalEventId AS duplicateSourceCanonicalId
"""

/** 「同一笔交易」的银行影子不进入常规列表/统计，只进独立参考计数。 */
internal const val LEDGER_SHADOW_EXCLUSION: String = """
        WHERE NOT EXISTS (
                  SELECT 1 FROM event_links sh
                  WHERE sh.kind = 'SAME_TRANSACTION' AND sh.secondaryEventId = e.eventId)
"""
