package eu.kanade.tachiyomi.data.player.service

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.di.applicationGraph
import eu.kanade.tachiyomi.util.CastProxy
import eu.kanade.tachiyomi.util.system.notificationBuilder
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import tachiyomi.i18n.ank.AMR
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

// ANK -->
/** Keeps the loopback server for muxed playlists alive while an external player is in front. */
class HlsMuxService : Service() {

    // Loopback only, so nothing else on the network can reach it
    private class Server : NanoHTTPD("127.0.0.1", 0) {
        // A whole mp4 can stream through here for far longer than the app's usual call timeout
        private val client by lazy {
            applicationGraph.networkHelper.client.newBuilder()
                .readTimeout(90, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.SECONDS)
                .build()
        }

        override fun serve(session: IHTTPSession): Response = CastProxy.serve(session, client)
    }

    private var server: Server? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, HlsMuxService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = notificationBuilder(Notifications.CHANNEL_HTTP_SERVER) {
            setSmallIcon(R.drawable.ic_dns_24dp)
            setColor(ContextCompat.getColor(this@HlsMuxService, R.color.ic_launcher))
            setContentTitle(stringResource(MR.strings.app_name))
            setContentText(stringResource(AMR.strings.http_server_is_running))
            addAction(R.drawable.ic_close_24dp, stringResource(MR.strings.action_close), stopIntent)
            setOngoing(true)
        }.build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (server == null) {
            try {
                server = Server().also { it.start() }
                origin.value = "http://127.0.0.1:${server?.listeningPort}"
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to start the HLS mux server" }
                server = null
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        origin.value = null
        server?.stop()
        server = null
        super.onDestroy()
    }

    companion object {
        private const val ACTION_STOP = "eu.kanade.tachiyomi.HlsMuxService.STOP"
        private const val NOTIFICATION_ID = -910
        private val origin = MutableStateFlow<String?>(null)

        /** Starts the server if needed and returns its address, or null if it couldn't start. */
        suspend fun start(context: Context): String? {
            try {
                context.startService(Intent(context, HlsMuxService::class.java))
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to start the HLS mux service" }
                return null
            }
            return withTimeoutOrNull(5.seconds) { origin.first { it != null } }
        }
    }
}
// ANK <--
