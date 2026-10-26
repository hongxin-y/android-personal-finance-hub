package com.relos.personalfinance.sync

import com.relos.personalfinance.data.ProviderKey

enum class SyncMode { FILE_IMPORT, OFFICIAL_AUTHORIZATION, SNAPSHOT_ONLY }

data class ProviderCapability(
    val provider: ProviderKey,
    val modes: Set<SyncMode>,
    val verified: Boolean,
    val note: String,
)

sealed interface SyncOutcome {
    data class NeedsUserAction(val title: String, val detail: String) : SyncOutcome
    data class Unsupported(val reason: String) : SyncOutcome
}

interface ProviderAdapter {
    val capability: ProviderCapability
    fun startSync(): SyncOutcome
}

class CmbAdapter : ProviderAdapter {
    override val capability = ProviderCapability(
        provider = ProviderKey.CMB,
        modes = setOf(SyncMode.FILE_IMPORT, SyncMode.OFFICIAL_AUTHORIZATION),
        verified = false,
        note = "Open API 产品和移动授权尚需真实开发者账号/真机验证；文件导入可先用",
    )

    override fun startSync(): SyncOutcome = SyncOutcome.NeedsUserAction(
        title = "招商银行需要官方授权或明细文件",
        detail = "先在招行官方页面完成授权，或从手机银行导出 PDF/Excel/CSV。App 不收集网银密码。",
    )
}

class AlipayAdapter : ProviderAdapter {
    override val capability = ProviderCapability(
        provider = ProviderKey.ALIPAY,
        modes = setOf(SyncMode.FILE_IMPORT),
        verified = true,
        note = "初版使用支付宝官方账单文件导入；自动申请账单尚未验证",
    )

    override fun startSync(): SyncOutcome = SyncOutcome.NeedsUserAction(
        title = "支付宝需要导入官方账单",
        detail = "请在支付宝申请个人对账账单，下载后通过文件选择器导入。",
    )
}

class WechatAdapter : ProviderAdapter {
    override val capability = ProviderCapability(
        provider = ProviderKey.WECHAT,
        modes = setOf(SyncMode.FILE_IMPORT),
        verified = false,
        note = "接口预留；当前版本需要真实账单样本适配",
    )

    override fun startSync(): SyncOutcome = SyncOutcome.NeedsUserAction(
        title = "微信需要导入官方账单",
        detail = "请从微信账单下载个人对账文件后导入。",
    )
}
