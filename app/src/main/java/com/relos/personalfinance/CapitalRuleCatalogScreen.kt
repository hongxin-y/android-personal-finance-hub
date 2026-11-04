package com.relos.personalfinance

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.CapitalGuardSpec
import com.relos.personalfinance.data.CapitalRuleCatalog
import com.relos.personalfinance.data.CapitalRuleSpec
import com.relos.personalfinance.data.CapitalSplitRuleSpec

/**
 * v0.16（规格 §B2）：**只读**的「资金性质与统计规则」页。
 *
 * 数据全部来自 [CapitalRuleCatalog]——和 [com.relos.personalfinance.data.CapitalTransferRules]
 * 执行判定时读的是同一个对象，所以界面展示的关键词、顺序、命中后的口径不可能与引擎不一致。
 *
 * 第一阶段只读：不支持在界面上编辑内置关键词（规格 §B2 明确要求）。
 * [highlightRuleId] 用于从交易详情的「规则命中诊断」跳进来时定位到具体一条规则。
 */
@Composable
internal fun CapitalRuleCatalogScreen(
    onClose: () -> Unit,
    highlightRuleId: String? = null,
    rules: List<CapitalRuleSpec> = CapitalRuleCatalog.rules,
    guards: List<CapitalGuardSpec> = CapitalRuleCatalog.guards,
    splitRule: CapitalSplitRuleSpec = CapitalRuleCatalog.splitRule,
    selfTransferRules: List<CapitalRuleSpec> = CapitalRuleCatalog.selfTransferRules,
) {
    val listState = rememberLazyListState()
    val highlightIndex = rules.indexOfFirst { it.ruleId == highlightRuleId }
    // 结构：0 头部 / 1 概念说明 / 2 规则区标题，之后每条规则一个 item。
    LaunchedEffect(highlightRuleId, rules) {
        if (highlightIndex >= 0) listState.animateScrollToItem(3 + highlightIndex)
    }
    LazyColumn(
        Modifier.fillMaxSize().testTag("capital-rule-catalog"),
        state = listState,
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("资金性质与统计规则", style = MaterialTheme.typography.headlineSmall)
                TextButton(onClick = onClose, modifier = Modifier.testTag("capital-rule-close")) { Text("完成") }
            }
        }
        item {
            Surface(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("先分清这五件事", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "① 资金性质：这笔钱是消费、收入，还是自己的本金在账户之间移动；" +
                            "② 交易是否真实发生（有效性）；③ 是否本人账户互转；" +
                            "④ 是否计入个人消费/收入与现金流；⑤ 消费分类。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "本页只展示内置规则，不能在界面上修改关键词；改规则仍走「自动分类规则」。 " +
                            "规则只在本机运行，不会因为打开本页而重算任何历史交易。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        item {
            Text("本金 / 账户间划转规则（按优先级从上到下匹配，命中即停）", style = MaterialTheme.typography.titleMedium)
        }
        items(rules.size) { index ->
            val spec = rules[index]
            RuleCard(spec, highlighted = spec.ruleId == highlightRuleId)
        }
        item {
            Text("保护条件（命中后上面的本金规则不生效）", style = MaterialTheme.typography.titleMedium)
        }
        items(guards.size) { index ->
            GuardCard(guards[index])
        }
        item {
            Text("拆分字段规则", style = MaterialTheme.typography.titleMedium)
        }
        item {
            SplitCard(splitRule)
        }
        item {
            Text("本人互转（自动语义，个人口径排除）", style = MaterialTheme.typography.titleMedium)
        }
        items(selfTransferRules.size) { index ->
            RuleCard(selfTransferRules[index], highlighted = selfTransferRules[index].ruleId == highlightRuleId)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleCard(spec: CapitalRuleSpec, highlighted: Boolean) {
    val shape = RoundedCornerShape(18.dp)
    val base = Modifier.fillMaxWidth()
    val decorated = if (highlighted) {
        base.border(2.dp, MaterialTheme.colorScheme.primary, shape)
    } else {
        base
    }
    Surface(decorated.testTag("capital-rule-${spec.ruleId}"), shape = shape, color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("#${spec.priority} ${spec.label}", style = MaterialTheme.typography.titleMedium)
                Text(spec.source.label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
            }
            Text("类别：${spec.category.label}", style = MaterialTheme.typography.bodySmall)
            Text(
                "匹配字段：${spec.fields.joinToString("；") { it.label }}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text("匹配条件：${spec.conditions}", style = MaterialTheme.typography.bodySmall)
            Text("关键词（${spec.phrases.size}）", style = MaterialTheme.typography.labelMedium)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                spec.phrases.forEachIndexed { index, phrase ->
                    Text(
                        phrase,
                        Modifier
                            .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(6.dp))
                            .testTag("capital-rule-phrase-${spec.ruleId}-$index")
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }
            Text("命中后：${spec.description}", style = MaterialTheme.typography.bodySmall)
            Text("个人消费：${spec.personalExpenseEffect}", style = MaterialTheme.typography.bodySmall)
            Text("现金流：${spec.cashFlowEffect}", style = MaterialTheme.typography.bodySmall)
            Text(
                if (spec.overrideable) "可以被用户覆盖：是" else "可以被用户覆盖：否",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (spec.overrideNote.isNotBlank()) {
                Text(spec.overrideNote, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GuardCard(spec: CapitalGuardSpec) {
    Surface(
        Modifier.fillMaxWidth().testTag("capital-guard-${spec.guardId}"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(spec.label, style = MaterialTheme.typography.titleMedium)
            Text("匹配字段：${spec.fields.joinToString("；") { it.label }}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(spec.description, style = MaterialTheme.typography.bodySmall)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                spec.phrases.forEachIndexed { index, phrase ->
                    Text(
                        phrase,
                        Modifier
                            .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(6.dp))
                            .testTag("capital-guard-phrase-${spec.guardId}-$index")
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
            Text("效果：${spec.effect}", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SplitCard(spec: CapitalSplitRuleSpec) {
    Surface(
        Modifier.fillMaxWidth().testTag("capital-rule-${spec.ruleId}"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("#${CapitalRuleCatalog.rules.size + 1} ${spec.label}", style = MaterialTheme.typography.titleMedium)
            Text(spec.description, style = MaterialTheme.typography.bodySmall)
            Text("产品词：${spec.products.joinToString("、")}", style = MaterialTheme.typography.bodySmall)
            Text("动作词：${spec.actions.joinToString("、")}", style = MaterialTheme.typography.bodySmall)
            Text("个人消费：${spec.personalExpenseEffect}", style = MaterialTheme.typography.bodySmall)
            Text("现金流：${spec.cashFlowEffect}", style = MaterialTheme.typography.bodySmall)
        }
    }
}
