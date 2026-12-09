package com.matias.traductorpantalla

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.graphics.Rect
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.abs

/**
 * Servicio en primer plano: captura la pantalla con MediaProjection, cada INTERVALO_MS
 * le pasa el cuadro a OcrTranslator y dibuja las traducciones con OverlayView.
 * Todo corre en el hilo principal salvo el OCR y la traducción (hilos de ML Kit).
 */
class ScreenTranslateService : Service() {

    companion object {
        /** Cada cuánto se analiza la pantalla. */
        const val INTERVALO_MS = 800L
        /** 1.0 = mejor OCR; 0.5 = más rápido y menos batería. */
        const val ESCALA = 1.0f
        /** Cuánto se espera a que la pantalla se redibuje sin el overlay. */
        private const val ESPERA_REDIBUJO_MS = 100L
        private const val MARGEN_OCULTO_NS = 8_000_000L

        const val EXTRA_CODIGO = "codigo"
        const val EXTRA_DATOS = "datos"
        const val EXTRA_ORIGEN = "origen"
        const val EXTRA_DESTINO = "destino"
        const val EXTRA_PANTALLA_COMPLETA = "pantalla_completa"
        const val EXTRA_VOZ = "voz"
        const val EXTRA_INTERNET = "internet"
        const val EXTRA_COMIC = "comic"
        const val ACCION_DETENER = "com.matias.traductorpantalla.DETENER"

        private const val CANAL = "traduccion"
        private const val ID_NOTIF = 1

        /** Para que MainActivity sepa si mostrar "Iniciar" o "Detener". */
        @Volatile var activo = false
            private set
    }

    private val scope = MainScope()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager

    private var proyeccion: MediaProjection? = null
    private var pantallaVirtual: VirtualDisplay? = null
    private var lector: ImageReader? = null
    private var overlay: OverlayView? = null
    private var ocr: OcrTranslator? = null
    private var bucle: Job? = null

    private var destino = "es"
    private var pantallaCompleta = true
    private var anchoCaptura = 0
    private var altoCaptura = 0

    private var tts: TextToSpeech? = null
    private var ttsListo = false
    private var leidos: Set<String> = emptySet()
    private var actuales: List<ItemTraducido> = emptyList()
    private var firmaRef: ByteArray? = null
    private var ultimaCaptura: Bitmap? = null
    private var visibleCompartida = true
    private var reintentos = 0
    private val limpiarSiOculta = Runnable {
        if (!visibleCompartida) {
            actuales = emptyList()
            leidos = emptySet()
            firmaRef = null
            overlay?.mostrar(emptyList(), 1f / ESCALA)
        }
    }
    private var revisar = false

    private val callbackProyeccion = object : MediaProjection.Callback() {
        // Android 14+, modo "una sola app": la app compartida se fue a segundo plano o volvió.
        override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
            visibleCompartida = isVisible
            handler.removeCallbacks(limpiarSiOculta)
            // Se espera un poco: avisos sueltos de un instante no deben borrar las traducciones.
            if (!isVisible) handler.postDelayed(limpiarSiOculta, 500)
        }

        override fun onStop() {
            stopSelf()
        }

        // Android 14+: en modo "una sola app" la ventana compartida puede cambiar de tamaño.
        override fun onCapturedContentResize(width: Int, height: Int) {
            ajustarTamano(width, height)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACCION_DETENER) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (proyeccion != null || intent == null) return START_NOT_STICKY

