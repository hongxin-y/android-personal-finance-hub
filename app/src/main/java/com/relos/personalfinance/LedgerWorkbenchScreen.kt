package com.relos.personalfinance

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.relos.personalfinance.data.ledger.LedgerDiagnosticsSnapshot

/**
 * v2 账务工作台的入口页。它把账户/覆盖/N:M 状态和写入约束放在同一个可解释页面，
 * 具体交易仍从账单详情进入现有对账、退款和拆分入口，避免产生第二套不一致的业务操作。
 */
@Composable
internal fun LedgerWorkbenchScreen(
    snapshot: LedgerDiagnosticsSnapshot?,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("账务工作台", style = MaterialTheme.typography.headlineSmall)
            TextButton(onClick = onClose) { Text("返回设置") }
        }
        Text(
            "这里展示 v2 账务模型的只读状态。来源记录始终保留；跨来源匹配、退款分配和内部还款" +
                "都必须经过统一守恒校验和单事务提交。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ContentCard {
            Text("数据模型状态", style = MaterialTheme.typography.titleMedium)
            if (snapshot == null) {
                Text("尚未读取状态。", modifier = Modifier.testTag("ledger-workbench-empty"))
            } else {
                Text("账户 ${snapshot.accountCount} · 覆盖 ${snapshot.coverageCount} · 经济事件 ${snapshot.economicEventCount}")
                Text("来源分配 ${snapshot.recordAllocationCount} · 退款分配 ${snapshot.refundAllocationCount}")
                Text("转账腿 ${snapshot.transferLegCount} · 已提交操作 ${snapshot.operationCount}")
            }
            PButtonSecondary(
                onClick = onRefresh,
                modifier = Modifier.fillMaxWidth().testTag("ledger-workbench-refresh"),
            ) { Text("刷新只读状态") }
        }
        ContentCard {
            Text("操作入口", style = MaterialTheme.typography.titleMedium)
            Text(
                "在账单详情中可进入同笔关联、退款关联和金额拆分；整理页保留自动候选与人工确认。" +
                    "候选找不到时仍可搜索全库，卡尾冲突、跨币种和超额分配会显示具体原因并阻止提交。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "账户覆盖和还款判定在导入诊断中以来源文件为依据；扫描结果只读，用户确认后才会产生 v2 操作记录。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}
