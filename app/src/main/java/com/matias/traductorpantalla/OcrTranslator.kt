package com.matias.traductorpantalla

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.io.Closeable

/** Un bloque de texto de la pantalla ya traducido. `caja` está en píxeles de la captura. */
data class ItemTraducido(val caja: Rect, val texto: String, val original: String)

/**
 * OCR + detección del idioma de CADA bloque + traducción, todo con ML Kit en el teléfono.
 * Así una pantalla con inglés y japonés a la vez se traduce entera.
 * Se usa siempre desde el hilo principal (los modelos trabajan en sus propios hilos),
 * así los mapas internos no necesitan sincronización.
 */
class OcrTranslator(
    /** Uno de Idiomas.modos: decide el lector de texto. */
    private val modo: String,
    private val destino: String,
    private val scope: CoroutineScope,
    /** Traducir por internet con Google (mejor calidad); sin conexión se usa ML Kit. */
    porInternet: Boolean = true,
    /** Avisa cuando empieza (null) o termina (true/false) la descarga de un idioma. */
    private val alDescargar: (idioma: String, ok: Boolean?) -> Unit = { _, _ -> },
) : Closeable {

    private val reconocedor = when (modo) {
        TranslateLanguage.JAPANESE -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        TranslateLanguage.CHINESE -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        TranslateLanguage.KOREAN -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val identificador = LanguageIdentification.getClient(
        LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.4f).build()
    )

    private val online = if (porInternet) TraductorOnline(destino) else null
    private val traductores = HashMap<String, Translator>()
    private val listos = HashSet<String>()
    private val descargando = HashSet<String>()
    private val cacheTraduccion = lru<String>(800)
    private val cacheIdioma = lru<String>(800)

    /** Marca como listos los idiomas que ya se bajaron en usos anteriores. */
    suspend fun cargarDescargados() {
        val bajados = try {
            RemoteModelManager.getInstance()
                .getDownloadedModels(TranslateRemoteModel::class.java).await()
                .map { it.language }.toMutableSet()
        } catch (e: Exception) {
            return
        }
        bajados += TranslateLanguage.ENGLISH   // el inglés viene incluido
        // Para traducir X → destino hacen falta los modelos de X y del destino.
        if (destino in bajados) listos += bajados - destino
    }

    /** Baja el modelo de traducción si hace falta. Devuelve false si falló (sin internet, etc.). */
    suspend fun preparar(idioma: String): Boolean {
        if (idioma == destino || idioma in listos) return true
        return try {
            traductor(idioma).downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            listos.add(idioma)
            true
        } catch (e: Exception) {
            false
        }
    }

    suspend fun procesar(captura: Bitmap): List<ItemTraducido> {
        val resultado = reconocedor.process(InputImage.fromBitmap(captura, 0)).await()
        return coroutineScope {
            resultado.textBlocks.map { async { traducirBloque(it) } }.awaitAll().filterNotNull()
        }
    }

    private suspend fun traducirBloque(bloque: Text.TextBlock): ItemTraducido? {
        val caja = bloque.boundingBox ?: return null
        val original = unirRenglones(bloque.lines.map { it.text })
        // Números, horas, símbolos sueltos: no hay nada que traducir.
        if (original.count { it.isLetter() } < 2) return null

        cacheTraduccion[original]?.let {
            return if (it.isEmpty()) null else ItemTraducido(caja, it, original)
        }

        val idioma = detectar(original) ?: return null
        if (idioma == destino) {
            cacheTraduccion[original] = ""
            return null
        }
        // Primero por internet (mucho mejor); si no hay conexión, el traductor del teléfono.
        online?.traducir(original)?.let { t ->
            val util = if (mismoTexto(t, original)) "" else t
            cacheTraduccion[original] = util
            return if (util.isEmpty()) null else ItemTraducido(caja, util, original)
        }
        if (idioma !in listos) {
            descargarEnSegundoPlano(idioma)
            return null
        }
        var traducido = try {
            traductor(idioma).translate(original).await()
        } catch (e: Exception) {
            return null
        }
        // El traductor a veces devuelve tal cual frases cortas o EN MAYÚSCULAS (las toma por
        // nombres propios): se reintenta de otra forma y se devuelve con la forma del original.
        if (mismoTexto(traducido, original) && !Idiomas.tieneCjk(original)) {
            // Entre comillas y en minúsculas el traductor sí la traduce; después se sacan las comillas.
            val otra = try {
                traductor(idioma).translate("\"" + original.lowercase() + "\"").await()
                    .trim().trim('"', '“', '”', '«', '»', '\'', ' ').replaceFirstChar { it.uppercase() }
            } catch (e: Exception) {
                traducido
            }
            traducido = if (original.none { it.isLowerCase() }) otra.uppercase() else otra
        }
        // "AM" → "Am", "OK" → "OK": no vale la pena tapar el original.
        val util = if (mismoTexto(traducido, original)) "" else traducido
        cacheTraduccion[original] = util
        return if (util.isEmpty()) null else ItemTraducido(caja, util, original)
    }

    /**
     * Junta los renglones de un bloque en una sola frase: sin espacio en japonés/chino, y
     * uniendo palabras cortadas con guion al final del renglón ("transla-" + "tion").
     */
    private fun unirRenglones(renglones: List<String>): String {
        val sb = StringBuilder()
        for (r in renglones.map { it.trim() }.filter { it.isNotEmpty() }) {
            when {
                sb.isEmpty() -> sb.append(r)
                Idiomas.tieneCjk(r) -> sb.append(r)
                sb.length >= 2 && sb.last() == '-' && sb[sb.length - 2].isLetter() && r.first().isLowerCase() -> {
                    sb.setLength(sb.length - 1)
                    sb.append(r)
                }
                else -> sb.append(' ').append(r)
            }
        }
        return sb.toString()
    }

    private fun mismoTexto(a: String, b: String) =
        a.filter { it.isLetterOrDigit() }.equals(b.filter { it.isLetterOrDigit() }, ignoreCase = true)

    /** Idioma de un bloque: primero el detector de ML Kit, y si duda, por el tipo de letra. */
    private suspend fun detectar(texto: String): String? {
        cacheIdioma[texto]?.let { return it.ifEmpty { null } }
        val mejor = try {
            identificador.identifyPossibleLanguages(texto).await().maxByOrNull { it.confidence }
        } catch (e: Exception) {
            null
        }
        var idioma = mejor?.languageTag?.let { TranslateLanguage.fromLanguageTag(it) }
        // Con pocas letras el detector adivina: si no está muy seguro y no es un idioma que ya
        // está en uso, se asume inglés (evita bajar 30 MB por una palabra mal detectada).
        val letras = texto.count { it.isLetter() }
        if (idioma != null && idioma != TranslateLanguage.ENGLISH && idioma !in listos &&
            !Idiomas.tieneCjk(texto) && letras < 25 && (mejor?.confidence ?: 0f) < 0.85f
        ) idioma = TranslateLanguage.ENGLISH

        // Corregir lo que el detector confunde seguido entre escrituras.
        idioma = when {
            Idiomas.tieneKana(texto) -> TranslateLanguage.JAPANESE
            Idiomas.tieneHangul(texto) -> TranslateLanguage.KOREAN
            Idiomas.tieneHan(texto) ->
                // Kanji sin kana: en modo japonés casi seguro es japonés.
                if (modo == TranslateLanguage.JAPANESE) TranslateLanguage.JAPANESE
                else TranslateLanguage.CHINESE
            // Letras latinas que el detector marca como japonés/chino/coreano: no puede ser.
            idioma == TranslateLanguage.JAPANESE || idioma == TranslateLanguage.CHINESE ||
                idioma == TranslateLanguage.KOREAN -> TranslateLanguage.ENGLISH
            // Palabras sueltas ("Start", "Menu") que el detector no reconoce: casi siempre inglés.
            idioma == null && texto.any { it in 'A'..'Z' || it in 'a'..'z' } -> TranslateLanguage.ENGLISH
            else -> idioma
        }
        cacheIdioma[texto] = idioma ?: ""
        return idioma
    }

    private fun descargarEnSegundoPlano(idioma: String) {
        if (!descargando.add(idioma)) return
        alDescargar(idioma, null)
        scope.launch {
            val ok = preparar(idioma)
            if (!ok) descargando.remove(idioma)   // se reintenta la próxima vez que aparezca
            alDescargar(idioma, ok)
        }
    }

    private fun traductor(idioma: String) = traductores.getOrPut(idioma) {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(idioma)
                .setTargetLanguage(destino)
                .build()
        )
    }

    override fun close() {
        reconocedor.close()
        identificador.close()
        traductores.values.forEach { it.close() }
        traductores.clear()
    }

    private fun <V> lru(max: Int) = object : LinkedHashMap<String, V>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?) = size > max
    }
}