        wm = getSystemService(WindowManager::class.java)
        crearCanal()
        // Android 14 exige estar en primer plano ANTES de pedir la proyección.
        startForeground(
            ID_NOTIF, notificacion("Preparando…"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        val codigo = intent.getIntExtra(EXTRA_CODIGO, 0)
        val datos = IntentCompat.getParcelableExtra(intent, EXTRA_DATOS, Intent::class.java)
        val origen = intent.getStringExtra(EXTRA_ORIGEN) ?: Idiomas.LATINO
        destino = intent.getStringExtra(EXTRA_DESTINO) ?: "es"
        pantallaCompleta = intent.getBooleanExtra(EXTRA_PANTALLA_COMPLETA, true)

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = datos?.let {
            try { mpm.getMediaProjection(codigo, it) } catch (e: Exception) { null }
        }
        if (p == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        proyeccion = p
        p.registerCallback(callbackProyeccion, handler)   // obligatorio antes de crear la pantalla virtual

        crearOverlay()
        iniciarCaptura()
        if (intent.getBooleanExtra(EXTRA_VOZ, false)) iniciarVoz()

        val porInternet = intent.getBooleanExtra(EXTRA_INTERNET, true)
        val comic = intent.getBooleanExtra(EXTRA_COMIC, false)
        val motor = OcrTranslator(origen, destino, scope, porInternet, comic) { idioma, ok ->
            val nombre = Idiomas.nombre(idioma)
            when (ok) {
                null -> actualizarNotificacion("Bajando el idioma $nombre… (solo la primera vez)")
                true -> {
                    actualizarNotificacion("Traduciendo")
                    revisar = true   // volver a mirar la pantalla con el idioma nuevo
                }
                false -> actualizarNotificacion("No se pudo bajar el idioma $nombre. Revisá la conexión.")
            }
        }
        ocr = motor
        activo = true

        bucle = scope.launch {
            motor.cargarDescargados()
            actualizarNotificacion("Traduciendo")
            while (isActive) {
                val inicio = System.currentTimeMillis()
                try {
                    ciclo(motor)
                } catch (e: Exception) {
                    if (!isActive) break
                }
                val transcurrido = System.currentTimeMillis() - inicio
                delay((INTERVALO_MS - transcurrido).coerceAtLeast(100))
            }
        }
        return START_NOT_STICKY
    }

    /** Un análisis de pantalla. */
    private suspend fun ciclo(motor: OcrTranslator) {
        val ov = overlay ?: return
        val reader = lector ?: return
        val barra = alturaBarra()

        // ¿Cambió algo de verdad? Llegan cuadros nuevos por cualquier redibujo (un cursor,
        // una animación mínima, nuestro propio overlay), así que se compara con el anterior.
        val cuadro = reader.acquireLatestImage()
        // Si en la app se eligió "una sola app" pero en el aviso del sistema se compartió toda la
        // pantalla, la captura incluye nuestros recuadros: pasar solos al modo pantalla completa.
        if (!pantallaCompleta && cuadro != null && actuales.isNotEmpty() && seVeOverlay(cuadro)) {
            cuadro.close()
            pantallaCompleta = true
            revisar = true
            return
        }
        var hayCambio = revisar
        if (cuadro != null) {
            val f = firma(cuadro, barra)
            if (!parecidas(firmaRef, f)) hayCambio = true
            firmaRef = f
        }
        if (!hayCambio) {
            cuadro?.close()
            return
        }
        revisar = false

        val conOverlay = pantallaCompleta && ov.tieneItems()
        val captura: Bitmap? = if (conOverlay) {
            cuadro?.close()
            capturaLimpia(ov, reader)
        } else {
            // Sin cuadro nuevo (revisión pedida con la pantalla quieta): se reusa la última captura.
            cuadro?.use { aBitmap(it) } ?: ultimaCaptura
        }
        if (captura == null) return
        val anterior = ultimaCaptura

        val leidosOcr = motor.procesar(captura)
        // Lo que cae en la barra de estado (hora, íconos) no se traduce.
        val visibles = leidosOcr.filter { it.caja.centerY() > barra }
        if (conOverlay && contaminado(visibles)) {
            // La captura salió con nuestras traducciones: descartarla y volver a mirar.
            if (captura !== anterior) captura.recycle()
            revisar = reintentos++ < 2
            return
        }
        reintentos = 0
        val items = combinar(estabilizar(visibles), anterior, captura)

        if (captura !== anterior) {
            anterior?.recycle()
            ultimaCaptura = captura
        }

        if (conOverlay) {
            // ¿Cambió la pantalla mientras se procesaba? (el overlay ya estaba repuesto, así que
            // la pantalla tiene que verse igual que antes de esconderlo)
            reader.acquireLatestImage()?.use {
                if (!parecidas(firmaRef, firma(it, barra))) revisar = true
            }
        }

        if (items != actuales) {
            actuales = items
            ov.mostrar(items, 1f / ESCALA)
            leerEnVoz(items)
            if (pantallaCompleta) {
                // El cuadro que generamos al redibujar el overlay pasa a ser la referencia;
                // si no, el próximo ciclo creería que la pantalla cambió.
                esperarCuadro(reader, ESPERA_REDIBUJO_MS)?.use { firmaRef = firma(it, barra) }
            }
        }
    }

    /**
     * Esconde el overlay lo mínimo posible: hasta que llega el primer cuadro armado DESPUÉS de
     * que Android confirmó que el overlay vacío ya se entregó a la pantalla. Se decide por la hora
     * de cada cuadro (no por cómo se ve: si la pantalla cambia sola, un cuadro viejo con el overlay
     * también "se ve distinto").
     */
    private suspend fun capturaLimpia(ov: OverlayView, reader: ImageReader): Bitmap? {
        reader.acquireLatestImage()?.close()
        val entregado = CompletableDeferred<Long>()
        ov.viewTreeObserver.registerFrameCommitCallback { entregado.complete(System.nanoTime()) }
        ov.oculto = true
        val desde = (withTimeoutOrNull(250) { entregado.await() } ?: System.nanoTime()) + MARGEN_OCULTO_NS
        var elegido: Image? = null
        val limite = System.currentTimeMillis() + 300
        while (elegido == null && System.currentTimeMillis() < limite) {
            delay(8)
            val c = reader.acquireLatestImage() ?: continue
            if (c.timestamp >= desde && !seVeOverlay(c)) elegido = c else c.close()
        }
        val bmp = elegido?.use { aBitmap(it) }
        ov.oculto = false
        return bmp
    }

    /**
     * ¿El cuadro todavía muestra nuestros recuadros? Se miran puntos dentro de cada recuadro: con el
     * overlay son casi negros (fondo del recuadro). Si en la última captura limpia esos mismos puntos
     * NO eran oscuros, el cuadro es viejo. (Si el fondo real es oscuro, no se puede saber: se acepta.)
     */
    private fun seVeOverlay(img: Image): Boolean {
        val limpia = ultimaCaptura?.takeIf { !it.isRecycled && it.width == img.width && it.height == img.height }
            ?: return false
        val plano = img.planes[0]
        val buf = plano.buffer
        var oscurosAhora = 0
        var oscurosAntes = 0
        var total = 0
        for (item in actuales) {
            val c = item.caja
            // Una grilla de puntos en el borde interno del recuadro (donde no hay letras).
            val puntos = listOf(
                c.left + 2 to c.top + 2, c.right - 3 to c.top + 2, c.left + 2 to c.bottom - 3,
                c.right - 3 to c.bottom - 3, c.centerX() to c.top + 1, c.centerX() to c.bottom - 2,
            )
            for ((x, y) in puntos) {
                if (x !in 0 until img.width || y !in 0 until img.height) continue
                val o = y * plano.rowStride + x * plano.pixelStride
                val r = buf.get(o).toInt() and 255
                val g = buf.get(o + 1).toInt() and 255
                val b = buf.get(o + 2).toInt() and 255
                val antes = limpia.getPixel(x, y)
                total++
                if (r < 75 && g < 75 && b < 80) oscurosAhora++
                if (android.graphics.Color.red(antes) < 75 && android.graphics.Color.green(antes) < 75 &&
                    android.graphics.Color.blue(antes) < 80) oscurosAntes++
            }
        }
        if (total < 4) return false
        return oscurosAhora * 10 >= total * 8 && oscurosAntes * 2 < total
    }

    /**
     * Última defensa contra leernos a nosotros mismos: si lo "leído" está hecho de las mismas
     * palabras que nuestras traducciones en pantalla, esa captura tenía el overlay.
     */
    private fun contaminado(items: List<ItemTraducido>): Boolean {
        val propias = actuales.flatMap { palabras(it.texto) }.toSet()
        if (propias.isEmpty()) return false
        return items.any { item ->
            val p = palabras(item.original)
            p.size >= 2 && p.count { it in propias } * 10 >= p.size * 6
        }
    }

    private fun palabras(s: String) =
        s.lowercase().split(Regex("[^\\p{L}]+")).filter { it.length >= 3 && it.none { c -> Idiomas.tieneCjk(c.toString()) } }

    private suspend fun esperarCuadro(reader: ImageReader, maxMs: Long): Image? {
        val limite = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < limite) {
            delay(10)
            reader.acquireLatestImage()?.let { primero ->
                // Dejar que termine de asentarse y quedarse con el último.
                delay(30)
                val ultimo = reader.acquireLatestImage()
                return if (ultimo != null) { primero.close(); ultimo } else primero
            }
        }
        return null
    }

    /**
     * La regla para que nada "parpadee": una traducción que ya está en pantalla solo se cambia si
     * la imagen debajo de ella cambió. El OCR a veces se saltea un texto, o junta dos renglones
     * que en la lectura anterior separó: si los píxeles son los mismos, se deja lo que había.
     */
    private fun combinar(nuevos: List<ItemTraducido>, antes: Bitmap?, ahora: Bitmap): List<ItemTraducido> {
        if (antes == null || antes.isRecycled || antes.width != ahora.width || antes.height != ahora.height) return nuevos
        val quietos = actuales.filter { regionIgual(antes, ahora, it.caja) }
        if (quietos.isEmpty()) return nuevos
        // De lo leído ahora, solo entra lo que cae mayormente fuera de las zonas quietas.
        val agregados = nuevos.filter { n ->
            if (quietos.any { it == n }) return@filter false
            val area = n.caja.width().toLong() * n.caja.height()
            val tapado = quietos.sumOf { q ->
                val r = Rect()
                if (r.setIntersect(q.caja, n.caja)) r.width().toLong() * r.height() else 0L
            }
            area > 0 && tapado * 2 < area
        }
        return quietos + agregados
    }

    private fun regionIgual(a: Bitmap, b: Bitmap, caja: Rect): Boolean {
        val r = Rect(caja)
        if (!r.intersect(0, 0, a.width, a.height)) return false
        var total = 0
        var distintos = 0
        var y = r.top
        while (y < r.bottom) {
            var x = r.left
            while (x < r.right) {
                val p = a.getPixel(x, y)
                val q = b.getPixel(x, y)
                val d = abs(((p shr 16) and 255) - ((q shr 16) and 255)) +
                    abs(((p shr 8) and 255) - ((q shr 8) and 255)) + abs((p and 255) - (q and 255))
                if (d > 90) distintos++
                total++
                x += 4
            }
            y += 4
        }
        return total > 0 && distintos * 50 <= total   // hasta 2 % de puntos distintos
    }

    private fun alturaBarra() = (wm.currentWindowMetrics.windowInsets
        .getInsets(WindowInsets.Type.statusBars()).top * ESCALA).toInt()

    /**
     * Si el OCR leyó casi lo mismo en el mismo lugar (le cambió una letra, la caja se movió un
     * píxel), se deja la traducción anterior para que no "baile".
     */
    private fun estabilizar(nuevos: List<ItemTraducido>): List<ItemTraducido> = nuevos.map { n ->
        actuales.firstOrNull { it.original == n.original && solapan(it.caja, n.caja) }
            ?: actuales.firstOrNull { solapan(it.caja, n.caja) && similares(it.original, n.original) }
            ?: n
    }

    private fun solapan(a: Rect, b: Rect): Boolean {
        val r = Rect()
        if (!r.setIntersect(a, b)) return false
        val inter = r.width().toLong() * r.height()
        val menor = minOf(a.width().toLong() * a.height(), b.width().toLong() * b.height())
        return menor > 0 && inter * 10 >= menor * 6
    }

    private fun similares(a: String, b: String): Boolean {
        val largo = maxOf(a.length, b.length)
        if (largo == 0) return true
        return distancia(a, b) * 5 <= largo   // hasta 20 % de letras distintas
    }

    private fun distancia(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val c = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + c)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }

