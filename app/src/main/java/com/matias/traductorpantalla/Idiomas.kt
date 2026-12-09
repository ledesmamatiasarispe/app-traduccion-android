package com.matias.traductorpantalla

import com.google.mlkit.nl.translate.TranslateLanguage

data class Idioma(val codigo: String, val nombre: String) {
    override fun toString() = nombre
}

object Idiomas {
    /** Solo letras latinas. */
    const val LATINO = "latn"

    /**
     * Qué escrituras hay en pantalla. El idioma de cada bloque se detecta solo; esto decide
     * qué lector de texto (OCR) se usa: el japonés, chino y coreano también leen letras latinas.
     */
    val modos = listOf(
        Idioma(LATINO, "Inglés, francés, portugués… (letras latinas)"),
        Idioma(TranslateLanguage.JAPANESE, "Japonés + letras latinas"),
        Idioma(TranslateLanguage.CHINESE, "Chino + letras latinas"),
        Idioma(TranslateLanguage.KOREAN, "Coreano + letras latinas"),
    )

    val destino = listOf(
        Idioma(TranslateLanguage.SPANISH, "Español"),
        Idioma(TranslateLanguage.ENGLISH, "Inglés"),
        Idioma(TranslateLanguage.PORTUGUESE, "Portugués"),
        Idioma(TranslateLanguage.FRENCH, "Francés"),
        Idioma(TranslateLanguage.ITALIAN, "Italiano"),
        Idioma(TranslateLanguage.GERMAN, "Alemán"),
    )

    private val nombres = mapOf(
        TranslateLanguage.ENGLISH to "inglés", TranslateLanguage.JAPANESE to "japonés",
        TranslateLanguage.CHINESE to "chino", TranslateLanguage.KOREAN to "coreano",
        TranslateLanguage.FRENCH to "francés", TranslateLanguage.GERMAN to "alemán",
        TranslateLanguage.ITALIAN to "italiano", TranslateLanguage.PORTUGUESE to "portugués",
        TranslateLanguage.SPANISH to "español", TranslateLanguage.RUSSIAN to "ruso",
        TranslateLanguage.DUTCH to "neerlandés", TranslateLanguage.POLISH to "polaco",
        TranslateLanguage.TURKISH to "turco",
    )

    fun nombre(codigo: String) = nombres[codigo] ?: codigo

    // ---- Escritura de un texto ----
    fun tieneKana(s: String) = s.any { it in '぀'..'ヿ' }
    fun tieneHangul(s: String) = s.any { it in '가'..'힯' || it in 'ᄀ'..'ᇿ' || it in '㄰'..'㆏' }
    fun tieneHan(s: String) = s.any { it in '一'..'鿿' || it in '㐀'..'䶿' }
    fun tieneCjk(s: String) = tieneKana(s) || tieneHangul(s) || tieneHan(s)
}
