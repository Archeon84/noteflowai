package com.noteflowai.app.viewmodel

import android.app.Application
import android.content.Intent
import android.content.IntentSender
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.noteflowai.app.data.BackupManager
import com.noteflowai.app.data.GoogleDriveManager
import com.noteflowai.app.data.NoteRepository
import com.noteflowai.app.data.RecordingRepository
import com.noteflowai.app.data.chat.ChatRepository
import com.noteflowai.app.data.settings.SettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class BackupDriveViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "BackupDriveVM"
    }

    private val settingsManager = SettingsManager.getInstance(application)
    private val noteRepository = NoteRepository.getInstance(application)
    private val recordingRepository = RecordingRepository.getInstance(application)
    private val chatRepository = ChatRepository.getInstance(application)
    private val backupManager = BackupManager(application)
    private val googleDriveManager = GoogleDriveManager(application)

    // Backup state
    private val _isBackingUp = MutableStateFlow(false)
    val isBackingUp: StateFlow<Boolean> = _isBackingUp.asStateFlow()

    private val _backupMessage = MutableStateFlow("")
    val backupMessage: StateFlow<String> = _backupMessage.asStateFlow()

    // Backup options
    private val _includeRecordings = MutableStateFlow(true)
    val includeRecordings: StateFlow<Boolean> = _includeRecordings.asStateFlow()

    // Google Drive state
    private val _isGoogleSignedIn = MutableStateFlow(googleDriveManager.isSignedIn())
    val isGoogleSignedIn: StateFlow<Boolean> = _isGoogleSignedIn.asStateFlow()

    private val _googleEmail = MutableStateFlow(googleDriveManager.getSignedInEmail())
    val googleEmail: StateFlow<String?> = _googleEmail.asStateFlow()

    private val _hasDriveBackupPassword = MutableStateFlow(settingsManager.driveBackupPasswordBlocking.isNotBlank())
    val hasDriveBackupPassword: StateFlow<Boolean> = _hasDriveBackupPassword.asStateFlow()

    // SAF Markdown Vault Sync state
    val vaultSyncTreeUri: StateFlow<String?> = settingsManager.vaultSyncTreeUri
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val vaultSyncLastEpoch: StateFlow<Long> = settingsManager.vaultSyncLastEpoch
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)
    val vaultSyncAutoEnabled: StateFlow<Boolean> = settingsManager.vaultSyncAutoEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    private val _isVaultSyncing = MutableStateFlow(false)
    val isVaultSyncing: StateFlow<Boolean> = _isVaultSyncing.asStateFlow()

    private val _vaultSyncMessage = MutableStateFlow("")
    val vaultSyncMessage: StateFlow<String> = _vaultSyncMessage.asStateFlow()

    // Local MCP Server Mode state (desktop AI bridge)
    val mcpServerEnabled: StateFlow<Boolean> = settingsManager.mcpServerEnabled
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val mcpServerPort: StateFlow<Int> = settingsManager.mcpServerPort
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), com.noteflowai.app.data.mcp.LocalMcpServer.DEFAULT_PORT)
    val mcpAllowLan: StateFlow<Boolean> = settingsManager.mcpAllowLan
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)
    val mcpAuthToken: StateFlow<String> = settingsManager.mcpAuthToken
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), "")
    val mcpStatus: StateFlow<com.noteflowai.app.service.McpServerStatus> =
        com.noteflowai.app.service.McpServerService.status

    fun setMcpServerEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            if (enabled) {
                settingsManager.getOrCreateMcpAuthToken()
                settingsManager.setMcpServerEnabled(true)
                com.noteflowai.app.service.McpServerService.start(app)
            } else {
                settingsManager.setMcpServerEnabled(false)
                com.noteflowai.app.service.McpServerService.stop(app)
            }
        }
    }

    fun setMcpAllowLan(allow: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val isLocalOnly = com.noteflowai.app.data.NetworkModule.isLocalOnly() || settingsManager.isLocalOnlyModeBlocking
            val effective = allow && !isLocalOnly
            settingsManager.setMcpAllowLan(effective)
            if (com.noteflowai.app.service.McpServerService.status.value.isRunning) {
                com.noteflowai.app.service.McpServerService.start(app)
            }
        }
    }

    fun rotateMcpToken() {
        viewModelScope.launch(Dispatchers.IO) {
            settingsManager.rotateMcpAuthToken()
            if (com.noteflowai.app.service.McpServerService.status.value.isRunning) {
                com.noteflowai.app.service.McpServerService.start(getApplication())
            }
        }
    }

    fun ensureMcpToken(): String = settingsManager.getOrCreateMcpAuthToken()

    fun getMcpDesktopConfigSnippet(): String {
        val status = com.noteflowai.app.service.McpServerService.status.value
        val port = if (status.isRunning) status.port else settingsManager.mcpServerPortBlocking
        val url = if (status.isRunning) status.endpointUrl else "http://127.0.0.1:$port/mcp"
        val token = settingsManager.getOrCreateMcpAuthToken()
        return com.noteflowai.app.data.mcp.LocalMcpServer.buildDesktopConfigJson(url, token)
    }

    fun connectVaultFolder(treeUri: android.net.Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching { app.contentResolver.takePersistableUriPermission(treeUri, flags) }
            settingsManager.setVaultSyncTreeUri(treeUri.toString())
            syncMarkdownVaultNowInternal(treeUri)
        }
    }

    fun disconnectVaultFolder() {
        viewModelScope.launch(Dispatchers.IO) {
            val current = settingsManager.vaultSyncTreeUriBlocking
            if (!current.isNullOrBlank()) {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                runCatching {
                    getApplication<Application>().contentResolver.releasePersistableUriPermission(
                        android.net.Uri.parse(current),
                        flags
                    )
                }
            }
            settingsManager.setVaultSyncTreeUri(null)
            settingsManager.setVaultSyncAutoEnabled(false)
            _vaultSyncMessage.value = "Disconnected Markdown vault folder"
        }
    }

    fun setVaultSyncAutoEnabled(enabled: Boolean) {
        viewModelScope.launch {
            settingsManager.setVaultSyncAutoEnabled(enabled)
        }
    }

    fun syncMarkdownVaultNow() {
        viewModelScope.launch(Dispatchers.IO) {
            val uriStr = settingsManager.vaultSyncTreeUriBlocking
            if (uriStr.isNullOrBlank()) {
                _vaultSyncMessage.value = "Choose a vault folder first"
                return@launch
            }
            syncMarkdownVaultNowInternal(android.net.Uri.parse(uriStr))
        }
    }

    private suspend fun syncMarkdownVaultNowInternal(treeUri: android.net.Uri) {
        if (_isVaultSyncing.value) return
        _isVaultSyncing.value = true
        _vaultSyncMessage.value = "Syncing Markdown vault..."
        try {
            val result = com.noteflowai.app.data.sync.SafMarkdownVaultSyncManager(getApplication())
                .sync(treeUri, noteRepository)
            if (result.success) {
                settingsManager.setVaultSyncLastEpoch(System.currentTimeMillis())
            }
            _vaultSyncMessage.value = result.message
        } catch (e: Exception) {
            _vaultSyncMessage.value = "Vault sync failed: ${e.message}"
        } finally {
            _isVaultSyncing.value = false
        }
    }

    fun setDriveBackupPassword(password: String) {
        viewModelScope.launch {
            settingsManager.setDriveBackupPassword(password)
            _hasDriveBackupPassword.value = password.trim().isNotBlank()
            _backupMessage.value = if (password.trim().isNotBlank()) {
                "Drive backup encryption password saved"
            } else {
                "Drive backup encryption password cleared (auto-sync paused)"
            }
        }
    }

    fun setIncludeRecordings(value: Boolean) { _includeRecordings.value = value }

    fun backupToLocal(password: String? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            _isBackingUp.value = true
            _backupMessage.value = ""
            try {
                val result = backupManager.createBackup(
                    settingsManager, noteRepository, recordingRepository, chatRepository,
                    includeRecordings = _includeRecordings.value,
                    password = password
                )
                _backupMessage.value = result.message
            } catch (e: Exception) {
                _backupMessage.value = "Backup failed: ${e.message}"
            } finally {
                _isBackingUp.value = false
            }
        }
    }

    fun restoreFromLocal(overwrite: Boolean = true, password: String? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            _isBackingUp.value = true
            _backupMessage.value = ""
            try {
                val app = getApplication<Application>()
                val candidateDirs = listOfNotNull(
                    File(app.filesDir, "NoteFlowAI_Backup"),
                    app.getExternalFilesDir(null)?.let { File(it, "NoteFlowAI_Backup") }
                )
                val latestBackup = candidateDirs
                    .flatMap { dir ->
                        dir.listFiles()?.filter { it.name.endsWith(".zip") || it.name.endsWith(".enc.zip") }.orEmpty()
                    }
                    .maxByOrNull { it.lastModified() }

                if (latestBackup == null) {
                    _backupMessage.value = "No backup file found"
                    return@launch
                }

                val result = backupManager.restoreBackup(latestBackup, settingsManager, noteRepository, recordingRepository, chatRepository, overwrite, password)
                _backupMessage.value = result.message
            } catch (e: Exception) {
                _backupMessage.value = "Restore failed: ${e.message}"
            } finally {
                _isBackingUp.value = false
            }
        }
    }

    fun restoreFromBackupFile(
        file: File,
        overwrite: Boolean = true,
        password: String? = null,
        deleteSourceAfter: Boolean = false
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            _isBackingUp.value = true
            _backupMessage.value = ""
            try {
                val result = backupManager.restoreBackup(file, settingsManager, noteRepository, recordingRepository, chatRepository, overwrite, password)
                _backupMessage.value = result.message
            } catch (e: Exception) {
                _backupMessage.value = "Restore failed: ${e.message}"
            } finally {
                if (deleteSourceAfter) {
                    runCatching { file.delete() }
                }
                _isBackingUp.value = false
            }
        }
    }

    fun clearBackupMessage() { _backupMessage.value = "" }

    fun handleGoogleSignInResult(data: Intent?) {
        val success = googleDriveManager.handleSignInResult(data)
        _isGoogleSignedIn.value = success
        _googleEmail.value = googleDriveManager.getSignedInEmail()
        if (success) _backupMessage.value = "Signed in to Google Drive"
    }

    fun googleSignOut() {
        googleDriveManager.signOut()
        _isGoogleSignedIn.value = false
        _googleEmail.value = null
        _backupMessage.value = "Signed out of Google Drive"
    }

    fun signInToGoogleDrive(onResolutionNeeded: (IntentSender) -> Unit) {
        viewModelScope.launch {
            when (val outcome = googleDriveManager.requestAuthorization()) {
                is GoogleDriveManager.AuthFlowOutcome.Authorized -> {
                    _isGoogleSignedIn.value = true
                    _googleEmail.value = googleDriveManager.getSignedInEmail()
                    _backupMessage.value = "Signed in to Google Drive"
                }
                is GoogleDriveManager.AuthFlowOutcome.NeedsResolution -> {
                    onResolutionNeeded(outcome.intentSender)
                }
                is GoogleDriveManager.AuthFlowOutcome.Failed -> {
                    _backupMessage.value = outcome.message
                }
            }
        }
    }

    fun backupToGoogleDrive(password: String? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            _isBackingUp.value = true
            _backupMessage.value = "Creating backup..."
            try {
                if (com.noteflowai.app.data.NetworkModule.isLocalOnly()) {
                    _backupMessage.value = "Blocked by Local-Only Mode: cloud upload disabled."
                    return@launch
                }
                val effectivePassword = password?.takeIf { it.isNotBlank() }
                    ?: settingsManager.driveBackupPasswordBlocking.takeIf { it.isNotBlank() }
                if (effectivePassword == null) {
                    _backupMessage.value = "Set a Drive encryption password before syncing to Google Drive"
                    return@launch
                }
                val result = backupManager.createBackup(
                    settingsManager, noteRepository, recordingRepository, chatRepository,
                    includeRecordings = _includeRecordings.value,
                    password = effectivePassword
                )
                if (!result.success || result.file == null) {
                    _backupMessage.value = result.message
                    return@launch
                }

                _backupMessage.value = "Uploading to Google Drive..."
                val driveResult = try {
                    googleDriveManager.uploadBackup(result.file!!)
                } finally {
                    runCatching { result.file?.delete() }
                }
                _backupMessage.value = driveResult.message
            } catch (e: Exception) {
                _backupMessage.value = "Google Drive backup failed: ${e.message}"
            } finally {
                _isBackingUp.value = false
            }
        }
    }

    fun restoreFromGoogleDrive(password: String? = null) {
        viewModelScope.launch(Dispatchers.IO) {
            _isBackingUp.value = true
            _backupMessage.value = "Downloading from Google Drive..."
            try {
                if (com.noteflowai.app.data.NetworkModule.isLocalOnly()) {
                    _backupMessage.value = "Blocked by Local-Only Mode: cloud download disabled."
                    return@launch
                }
                val driveResult = googleDriveManager.downloadLatestBackup()
                if (!driveResult.success || driveResult.file == null) {
                    _backupMessage.value = driveResult.message
                    return@launch
                }

                _backupMessage.value = "Restoring..."
                val effectivePassword = password?.takeIf { it.isNotBlank() }
                    ?: settingsManager.driveBackupPasswordBlocking.takeIf { it.isNotBlank() }
                val restoreResult = backupManager.restoreBackup(driveResult.file, settingsManager, noteRepository, recordingRepository, chatRepository, true, effectivePassword)
                _backupMessage.value = restoreResult.message
            } catch (e: Exception) {
                _backupMessage.value = "Google Drive restore failed: ${e.message}"
            } finally {
                _isBackingUp.value = false
            }
        }
    }

    fun exportAllNotes() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                noteRepository.init()
                val notes = noteRepository.notesFlow.value
                if (notes.isEmpty()) {
                    _backupMessage.value = "No notes to export"
                    return@launch
                }
                val exportDir = File(getApplication<Application>().getExternalFilesDir(null), "NoteFlowAI_Backup")
                exportDir.mkdirs()
                var exported = 0
                for (note in notes) {
                    val content = noteRepository.readNote(note.fileName)
                    val outFile = File(exportDir, note.fileName)
                    outFile.writeText(content)
                    exported++
                }
                withContext(Dispatchers.Main) {
                    _backupMessage.value = "Exported $exported notes to ${exportDir.absolutePath}"
                }
            } catch (e: Exception) {
                _backupMessage.value = "Export failed: ${e.message}"
            }
        }
    }

    // Auto-sync to Google Drive (debounced)
    private var autoSyncJob: Job? = null

    fun scheduleAutoSync() {
        autoSyncJob?.cancel()
        autoSyncJob = viewModelScope.launch {
            delay(5000)
            withContext(Dispatchers.IO) {
                // Local SAF Markdown Vault sync works 100% offline — run even in Local-Only Mode.
                val vaultUriStr = settingsManager.vaultSyncTreeUriBlocking
                if (!vaultUriStr.isNullOrBlank() && settingsManager.vaultSyncAutoEnabledBlocking) {
                    try {
                        syncMarkdownVaultNowInternal(android.net.Uri.parse(vaultUriStr))
                    } catch (e: Exception) {
                        Log.e(TAG, "Vault auto-sync failed: ${e.message}")
                    }
                }
                if (com.noteflowai.app.data.NetworkModule.isLocalOnly() || settingsManager.isLocalOnlyMode.first()) {
                    Log.i(TAG, "Auto-sync skipped: Local-Only Mode is active")
                    return@withContext
                }
                if (_isGoogleSignedIn.value) {
                    val passphrase = settingsManager.driveBackupPasswordBlocking
                    if (passphrase.isBlank()) {
                        Log.i(TAG, "Auto-sync skipped: Drive backup encryption password not configured")
                        return@withContext
                    }
                    try {
                        val result = backupManager.createBackup(
                            settingsManager, noteRepository, recordingRepository, chatRepository,
                            includeRecordings = false,
                            password = passphrase
                        )
                        if (result.success && result.file != null) {
                            try {
                                googleDriveManager.uploadBackup(result.file, remoteFileName = "NoteFlowAI_AutoSync.enc.zip")
                                Log.i(TAG, "Encrypted auto-sync completed")
                            } finally {
                                runCatching { result.file.delete() }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Auto-sync failed: ${e.message}")
                    }
                }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        autoSyncJob?.cancel()
    }
}