    /** Huella liviana del cuadro: un punto gris cada PASO píxeles, sin la barra de estado. */
    private fun firma(img: Image, desdeY: Int): ByteArray {
        val plano = img.planes[0]
        val buf = plano.buffer
        val rs = plano.rowStride
        val ps = plano.pixelStride
        val paso = maxOf(2, (6 * ESCALA).toInt())
        val cols = img.width / paso
        val filas = maxOf(0, (img.height - desdeY) / paso)
        val f = ByteArray(cols * filas)
        var i = 0
        for (fy in 0 until filas) {
            val base = (desdeY + fy * paso) * rs
            for (fx in 0 until cols) {
                val o = base + fx * paso * ps
                val g = ((buf.get(o).toInt() and 255) + 2 * (buf.get(o + 1).toInt() and 255) +
                    (buf.get(o + 2).toInt() and 255)) shr 2
                f[i++] = g.toByte()
            }
        }
        return f
    }

    /** Parecidas = como mucho unos pocos puntos cambiaron (un cursor que titila, por ejemplo). */
    private fun parecidas(a: ByteArray?, b: ByteArray): Boolean {
        if (a == null || a.size != b.size) return false
        var distintos = 0
        for (i in a.indices) {
            if (abs((a[i].toInt() and 255) - (b[i].toInt() and 255)) > 40 && ++distintos > 10) return false
        }
        return true
    }

