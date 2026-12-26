package com.relos.personalfinance.backup

import android.content.Context
import android.content.SharedPreferences
import com.relos.personalfinance.BuildConfig
import com.relos.personalfinance.MerchantCategoryRules
import com.relos.personalfinance.data.BudgetStore
import com.relos.personalfinance.data.FinanceDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL

data class BackupManifest(
    val schemaVersion: Int = 1,
    val appVersionName: String,
    val appVersionCode: Int,
    val dbVersion: Int,
    val createdAtEpochMs: Long,
    val eventCount: Int,
    val dbSha256: String,
)

data class NasBackupMeta(
    val exists: Boolean,
    val updatedAtEpochMs: Long = 0L,
    val sizeBytes: Long = 0L,
    val sha256: String = "",
    val historyCount: Int = 0,
)

/**
 * 全量加密备份与恢复管理器：
 * - 备份内容：完整 Room SQLite 数据库（先 WAL checkpoint 落盘）+ 全部非敏感用户偏好（分类/别名/规则/预算/显示设置）；
 * - 绝不包含 Android Keystore 邮箱密码密文；
 * - 恢复前先完成 AES-GCM 认证解密、manifest 与 SQLite 文件头校验，校验通过再原子替换数据库与偏好。
 */
object BackupRestoreManager {
    private const val MANIFEST_ENTRY = "manifest.json"
    private const val DB_ENTRY = "database/finance_hub.db"
    private const val PREF_PREFIX = "prefs/"
    private val SQLITE_HEADER = "SQLite format 3\u0000".toByteArray(Charsets.US_ASCII)

    /** 纳入备份的非敏感偏好文件（刻意排除邮箱密钥库）。 */
    private val BACKUP_PREF_NAMES = listOf(
        "summary_preferences",
        "merchant_aliases",
        "auto_rules",
        "maintenance_log",
        "custom_categories",
        "reconciliation_rules",
        MerchantCategoryRules.PREFERENCES_NAME,
        "ui_view_prefs",
        BudgetStore.PREF_NAME,
        "theme_preferences",
    )

