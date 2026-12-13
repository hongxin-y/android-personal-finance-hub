package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.EventWithProvenance
import java.math.BigDecimal

/**
 * v0.13.4（用户反馈第 4 轮 · 之二）：整理页两个列表共用的搜索与排序模型。
 *
 * 用户原话：「已匹配到的退款/跨平台交易也给个搜索器和排序 按金额时间选」。
 * 两个列表的元素类型不同（`SameTransactionPair` / `RefundMatch`），但用户要找的是同一批字段：
 * 商户、商品、备注、订单号、金额、时间。所以这里只定义**排序枚举 + 关键词匹配 + 统一搜索条**。
 */
internal enum class OrganizeSort(val label: String) {
    TIME_DESC("时间（新→旧）"),
    TIME_ASC("时间（旧→新）"),
    AMOUNT_DESC("金额（大→小）"),
    AMOUNT_ASC("金额（小→大）"),
}

internal object OrganizeSearch {
    /**
     * 关键词是否命中 [fields] 中任意一项（大小写不敏感、忽略首尾空白）。
     *
     * 空白关键词视为「不筛选」。空格分隔的多个关键词要求**全部**命中（AND），
     * 这样「星巴克 45」能同时限定商户与金额；单关键词仍是最常用的模糊搜索。
     */
    fun matches(query: String, fields: List<String?>): Boolean {
        val terms = query.trim().lowercase().split(' ', '\u3000').filter { it.isNotEmpty() }
        if (terms.isEmpty()) return true
        val haystack = fields.filterNotNull().joinToString(" ").lowercase()
        return terms.all { haystack.contains(it) }
    }

    /** 金额统一走 [BigDecimal]，避免 "88.8" 与 "88.80" 的文本比较差异。 */
    fun amountOf(amountDecimal: String?): BigDecimal =
        runCatching { BigDecimal(amountDecimal?.trim().orEmpty()) }.getOrNull() ?: BigDecimal.ZERO

    /**
     * 稳定排序：金额相同时用时间兜底，保证同一份数据两次渲染顺序一致。
     *
     * 时间字段是 `yyyy-MM-dd HH:mm:ss` 形式的文本，字典序与时间序一致，不需要解析。
     */
    fun <T> sort(items: List<T>, sort: OrganizeSort, occurredAt: (T) -> String, amount: (T) -> String): List<T> {
        if (items.size < 2) return items
        val comparator: Comparator<T> = when (sort) {
            OrganizeSort.TIME_DESC -> compareByDescending { occurredAt(it) }
            OrganizeSort.TIME_ASC -> compareBy { occurredAt(it) }
            OrganizeSort.AMOUNT_DESC -> compareByDescending { amountOf(amount(it)) }
            OrganizeSort.AMOUNT_ASC -> compareBy { amountOf(amount(it)) }
        }
        return items.sortedWith(comparator.thenByDescending { occurredAt(it) })
    }

    /** 配对/匹配卡片的「代表记录」：同一笔交易可能在两边出现，取较新的一条更符合直觉。 */
    fun newest(events: List<EventWithProvenance>): EventWithProvenance? =
        events.filter { it.eventId.isNotBlank() }.maxByOrNull { it.occurredAtText }

    /** 卡片上参与关键词匹配的字段（商户、商品、备注、订单号、支付方式、平台）。 */
    fun fieldsOf(vararg events: EventWithProvenance?): List<String?> = events.flatMap { event ->
        if (event == null) {
            emptyList()
        } else {
            listOf(
                event.merchant,
                event.product,
                event.note,
                event.nativeId,
                event.paymentMethod,
                TransactionPresentation.sourceLabel(event),
            )
        }
    }
}

/**
 * 搜索框 + 排序菜单 + 结果计数。两个整理列表共用，避免一个页面有搜索另一个没有。
 *
 * 排序选择存进 [rememberSaveable]，切 Tab / 旋转屏幕都不会丢（与审计 S-05 同款要求）；
 * 关键词不落盘，离开页面即清空 —— 它是临时的查找动作，不是持久筛选条件。
 */
@Composable
internal fun OrganizeSearchBar(
    query: String,
    onQuery: (String) -> Unit,
    sort: OrganizeSort,
    onSort: (OrganizeSort) -> Unit,
    placeholder: String,
    tag: String,
    resultLabel: String,
) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ProtoTextField(
                value = query,
                onValueChange = onQuery,
                modifier = Modifier.fillMaxWidth().testTag(tag),
                singleLine = true,
                placeholder = {
                    Text(
                        placeholder,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                trailingIcon = if (query.isEmpty()) {
                    null
                } else {
                    {
                        TextButton(onClick = { onQuery("") }, modifier = Modifier.testTag("$tag-clear")) {
                            Text("清空", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                },
            )
            LedgerPair(
                minimumStart = 120.dp,
                centered = true,
                alignEndWhenStacked = false,
                start = {
                    Text(
                        resultLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                end = {
                    ProtoFilterMenu(
                        label = "排序：${sort.label}",
                        options = OrganizeSort.entries.map { it.name to it.label },
                        selected = sort.name,
                        onSelected = { id -> OrganizeSort.entries.firstOrNull { it.name == id }?.let(onSort) },
                        filled = true,
                        modifier = Modifier.testTag("$tag-sort"),
                    )
                },
            )
        }
    }
}
