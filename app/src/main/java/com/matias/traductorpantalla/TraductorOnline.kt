package com.matias.traductorpantalla

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Traducción por internet con Google Translate (el mismo servicio gratuito que usa la web del
 * traductor; no es una API oficial, así que si un día falla se vuelve al traductor sin internet).
 * Traduce mucho mejor que el modelo de ML Kit porque es el modelo grande de Google.
 */
class TraductorOnline(private val destino: String) {

    /** Pocas consultas a la vez para no saturar el servicio. */
    private val turnos = Semaphore(4)

    /** Pausa después de un error (sin internet, bloqueo temporal): no insistir en cada bloque. */
    @Volatile private var pausaHasta = 0L

    fun disponible() = System.currentTimeMillis() >= pausaHasta

    /** Devuelve la traducción, o null si no se pudo (y entonces se usa el traductor sin internet). */
    suspend fun traducir(texto: String): String? {
        if (!disponible()) return null
        return turnos.withPermit {
            withContext(Dispatchers.IO) {
                try {
                    consultar(texto)
                } catch (e: Exception) {
                    pausaHasta = System.currentTimeMillis() + 30_000
                    null
                }
            }
        }
    }

    private fun consultar(texto: String): String? {
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&dt=t" +
            "&tl=" + destinoGoogle() + "&q=" + URLEncoder.encode(texto, "UTF-8")
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 4_000
        c.readTimeout = 6_000
        try {
            if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
            val j = JSONArray(c.inputStream.bufferedReader().readText())
            val partes = j.optJSONArray(0) ?: return null
            val sb = StringBuilder()
            for (i in 0 until partes.length()) {
                val p = partes.optJSONArray(i) ?: continue
                if (!p.isNull(0)) sb.append(p.optString(0))
            }
            return sb.toString().trim().ifEmpty { null }
        } finally {
            c.disconnect()
        }
    }

    private fun destinoGoogle() = when (destino) {
        "zh" -> "zh-CN"
        else -> destino
    }
}