    suspend fun createEncryptedBackup(
        context: Context,
        passphrase: String,
    ): Pair<ByteArray, BackupManifest> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val db = FinanceDatabase.get(appContext)
        val eventCount = db.dao().eventCount()
        // 先将 WAL 日志合并进主库文件，确保拷贝出来的 sqlite 文件包含全部最新修改。
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { cursor ->
            if (cursor.moveToFirst()) cursor.getInt(0)
        }
        val dbFile = appContext.getDatabasePath(FinanceDatabase.MAIN_DATABASE_NAME)
        if (!dbFile.isFile) throw IllegalStateException("找不到本地账本数据库文件")
        val dbBytes = dbFile.readBytes()
        if (dbBytes.size < SQLITE_HEADER.size || !dbBytes.copyOfRange(0, SQLITE_HEADER.size).contentEquals(SQLITE_HEADER)) {
            throw IllegalStateException("本地账本数据库格式异常")
        }
        val manifest = BackupManifest(
            schemaVersion = 1,
            appVersionName = BuildConfig.VERSION_NAME,
            appVersionCode = BuildConfig.VERSION_CODE,
            dbVersion = db.openHelper.readableDatabase.version,
            createdAtEpochMs = System.currentTimeMillis(),
            eventCount = eventCount,
            dbSha256 = EncryptedBackupCodec.sha256Hex(dbBytes),
        )
        val entries = LinkedHashMap<String, ByteArray>()
        entries[MANIFEST_ENTRY] = manifestToJson(manifest).toByteArray(Charsets.UTF_8)
        entries[DB_ENTRY] = dbBytes
        for (prefName in BACKUP_PREF_NAMES) {
            val prefs = appContext.getSharedPreferences(prefName, Context.MODE_PRIVATE)
            if (prefs.all.isNotEmpty()) {
                entries["$PREF_PREFIX$prefName.json"] = serializePrefs(prefs).toByteArray(Charsets.UTF_8)
            }
        }
        val plainZip = EncryptedBackupCodec.packZip(entries)
        val encrypted = EncryptedBackupCodec.encrypt(plainZip, passphrase)
        encrypted to manifest
    }

    suspend fun restoreEncryptedBackup(
        context: Context,
        encryptedBytes: ByteArray,
        passphrase: String,
    ): BackupManifest = withContext(Dispatchers.IO) {
        val plainZip = EncryptedBackupCodec.decrypt(encryptedBytes, passphrase)
        val entries = EncryptedBackupCodec.unpackZip(plainZip)
        val manifestBytes = entries[MANIFEST_ENTRY]
            ?: throw IllegalArgumentException("备份缺少 manifest 清单文件")
        val dbBytes = entries[DB_ENTRY]
            ?: throw IllegalArgumentException("备份缺少数据库文件")
        if (dbBytes.size < SQLITE_HEADER.size || !dbBytes.copyOfRange(0, SQLITE_HEADER.size).contentEquals(SQLITE_HEADER)) {
            throw IllegalArgumentException("备份中的数据库文件损坏")
        }
        val manifest = parseManifest(manifestBytes.toString(Charsets.UTF_8))
        val actualSha = EncryptedBackupCodec.sha256Hex(dbBytes)
        if (manifest.dbSha256.isNotBlank() && !manifest.dbSha256.equals(actualSha, ignoreCase = true)) {
            throw IllegalArgumentException("备份数据库 SHA-256 校验失败")
        }

        val appContext = context.applicationContext
        // 关闭当前 Room 单例再替换文件，并清掉旧 WAL/SHM 防止脏日志覆盖新库。
        FinanceDatabase.closeForRestore()
        val dbFile = appContext.getDatabasePath(FinanceDatabase.MAIN_DATABASE_NAME)
        dbFile.parentFile?.mkdirs()
        File(dbFile.path + "-wal").delete()
        File(dbFile.path + "-shm").delete()
        val tempFile = File(dbFile.parentFile, "${FinanceDatabase.MAIN_DATABASE_NAME}.restore.tmp")
        tempFile.writeBytes(dbBytes)
        if (dbFile.exists() && !dbFile.delete()) {
            tempFile.delete()
            throw IOException("无法替换现有数据库文件")
        }
        if (!tempFile.renameTo(dbFile)) {
            tempFile.copyTo(dbFile, overwrite = true)
            tempFile.delete()
        }

        for (prefName in BACKUP_PREF_NAMES) {
            val raw = entries["$PREF_PREFIX$prefName.json"]?.toString(Charsets.UTF_8)
            val prefs = appContext.getSharedPreferences(prefName, Context.MODE_PRIVATE)
            if (raw != null) {
                restorePrefs(prefs, raw)
            }
        }
        manifest
    }

    private fun manifestToJson(m: BackupManifest): String = JSONObject().apply {
        put("schemaVersion", m.schemaVersion)
        put("appVersionName", m.appVersionName)
        put("appVersionCode", m.appVersionCode)
        put("dbVersion", m.dbVersion)
        put("createdAtEpochMs", m.createdAtEpochMs)
        put("eventCount", m.eventCount)
        put("dbSha256", m.dbSha256)
    }.toString()

    private fun parseManifest(raw: String): BackupManifest {
        val json = JSONObject(raw)
        return BackupManifest(
            schemaVersion = json.optInt("schemaVersion", 1),
            appVersionName = json.optString("appVersionName", ""),
            appVersionCode = json.optInt("appVersionCode", 0),
            dbVersion = json.optInt("dbVersion", 0),
            createdAtEpochMs = json.optLong("createdAtEpochMs", 0L),
            eventCount = json.optInt("eventCount", 0),
            dbSha256 = json.optString("dbSha256", ""),
        )
    }

    private fun serializePrefs(prefs: SharedPreferences): String {
        val root = JSONObject()
        for ((key, value) in prefs.all) {
            val item = JSONObject()
            when (value) {
                is String -> {
                    item.put("t", "S")
                    item.put("v", value)
                }
                is Boolean -> {
                    item.put("t", "B")
                    item.put("v", value)
                }
                is Int -> {
                    item.put("t", "I")
                    item.put("v", value)
                }
                is Long -> {
                    item.put("t", "L")
                    item.put("v", value)
                }
                is Float -> {
                    item.put("t", "F")
                    item.put("v", value.toDouble())
                }
                is Set<*> -> {
                    item.put("t", "SS")
                    val arr = JSONArray()
                    value.filterIsInstance<String>().forEach { arr.put(it) }
                    item.put("v", arr)
                }
                else -> continue
            }
            root.put(key, item)
        }
        return root.toString()
    }

    private fun restorePrefs(prefs: SharedPreferences, rawJson: String) {
        val root = JSONObject(rawJson)
        val editor = prefs.edit().clear()
        val keys = root.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val item = root.optJSONObject(key) ?: continue
            when (item.optString("t")) {
                "S" -> editor.putString(key, item.optString("v", ""))
                "B" -> editor.putBoolean(key, item.optBoolean("v", false))
                "I" -> editor.putInt(key, item.optInt("v", 0))
                "L" -> editor.putLong(key, item.optLong("v", 0L))
                "F" -> editor.putFloat(key, item.optDouble("v", 0.0).toFloat())
                "SS" -> {
                    val arr = item.optJSONArray("v")
                    val set = LinkedHashSet<String>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) set.add(arr.optString(i, ""))
                    }
                    editor.putStringSet(key, set)
                }
            }
        }
        editor.commit()
    }
}

