package com.noteflowai.app.security

import android.content.Context
import android.os.Build
import android.os.Debug
import com.noteflowai.app.util.SafeLogger
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Defensive runtime security detector for NoteFlow AI.
 * Detects dynamic hooking frameworks (Frida, Xposed), root environments,
 * active debuggers / tracers, and virtual app-cloning sandboxes.
 */
object SecurityDetector {

    private const val TAG = "SecurityDetector"

    @Volatile
    var isRuntimeIntegrityWarning: Boolean = false

    fun isTestEnvironment(): Boolean {
        return Build.FINGERPRINT.startsWith("robolectric", ignoreCase = true) ||
               Build.HARDWARE.contains("robolectric", ignoreCase = true) ||
               Build.DEVICE.contains("robolectric", ignoreCase = true)
    }

    /**
     * Aggregated security posture evaluation.
     * Returns true if any active tampering, hooking, or unauthorized tracer is detected.
     */
    fun isCompromised(context: Context): Boolean {
        if (isTestEnvironment()) return false
        return isDebuggerAttached() || isFridaDetected() || isVirtualSpaceDetected(context)
    }

    /**
     * Checks if a Java debugger or native Linux ptrace is attached to this process.
     */
    fun isDebuggerAttached(): Boolean {
        if (Debug.isDebuggerConnected() || Debug.waitingForDebugger()) {
            SafeLogger.w(TAG, "Debugger connected via Android Debug API")
            return true
        }

        // Check Linux TracerPid in /proc/self/status (detects gdb, lldb, frida)
        try {
            BufferedReader(FileReader("/proc/self/status")).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    if (line!!.startsWith("TracerPid:")) {
                        val pidStr = line!!.substringAfter("TracerPid:").trim()
                        val tracerPid = pidStr.toIntOrNull() ?: 0
                        if (tracerPid > 0) {
                            SafeLogger.w(TAG, "Process is being traced by PID: $tracerPid")
                            return true
                        }
                        break
                    }
                }
            }
        } catch (_: Exception) {}

        return false
    }

    /**
     * Detects Frida dynamic instrumentation and Xposed hooking frameworks.
     */
    fun isFridaDetected(): Boolean {
        // 1. Scan /proc/self/maps for injected hooking libraries
        try {
            BufferedReader(FileReader("/proc/self/maps")).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line!!.lowercase()
                    if (l.contains("frida") ||
                        l.contains("frida-gadget") ||
                        l.contains("xposed") ||
                        l.contains("libmembi") ||
                        l.contains("gum-js-loop")) {
                        SafeLogger.w(TAG, "Hooking artifact detected in memory maps")
                        return true
                    }
                }
            }
        } catch (_: Exception) {}

        // 2. Check for default Frida server TCP ports (27042, 27043) off the main thread
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            for (port in listOf(27042, 27043)) {
                try {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress("127.0.0.1", port), 30)
                        SafeLogger.w(TAG, "Frida server port open on $port")
                        return true
                    }
                } catch (_: Exception) {}
            }
        }

        // 3. Check for typical Frida binaries placed on device
        val fridaBinaries = listOf(
            "/data/local/tmp/frida-server",
            "/data/local/tmp/re.frida.server",
            "/data/local/tmp/frida"
        )
        for (path in fridaBinaries) {
            if (File(path).exists()) {
                SafeLogger.w(TAG, "Frida binary found at $path")
                return true
            }
        }

        // 4. Check for Xposed framework classes via reflection
        val xposedClasses = listOf(
            "de.robv.android.xposed.XposedBridge",
            "de.robv.android.xposed.XC_MethodHook"
        )
        for (className in xposedClasses) {
            try {
                Class.forName(className)
                SafeLogger.w(TAG, "Xposed class found: $className")
                return true
            } catch (_: ClassNotFoundException) {}
        }

        return false
    }

    /**
     * Checks if the device has root access (su binaries, test-keys build, Magisk).
     */
    fun isRootDetected(): Boolean {
        val suPaths = listOf(
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/data/local/xbin/su",
            "/data/local/bin/su",
            "/data/local/su",
            "/system/sd/xbin/su",
            "/system/bin/failsafe/su"
        )
        for (path in suPaths) {
            if (File(path).exists()) {
                SafeLogger.w(TAG, "SU binary detected at $path")
                return true
            }
        }

        val buildTags = Build.TAGS
        if (buildTags != null && buildTags.contains("test-keys")) {
            SafeLogger.w(TAG, "OS built with test-keys")
            return true
        }

        // Scan /proc/mounts for Magisk overlays
        try {
            BufferedReader(FileReader("/proc/mounts")).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line!!.lowercase()
                    if (l.contains("magisk") || l.contains("core/mirror") || l.contains("/sbin/.magisk")) {
                        SafeLogger.w(TAG, "Magisk mount detected")
                        return true
                    }
                }
            }
        } catch (_: Exception) {}

        return false
    }

    /**
     * Detects if NoteFlow AI is running inside a virtual app cloner / parallel container
     * (e.g. Parallel Space, Dual Space, VMOS) which intercepts app I/O without root.
     */
    fun isVirtualSpaceDetected(context: Context): Boolean {
        val filesDir = context.filesDir.absolutePath
        val expectedPackage = context.packageName

        // Virtual containers often relocate private directories
        val virtualArtifacts = listOf(
            "com.lbe.parallel",
            "io.va.exposed",
            "com.vmos",
            "dualspace",
            "com.excelliance.dualaid"
        )
        for (artifact in virtualArtifacts) {
            if (filesDir.contains(artifact, ignoreCase = true)) {
                SafeLogger.w(TAG, "Virtual app container detected: $artifact")
                return true
            }
        }

        return false
    }
}
