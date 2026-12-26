package com.relos.personalfinance.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 本地全量备份的零知识加密编解码器（纯 JVM，无 Android 依赖）。
 *
 * 容器格式：
 * - `MAGIC`（6 字节）：ASCII `PFBK01`
 * - `salt`（16 字节）：随机盐
 * - `iv`（12 字节）：随机 GCM Nonce
 * - `ciphertext`：PBKDF2WithHmacSHA256 (120,000 次迭代) 派生 AES-256-GCM 密文（含 128-bit 认证标签）
 *
 * 密码错或文件任意字节被篡改时 GCM 认证直接失败，绝不产出损坏明文。
 */
object EncryptedBackupCodec {
    val MAGIC: ByteArray = "PFBK01".toByteArray(Charsets.US_ASCII)
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128
    private const val PBKDF2_ITERATIONS = 120_000
    private const val MAX_ARCHIVE_BYTES = 64 * 1024 * 1024

    fun encrypt(plainZip: ByteArray, passphrase: String): ByteArray {
        val secret = passphrase.trim()
        require(secret.length >= 4) { "请设置至少 4 位备份密码" }
        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }
        val key = deriveKey(secret, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(MAGIC)
        val ciphertext = cipher.doFinal(plainZip)
        val out = ByteArrayOutputStream(MAGIC.size + SALT_BYTES + IV_BYTES + ciphertext.size)
        out.write(MAGIC)
        out.write(salt)
        out.write(iv)
        out.write(ciphertext)
        return out.toByteArray()
    }

    fun decrypt(encrypted: ByteArray, passphrase: String): ByteArray {
        val secret = passphrase.trim()
        require(secret.isNotEmpty()) { "请输入备份密码" }
        val headerSize = MAGIC.size + SALT_BYTES + IV_BYTES
        if (encrypted.size <= headerSize + 16 || !encrypted.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
            throw IllegalArgumentException("这不是有效的加密备份文件（文件头不匹配）")
        }
        val salt = encrypted.copyOfRange(MAGIC.size, MAGIC.size + SALT_BYTES)
        val iv = encrypted.copyOfRange(MAGIC.size + SALT_BYTES, headerSize)
        val ciphertext = encrypted.copyOfRange(headerSize, encrypted.size)
        val key = deriveKey(secret, salt)
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(MAGIC)
            cipher.doFinal(ciphertext)
        } catch (e: GeneralSecurityException) {
            throw IllegalArgumentException("备份密码不正确或备份文件已损坏", e)
        }
    }

    fun packZip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, bytes) in entries.toSortedMap()) {
                require(!name.contains("..") && !name.startsWith("/")) { "非法归档路径：$name" }
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    fun unpackZip(zipBytes: ByteArray): Map<String, ByteArray> {
        val result = LinkedHashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (entry.isDirectory || name.contains("..") || name.startsWith("/")) {
                    zis.closeEntry()
                    continue
                }
                val buf = ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val read = zis.read(chunk)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_ARCHIVE_BYTES) {
                        throw IllegalArgumentException("备份内容超出 64 MiB 安全上限")
                    }
                    buf.write(chunk, 0, read)
                }
                result[name] = buf.toByteArray()
                zis.closeEntry()
            }
        }
        return result
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_BITS)
        return try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            SecretKeySpec(bytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }
}
