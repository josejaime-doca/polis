package net.polis.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import net.polis.core.NodeState
import net.polis.core.Perm

/**
 * Sincronización en segundo plano. Por defecto está pedida; si Android no la permite del todo
 * (notificaciones o ahorro de batería), la app muestra un aviso para activarla.
 */
class BackgroundController(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("polis", Context.MODE_PRIVATE)
    private val _status = MutableStateFlow(BackgroundStatus.OFF)
    val status: StateFlow<BackgroundStatus> = _status

    var wanted: Boolean
        get() = prefs.getBoolean("bg_wanted", true)
        set(v) { prefs.edit().putBoolean("bg_wanted", v).apply(); refresh() }

    fun notificationsAllowed(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun batteryUnrestricted(): Boolean =
        (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)

    fun refresh() {
        _status.value = when {
            !wanted -> BackgroundStatus.OFF
            notificationsAllowed() && batteryUnrestricted() -> BackgroundStatus.ACTIVE
            else -> BackgroundStatus.NEEDS_PERMISSION
        }
    }

    fun startIfWanted() {
        if (!wanted) return
        runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, SyncService::class.java)) }
    }

    fun stop() {
        ctx.stopService(Intent(ctx, SyncService::class.java))
    }
}

object AppVisibility {
    @Volatile var visible = false
}

class SyncService : Service() {
    companion object {
        private const val CHANNEL_SYNC = "sync"
        private const val CHANNEL_NEWS = "news"
        private const val ID_SYNC = 1
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var watcher: Job? = null
    private val seen = HashMap<String, Counts>()
    private val seenDm = HashMap<String, Int>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_SYNC, "Sincronización", NotificationManager.IMPORTANCE_MIN))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_NEWS, "Novedades de tus organizaciones", NotificationManager.IMPORTANCE_DEFAULT))
        val notification = Notification.Builder(this, CHANNEL_SYNC)
            .setSmallIcon(R.drawable.ic_stat_polis)
            .setContentTitle("Polis está conectado")
            .setContentText("Sincronizando de forma cifrada con otros nodos")
            .setContentIntent(openApp())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID_SYNC, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID_SYNC, notification)
        if (watcher == null) watcher = scope.launch { watch() }
        return START_STICKY
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Avisa de novedades (intervenciones, votaciones, solicitudes) si la app no está abierta. */
    private suspend fun watch() {
        val node = (application as PolisApplication).node
        node.state.collect { st -> notifyChanges(st) }
    }

    private data class Counts(val posts: Int, val polls: Int, val joins: Int)

    private fun notifyChanges(st: NodeState) {
        val me = st.me ?: return
        notifyMessages(st)
        for (org in st.orgs.values) {
            if (!org.isMember(me)) continue
            val now = Counts(
                org.debates.sumOf { d -> d.posts.count { it.author != me } },
                org.polls.count { it.creator != me },
                if (org.can(me, Perm.MANAGE_MEMBERS)) org.pendingJoins.size else 0,
            )
            val before = seen.put(org.orgId, now) ?: continue
            if (AppVisibility.visible) continue
            val news = buildList {
                if (now.posts > before.posts) add("nuevas intervenciones")
                if (now.polls > before.polls) add("nueva votación")
                if (now.joins > before.joins) add("solicitudes de ingreso")
            }
            if (news.isEmpty()) continue
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) continue
            // En la pantalla de bloqueo del móvil solo se ve "Polis: novedades", sin el nombre de la organización.
            val public = Notification.Builder(this, CHANNEL_NEWS)
                .setSmallIcon(R.drawable.ic_stat_polis)
                .setContentTitle("Polis")
                .setContentText("Tienes novedades")
                .build()
            getSystemService(NotificationManager::class.java).notify(
                org.orgId.hashCode(),
                Notification.Builder(this, CHANNEL_NEWS)
                    .setSmallIcon(R.drawable.ic_stat_polis)
                    .setContentTitle("#${org.name}")
                    .setContentText(news.joinToString(", ").replaceFirstChar { it.uppercase() })
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setPublicVersion(public)
                    .setContentIntent(openApp())
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }

    /** Un aviso por conversación con mensajes nuevos; nunca muestra el contenido. */
    private fun notifyMessages(st: NodeState) {
        for (c in st.conversations) {
            if (c.blocked) continue
            val before = seenDm.put(c.peer, c.unread)
            if (before == null || c.unread <= before || AppVisibility.visible) continue
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) continue
            val public = Notification.Builder(this, CHANNEL_NEWS).setSmallIcon(R.drawable.ic_stat_polis)
                .setContentTitle("Polis").setContentText("Tienes novedades").build()
            getSystemService(NotificationManager::class.java).notify(
                c.peer.hashCode(),
                Notification.Builder(this, CHANNEL_NEWS)
                    .setSmallIcon(R.drawable.ic_stat_polis)
                    .setContentTitle("@${c.handle}")
                    .setContentText(if (c.request) "Solicitud de mensaje" else if (c.unread == 1) "Mensaje nuevo" else "${c.unread} mensajes nuevos")
                    .setVisibility(Notification.VISIBILITY_PRIVATE)
                    .setPublicVersion(public)
                    .setContentIntent(openApp())
                    .setAutoCancel(true)
                    .build(),
            )
        }
    }

    override fun onDestroy() {
        watcher?.cancel()
        scope.coroutineContext[Job]?.cancel()
        super.onDestroy()
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // Crear la aplicación ya arranca el nodo y, si está pedido, el servicio.
        (context.applicationContext as? PolisApplication)?.background?.startIfWanted()
    }
}
