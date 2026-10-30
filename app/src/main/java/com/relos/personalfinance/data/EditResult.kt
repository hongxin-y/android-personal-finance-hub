package com.relos.personalfinance.data

/**
 * 审计 D-12：分类 / 本人互转 / 金额拆分 / 退款匹配共用的统一编辑结果。
 *
 * 约定（同时满足 P0-07）：
 * - 保存由结果驱动，只有 [Success] 才允许关闭编辑弹窗；
 * - [Error] 必须留在原处、保留用户草稿并显示原因；
 * - [Loading] 期间禁用重复提交与关闭手势。
 */
sealed interface EditResult {
    /** 没有进行中的编辑。 */
    data object Idle : EditResult

    /** 正在保存，禁止重复提交。 */
    data object Loading : EditResult

    /** 保存成功；[message] 用于一次性提示，[token] 用于区分多次相同成功。 */
    data class Success(val message: String, val token: Long = 0L) : EditResult

    /** 保存失败；[message] 必须展示给用户，草稿保留。 */
    data class Error(val message: String) : EditResult
}
