package net.polis.app

import java.io.File

/** Reglas para abrir archivos recibidos de otras personas sin riesgo. */
object SafeFiles {
    private val dangerousExt = setOf(
        "apk", "apks", "xapk", "apkm", "aab", "dex", "jar", "so", "sh", "bat", "cmd", "exe", "msi", "dll",
        "js", "vbs", "ps1", "html", "htm", "svg", "xhtml",
    )
    private val dangerousMime = listOf("application/vnd.android", "application/java", "application/x-sh", "application/x-msdownload",
        "text/html", "application/xhtml", "image/svg", "application/javascript", "text/javascript")
    private val safeViewMime = mapOf(
        "pdf" to "application/pdf", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "webp" to "image/webp",
        "gif" to "image/gif", "mp4" to "video/mp4", "webm" to "video/webm", "3gp" to "video/3gpp", "txt" to "text/plain",
        "csv" to "text/csv", "doc" to "application/msword", "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel", "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "odt" to "application/vnd.oasis.opendocument.text", "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "ppt" to "application/vnd.ms-powerpoint", "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    )

    private fun ext(name: String) = name.substringAfterLast('.', "").lowercase()

    /** Instaladores, ejecutables y páginas web (que pueden ejecutar código) no se abren nunca. */
    fun isDangerous(name: String, mime: String): Boolean =
        ext(name) in dangerousExt || dangerousMime.any { mime.lowercase().startsWith(it) }

    /** El tipo para abrir se decide por la extensión conocida, no por lo que diga quien lo envió. */
    fun viewMime(name: String, mime: String): String = safeViewMime[ext(name)] ?: when {
        mime.startsWith("image/") -> "image/*"
        mime.startsWith("video/") -> "video/*"
        else -> "application/octet-stream"
    }

    fun safeName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]"), "_").trimStart('.').take(100).ifBlank { "archivo" }

    /** Los archivos abiertos se descifran temporalmente: se borran pasado un rato. */
    fun cleanShared(cacheDir: File, maxAgeMs: Long) {
        val now = System.currentTimeMillis()
        File(cacheDir, "shared").listFiles()?.forEach { if (now - it.lastModified() > maxAgeMs) it.delete() }
        cacheDir.listFiles { f -> f.name.startsWith("ocr") && f.name.endsWith(".pdf") }?.forEach { it.delete() }
    }
}
