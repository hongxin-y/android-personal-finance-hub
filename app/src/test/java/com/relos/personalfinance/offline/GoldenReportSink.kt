package com.relos.personalfinance.offline

import java.io.File

/**
 * 黄金用例报告落盘（规格 §八.5「33 组黄金用例的逐项结果」）：
 * 既打印到测试输出，也追加写进 `build/offline-replay/golden-cases.txt`，
 * 方便生成交付文档时直接取真实运行结果。路径固定、不含任何账单路径。
 */
object GoldenReportSink {
    @Volatile
    private var target: File? = null

    /**
     * 报告目录：优先进程工作目录下的 `offline-replay-output/`（Gradle 跑测试时就是模块目录），
     * 取不到时退回系统临时目录。两条路径都不包含账单目录。
     */
    fun outputDirectory(): File {
        val candidate = File(System.getProperty("user.dir") ?: ".", "offline-replay-output")
        return if (candidate.parentFile?.canWrite() == true) candidate else File(System.getProperty("java.io.tmpdir"), "offline-replay-output")
    }

    fun configure(file: File) {
        target = file
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()
    }

    fun append(text: String) {
        val file = target ?: return
        file.parentFile?.mkdirs()
        file.appendText(text + "\n")
    }
}
