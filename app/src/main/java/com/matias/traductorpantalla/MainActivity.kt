package com.matias.traductorpantalla

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.tasks.await

/** Pantalla de inicio: elegir idiomas, pedir permisos, bajar el modelo y arrancar el servicio. */
class MainActivity : ComponentActivity() {

    private val prefs by lazy { getSharedPreferences("ajustes", MODE_PRIVATE) }

    private lateinit var spOrigen: Spinner
    private lateinit var spDestino: Spinner
    private lateinit var rbUnaApp: RadioButton
    private lateinit var rbPantalla: RadioButton
    private lateinit var cbVoz: CheckBox
    private lateinit var cbInternet: CheckBox
    private lateinit var cbComic: CheckBox
    private lateinit var boton: Button
    private lateinit var estado: TextView
    private lateinit var btnPermiso: Button
    private lateinit var txtVersion: TextView

    private val pedirOverlay = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (Settings.canDrawOverlays(this)) iniciar()
        else mostrarEstado("Sin el permiso \"Mostrar sobre otras apps\" no se pueden dibujar las traducciones.")
    }

    private val pedirNotificaciones = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        iniciar(notificacionesPreguntadas = true)
    }

    private val pedirCaptura = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val datos = r.data
        if (r.resultCode != RESULT_OK || datos == null) {
            mostrarEstado("Cancelaste la captura de pantalla.")
            return@registerForActivityResult
        }
        val servicio = Intent(this, ScreenTranslateService::class.java)
            .putExtra(ScreenTranslateService.EXTRA_CODIGO, r.resultCode)
            .putExtra(ScreenTranslateService.EXTRA_DATOS, datos)
            .putExtra(ScreenTranslateService.EXTRA_ORIGEN, origen())
            .putExtra(ScreenTranslateService.EXTRA_DESTINO, destino())
            .putExtra(ScreenTranslateService.EXTRA_PANTALLA_COMPLETA, rbPantalla.isChecked)
            .putExtra(ScreenTranslateService.EXTRA_VOZ, cbVoz.isChecked)
            .putExtra(ScreenTranslateService.EXTRA_INTERNET, cbInternet.isChecked)
            .putExtra(ScreenTranslateService.EXTRA_COMIC, cbComic.isChecked)
        ContextCompat.startForegroundService(this, servicio)
        mostrarEstado("Traducción en marcha. Para frenarla usá \"Detener\" en la notificación o volvé acá.")
        boton.text = "Detener traducción"
        moveTaskToBack(true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(construirPantalla())
    }

    override fun onResume() {
        super.onResume()
        boton.text = if (ScreenTranslateService.activo) "Detener traducción" else "Iniciar traducción"
        btnPermiso.visibility = if (Updater.puedeInstalar(this)) View.GONE else View.VISIBLE
        // Revisión automática (como mucho una por hora); nunca en medio de una traducción.
        if (!ScreenTranslateService.activo) lifecycleScope.launch {
            val v = withContext(Dispatchers.IO) { Updater.revisionRapida(this@MainActivity) } ?: return@launch
            instalar(v, "Hay una versión nueva, la ${v.nombre}. Actualizando; la app se va a reiniciar.")
        }
    }

    private fun buscarActualizaciones() {
        mostrarEstado("Buscando actualizaciones…")
        lifecycleScope.launch {
            val (msg, v) = withContext(Dispatchers.IO) { Updater.revisarAhora(this@MainActivity) }
            if (v == null) mostrarEstado(msg) else instalar(v, msg)
        }
    }

    private suspend fun instalar(v: Updater.Version, msg: String) {
        if (ScreenTranslateService.activo) return
        mostrarEstado(msg)
        try {
            withContext(Dispatchers.IO) { Updater.instalar(this@MainActivity, v) }
        } catch (e: Exception) {
            mostrarEstado("No pude actualizar: ${e.message}")
        }
    }

    private fun construirPantalla(): View {
        val dp = resources.displayMetrics.density
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val m = (20 * dp).toInt()
            setPadding(m, m, m, m)
        }
        fun etiqueta(t: String, para: View? = null) = TextView(this).apply {
            text = t
            textSize = 17f
            setPadding(0, (18 * dp).toInt(), 0, (4 * dp).toInt())
            para?.let { labelFor = it.id }
        }

        col.addView(TextView(this).apply {
            text = "Traductor de pantalla"
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
            isFocusable = true
            isAccessibilityHeading = true
        })
        col.addView(TextView(this).apply {
            text = "Lee el texto de otra app y pone la traducción encima. Funciona sin internet " +
                "después de bajar cada idioma la primera vez."
            textSize = 15f
            setPadding(0, (8 * dp).toInt(), 0, 0)
        })

        spOrigen = Spinner(this).apply {
            id = View.generateViewId()
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, Idiomas.modos)
            contentDescription = "Qué letras hay en pantalla"
        }
        col.addView(etiqueta("¿Qué letras hay en pantalla? El idioma de cada texto se detecta solo.", spOrigen))
        col.addView(spOrigen)

        spDestino = Spinner(this).apply {
            id = View.generateViewId()
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, Idiomas.destino)
            contentDescription = "Traducir a"
        }
        col.addView(etiqueta("Traducir a", spDestino))
        col.addView(spDestino)

        val soportaUnaApp = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        rbUnaApp = RadioButton(this).apply {
            id = View.generateViewId()
            text = if (soportaUnaApp) "Una sola app (recomendado). En el aviso de captura elegí \"Una sola app\"."
            else "Una sola app (necesita Android 14 o más)"
            isEnabled = soportaUnaApp
        }
        rbPantalla = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Toda la pantalla. La traducción parpadea un instante cada vez que la pantalla cambia."
        }
        val grupo = RadioGroup(this).apply {
            addView(rbUnaApp)
            addView(rbPantalla)
            contentDescription = "Qué vas a compartir"
        }
        col.addView(etiqueta("¿Qué vas a compartir?"))
        col.addView(grupo)

        cbVoz = CheckBox(this).apply {
            text = "Leer las traducciones en voz alta"
            textSize = 16f
        }
        col.addView(cbVoz.also { it.setPadding(0, (12 * dp).toInt(), 0, 0) })
        cbInternet = CheckBox(this).apply {
            text = "Traducir por internet con Google Translate (mucho mejor). Sin conexión usa el traductor del teléfono."
            textSize = 16f
        }
        col.addView(cbInternet)
        cbComic = CheckBox(this).apply {
            text = "Modo cómic / manga: junta cada globo, lo lee agrandado, entiende texto vertical " +
                "y saca el furigana. Un poco más lento."
            textSize = 16f
        }
        col.addView(cbComic)

        boton = Button(this).apply {
            text = "Iniciar traducción"
            textSize = 18f
            setOnClickListener {
                if (ScreenTranslateService.activo) detener() else iniciar()
            }
        }
        col.addView(boton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = (24 * dp).toInt() })

        estado = TextView(this).apply {
            textSize = 16f
            setPadding(0, (16 * dp).toInt(), 0, 0)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        col.addView(estado)

        col.addView(etiqueta("Actualizaciones"))
        txtVersion = TextView(this).apply {
            text = "Versión instalada: ${Updater.nombreActual(context)}. La app se actualiza sola desde internet."
            textSize = 15f
        }
        col.addView(txtVersion)
        btnPermiso = Button(this).apply {
            text = "Permitir actualizaciones automáticas"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
        }
        col.addView(btnPermiso)
        col.addView(Button(this).apply {
            text = "Buscar actualizaciones"
            setOnClickListener { buscarActualizaciones() }
        })

        // Restaurar la última elección
        spOrigen.setSelection(Idiomas.modos.indexOfFirst { it.codigo == prefs.getString("modo", Idiomas.LATINO) }.coerceAtLeast(0))
        spDestino.setSelection(Idiomas.destino.indexOfFirst { it.codigo == prefs.getString("destino", "es") }.coerceAtLeast(0))
        val completa = !soportaUnaApp || prefs.getBoolean("pantalla_completa", false)
        (if (completa) rbPantalla else rbUnaApp).isChecked = true
        cbVoz.isChecked = prefs.getBoolean("voz", false)
        cbInternet.isChecked = prefs.getBoolean("internet", true)
        cbComic.isChecked = prefs.getBoolean("comic", true)

        return ScrollView(this).apply {
            fitsSystemWindows = true
            addView(col)
        }
    }

    private fun origen() = (spOrigen.selectedItem as Idioma).codigo
    private fun destino() = (spDestino.selectedItem as Idioma).codigo

    private fun iniciar(notificacionesPreguntadas: Boolean = false) {
        prefs.edit()
            .putString("modo", origen())
            .putString("destino", destino())
            .putBoolean("pantalla_completa", rbPantalla.isChecked)
            .putBoolean("voz", cbVoz.isChecked)
            .putBoolean("internet", cbInternet.isChecked)
            .putBoolean("comic", cbComic.isChecked)
            .apply()

        if (!Settings.canDrawOverlays(this)) {
            mostrarEstado("Activá \"Mostrar sobre otras apps\" para Traductor de pantalla y volvé con Atrás.")
            pedirOverlay.launch(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }
        if (!notificacionesPreguntadas && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            pedirNotificaciones.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }

        boton.isEnabled = false
        lifecycleScope.launch {
            // Traduciendo por internet no hace falta bajar nada para empezar (el traductor sin
            // conexión se baja después, solo con Wi-Fi). Sin internet, se bajan de entrada el inglés
            // y el idioma asiático elegido; cualquier otro se baja cuando aparece en pantalla.
            val idiomas = if (cbInternet.isChecked) emptyList() else listOfNotNull(
                com.google.mlkit.nl.translate.TranslateLanguage.ENGLISH,
                origen().takeIf { it != Idiomas.LATINO },
            ).filter { it != destino() }
            if (idiomas.isNotEmpty()) {
                mostrarEstado("Preparando los idiomas. La primera vez se bajan (unos 30 MB cada uno)…")
            }
            var listo = true
            for (idioma in idiomas) listo = listo && descargarModelo(idioma, destino())
            boton.isEnabled = true
            if (!listo) {
                mostrarEstado("No se pudo bajar el idioma. Revisá la conexión a internet y probá de nuevo.")
                return@launch
            }
            mostrarEstado("Ahora elegí qué compartir en el aviso del sistema.")
            val mpm = getSystemService(MediaProjectionManager::class.java)
            pedirCaptura.launch(mpm.createScreenCaptureIntent())
        }
    }

    private suspend fun descargarModelo(desde: String, hacia: String): Boolean {
        val t = Translation.getClient(
            TranslatorOptions.Builder().setSourceLanguage(desde).setTargetLanguage(hacia).build()
        )
        return try {
            t.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            true
        } catch (e: Exception) {
            false
        } finally {
            t.close()
        }
    }

    private fun detener() {
        startService(Intent(this, ScreenTranslateService::class.java).setAction(ScreenTranslateService.ACCION_DETENER))
        boton.text = "Iniciar traducción"
        mostrarEstado("Traducción detenida.")
    }

    private fun mostrarEstado(t: String) {
        estado.text = t
    }
}