/**
 * 与 NAS 私有下载/备份服务交互的 HTTP 客户端（仅上传客户端 AES-256-GCM 密文，NAS 端零明文）。
 */
object NasBackupClient {
    const val DEFAULT_BASE_URL = "http://100.117.33.27:8768"
    private const val PREF_NAME = "nas_backup_prefs"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_LAST_BACKUP_MS = "last_backup_ms"
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_DOWNLOAD_BYTES = 64 * 1024 * 1024

    fun loadBaseUrl(context: Context): String =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_BASE_URL, DEFAULT_BASE_URL)
            ?.trim()
            ?.trimEnd('/')
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: DEFAULT_BASE_URL

    fun saveBaseUrl(context: Context, url: String) {
        val cleaned = url.trim().trimEnd('/')
        if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
            context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_BASE_URL, cleaned).apply()
        }
    }

    fun loadLastBackupEpochMs(context: Context): Long =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_BACKUP_MS, 0L)

    fun saveLastBackupEpochMs(context: Context, epochMs: Long) {
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putLong(KEY_LAST_BACKUP_MS, epochMs).apply()
    }

    suspend fun fetchMeta(baseUrl: String): NasBackupMeta = withContext(Dispatchers.IO) {
        val conn = openConnection("${baseUrl.trimEnd('/')}/backup/meta", "GET")
        try {
            val code = conn.responseCode
            if (code == 404) return@withContext NasBackupMeta(exists = false)
            if (code !in 200..299) throw IOException("NAS 返回 HTTP $code，请确认 NAS 备份服务已升级")
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseMeta(body)
        } finally {
            conn.disconnect()
        }
    }

    suspend fun uploadLatest(baseUrl: String, encryptedBytes: ByteArray): NasBackupMeta = withContext(Dispatchers.IO) {
        val conn = openConnection("${baseUrl.trimEnd('/')}/backup/latest", "PUT").apply {
            doOutput = true
            setRequestProperty("Content-Type", "application/octet-stream")
            setFixedLengthStreamingMode(encryptedBytes.size)
        }
        try {
            conn.outputStream.use { it.write(encryptedBytes) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = runCatching { conn.errorStream?.bufferedReader()?.readText().orEmpty() }.getOrDefault("")
                throw IOException("上传到 NAS 失败（HTTP $code）${if (err.isNotBlank()) "：$err" else ""}")
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseMeta(body)
        } finally {
            conn.disconnect()
        }
    }

    suspend fun downloadLatest(baseUrl: String): ByteArray = withContext(Dispatchers.IO) {
        val conn = openConnection("${baseUrl.trimEnd('/')}/backup/latest", "GET")
        try {
            val code = conn.responseCode
            if (code == 404) throw IOException("NAS 上还没有保存过加密备份")
            if (code !in 200..299) throw IOException("从 NAS 下载备份失败（HTTP $code）")
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_DOWNLOAD_BYTES) throw IOException("备份文件超过 64 MiB 限制")
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(url: String, method: String): HttpURLConnection =
        (URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
        }

    private fun parseMeta(body: String): NasBackupMeta {
        val json = JSONObject(body)
        return NasBackupMeta(
            exists = json.optBoolean("exists", false),
            updatedAtEpochMs = json.optLong("updatedAtEpochMs", 0L),
            sizeBytes = json.optLong("sizeBytes", 0L),
            sha256 = json.optString("sha256", ""),
            historyCount = json.optInt("historyCount", 0),
        )
    }
}
