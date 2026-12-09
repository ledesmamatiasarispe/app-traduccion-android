package com.matias.traductorpantalla

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.IntentCompat
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Actualizaciones automáticas desde GitHub. Cada versión se publica (scripts/publicar.sh) en la rama
 * "actualizaciones" del repositorio público, con version.json y el APK.
 * La primera actualización Android la hace confirmar; después la app se actualiza sola,
 * porque fue ella misma la que instaló la versión anterior.
 */
object Updater {
    private const val BASE =
        "https://raw.githubusercontent.com/ledesmamatiasarispe/app-traduccion-android/actualizaciones/"
    private const val CANAL = "actualizaciones"
    private const val CADA_MS = 60 * 60 * 1000L   // como mucho una consulta por hora

    class Version(val codigo: Long, val nombre: String, val apkUrl: String)

    fun codigoActual(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    fun nombreActual(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""

    /** ¿Android deja que esta app instale actualizaciones? (permiso "instalar apps desconocidas") */
    fun puedeInstalar(ctx: Context) = ctx.packageManager.canRequestPackageInstalls()

    /** Última versión publicada (bloquea). null si no se pudo consultar. */
    fun ultima(timeoutMs: Int = 15_000): Version? {
        val c = URL(BASE + "version.json?t=" + System.currentTimeMillis()).openConnection() as HttpURLConnection
        c.useCaches = false
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        try {
            if (c.responseCode != 200) return null
            val j = JSONObject(c.inputStream.bufferedReader().readText())
            return Version(j.getLong("versionCode"), j.optString("versionName"), BASE + j.getString("apk"))
        } finally {
            c.disconnect()
        }
    }

    /**
     * Revisión rápida al abrir la app: como mucho una por hora y pocos segundos de espera.
     * Devuelve la versión nueva si hay una que se pueda instalar, o null (también sin internet).
     */
    fun revisionRapida(ctx: Context): Version? {
        val prefs = ctx.getSharedPreferences("ajustes", Context.MODE_PRIVATE)
        val ahora = System.currentTimeMillis()
        if (ahora - prefs.getLong("ultimaRevision", 0) < CADA_MS) return null
        prefs.edit().putLong("ultimaRevision", ahora).apply()
        val v = try { ultima(timeoutMs = 4_000) } catch (e: Exception) { null } ?: return null
        return v.takeIf { it.codigo > codigoActual(ctx) && puedeInstalar(ctx) }
    }

    /** Revisión pedida a mano: devuelve un texto para mostrar, o null si empezó a instalar. */
    fun revisarAhora(ctx: Context): Pair<String, Version?> {
        ctx.getSharedPreferences("ajustes", Context.MODE_PRIVATE).edit()
            .putLong("ultimaRevision", System.currentTimeMillis()).apply()
        val v = try { ultima() } catch (e: Exception) { null }
            ?: return "No pude revisar si hay actualizaciones. Revisá la conexión a internet." to null
        if (v.codigo <= codigoActual(ctx)) return "Ya tenés la última versión, la ${nombreActual(ctx)}." to null
        if (!puedeInstalar(ctx)) return "Hay una versión nueva, la ${v.nombre}. Primero tocá «Permitir actualizaciones automáticas»." to null
        return "Hay una versión nueva, la ${v.nombre}. Bajándola; la app se va a reiniciar." to v
    }

    /** Descarga e instala una versión (bloquea; llamar fuera del hilo principal). */
    fun instalar(ctx: Context, v: Version) {
        val apk = File(ctx.cacheDir, "actualizacion.apk")
        descargar(v.apkUrl, apk)
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("app.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                s.fsync(out)
            }
            val intent = Intent(ctx, ResultadoInstalacion::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            s.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
        }
    }

    private fun descargar(url: String, destino: File) {
        var u = URL(url)
        repeat(5) {
            val c = u.openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20_000
            c.readTimeout = 60_000
            try {
                when (c.responseCode) {
                    in 300..399 -> { u = URL(u, c.getHeaderField("Location")); return@repeat }
                    200 -> { c.inputStream.use { i -> destino.outputStream().use { i.copyTo(it) } }; return }
                    else -> throw IllegalStateException("descarga: HTTP ${c.responseCode}")
                }
            } finally {
                c.disconnect()
            }
        }
        throw IllegalStateException("descarga: demasiadas redirecciones")
    }

    fun notificar(ctx: Context, titulo: String, texto: String, intent: Intent?) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CANAL, "Actualizaciones", NotificationManager.IMPORTANCE_DEFAULT))
        val destino = intent ?: Intent(ctx, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            ctx, 3, destino.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        nm.notify(
            3, android.app.Notification.Builder(ctx, CANAL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(titulo)
                .setContentText(texto)
                .setStyle(android.app.Notification.BigTextStyle().bigText(texto))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
        )
    }
}

/** Resultado de la instalación. Si Android pide confirmación (la primera vez), se la muestra. */
class ResultadoInstalacion : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmar = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java) ?: return
                Updater.notificar(ctx, "Actualización lista", "Tocá para instalar la versión nueva del Traductor de pantalla.", confirmar)
                try { ctx.startActivity(confirmar.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
            }
            PackageInstaller.STATUS_SUCCESS -> {}
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "error"
                Updater.notificar(ctx, "No se pudo actualizar", msg, null)
            }
        }
    }
}
