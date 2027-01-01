package com.upfire.upcapturemobile

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log simples em arquivo, pra poder diagnosticar problemas de rede/NDI
 * sem precisar de cabo USB nem ADB - o usuário só aperta "Compartilhar log"
 * na tela principal e manda o arquivo (por WhatsApp, Telegram, etc).
 */
object Logger {
    private const val NOME_ARQUIVO = "up_capture_mobile_log.txt"
    private val formato = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())

    fun arquivo(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, NOME_ARQUIVO)

    @Synchronized
    fun log(context: Context, tag: String, mensagem: String) {
        Log.d(tag, mensagem)
        try {
            val linha = "${formato.format(Date())} [$tag] $mensagem\n"
            arquivo(context).appendText(linha)
        } catch (e: Exception) {
            // se nem o log conseguir gravar, não tem o que fazer
        }
    }

    fun logErro(context: Context, tag: String, mensagem: String, erro: Throwable) {
        log(context, tag, "$mensagem -> ${Log.getStackTraceString(erro)}")
    }

    @Synchronized
    fun limpar(context: Context) {
        try { arquivo(context).writeText("") } catch (e: Exception) {}
    }
}
