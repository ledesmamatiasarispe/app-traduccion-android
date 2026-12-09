package com.matias.traductorpantalla

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View

/**
 * Vista transparente a pantalla completa. Solo pinta un recuadro oscuro con la
 * traducción encima de cada bloque de texto; el resto queda 100 % transparente.
 */
class OverlayView(context: Context) : View(context) {

    private var items: List<ItemTraducido> = emptyList()
    private var escala = 1f
    private val pos = IntArray(2)
    private val densidad = resources.displayMetrics.density

    // Opaco: la ventana entera ya lleva la transparencia máxima que permite Android
    // para no bloquear los toques (ver ScreenTranslateService.crearOverlay).
    private val fondo = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(15, 15, 20) }

    init {
        // Es solo visual; la lectura en voz alta la hace el servicio con TextToSpeech.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    fun tieneItems() = items.isNotEmpty()

    /** Para capturar la pantalla sin las traducciones: la ventana queda, pero no dibuja nada. */
    var oculto = false
        set(v) {
            field = v
            invalidate()
        }
    private val texto = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    fun mostrar(nuevos: List<ItemTraducido>, escala: Float) {
        items = nuevos
        this.escala = escala
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (oculto) return
        // Por si la ventana del overlay no arranca exactamente en (0,0) de la pantalla.
        getLocationOnScreen(pos)
        val margen = 4 * densidad

        for (item in items) {
            val r = RectF(
                item.caja.left * escala - pos[0] - margen,
                item.caja.top * escala - pos[1] - margen,
                item.caja.right * escala - pos[0] + margen,
                item.caja.bottom * escala - pos[1] + margen
            )
            canvas.drawRoundRect(r, 6 * densidad, 6 * densidad, fondo)

            val ancho = (r.width() - 2 * margen).toInt().coerceAtLeast(1)
            val altoMax = r.height() - 2 * margen
            val layout = ajustarTexto(item.texto, ancho, altoMax)
            canvas.save()
            canvas.translate(r.left + margen, r.top + margen)
            layout.draw(canvas)
            canvas.restore()
        }
    }

    /** Achica la letra hasta que la traducción entre en el recuadro original. */
    private fun ajustarTexto(s: String, ancho: Int, altoMax: Float): StaticLayout {
        var tam = 22 * densidad
        val minimo = 8 * densidad
        while (true) {
            texto.textSize = tam
            val l = StaticLayout.Builder.obtain(s, 0, s.length, texto, ancho)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1f)
                .setIncludePad(false)
                .build()
            if (l.height <= altoMax || tam <= minimo) return l
            tam -= 1 * densidad
        }
    }
}
