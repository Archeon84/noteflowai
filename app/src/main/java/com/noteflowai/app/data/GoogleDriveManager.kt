@file:Suppress("DEPRECATION")

package com.noteflowai.app.data

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.android.gms.auth.api.identity.AuthorizationClient
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import com.google.api.client.http.FileContent
import com.google.api.client.http.HttpRequestInitializer
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.DriveScopes
import com.google.api.services.drive.model.File as DriveFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class GoogleDriveManager(private val context: Context) {

    companion object {
        private const val TAG = "GoogleDriveManager"
        private const val BACKUP_FOLDER_NAME = "NoteFlowAI_Backups"
        private const val MIME_TYPE_ZIP = "application/zip"
        private const val PREFS_NAME = "google_drive_prefs"
        private const val SECURE_TOKEN_PREFS_NAME = "google_drive_secure_prefs"
        private const val KEY_ACCOUNT_EMAIL = "account_email"
        private const val KEY_AUTHORIZED = "drive_authorized"
        private const val KEY_LAST_ACCESS_TOKEN = "last_access_token"
        private const val DRIVE_API_ORIGIN = "https://www.googleapis.com/"
    }

    private val secureTokenPrefs: SharedPreferences by lazy {
        try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                SECURE_TOKEN_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            if (!com.noteflowai.app.BuildConfig.DEBUG ||
                !com.noteflowai.app.security.AppSignatureVerifier.isTestEnvironment()
            ) {
                throw IllegalStateException("Android KeyStore unavailable for Drive token storage", e)
            }
            context.getSharedPreferences("${SECURE_TOKEN_PREFS_NAME}_fallback", Context.MODE_PRIVATE)
        }
    }

    private val gsonFactory = GsonFactory.getDefaultInstance()
    private val httpTransport = NetHttpTransport()
    private val authorizationClient: AuthorizationClient by lazy {
        Identity.getAuthorizationClient(context)
    }

    @Volatile
    private var cachedAccessToken: String? = null

    private fun buildAuthorizationRequest(): AuthorizationRequest =
        AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(DriveScopes.DRIVE_FILE)))
            .build()

    sealed class AuthFlowOutcome {
        data object Authorized : AuthFlowOutcome()
        data class NeedsResolution(val intentSender: IntentSender) : AuthFlowOutcome()
        data class Failed(val message: String) : AuthFlowOutcome()
    }

    suspend fun requestAuthorization(): AuthFlowOutcome = withContext(Dispatchers.IO) {
        try {
            NetworkModule.requireNetworkAllowed(DRIVE_API_ORIGIN)
            val result = Tasks.await(authorizationClient.authorize(buildAuthorizationRequest()))
            if (result.hasResolution()) {
                val pendingIntent = result.pendingIntent
                    ?: return@withContext AuthFlowOutcome.Failed("Missing authorization consent intent")
                AuthFlowOutcome.NeedsResolution(pendingIntent.intentSender)
            } else {
                persistAuthorizedResult(result)
                AuthFlowOutcome.Authorized
            }
        } catch (e: com.noteflowai.app.data.network.LocalOnlyBlockedException) {
            AuthFlowOutcome.Failed("Blocked by Local-Only Mode: Google sign-in disabled.")
        } catch (e: Exception) {
            Log.e(TAG, "Google Drive authorization failed", e)
            AuthFlowOutcome.Failed("Authorization failed: ${e.message}")
        }
    }

    fun isSignedIn(): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_AUTHORIZED, false) ||
            !prefs.getString(KEY_ACCOUNT_EMAIL, null).isNullOrBlank()
    }

    fun getSignedInEmail(): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_ACCOUNT_EMAIL, null)
    }

    fun handleSignInResult(data: Intent?): Boolean {
        if (data == null) return false
        return try {
            val result = authorizationClient.getAuthorizationResultFromIntent(data)
            persistAuthorizedResult(result)
            Log.i(TAG, "Google Drive authorization succeeded")
            true
        } catch (e: ApiException) {
            Log.e(TAG, "Authorization failed: ${e.statusCode}", e)
            false
        } catch (e: Exception) {
            Log.e(TAG, "Authorization handling failed", e)
            false
        }
    }

    private fun persistAuthorizedResult(result: AuthorizationResult) {
        val token = result.accessToken
        cachedAccessToken = token
        if (!token.isNullOrBlank()) {
            secureTokenPrefs.edit().putString(KEY_LAST_ACCESS_TOKEN, token).apply()
        }
        val email = try {
            result.toGoogleSignInAccount()?.email
        } catch (_: Throwable) {
            null
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putBoolean(KEY_AUTHORIZED, true)
            if (!email.isNullOrBlank()) {
                putString(KEY_ACCOUNT_EMAIL, email)
            }
        }.apply()
    }

    fun signOut() {
        val tokenToClear = cachedAccessToken ?: secureTokenPrefs.getString(KEY_LAST_ACCESS_TOKEN, null)
        cachedAccessToken = null
        secureTokenPrefs.edit().remove(KEY_LAST_ACCESS_TOKEN).apply()
        if (!tokenToClear.isNullOrBlank()) {
            try {
                authorizationClient.clearToken(
                    ClearTokenRequest.builder().setToken(tokenToClear).build()
                )
            } catch (_: Exception) {}
            // Best-effort server-side OAuth grant revocation (respecting Local-Only Mode)
            if (!NetworkModule.isLocalOnly()) {
                Thread {
                    runCatching {
                        val conn = NetworkModule.openCheckedConnection(
                            urlString = "https://oauth2.googleapis.com/revoke",
                            method = "POST",
                            connectTimeoutMs = 10_000,
                            readTimeoutMs = 10_000
                        )
                        conn.doOutput = true
                        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                        conn.outputStream.use { os ->
                            val body = "token=${java.net.URLEncoder.encode(tokenToClear, "UTF-8")}"
                            os.write(body.toByteArray(Charsets.UTF_8))
                        }
                        conn.responseCode
                        conn.disconnect()
                    }
                }.start()
            }
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ACCOUNT_EMAIL)
            .remove(KEY_AUTHORIZED)
            .apply()
    }

    private fun getDriveService(): Drive? {
        NetworkModule.requireNetworkAllowed(DRIVE_API_ORIGIN)
        if (!isSignedIn()) return null

        val result = try {
            Tasks.await(authorizationClient.authorize(buildAuthorizationRequest()))
        } catch (e: Exception) {
            Log.w(TAG, "Silent Drive token refresh failed: ${e.message}")
            return null
        }

        if (result.hasResolution()) {
            Log.w(TAG, "Drive authorization requires user consent again")
            return null
        }

        val accessToken = result.accessToken ?: cachedAccessToken ?: return null
        cachedAccessToken = accessToken
        secureTokenPrefs.edit().putString(KEY_LAST_ACCESS_TOKEN, accessToken).apply()

        val requestInitializer = HttpRequestInitializer { request ->
            request.headers.authorization = "Bearer $accessToken"
        }

        return Drive.Builder(httpTransport, gsonFactory, requestInitializer)
            .setApplicationName("NoteFlowAI")
            .build()
    }

    data class DriveResult(val success: Boolean, val message: String)
    data class DriveDownloadResult(val success: Boolean, val message: String, val file: File? = null)

    suspend fun uploadBackup(backupFile: File, remoteFileName: String? = null): DriveResult = withContext(Dispatchers.IO) {
        try {
            NetworkModule.requireNetworkAllowed(DRIVE_API_ORIGIN)
            val drive = getDriveService() ?: return@withContext DriveResult(false, "Not signed in to Google Drive")

            val folderId = findOrCreateFolder(drive)
            val targetName = remoteFileName?.takeIf { it.isNotBlank() } ?: backupFile.name

            val existingFile = findFileByName(drive, targetName, folderId)
            if (existingFile != null) {
                val content = FileContent(MIME_TYPE_ZIP, backupFile)
                drive.files().update(existingFile.id, null, content).execute()
                Log.i(TAG, "Updated existing backup: $targetName")
                return@withContext DriveResult(true, "Updated backup on Google Drive: $targetName")
            }

            val fileMetadata = DriveFile().apply {
                name = targetName
                parents = listOf(folderId)
            }
            val content = FileContent(MIME_TYPE_ZIP, backupFile)
            val uploaded = drive.files().create(fileMetadata, content)
                .setFields("id, name, size")
                .execute()

            Log.i(TAG, "Uploaded backup: ${uploaded.name} (${uploaded.size} bytes)")
            DriveResult(true, "Uploaded to Google Drive: ${uploaded.name}")
        } catch (e: com.noteflowai.app.data.network.LocalOnlyBlockedException) {
            Log.w(TAG, "Upload blocked by Local-Only Mode")
            DriveResult(false, "Blocked by Local-Only Mode: cloud upload disabled.")
        } catch (e: Exception) {
            Log.e(TAG, "Upload failed", e)
            DriveResult(false, "Upload failed: ${e.message}")
        }
    }

    suspend fun downloadLatestBackup(): DriveDownloadResult = withContext(Dispatchers.IO) {
        try {
            NetworkModule.requireNetworkAllowed(DRIVE_API_ORIGIN)
            val drive = getDriveService() ?: return@withContext DriveDownloadResult(false, "Not signed in to Google Drive")

            val folderId = findOrCreateFolder(drive)
            val files = drive.files().list()
                .setQ("'$folderId' in parents and mimeType='$MIME_TYPE_ZIP' and trashed=false")
                .setSpaces("drive")
                .setOrderBy("modifiedTime desc")
                .setFields("files(id, name, size, modifiedTime)")
                .execute()
                .files

            if (files.isNullOrEmpty()) {
                return@withContext DriveDownloadResult(false, "No backups found on Google Drive")
            }

            val latest = files[0]
            val backupDir = File(context.filesDir, "NoteFlowAI_Backup")
            backupDir.mkdirs()
            val safeFileName = (latest.name ?: "NoteFlowAI_Backup.zip")
                .replace(Regex("[/\\\\]"), "_")
                .replace("..", "_")
                .take(200)
            val destFile = File(backupDir, safeFileName)
            val dirPath = backupDir.canonicalPath
            val filePath = destFile.canonicalPath
            if (filePath != dirPath && !filePath.startsWith(dirPath + File.separator)) {
                return@withContext DriveDownloadResult(false, "Invalid backup filename")
            }

            val maxDownloadBytes = BackupManager.MAX_RESTORE_TOTAL_BYTES
            var totalDownloaded = 0L
            try {
                drive.files().get(latest.id).executeMediaAsInputStream().use { input ->
                    FileOutputStream(destFile).use { output ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
                            totalDownloaded += read
                            if (totalDownloaded > maxDownloadBytes) {
                                throw IllegalArgumentException("Drive backup exceeds maximum allowed size ($maxDownloadBytes bytes)")
                            }
                            output.write(buf, 0, read)
                        }
                    }
                }
            } catch (e: Exception) {
                destFile.delete()
                throw e
            }

            Log.i(TAG, "Downloaded: $safeFileName (${latest.size} bytes)")
            DriveDownloadResult(true, "Downloaded from Google Drive: $safeFileName", destFile)
        } catch (e: com.noteflowai.app.data.network.LocalOnlyBlockedException) {
            Log.w(TAG, "Download blocked by Local-Only Mode")
            DriveDownloadResult(false, "Blocked by Local-Only Mode: cloud download disabled.")
        } catch (e: Exception) {
            Log.e(TAG, "Download failed", e)
            DriveDownloadResult(false, "Download failed: ${e.message}")
        }
    }

    private fun findOrCreateFolder(drive: Drive): String {
        val folderName = BACKUP_FOLDER_NAME
        val result = drive.files().list()
            .setQ("mimeType='application/vnd.google-apps.folder' and name='$folderName' and trashed=false")
            .setSpaces("drive")
            .setFields("files(id)")
            .execute()

        if (!result.files.isNullOrEmpty()) {
            return result.files[0].id
        }

        val folderMetadata = DriveFile().apply {
            name = folderName
            mimeType = "application/vnd.google-apps.folder"
        }
        val folder = drive.files().create(folderMetadata)
            .setFields("id")
            .execute()
        return folder.id
    }

    private fun findFileByName(drive: Drive, name: String, folderId: String): DriveFile? {
        val escapedName = name.replace("\\", "\\\\").replace("'", "\\'")
        val escapedFolderId = folderId.replace("\\", "\\\\").replace("'", "\\'")
        return drive.files().list()
            .setQ("'$escapedFolderId' in parents and name='$escapedName' and trashed=false")
            .setSpaces("drive")
            .setFields("files(id, name)")
            .execute()
            .files
            ?.firstOrNull()
    }
}
