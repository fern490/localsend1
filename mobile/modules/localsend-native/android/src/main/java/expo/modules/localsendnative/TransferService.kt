package expo.modules.localsendnative

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Foreground Service con notificación persistente.
 *
 * Mientras está activo, Android considera que la app está haciendo un trabajo
 * visible para el usuario y no la mata aunque cambie de app o apague la
 * pantalla. Además tomamos:
 *  - WakeLock parcial: la CPU no se duerme con la pantalla apagada.
 *  - WifiLock: el Wi-Fi no entra en modo ahorro (bajaría mucho la velocidad).
 */
class TransferService : Service() {

  companion object {
    private const val CHANNEL_ID = "localsend_transfers"
    private const val NOTIFICATION_ID = 53317

    @Volatile var running = false

    fun start(ctx: Context, title: String, text: String) {
      val intent = Intent(ctx, TransferService::class.java)
        .putExtra("title", title)
        .putExtra("text", text)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(intent)
      else ctx.startService(intent)
    }

    fun update(ctx: Context, title: String, text: String, progress: Int) {
      if (!running) return
      val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      nm.notify(NOTIFICATION_ID, build(ctx, title, text, progress))
    }

    fun stop(ctx: Context) {
      ctx.stopService(Intent(ctx, TransferService::class.java))
    }

    private fun ensureChannel(ctx: Context) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
          val ch = NotificationChannel(CHANNEL_ID, "Transferencias", NotificationManager.IMPORTANCE_LOW)
          ch.description = "Progreso de envío y recepción de archivos"
          nm.createNotificationChannel(ch)
        }
      }
    }

    /** progress: 0..100, o -1 para barra indeterminada. */
    fun build(ctx: Context, title: String, text: String, progress: Int): Notification {
      ensureChannel(ctx)
      val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
      val pending = PendingIntent.getActivity(
        ctx, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
      )
      @Suppress("DEPRECATION")
      val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(ctx, CHANNEL_ID)
      else Notification.Builder(ctx)
      return builder
        .setContentTitle(title)
        .setContentText(text)
        .setSmallIcon(android.R.drawable.stat_sys_upload)
        .setContentIntent(pending)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setProgress(100, progress.coerceIn(0, 100), progress < 0)
        .build()
    }
  }

  private var wakeLock: PowerManager.WakeLock? = null
  private var wifiLock: WifiManager.WifiLock? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    val title = intent?.getStringExtra("title") ?: "LocalSend"
    val text = intent?.getStringExtra("text") ?: "Transfiriendo…"
    val notification = build(this, title, text, -1)

    // Android exige llamar a startForeground en menos de 5 s.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    } else {
      startForeground(NOTIFICATION_ID, notification)
    }
    running = true
    acquireLocks()
    return START_NOT_STICKY
  }

  private fun acquireLocks() {
    if (wakeLock == null) {
      val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
      wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "localsend:transfer").apply {
        setReferenceCounted(false)
        acquire(6 * 60 * 60 * 1000L) // tope de seguridad: 6 h
      }
    }
    if (wifiLock == null) {
      val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
      @Suppress("DEPRECATION")
      wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "localsend:wifi").apply {
        setReferenceCounted(false)
        acquire()
      }
    }
  }

  override fun onDestroy() {
    running = false
    try { wakeLock?.release() } catch (_: Exception) {}
    try { wifiLock?.release() } catch (_: Exception) {}
    wakeLock = null
    wifiLock = null
    super.onDestroy()
  }
}
