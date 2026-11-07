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
        note = "支持招商银行官方 App 导出普通账单/信用卡对账单后发到已验证邮箱；Open API 仍需官方授权",
    )

    override fun startSync(): SyncOutcome = SyncOutcome.NeedsUserAction(
        title = "招商银行需要官方 App 导出账单",
        detail = "普通账单和信用卡账单都可以在招商银行官方 App 内发送到已验证邮箱，App 不收集网银密码。",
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
        note = "支持微信官方账单下载后发送到已验证邮箱；当前仍保留文件导入入口",
    )

    override fun startSync(): SyncOutcome = SyncOutcome.NeedsUserAction(
        title = "微信需要在官方页面申请账单",
        detail = "从微信账单下载个人对账文件并发送到已验证邮箱，或下载后手动导入。",
    )
}
