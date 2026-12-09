package com.matias.traductorpantalla

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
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
    /** Modo cómic/manga: junta cada globo, lo relee agrandado, ordena texto vertical, saca furigana. */
    private val comic: Boolean = false,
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
            // Si se traduce por internet, el modelo es solo un respaldo: bajarlo únicamente con Wi-Fi.
            val condiciones = if (online != null) DownloadConditions.Builder().requireWifi().build()
            else DownloadConditions.Builder().build()
            traductor(idioma).downloadModelIfNeeded(condiciones).await()
            listos.add(idioma)
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Una letra leída por el OCR, con su lugar en la pantalla. */
    private class Letra(val texto: String, val caja: Rect)

    /** Un renglón leído por el OCR (en texto vertical, una columna). */
    private class Renglon(
        val texto: String,
        val caja: Rect,
        val confianza: Float = 1f,
        val letras: List<Letra> = emptyList(),
    )

    /** Convierte un renglón del OCR, llevando sus cajas a coordenadas de la captura. */
    private fun renglonDe(l: Text.Line, dx: Int = 0, dy: Int = 0, esc: Float = 1f): Renglon? {
        val c = l.boundingBox ?: return null
        fun m(r: Rect) = Rect(
            dx + (r.left / esc).toInt(), dy + (r.top / esc).toInt(),
            dx + (r.right / esc).toInt(), dy + (r.bottom / esc).toInt()
        )
        val letras = try {
            l.elements.flatMap { e -> e.symbols.mapNotNull { s -> s.boundingBox?.let { Letra(s.text, m(it)) } } }
        } catch (e: Exception) {
            emptyList()
        }
        return Renglon(l.text, m(c), l.confidence, letras)
    }

    private fun confianzaMedia(rs: List<Renglon>): Float {
        val largo = rs.sumOf { it.texto.length }
        return if (largo == 0) 0f else rs.sumOf { (it.confianza * it.texto.length).toDouble() }.toFloat() / largo
    }

    /** Un bloque de texto: un párrafo, o en modo cómic un globo entero. */
    private class Grupo(val renglones: List<Renglon>, val caja: Rect)

    suspend fun procesar(captura: Bitmap): List<ItemTraducido> {
        val resultado = reconocedor.process(InputImage.fromBitmap(captura, 0)).await()
        var grupos = resultado.textBlocks.mapNotNull { b ->
            val caja = b.boundingBox ?: return@mapNotNull null
            val renglones = b.lines.mapNotNull { renglonDe(it) }
                // En modo cómic, letras sueltas dudosas suelen ser partes del dibujo.
                .filterNot { comic && it.texto.trim().length <= 1 && it.confianza < 0.5f }
            if (renglones.isEmpty()) null else Grupo(renglones, Rect(caja))
        }.flatMap { g ->
            // El OCR a veces mete en un mismo bloque texto de tamaños muy distintos (un globo y
            // un cartel de la interfaz): en modo cómic separarlos y que el agrupado decida.
            val t = g.renglones.map { minOf(it.caja.width(), it.caja.height()) }
            if (comic && g.renglones.size > 1 && t.max() > t.min() * 2.5f)
                g.renglones.map { Grupo(listOf(it), Rect(it.caja)) }
            else listOf(g)
        }
        if (comic) {
            val juntos = agrupar(grupos)
            grupos = sinGruposFurigana(juntos)
            // Furigana ya reconocido: se tapa en los recortes para que no ensucie la relectura.
            val tapar = juntos.filter { g -> grupos.none { it === g } }.map { it.caja }
            // Releer cada globo de a uno (el OCR ya usa varios núcleos por dentro).
            grupos = grupos.map { releer(captura, it, tapar) }
        }
        return coroutineScope {
            grupos.map { async { traducirGrupo(it) } }.awaitAll().filterNotNull()
        }
    }

    // ---------- Lectura de cómics ----------

    /** Tamaño de letra de un grupo: el "grosor" típico de sus renglones (alto, o ancho si es vertical). */
    private fun tamLetra(renglones: List<Renglon>): Int {
        val grosores = renglones.filter { it.texto.length >= 2 }.ifEmpty { renglones }
            .map { minOf(it.caja.width(), it.caja.height()) }.sorted()
        return if (grosores.isEmpty()) 0 else grosores[grosores.size / 2]
    }

    /**
     * Junta los pedazos de un mismo globo: el OCR suele cortar un globo en varios bloques (sobre
     * todo con texto vertical). Se unen los bloques muy cercanos con letra de tamaño parecido.
     */
    private fun agrupar(entrada: List<Grupo>): List<Grupo> {
        val grupos = entrada.toMutableList()
        var unio = true
        while (unio) {
            unio = false
            loop@ for (i in grupos.indices) for (j in i + 1 until grupos.size) {
                val a = grupos[i]
                val b = grupos[j]
                val ta = tamLetra(a.renglones)
                val tb = tamLetra(b.renglones)
                if (ta <= 0 || tb <= 0 || maxOf(ta, tb) > 1.7f * minOf(ta, tb)) continue
                val margen = (0.8f * minOf(ta, tb)).toInt()
                val ampliada = Rect(a.caja).apply { inset(-margen, -margen) }
                if (Rect.intersects(ampliada, b.caja)) {
                    grupos[i] = Grupo(a.renglones + b.renglones, Rect(a.caja).apply { union(b.caja) })
                    grupos.removeAt(j)
                    unio = true
                    break@loop
                }
            }
        }
        return grupos
    }

    /**
     * Furigana que el OCR leyó como bloque aparte (no se une al globo por ser de otro tamaño):
     * kana sueltos, mucho más chicos que el texto de la página y pegados a un bloque grande.
     */
    private fun sinGruposFurigana(grupos: List<Grupo>): List<Grupo> {
        if (modo != TranslateLanguage.JAPANESE) return grupos
        val tams = grupos.filter { g -> g.renglones.any { Idiomas.tieneCjk(it.texto) } }.map { tamLetra(it.renglones) }.sorted()
        if (tams.size < 2) return grupos
        val mediana = tams[tams.size / 2]
        return grupos.filterNot { g ->
            val letras = g.renglones.joinToString("") { it.texto }.filter { it.isLetter() }
            val t = tamLetra(g.renglones)
            letras.isNotEmpty() && letras.all { it in '\u3040'..'\u30FF' } && t < mediana * 0.65f &&
                grupos.any { o -> o !== g && tamLetra(o.renglones) >= mediana * 0.8f &&
                    Rect.intersects(Rect(o.caja).apply { inset(-2 * t, -2 * t) }, g.caja) }
        }
    }

    /**
     * Vuelve a leer un globo recortado y agrandado: con letra grande el OCR se equivoca mucho
     * menos (los kanji chicos de un manga en la pantalla del teléfono le cuestan).
     */
    private suspend fun releer(captura: Bitmap, g: Grupo, tapar: List<Rect> = emptyList()): Grupo {
        val tam = tamLetra(g.renglones)
        if (tam <= 0) return g
        val pad = (tam * 0.7f).toInt() + 6
        val r = Rect(g.caja).apply { inset(-pad, -pad) }
        if (!r.intersect(0, 0, captura.width, captura.height) || r.width() < 8 || r.height() < 8) return g
        val recorte = Bitmap.createBitmap(captura, r.left, r.top, r.width(), r.height())
            .copy(Bitmap.Config.ARGB_8888, true)
        val enRecorte = tapar.filter { Rect.intersects(it, r) }
        if (enRecorte.isNotEmpty()) {
            val lienzo = Canvas(recorte)
            val pintura = Paint()
            for (t in enRecorte) {
                val m = maxOf(3, minOf(t.width(), t.height()) / 4)
                val c = Rect(t.left - r.left - m, t.top - r.top - m, t.right - r.left + m, t.bottom - r.top + m)
                pintura.color = colorFondo(recorte, c)
                lienzo.drawRect(c, pintura)
            }
        }
        // Letras chicas se agrandan; letras enormes (globos con zoom) se achican: el OCR anda mejor
        // con letras medianas y, si son gigantes, ve cada trazo como una letra aparte.
        var escala = (96f / tam).coerceIn(0.4f, 3f)
        suspend fun leer(e: Float, grosor: Int = 0): Pair<Bitmap, List<Renglon>> {
            var img = if (kotlin.math.abs(e - 1f) > 0.05f)
                Bitmap.createScaledBitmap(recorte, maxOf(8, (r.width() * e).toInt()), maxOf(8, (r.height() * e).toInt()), true)
            else recorte
            if (grosor > 0) {
                val g2 = engrosar(img, grosor)
                if (img !== recorte) img.recycle()
                img = g2
            }
            val rs = reconocedor.process(InputImage.fromBitmap(img, 0)).await().textBlocks.flatMap { it.lines }
                .mapNotNull { renglonDe(it, r.left, r.top, e) }
                .filterNot { it.texto.trim().length <= 1 && it.confianza < 0.5f }
            return img to rs
        }
        var tapada: Bitmap? = null
        var grande: Bitmap = recorte
        return try {
            var (img, nuevos) = leer(escala)
            grande = img
            // Lectura dudosa (tipografías raras, letras gigantes o borrosas): probar otros tamaños
            // y trazos más gruesos, y quedarse con la lectura en la que el OCR confía más.
            if (confianzaMedia(nuevos) < 0.6f) {
                val chica = (48f / tam).coerceIn(0.2f, 3f)
                val variantes = listOf(chica to 0, chica to 1, chica to 2, (64f / tam).coerceIn(0.2f, 3f) to 2)
                for ((e, k) in variantes) {
                    val (img2, otros) = leer(e, k)
                    if (otros.isNotEmpty() && confianzaMedia(otros) > confianzaMedia(nuevos) + 0.03f) {
                        if (grande !== recorte) grande.recycle()
                        grande = img2; nuevos = otros; escala = e
                    } else if (img2 !== recorte) img2.recycle()
                    if (confianzaMedia(nuevos) >= 0.75f) break
                }
            }
            // Japonés con furigana: pintarlo del color del fondo y leer otra vez. Así el OCR ve
            // los kanji limpios (el furigana pegado le hace confundir un kanji con otro).
            val cjkLeidas = nuevos.sumOf { n -> n.letras.count { Idiomas.tieneCjk(it.texto) } }
            val furigana = if (modo == TranslateLanguage.JAPANESE && confianzaMedia(nuevos) >= 0.5f)
                letrasFurigana(nuevos, esVertical(nuevos)).takeIf { it.size * 2 <= cjkLeidas } ?: emptySet()
            else emptySet()
            if (furigana.isNotEmpty()) {
                val t = grande.copy(Bitmap.Config.ARGB_8888, true)
                tapada = t
                val lienzo = Canvas(t)
                val pintura = Paint()
                for (l in furigana) {
                    // Las cajas de cada letra son aproximadas: tapar con un margen para no dejar restos.
                    val m = (tamDe(l.caja) * 0.25f + 2) * escala
                    val c = Rect(
                        ((l.caja.left - r.left) * escala - m).toInt(), ((l.caja.top - r.top) * escala - m).toInt(),
                        ((l.caja.right - r.left) * escala + m).toInt(), ((l.caja.bottom - r.top) * escala + m).toInt()
                    )
                    pintura.color = colorFondo(t, c)
                    lienzo.drawRect(c, pintura)
                }
                val otra = reconocedor.process(InputImage.fromBitmap(t, 0)).await().textBlocks.flatMap { it.lines }
                    .mapNotNull { renglonDe(it, r.left, r.top, escala) }
                    .filterNot { it.texto.trim().length <= 1 && it.confianza < 0.5f }
                // Usar la lectura sin furigana solo si no perdió texto de verdad.
                val esperado = nuevos.flatMap { it.letras }.count { it !in furigana && Idiomas.tieneCjk(it.texto) }
                val obtenido = otra.flatMap { it.letras }.count { Idiomas.tieneCjk(it.texto) }
                if (otra.isNotEmpty() && obtenido * 10 >= esperado * 8) nuevos = otra
            }
            val antes = g.renglones.sumOf { it.texto.length }
            val ahora = nuevos.sumOf { it.texto.length }
            // Quedarse con la relectura salvo que haya perdido mucho texto o salga claramente más dudosa.
            val peor = confianzaMedia(nuevos) < confianzaMedia(g.renglones) - 0.1f
            if (nuevos.isEmpty() || ahora * 10 < antes * 6 || peor) g else Grupo(nuevos, g.caja)
        } catch (e: Exception) {
            g
        } finally {
            tapada?.recycle()
            if (grande !== recorte) grande.recycle()
            recorte.recycle()
            if (recorte !== captura) recorte.recycle()
        }
    }

    /** Engrosa los trazos oscuros (filtro de mínimo de radio k). */
    private fun engrosar(b: Bitmap, k: Int): Bitmap {
        val w = b.width; val h = b.height
        val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
        val lum = IntArray(w * h) { val c = px[it]; ((c shr 16 and 255) + (c shr 8 and 255) + (c and 255)) / 3 }
        val tmp = IntArray(w * h); val out = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) { var m = 255; for (d in -k..k) { val xx = x + d; if (xx in 0 until w) m = minOf(m, lum[y * w + xx]) }; tmp[y * w + x] = m }
        for (y in 0 until h) for (x in 0 until w) { var m = 255; for (d in -k..k) { val yy = y + d; if (yy in 0 until h) m = minOf(m, tmp[yy * w + x]) }; out[y * w + x] = (0xFF shl 24) or (m shl 16) or (m shl 8) or m }
        return Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
    }

    /** Color típico alrededor de una caja (el fondo del globo), para tapar algo sin que se note. */
    private fun colorFondo(b: Bitmap, c: Rect): Int {
        val puntos = listOf(
            c.left - 2 to c.top - 2, c.right + 2 to c.top - 2, c.left - 2 to c.bottom + 2,
            c.right + 2 to c.bottom + 2, c.centerX() to c.top - 3, c.centerX() to c.bottom + 3,
        ).filter { (x, y) -> x in 0 until b.width && y in 0 until b.height }.map { (x, y) -> b.getPixel(x, y) }
        if (puntos.isEmpty()) return android.graphics.Color.WHITE
        // El más claro: el fondo de los globos suele ser blanco y los bordes, trazos oscuros.
        return puntos.maxBy { android.graphics.Color.red(it) + android.graphics.Color.green(it) + android.graphics.Color.blue(it) }
    }

    /**
     * Arma la frase de un grupo: ordena los renglones (columnas verticales de derecha a izquierda,
     * como se lee un manga) y saca el furigana (las letritas de lectura al costado de los kanji).
     */
    private fun armarTexto(todos: List<Renglon>): String {
        // En un globo en japonés, chino o coreano, un pedacito suelto de letras latinas o números
        // (1 o 2 caracteres, sin signos) suele ser un trazo del dibujo leído como "1" o "l".
        val cjk = todos.sumOf { r -> r.texto.count { Idiomas.tieneCjk(it.toString()) } }
        val renglones = if (comic && cjk >= 4) todos.filterNot { r ->
            val t = r.texto.trim()
            t.length <= 2 && t.any { it.isLetterOrDigit() } && t.none { Idiomas.tieneCjk(it.toString()) }
        }.ifEmpty { todos }.map { r ->
            // Un trazo vertical del dibujo pegado al principio o al final de una columna ("1ござ…").
            val t = r.texto.replace(Regex("^[1lI|](?=[\\u3041-\\u3062\\u3064-\\u3096])"), "")
                .replace(Regex("(?<=[\\u3041-\\u3096])[1lI|]$"), "")
            if (t == r.texto) r else Renglon(t, r.caja, r.confianza, r.letras.filter { l -> l.texto !in setOf("1", "l", "I", "|") })
        } else todos
        val vertical = esVertical(renglones)
        var usar = renglones
        if (modo == TranslateLanguage.JAPANESE || Idiomas.tieneKana(renglones.joinToString("") { it.texto })) {
            usar = sinFurigana(renglones, vertical)
        }
        val ordenados = ordenar(usar, vertical)
        return unirRenglones(ordenados.map { it.texto })
    }

    /**
     * Orden de lectura. Vertical: columnas de derecha a izquierda y, dentro de cada columna
     * (pedazos que se superponen en horizontal, como un "!?" leído aparte), de arriba abajo.
     * Horizontal: renglones de arriba abajo y, dentro de cada renglón, de izquierda a derecha.
     */
    private fun ordenar(rs: List<Renglon>, vertical: Boolean): List<Renglon> {
        fun ini(c: Rect) = if (vertical) c.left else c.top
        fun fin(c: Rect) = if (vertical) c.right else c.bottom
        val grupos = mutableListOf<MutableList<Renglon>>()
        val base = if (vertical) rs.sortedByDescending { it.caja.centerX() } else rs.sortedBy { it.caja.centerY() }
        for (r in base) {
            val g = grupos.firstOrNull { g ->
                g.any { o ->
                    val sol = minOf(fin(o.caja), fin(r.caja)) - maxOf(ini(o.caja), ini(r.caja))
                    sol * 2 > minOf(fin(o.caja) - ini(o.caja), fin(r.caja) - ini(r.caja))
                }
            }
            if (g != null) g += r else grupos += mutableListOf(r)
        }
        return grupos.flatMap { g -> if (vertical) g.sortedBy { it.caja.top } else g.sortedBy { it.caja.left } }
    }

    private fun esVertical(renglones: List<Renglon>): Boolean {
        val largos = renglones.filter { it.texto.trim().length >= 2 }
        val verticales = largos.count { it.caja.height() > it.caja.width() * 1.3f }
        return largos.isNotEmpty() && verticales * 2 >= largos.size
    }

    private fun tamDe(r: Rect) = maxOf(r.width(), r.height())

    /**
     * Furigana: kana chiquitos al lado de los kanji que indican cómo se leen. Se reconocen letra por
     * letra: kana bastante más chicos que el resto del globo, o corridos al costado de la columna.
     */
    private fun letrasFurigana(renglones: List<Renglon>, vertical: Boolean): Set<Letra> {
        val esKana = { s: String -> s.isNotEmpty() && s.all { it in '\u3040'..'\u30FF' } }
        val cjk = renglones.flatMap { it.letras }.filter { Idiomas.tieneCjk(it.texto) }
        if (cjk.size < 3) return emptySet()
        // Tamaño de referencia: el de las letras grandes (percentil 75), así los furigana mismos
        // no arrastran la referencia hacia abajo.
        val tamanos = cjk.map { tamDe(it.caja) }.sorted()
        val mediana = tamanos[(tamanos.size * 3) / 4].toFloat()
        val eje = { l: Letra -> if (vertical) l.caja.centerX() else l.caja.centerY() }
        // Ejes de las columnas (o renglones) de texto principal: donde caen sus letras grandes.
        val ejes = renglones.mapNotNull { r ->
            val grandes = r.letras.filter { tamDe(it.caja) >= mediana * 0.66f }.map(eje).sorted()
            if (grandes.size >= 2) grandes[grandes.size / 2] else null
        }
        val res = HashSet<Letra>()
        for (r in renglones) for (l in r.letras) {
            if (!esKana(l.texto) || tamDe(l.caja) >= mediana * 0.8f) continue
            // Un kana chico DENTRO de la columna es normal (っ, ゃ, く); el furigana va al costado.
            val corrida = if (ejes.isEmpty()) tamDe(l.caja) < mediana * 0.6f
            else ejes.minOf { kotlin.math.abs(eje(l) - it) } > mediana * 0.4f
            if (corrida) res += l
        }
        return res
    }

    private fun sinFurigana(renglones: List<Renglon>, vertical: Boolean): List<Renglon> {
        val quitar = letrasFurigana(renglones, vertical)
        if (quitar.isEmpty()) return renglones
        // Si la lectura es dudosa las cajas de las letras no son confiables; y el furigana nunca
        // es más que el texto principal: en esos casos no tocar nada.
        val cjk = renglones.sumOf { r -> r.letras.count { Idiomas.tieneCjk(it.texto) } }
        if (confianzaMedia(renglones) < 0.5f || quitar.size * 2 > cjk) return renglones
        return renglones.mapNotNull { r ->
            if (r.letras.none { it in quitar }) return@mapNotNull r
            val quedan = r.letras.filterNot { it in quitar }
            if (quedan.isEmpty()) null else Renglon(quedan.joinToString("") { it.texto }, r.caja, r.confianza, quedan)
        }.ifEmpty { renglones }
    }

    // ---------- Traducción ----------

    private suspend fun traducirGrupo(grupo: Grupo): ItemTraducido? {
        val caja = grupo.caja
        val original = armarTexto(grupo.renglones)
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
                // Japonés y chino no usan espacios; el coreano sí.
                Idiomas.tieneKana(r) || Idiomas.tieneHan(r) -> sb.append(r)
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
        // Con traducción por internet la descarga es silenciosa (solo un respaldo para cuando no
        // haya conexión); sin internet se avisa, porque hasta que termine ese idioma no se traduce.
        val avisar = online == null
        if (avisar) alDescargar(idioma, null)
        scope.launch {
            val ok = preparar(idioma)
            if (!ok) descargando.remove(idioma)   // se reintenta la próxima vez que aparezca
            if (avisar || ok) alDescargar(idioma, ok)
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
