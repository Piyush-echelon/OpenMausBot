package com.openmausbot.tablet

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * Foreground service hosting the embedded Node 24.22.1 OpenMausBot server.
 *
 * Uses `libdshnode.so` (PIE launcher linked to `libnode.so` with RUNPATH=$ORIGIN),
 * extracted by Android's installer into the executable `nativeLibraryDir`,
 * bypassing Android 10+ `noexec` restrictions on app data directories.
 */
class OpenMausBotServerService : Service() {

    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var nodeProcess: Process? = null
    @Volatile private var cuaBridge: AndroidCuaBridgeServer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEngine()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                stopEngine()
                startForegroundCompat(getString(R.string.engine_starting))
                launchEngineAsync()
                return START_STICKY
            }
            else -> {
                startForegroundCompat(getString(R.string.engine_starting))
                if (nodeProcess?.isAlive != true) {
                    launchEngineAsync()
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopEngine()
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun startForegroundCompat(text: String) {
        ensureNotificationChannel()
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun launchEngineAsync() {
        updateState(EngineState.STARTING, "Preparing embedded Node 24 runtime…")
        executor.execute {
            try {
                val nativeDir = File(applicationInfo.nativeLibraryDir)
                val nodeLauncher = File(nativeDir, "libdshnode.so")
                if (!nodeLauncher.isFile) {
                    throw IllegalStateException(
                        "Embedded Node 24 runtime not found at ${nodeLauncher.absolutePath}. " +
                            "Build the APK after running scripts/stage-android-bundle.mjs.",
                    )
                }

                val runtimeDir = extractBundledAssetsIfNeeded()
                val serverEntry = File(runtimeDir, "server/index.js")
                val uiDir = File(runtimeDir, "ui")
                if (!serverEntry.isFile || !File(uiDir, "index.html").isFile) {
                    throw IllegalStateException("Bundled OpenMausBot assets are incomplete in ${runtimeDir.absolutePath}")
                }

                val token = generateToken()
                val bridge = AndroidCuaBridgeServer(AndroidCuaBridgeServer.DEFAULT_PORT, token)
                bridge.start()
                cuaBridge = bridge

                val homeDir = File(filesDir, "home").apply { mkdirs() }
                val dataDir = File(filesDir, "data").apply { mkdirs() }

                appendLog("Starting Node 24 (${nodeLauncher.name}) on $LOCAL_SERVER_URL")
                val builder = ProcessBuilder(nodeLauncher.absolutePath, serverEntry.absolutePath).apply {
                    directory(runtimeDir)
                    redirectErrorStream(true)
                    environment().apply {
                        put("HOME", homeDir.absolutePath)
                        put("TMPDIR", cacheDir.absolutePath)
                        put("OMB_PORT", LOCAL_SERVER_PORT.toString())
                        put("OMB_DATA_DIR", dataDir.absolutePath)
                        put("OMB_STATIC_DIR", uiDir.absolutePath)
                        put("OMB_RESOURCES_PATH", runtimeDir.absolutePath)
                        put("OMB_ANDROID_CUA_URL", "http://127.0.0.1:${AndroidCuaBridgeServer.DEFAULT_PORT}")
                        put("OMB_ANDROID_CUA_TOKEN", token)
                        put("OMB_RIPGREP_PATH", File(nativeDir, "librg.so").absolutePath)
                        put("NODE_NO_WARNINGS", "1")
                        put("LD_LIBRARY_PATH", nativeDir.absolutePath)
                    }
                }

                val process = builder.start()
                nodeProcess = process

                // Drain stdout/stderr in a background thread so the pipe never blocks.
                Thread({
                    try {
                        BufferedReader(InputStreamReader(process.inputStream)).useLines { lines ->
                            lines.forEach { appendLog(it) }
                        }
                    } catch (_: Exception) {
                    }
                    val exit = runCatching { process.waitFor() }.getOrDefault(-1)
                    if (nodeProcess === process) {
                        nodeProcess = null
                        appendLog("Embedded server exited with code $exit")
                        if (currentState != EngineState.STOPPED) {
                            updateState(EngineState.ERROR, "Embedded server exited (code $exit)")
                        }
                    }
                }, "omb-node-logs").apply { isDaemon = true; start() }

                // Poll /api/health until ready (first cold boot on tablet can take a few seconds).
                val deadline = System.currentTimeMillis() + 60_000L
                while (System.currentTimeMillis() < deadline && process.isAlive) {
                    val health = ServerHealthChecker.check(LOCAL_SERVER_URL)
                    if (health.ok) {
                        appendLog("Embedded server ready ($LOCAL_SERVER_URL)")
                        LocalBrowserSession.ensurePaired(LOCAL_SERVER_URL) { appendLog(it) }
                        updateState(EngineState.READY, LOCAL_SERVER_URL)
                        updateNotification(getString(R.string.engine_running, LOCAL_SERVER_URL))
                        return@execute
                    }
                    Thread.sleep(350L)
                }

                if (!process.isAlive) {
                    throw IllegalStateException("Server exited during startup. Open Server Logs for details.")
                }
                throw IllegalStateException("Timed out waiting for $LOCAL_SERVER_URL/api/health")
            } catch (error: Exception) {
                val msg = error.message ?: error.javaClass.simpleName
                appendLog("ERROR: $msg")
                updateState(EngineState.ERROR, msg)
                updateNotification("OpenMausBot engine error")
            }
        }
    }

    private fun extractBundledAssetsIfNeeded(): File {
        val runtimeDir = File(filesDir, "runtime")
        val stampFile = File(runtimeDir, ".stamp")
        val bundledStamp = assets.open("omb-runtime-version.txt").bufferedReader().use { it.readText().trim() }
        if (stampFile.isFile && stampFile.readText().trim() == bundledStamp) {
            return runtimeDir
        }
        appendLog("Extracting bundled UI + server ($bundledStamp)…")
        val tmpDir = File(filesDir, "runtime.tmp")
        if (tmpDir.exists()) tmpDir.deleteRecursively()
        tmpDir.mkdirs()

        copyAssetTree("omb-ui", File(tmpDir, "ui"))
        copyAssetTree("omb-server", File(tmpDir, "server"))
        File(tmpDir, ".stamp").writeText("$bundledStamp\n")

        if (runtimeDir.exists()) runtimeDir.deleteRecursively()
        if (!tmpDir.renameTo(runtimeDir)) {
            tmpDir.copyRecursively(runtimeDir, overwrite = true)
            tmpDir.deleteRecursively()
        }
        return runtimeDir
    }

    private fun copyAssetTree(assetPath: String, target: File) {
        val children = assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            target.parentFile?.mkdirs()
            assets.open(assetPath).use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        } else {
            target.mkdirs()
            for (child in children) {
                copyAssetTree("$assetPath/$child", File(target, child))
            }
        }
    }

    private fun stopEngine() {
        updateState(EngineState.STOPPED, "Stopped")
        val proc = nodeProcess
        nodeProcess = null
        if (proc != null) {
            runCatching { proc.destroy() }
        }
        cuaBridge?.stop()
        cuaBridge = null
    }

    private fun generateToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "OpenMausBot Local Engine",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps the embedded OpenMausBot server running on this tablet"
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OpenMausBotServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_omb)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.action_stop_engine), stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    enum class EngineState { STOPPED, STARTING, READY, ERROR }

    fun interface StateListener {
        fun onStateChanged(state: EngineState, message: String)
    }

    companion object {
        const val LOCAL_SERVER_PORT = 8799
        const val LOCAL_SERVER_URL = "http://127.0.0.1:$LOCAL_SERVER_PORT"
        const val ACTION_START = "com.openmausbot.tablet.action.START"
        const val ACTION_STOP = "com.openmausbot.tablet.action.STOP"
        const val ACTION_RESTART = "com.openmausbot.tablet.action.RESTART"

        private const val CHANNEL_ID = "omb_local_engine"
        private const val NOTIFICATION_ID = 4201
        private const val MAX_LOG_LINES = 200

        @Volatile var currentState: EngineState = EngineState.STOPPED
            private set
        @Volatile var currentMessage: String = ""
            private set

        private val listeners = CopyOnWriteArraySet<StateListener>()
        private val logLines = ArrayDeque<String>(MAX_LOG_LINES)

        fun addListener(listener: StateListener) {
            listeners.add(listener)
            listener.onStateChanged(currentState, currentMessage)
        }

        fun removeListener(listener: StateListener) {
            listeners.remove(listener)
        }

        fun recentLogs(): String = synchronized(logLines) {
            if (logLines.isEmpty()) "(no logs yet)" else logLines.joinToString("\n")
        }

        fun start(context: Context) {
            val intent = Intent(context, OpenMausBotServerService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun restart(context: Context) {
            val intent = Intent(context, OpenMausBotServerService::class.java).setAction(ACTION_RESTART)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun hasEmbeddedRuntime(context: Context): Boolean =
            File(context.applicationInfo.nativeLibraryDir, "libdshnode.so").isFile

        private fun updateState(state: EngineState, message: String) {
            currentState = state
            currentMessage = message
            for (listener in listeners) {
                listener.onStateChanged(state, message)
            }
        }

        private fun appendLog(line: String) {
            Log.i("OpenMausBotServer", line)
            synchronized(logLines) {
                if (logLines.size >= MAX_LOG_LINES) logLines.removeFirst()
                logLines.addLast(line)
            }
        }
    }
}
