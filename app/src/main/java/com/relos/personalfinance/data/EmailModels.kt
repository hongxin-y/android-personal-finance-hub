package com.relos.personalfinance.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 本地邮箱连接的元数据。密码/应用专用密码永远不进 Room，
 * [secretAlias] 只指向 Android Keystore 加密存储中的条目。
 */
@Entity(
    tableName = "email_accounts",
    indices = [Index(value = ["email"], unique = true)],
)
data class EmailAccountEntity(
    @PrimaryKey val accountId: String,
    val email: String,
    val displayName: String,
    val provider: String,
    val username: String,
    val imapHost: String,
    val imapPort: Int,
    val imapSsl: Boolean,
    val smtpHost: String,
    val smtpPort: Int,
    val smtpSsl: Boolean,
    val smtpStartTls: Boolean,
    val secretAlias: String,
    val verificationStatus: String,
    val verificationCodeHash: String? = null,
    val verificationRequestedAtEpochMs: Long? = null,
    val verifiedAtEpochMs: Long? = null,
    val enabled: Boolean = true,
    val lastSyncAtEpochMs: Long? = null,
    val lastSyncError: String? = null,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
)

enum class EmailVerificationStatus {
    PENDING,
    VERIFIED,
    ERROR,
}

/** 只记录邮件/附件的处理结果，用于跨邮箱去重、加密压缩包待解锁与失败可追踪。 */
@Entity(
    tableName = "email_attachment_imports",
    primaryKeys = ["accountId", "messageKey", "attachmentSha256"],
    indices = [
        Index(value = ["attachmentSha256"], unique = true),
        Index(value = ["accountId", "receivedAtEpochMs"]),
    ],
)
data class EmailAttachmentImportEntity(
    val accountId: String,
    val messageKey: String,
    val attachmentSha256: String,
    val attachmentName: String,
    val subject: String,
    val receivedAtEpochMs: Long,
    val status: String,
    val attemptId: String? = null,
    val errorMessage: String? = null,
    val createdAtEpochMs: Long,
    val providerId: String = "",
    val localFilePath: String? = null,
    val passwordHint: String? = null,
)

object EmailAttachmentImportStatus {
    const val IMPORTED = "IMPORTED"
    const val PENDING_PASSWORD = "PENDING_PASSWORD"
    const val DISMISSED = "DISMISSED"
    const val FAILED = "FAILED"
}

data class EmailAccountDraft(
    val email: String,
    val displayName: String,
    val password: String,
    val imapHost: String,
    val imapPort: Int,
    val imapSsl: Boolean,
    val smtpHost: String,
    val smtpPort: Int,
    val smtpSsl: Boolean,
    val smtpStartTls: Boolean,
)

data class EmailProviderPreset(
    val provider: String,
    val imapHost: String,
    val imapPort: Int,
    val imapSsl: Boolean,
    val smtpHost: String,
    val smtpPort: Int,
    val smtpSsl: Boolean,
    val smtpStartTls: Boolean,
)

object EmailProviderPresets {
    fun forAddress(address: String): EmailProviderPreset {
        val domain = address.substringAfter('@', "").lowercase()
        return when {
            domain == "gmail.com" || domain.endsWith(".googlemail.com") -> EmailProviderPreset(
                provider = "Gmail",
                imapHost = "imap.gmail.com",
                imapPort = 993,
                imapSsl = true,
                smtpHost = "smtp.gmail.com",
                smtpPort = 465,
                smtpSsl = true,
                smtpStartTls = false,
            )
            domain == "qq.com" -> EmailProviderPreset(
                provider = "QQ 邮箱",
                imapHost = "imap.qq.com",
                imapPort = 993,
                imapSsl = true,
                smtpHost = "smtp.qq.com",
                smtpPort = 465,
                smtpSsl = true,
                smtpStartTls = false,
            )
            domain == "163.com" || domain == "126.com" || domain == "yeah.net" -> EmailProviderPreset(
                provider = "网易邮箱",
                imapHost = "imap." + domain,
                imapPort = 993,
                imapSsl = true,
                smtpHost = "smtp." + domain,
                smtpPort = 465,
                smtpSsl = true,
                smtpStartTls = false,
            )
            domain == "outlook.com" || domain == "hotmail.com" || domain == "live.com" -> EmailProviderPreset(
                provider = "Outlook",
                imapHost = "outlook.office365.com",
                imapPort = 993,
                imapSsl = true,
                smtpHost = "smtp.office365.com",
                smtpPort = 587,
                smtpSsl = false,
                smtpStartTls = true,
            )
            else -> EmailProviderPreset(
                provider = if (domain.isBlank()) "自定义邮箱" else domain,
                imapHost = "",
                imapPort = 993,
                imapSsl = true,
                smtpHost = "",
                smtpPort = 465,
                smtpSsl = true,
                smtpStartTls = false,
            )
        }
    }
}
