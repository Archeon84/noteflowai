package com.noteflowai.app.data

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.noteflowai.app.data.chat.ChatRepository
import com.noteflowai.app.data.chat.ChatSession
import com.noteflowai.app.data.settings.SettingsManager
import com.noteflowai.app.util.SafeLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.*
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class BackupManager(private val context: Context) {

    private val gson = Gson()
    private val notesDir = File(context.filesDir, "notes")
    private val recordingsDir = File(context.filesDir, "recordings")
    private val chatsDir = File(context.filesDir, "chats")

    private fun isWithinDirectory(file: File, dir: File): Boolean {
        val dirPath = dir.canonicalPath
        val filePath = file.canonicalPath
        return filePath == dirPath || filePath.startsWith(dirPath + File.separator)
    }

    private fun isValidEntryFileName(fileName: String): Boolean {
        return fileName.isNotBlank() &&
            !fileName.contains("..") &&
            !fileName.contains('/') &&
            !fileName.contains('\\')
    }

    data class BackupResult(val success: Boolean, val message: String, val file: File? = null)

    companion object {
        const val MAGIC_HEADER = "NFENC01"
        const val MAGIC_HEADER_V2 = "NFENC02"
        private const val HEADER_LENGTH_BYTES = 7 + 16 + 12 // magic + salt + iv
        private const val MAX_SETTINGS_JSON_BYTES = 1024 * 1024 // 1 MB cap for settings.json
        internal const val MAX_RESTORE_ENTRY_BYTES = 100L * 1024 * 1024 // 100 MB per text/default entry
        internal const val MAX_RESTORE_BINARY_ENTRY_BYTES = 256L * 1024 * 1024 // 256 MB per recording/DB entry
        internal const val MAX_RESTORE_TOTAL_BYTES = 512L * 1024 * 1024 // 512 MB total restored archive cap
        internal const val MAX_RESTORE_ENTRIES = 10_000
        private const val SALT_LENGTH_BYTES = 16
        private const val IV_LENGTH_BYTES = 12
        private const val KEY_LENGTH_BITS = 256
        private const val PBKDF2_ITERATIONS = 100_000
        private const val GCM_TAG_LENGTH_BITS = 128

        fun encryptContainer(
            inputStream: InputStream,
            outputStream: OutputStream,
            password: String
        ) {
            val random = SecureRandom()
            val salt = ByteArray(SALT_LENGTH_BYTES).also { random.nextBytes(it) }
            val iv = ByteArray(IV_LENGTH_BYTES).also { random.nextBytes(it) }

            val keySpec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LENGTH_BITS)
            val secretKeyFactory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val keyBytes = secretKeyFactory.generateSecret(keySpec).encoded
            val secretKey = SecretKeySpec(keyBytes, "AES")

            val header = ByteArrayOutputStream(HEADER_LENGTH_BYTES).apply {
                write(MAGIC_HEADER_V2.toByteArray(Charsets.US_ASCII))
                write(salt)
                write(iv)
            }.toByteArray()

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, gcmSpec)
            // Authenticate magic header, salt, and IV via GCM AAD
            cipher.updateAAD(header)

            outputStream.write(header)

            val buf = ByteArray(8192)
            while (true) {
                val read = inputStream.read(buf)
                if (read == -1) break
                val out = cipher.update(buf, 0, read)
                if (out != null && out.isNotEmpty()) outputStream.write(out)
            }
            val finalBlock = cipher.doFinal()
            if (finalBlock != null && finalBlock.isNotEmpty()) outputStream.write(finalBlock)
            outputStream.flush()
        }

        private fun readExact(input: InputStream, target: ByteArray): Boolean {
            var offset = 0
            while (offset < target.size) {
                val r = input.read(target, offset, target.size - offset)
                if (r == -1) return false
                offset += r
            }
            return true
        }

        fun decryptContainer(
            inputStream: InputStream,
            outputStream: OutputStream,
            password: String
        ) {
            val magicBytes = ByteArray(7)
            if (!readExact(inputStream, magicBytes)) {
                throw IllegalArgumentException("Invalid encrypted backup archive header")
            }
            val magic = String(magicBytes, Charsets.US_ASCII)
            val useHeaderAad = when (magic) {
                MAGIC_HEADER_V2 -> true
                MAGIC_HEADER -> false
                else -> throw IllegalArgumentException("Invalid encrypted backup archive header")
            }

            val salt = ByteArray(SALT_LENGTH_BYTES)
            if (!readExact(inputStream, salt)) {
                throw IllegalArgumentException("Corrupted backup header: incomplete salt")
            }

            val iv = ByteArray(IV_LENGTH_BYTES)
            if (!readExact(inputStream, iv)) {
                throw IllegalArgumentException("Corrupted backup header: incomplete IV")
            }

            val keySpec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LENGTH_BITS)
            val secretKeyFactory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            val keyBytes = secretKeyFactory.generateSecret(keySpec).encoded
            val secretKey = SecretKeySpec(keyBytes, "AES")

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, gcmSpec)
            if (useHeaderAad) {
                val header = ByteArrayOutputStream(HEADER_LENGTH_BYTES).apply {
                    write(magicBytes)
                    write(salt)
                    write(iv)
                }.toByteArray()
                cipher.updateAAD(header)
            }

            // Use explicit update()+doFinal() instead of CipherInputStream so AEADBadTagException
            // is guaranteed to throw on tamper or wrong password rather than being swallowed.
            val buf = ByteArray(8192)
            while (true) {
                val read = inputStream.read(buf)
                if (read == -1) break
                val out = cipher.update(buf, 0, read)
                if (out != null && out.isNotEmpty()) outputStream.write(out)
            }
            val finalBlock = cipher.doFinal()
            if (finalBlock != null && finalBlock.isNotEmpty()) outputStream.write(finalBlock)
            outputStream.flush()
        }
    }

    /**
     * Create a full backup file containing:
     * - settings.json (all DataStore preferences, credentials stripped)
     * - notes/ (all note files)
     * - recordings/ (all WAV files)
     * - chats/ (all chat session files)
     *
     * If [password] is provided, exports an AES-256-GCM encrypted `.enc.zip` container.
     * Otherwise exports a standard `.zip` file.
     */
    suspend fun createBackup(
        settingsManager: SettingsManager,
        noteRepository: NoteRepository,
        recordingRepository: RecordingRepository,
        chatRepository: ChatRepository,
        includeRecordings: Boolean = true,
        password: String? = null
    ): BackupResult = withContext(Dispatchers.IO) {
        try {
            val dateStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            val backupDir = File(context.filesDir, "NoteFlowAI_Backup")
            backupDir.mkdirs()

            val isEncrypted = !password.isNullOrBlank()
            val extension = if (isEncrypted) "enc.zip" else "zip"
            val backupFile = File(backupDir, "NoteFlowAI_Backup_$dateStr.$extension")

            // Collect all settings (API keys and private credentials are intentionally excluded).
            val settingsJson = collectSettings(settingsManager)
            val tempMemorySnapshot = File(context.cacheDir, "temp_memory_backup_$dateStr.db")
            val hasMemorySnapshot = try {
                com.noteflowai.app.data.memory.db.MemoryDatabase.exportPortableSnapshot(context, tempMemorySnapshot)
            } catch (_: Throwable) {
                false
            }

            fun writeArchiveEntries(zos: ZipOutputStream) {
                var totalBytes = 0L
                fun checkEntryAndTotal(label: String, size: Long, isBinary: Boolean) {
                    val entryCap = if (isBinary) MAX_RESTORE_BINARY_ENTRY_BYTES else MAX_RESTORE_ENTRY_BYTES
                    if (size > entryCap) {
                        throw IllegalArgumentException(
                            "Backup entry '$label' (${size / (1024 * 1024)} MB) exceeds max allowed size (${entryCap / (1024 * 1024)} MB)"
                        )
                    }
                    totalBytes += size
                    if (totalBytes > MAX_RESTORE_TOTAL_BYTES) {
                        throw IllegalArgumentException(
                            "Total backup size exceeds max restorable limit (${MAX_RESTORE_TOTAL_BYTES / (1024 * 1024)} MB)"
                        )
                    }
                }

                val settingsBytes = settingsJson.toByteArray(Charsets.UTF_8)
                checkEntryAndTotal("settings.json", settingsBytes.size.toLong(), isBinary = false)
                putZipEntry(zos, "settings.json", settingsBytes)

                if (notesDir.exists()) {
                    notesDir.listFiles()?.forEach { file ->
                        if (file.isFile) {
                            val bytes = com.noteflowai.app.security.EncryptedFileStore.readText(file).toByteArray(Charsets.UTF_8)
                            checkEntryAndTotal("notes/${file.name}", bytes.size.toLong(), isBinary = false)
                            putZipEntry(zos, "notes/${file.name}", bytes)
                        }
                    }
                }

                if (includeRecordings && recordingsDir.exists()) {
                    recordingsDir.listFiles()?.forEach { file ->
                        if (file.isFile) {
                            checkEntryAndTotal("recordings/${file.name}", file.length(), isBinary = true)
                            streamFileToZip(zos, "recordings/${file.name}", file)
                        }
                    }
                }

                if (chatsDir.exists()) {
                    chatsDir.listFiles()?.forEach { file ->
                        if (file.isFile) {
                            val bytes = com.noteflowai.app.security.EncryptedFileStore.readText(file).toByteArray(Charsets.UTF_8)
                            checkEntryAndTotal("chats/${file.name}", bytes.size.toLong(), isBinary = false)
                            putZipEntry(zos, "chats/${file.name}", bytes)
                        }
                    }
                }

                if (hasMemorySnapshot && tempMemorySnapshot.exists()) {
                    checkEntryAndTotal("memory/${com.noteflowai.app.data.memory.db.MemoryDatabase.DATABASE_NAME}", tempMemorySnapshot.length(), isBinary = true)
                    streamFileToZip(zos, "memory/${com.noteflowai.app.data.memory.db.MemoryDatabase.DATABASE_NAME}", tempMemorySnapshot)
                }
            }

            try {
                if (isEncrypted) {
                    val tempZip = File(context.cacheDir, "temp_backup_$dateStr.zip")
                    try {
                        ZipOutputStream(BufferedOutputStream(FileOutputStream(tempZip))).use { zos ->
                            writeArchiveEntries(zos)
                        }

                        BufferedInputStream(FileInputStream(tempZip)).use { bis ->
                            BufferedOutputStream(FileOutputStream(backupFile)).use { bos ->
                                encryptContainer(bis, bos, password)
                            }
                        }
                    } finally {
                        tempZip.delete()
                    }
                } else {
                    ZipOutputStream(BufferedOutputStream(FileOutputStream(backupFile))).use { zos ->
                        writeArchiveEntries(zos)
                    }
                }
            } finally {
                if (tempMemorySnapshot.exists()) tempMemorySnapshot.delete()
            }

            SafeLogger.i("BackupManager", "Backup created: ${backupFile.absolutePath} (${backupFile.length()} bytes)")
            BackupResult(true, "Backup created: ${backupFile.name}", backupFile)
        } catch (e: Exception) {
            SafeLogger.e("BackupManager", "Backup failed", e)
            BackupResult(false, "Backup failed: ${e.message}")
        }
    }

    /**
     * Restore from a backup archive (.zip or .enc.zip).
     * overwrite=true replaces all data; overwrite=false merges (skips existing).
     */
    suspend fun restoreBackup(
        backupFile: File,
        settingsManager: SettingsManager,
        noteRepository: NoteRepository,
        recordingRepository: RecordingRepository,
        chatRepository: ChatRepository,
        overwrite: Boolean = true,
        password: String? = null
    ): BackupResult = restoreBackupBounded(
        backupFile = backupFile,
        settingsManager = settingsManager,
        noteRepository = noteRepository,
        recordingRepository = recordingRepository,
        chatRepository = chatRepository,
        overwrite = overwrite,
        password = password
    )

    internal suspend fun restoreBackupBounded(
        backupFile: File,
        settingsManager: SettingsManager,
        noteRepository: NoteRepository,
        recordingRepository: RecordingRepository,
        chatRepository: ChatRepository,
        overwrite: Boolean = true,
        password: String? = null,
        maxEntryBytes: Long = MAX_RESTORE_ENTRY_BYTES,
        maxTotalBytes: Long = MAX_RESTORE_TOTAL_BYTES,
        maxEntries: Int = MAX_RESTORE_ENTRIES
    ): BackupResult = withContext(Dispatchers.IO) {
        try {
            if (!backupFile.exists()) {
                return@withContext BackupResult(false, "Backup file not found")
            }

            // Check if file is encrypted with MAGIC_HEADER (v1) or MAGIC_HEADER_V2 (v2 AAD)
            val headerBytes = ByteArray(7)
            val isEncrypted = FileInputStream(backupFile).use { fis ->
                val read = fis.read(headerBytes)
                val magic = if (read == 7) String(headerBytes, Charsets.US_ASCII) else ""
                magic == MAGIC_HEADER || magic == MAGIC_HEADER_V2
            }

            val targetZipFile: File
            val isTempZip: Boolean

            if (isEncrypted) {
                if (password.isNullOrBlank()) {
                    return@withContext BackupResult(false, "Password required for encrypted backup archive")
                }
                targetZipFile = File(context.cacheDir, "temp_restore_${System.currentTimeMillis()}.zip")
                isTempZip = true

                try {
                    BufferedInputStream(FileInputStream(backupFile)).use { bis ->
                        BufferedOutputStream(FileOutputStream(targetZipFile)).use { bos ->
                            decryptContainer(bis, bos, password)
                        }
                    }
                } catch (e: Exception) {
                    targetZipFile.delete()
                    return@withContext BackupResult(false, "Invalid password or corrupted backup archive: ${e.message}")
                }
            } else {
                targetZipFile = backupFile
                isTempZip = false
            }

            var notesRestored = 0
            var recordingsRestored = 0
            var chatsRestored = 0
            var settingsRestored = false
            var pendingSettingsJson: String? = null
            var sawRecordingsSection = false
            var totalEntries = 0
            var totalRestoredBytes = 0L

            val stageRoot = File(context.cacheDir, "restore_stage_${System.nanoTime()}")
            val stageNotes = File(stageRoot, "notes").apply { mkdirs() }
            val stageRecordings = File(stageRoot, "recordings").apply { mkdirs() }
            val stageChats = File(stageRoot, "chats").apply { mkdirs() }
            val stageMemory = File(stageRoot, "memory").apply { mkdirs() }
            var memoryDbRestored = false

            try {
                ZipInputStream(BufferedInputStream(FileInputStream(targetZipFile))).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        totalEntries++
                        if (totalEntries > maxEntries) {
                            throw IllegalArgumentException("Backup archive exceeds maximum entry count ($maxEntries)")
                        }
                        val name = entry.name

                        if (name == "settings.json") {
                            val bytes = readBoundedBytes(zis, MAX_SETTINGS_JSON_BYTES)
                            totalRestoredBytes += bytes.size
                            if (totalRestoredBytes > maxTotalBytes) {
                                throw IllegalArgumentException("Backup archive exceeds maximum uncompressed size")
                            }
                            pendingSettingsJson = String(bytes)
                        } else {
                            if (name.startsWith("recordings/")) {
                                sawRecordingsSection = true
                            }
                            if (!entry.isDirectory) {
                                val isBinarySection = name.startsWith("recordings/") || name.startsWith("memory/")
                                val stageDir = when {
                                    name.startsWith("notes/") -> stageNotes
                                    name.startsWith("recordings/") -> stageRecordings
                                    name.startsWith("chats/") -> stageChats
                                    name.startsWith("memory/") -> stageMemory
                                    else -> null
                                }
                                if (stageDir != null) {
                                    val fileName = name.substringAfter('/')
                                    val stagedFile = File(stageDir, fileName)
                                    if (isValidEntryFileName(fileName) && isWithinDirectory(stagedFile, stageDir)) {
                                        val remaining = (maxTotalBytes - totalRestoredBytes).coerceAtLeast(0L)
                                        val effectiveEntryCap = if (isBinarySection) {
                                            maxOf(maxEntryBytes, MAX_RESTORE_BINARY_ENTRY_BYTES)
                                        } else {
                                            maxEntryBytes
                                        }
                                        totalRestoredBytes += writeZipEntryTo(zis, stagedFile, minOf(effectiveEntryCap, remaining))
                                    }
                                }
                            }
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }

                // Commit staged restore only after the archive is verified complete and within caps.
                pendingSettingsJson?.let {
                    restoreSettings(it, settingsManager)
                    settingsRestored = true
                }

                notesDir.mkdirs()
                recordingsDir.mkdirs()
                chatsDir.mkdirs()

                if (overwrite) {
                    notesDir.listFiles()?.forEach { it.deleteRecursively() }
                    chatsDir.listFiles()?.forEach { it.deleteRecursively() }
                    if (sawRecordingsSection) {
                        recordingsDir.listFiles()?.forEach { it.deleteRecursively() }
                    }
                }

                notesRestored = commitStagedFiles(stageNotes, notesDir, overwrite, encryptTextAtRest = true)
                recordingsRestored = commitStagedFiles(stageRecordings, recordingsDir, overwrite, encryptTextAtRest = false)
                chatsRestored = commitStagedFiles(stageChats, chatsDir, overwrite, encryptTextAtRest = true)

                if (overwrite) {
                    val stagedMemoryDb = File(stageMemory, com.noteflowai.app.data.memory.db.MemoryDatabase.DATABASE_NAME)
                    if (stagedMemoryDb.exists() && stagedMemoryDb.length() > 0L) {
                        memoryDbRestored = runCatching {
                            com.noteflowai.app.data.memory.db.MemoryDatabase.importPortableSnapshot(context, stagedMemoryDb)
                        }.getOrDefault(false)
                    }
                }
            } finally {
                stageRoot.deleteRecursively()
                if (isTempZip) {
                    targetZipFile.delete()
                }
            }

            // Refresh repositories
            noteRepository.refreshNotesList()
            recordingRepository.refresh()
            chatRepository.refresh()

            // Reconcile derived memory, capture, and search/graph state so restored files are not paired with stale DB/index rows.
            reconcileDerivedStateAfterRestore(
                overwrite = overwrite,
                hasRestoredNotes = notesRestored > 0,
                memoryDbRestored = memoryDbRestored
            )

            val msg = buildString {
                append("Restored: ")
                if (settingsRestored) append("settings, ")
                append("$notesRestored notes, ")
                append("$recordingsRestored recordings, ")
                append("$chatsRestored chat sessions")
            }

            SafeLogger.i("BackupManager", msg)
            BackupResult(true, msg)
        } catch (e: Exception) {
            SafeLogger.e("BackupManager", "Restore failed", e)
            BackupResult(false, "Restore failed: ${e.message}")
        }
    }

    private suspend fun collectSettings(sm: SettingsManager): String {
        // Note: API keys and AI presets are deliberately NOT included. They are
        // credentials stored in EncryptedSharedPreferences; exporting them in a
        // plaintext settings.json (or to the cloud via Google Drive) would leak
        // working credentials. Users re-enter keys after a restore.
        val map = mutableMapOf<String, Any?>(
            "whisper_model" to sm.whisperModel.first(),
            "is_dark_mode" to sm.isDarkMode.first(),
            "translate_mode" to sm.isTranslateMode.first(),
            "transcription_language" to sm.transcriptionLanguage.first(),
            "app_theme" to sm.appTheme.first(),
            "app_font" to sm.appFont.first(),
            "is_online_mode" to sm.isOnlineMode.first(),
            "ai_provider" to sm.aiProvider.first(),
            "ai_base_url" to sm.aiBaseUrl.first(),
            "ai_model_name" to sm.aiModelName.first(),
            "ai_system_prompt" to sm.aiSystemPrompt.first(),
            "ai_thinking_mode" to sm.aiThinkingMode.first(),
            "ai_temperature" to sm.aiTemperature.first(),
            "ai_presence_penalty" to sm.aiPresencePenalty.first(),
            "ai_top_p" to sm.aiTopP.first(),
            "ai_context_tokens" to sm.aiContextTokens.first(),
            "ai_kv_cache" to sm.aiKvCache.first(),
            "ai_web_search_enabled" to sm.aiWebSearchEnabled.first(),
            "ai_search_api_url" to sm.aiSearchApiUrl.first(),
            "ai_max_requests_per_min" to sm.aiMaxRequestsPerMin.first()
        )
        return gson.toJson(map)
    }

    internal suspend fun restoreSettings(json: String, sm: SettingsManager) {
        try {
            @Suppress("UNCHECKED_CAST")
            val map = gson.fromJson(json, Map::class.java) as Map<String, Any>

            (map["whisper_model"] as? String)?.let { sm.setWhisperModel(it) }
            (map["is_dark_mode"] as? Boolean)?.let { sm.setDarkMode(it) }
            (map["translate_mode"] as? Boolean)?.let { sm.setTranslateMode(it) }
            (map["transcription_language"] as? String)?.let { sm.setTranscriptionLanguage(it) }
            (map["app_theme"] as? String)?.let { sm.setAppTheme(it) }
            (map["app_font"] as? String)?.let { sm.setAppFont(it) }
            // Never overwrite security- or privacy-sensitive settings from an untrusted backup:
            // - ai_base_url / ai_search_api_url / ai_provider (credential/context exfiltration)
            // - is_online_mode (silent cloud transcription downgrade)
            // - ai_system_prompt (persistent prompt injection)
            // - ai_model_name (cost/routing manipulation)
            if (map.containsKey("ai_temperature") || map.containsKey("ai_presence_penalty") ||
                map.containsKey("ai_top_p") || map.containsKey("ai_context_tokens") ||
                map.containsKey("ai_kv_cache")
            ) {
                sm.updateAiSettings(
                    provider = sm.aiProvider.first(),
                    apiKey = sm.aiApiKeyBlocking,
                    baseUrl = sm.aiBaseUrl.first(),
                    modelName = sm.aiModelName.first(),
                    systemPrompt = sm.aiSystemPrompt.first(),
                    temperature = (map["ai_temperature"] as? Double)?.toFloat() ?: sm.aiTemperature.first(),
                    presencePenalty = (map["ai_presence_penalty"] as? Double)?.toFloat() ?: sm.aiPresencePenalty.first(),
                    topP = (map["ai_top_p"] as? Double)?.toFloat() ?: sm.aiTopP.first(),
                    contextTokens = (map["ai_context_tokens"] as? Double)?.toInt() ?: sm.aiContextTokens.first(),
                    useKvCache = (map["ai_kv_cache"] as? Boolean) ?: sm.aiKvCache.first()
                )
            }
            (map["ai_thinking_mode"] as? Boolean)?.let { sm.setAiThinkingMode(it) }
            (map["ai_max_requests_per_min"] as? Double)?.toInt()?.let { sm.setAiMaxRequestsPerMin(it) }
        } catch (e: Exception) {
            SafeLogger.e("BackupManager", "Failed to restore settings", e)
        }
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IllegalArgumentException("settings.json exceeds maximum allowed size ($maxBytes bytes)")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun putZipEntry(zos: ZipOutputStream, name: String, data: ByteArray) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(data)
        zos.closeEntry()
    }

    private fun streamFileToZip(zos: ZipOutputStream, name: String, file: java.io.File) {
        zos.putNextEntry(ZipEntry(name))
        file.inputStream().use { input ->
            input.copyTo(zos, bufferSize = 8192)
        }
        zos.closeEntry()
    }

    private fun writeZipEntryTo(
        zis: ZipInputStream,
        destFile: java.io.File,
        maxBytes: Long
    ): Long {
        destFile.parentFile?.mkdirs()
        var written = 0L
        try {
            FileOutputStream(destFile).use { output ->
                val buf = ByteArray(8192)
                while (true) {
                    val read = zis.read(buf)
                    if (read == -1) break
                    written += read
                    if (written > maxBytes) {
                        throw IllegalArgumentException("Backup entry ${destFile.name} exceeds maximum allowed size ($maxBytes bytes)")
                    }
                    output.write(buf, 0, read)
                }
            }
            return written
        } catch (e: Exception) {
            destFile.delete()
            throw e
        }
    }

    private fun commitStagedFiles(
        stageDir: File,
        targetDir: File,
        overwrite: Boolean,
        encryptTextAtRest: Boolean = false
    ): Int {
        var count = 0
        val stagedFiles = stageDir.listFiles() ?: return 0
        for (staged in stagedFiles) {
            if (!staged.isFile) continue
            val dest = File(targetDir, staged.name)
            if (!isWithinDirectory(dest, targetDir)) continue
            if (overwrite || !dest.exists()) {
                if (dest.exists()) dest.delete()
                if (encryptTextAtRest) {
                    val content = staged.readText(Charsets.UTF_8)
                    com.noteflowai.app.security.EncryptedFileStore.writeText(dest, content)
                    staged.delete()
                } else {
                    if (!staged.renameTo(dest)) {
                        staged.copyTo(dest, overwrite = true)
                        staged.delete()
                    }
                }
                count++
            }
        }
        return count
    }

    private suspend fun reconcileDerivedStateAfterRestore(
        overwrite: Boolean,
        hasRestoredNotes: Boolean,
        memoryDbRestored: Boolean = false
    ) {
        if (overwrite && !memoryDbRestored) {
            runCatching {
                com.noteflowai.app.data.memory.repository.MemoryRepository(context).purgeDerivedMemoryData()
            }
            runCatching {
                com.noteflowai.app.data.capture.RawCaptureRepository.getInstance(context).clearAll()
            }
            runCatching {
                com.noteflowai.app.data.memory.pipeline.SegmentEmbeddingService.getInstance(context).clearAll()
            }
        }
        // Always remove legacy plaintext segment BM25 file and rebuildable search/query caches.
        runCatching { File(context.filesDir, "search_index/segment_bm25.json").delete() }
        runCatching { File(context.filesDir, "rag_self_improve/query_cache.json").delete() }
        runCatching { com.noteflowai.app.data.search.NoteIndexPersistence.clear(context) }
        runCatching { com.noteflowai.app.data.search.EmbeddingIndex().clear(context) }
        runCatching { com.noteflowai.app.data.concept.ConceptGraphRepository.getInstance(context).clear(context) }
        if (hasRestoredNotes && overwrite && !memoryDbRestored) {
            runCatching { com.noteflowai.app.data.memory.rebuild.MemoryRebuildScheduler.enqueue(context) }
        }
    }
}