    private fun aBitmap(img: Image): Bitmap {
        val plano = img.planes[0]
        val anchoConRelleno = plano.rowStride / plano.pixelStride
        val bmp = Bitmap.createBitmap(anchoConRelleno, img.height, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(plano.buffer)
        if (anchoConRelleno == img.width) return bmp
        val recortado = Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
        bmp.recycle()
        return recortado
    }

    // ---------- Captura ----------

    private fun iniciarCaptura() {
        val b = wm.currentWindowMetrics.bounds
        anchoCaptura = (b.width() * ESCALA).toInt()
        altoCaptura = (b.height() * ESCALA).toInt()
        val reader = ImageReader.newInstance(anchoCaptura, altoCaptura, PixelFormat.RGBA_8888, 2)
        lector = reader
        pantallaVirtual = proyeccion?.createVirtualDisplay(
            "TraductorPantalla", anchoCaptura, altoCaptura, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, handler
        )
    }

    /** Ancho y alto en píxeles reales de pantalla. Se llama al rotar o al cambiar la app compartida. */
    private fun ajustarTamano(ancho: Int, alto: Int) {
        val vd = pantallaVirtual ?: return
        val w = (ancho * ESCALA).toInt()
        val h = (alto * ESCALA).toInt()
        if (w <= 0 || h <= 0 || (w == anchoCaptura && h == altoCaptura)) return
        anchoCaptura = w
        altoCaptura = h
        val viejo = lector
        val nuevo = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        lector = nuevo
        vd.resize(w, h, resources.displayMetrics.densityDpi)
        vd.surface = nuevo.surface
        viejo?.close()
        firmaRef = null
        actuales = emptyList()
        ultimaCaptura = null   // puede estar en uso por el OCR: la libera el recolector
        overlay?.mostrar(emptyList(), 1f / ESCALA)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (pantallaVirtual != null) {
            val b = wm.currentWindowMetrics.bounds
            ajustarTamano(b.width(), b.height())
        }
    }

    // ---------- Overlay ----------

    private fun crearOverlay() {
        val ov = OverlayView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setFitInsetsTypes(0)
            // Android 12+: si el overlay es más opaco que este límite, el sistema bloquea los
            // toques a la app de abajo aunque el overlay no sea tocable.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                alpha = getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch
            }
        }
        wm.addView(ov, params)
        overlay = ov
    }

    // ---------- Voz ----------

    private fun iniciarVoz() {
        tts = TextToSpeech(this) { estado ->
            if (estado == TextToSpeech.SUCCESS) {
                tts?.language = Locale.forLanguageTag(destino)
                ttsListo = true
            }
        }
    }

    /** Lee solo las traducciones que aparecieron desde el último análisis, de arriba hacia abajo. */
    private fun leerEnVoz(items: List<ItemTraducido>) {
        val t = tts ?: return
        if (!ttsListo) return
        val ordenados = items.sortedWith(compareBy({ it.caja.top }, { it.caja.left })).map { it.texto }
        val actuales = ordenados.toSet()
        for (texto in ordenados) {
            if (texto !in leidos) t.speak(texto, TextToSpeech.QUEUE_ADD, null, texto.hashCode().toString())
        }
        leidos = actuales
    }

    // ---------- Notificación ----------

    private fun crearCanal() {
        val canal = NotificationChannel(CANAL, "Traducción en curso", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(canal)
    }

    private fun notificacion(texto: String): Notification {
        val detener = PendingIntent.getService(
            this, 1, Intent(this, ScreenTranslateService::class.java).setAction(ACCION_DETENER),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val abrir = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_traductor)
            .setContentTitle("Traductor de pantalla")
            .setContentText(texto)
            .setOngoing(true)
            .setContentIntent(abrir)
            .addAction(Notification.Action.Builder(null, "Detener", detener).build())
            .build()
    }

    private fun actualizarNotificacion(texto: String) {
        getSystemService(NotificationManager::class.java).notify(ID_NOTIF, notificacion(texto))
    }

    override fun onDestroy() {
        activo = false
        handler.removeCallbacks(limpiarSiOculta)
        bucle?.cancel()
        scope.cancel()
        pantallaVirtual?.release()
        pantallaVirtual = null
        lector?.close()
        lector = null
        proyeccion?.let {
            it.unregisterCallback(callbackProyeccion)
            it.stop()
        }
        proyeccion = null
        overlay?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        overlay = null
        ocr?.close()
        tts?.shutdown()
        ultimaCaptura = null   // puede estar en uso por el OCR: la libera el recolector
        super.onDestroy()
    }
}
