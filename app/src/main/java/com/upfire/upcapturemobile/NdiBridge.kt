package com.upfire.upcapturemobile

import java.nio.ByteBuffer

/**
 * Ponte pra libndi.so oficial (baixada pelo usuário em ndi.video).
 * O código nativo fica em app/src/main/cpp/ndi_jni.cpp.
 */
object NdiBridge {
    init {
        System.loadLibrary("upndijni")
    }

    private external fun nativeInicializar(): Boolean
    private external fun nativeCriarEnvio(nome: String): Long
    private external fun nativeMandarQuadro(
        alca: Long, bufferDireto: ByteBuffer, largura: Int, altura: Int, passoLinha: Int
    )
    private external fun nativeMandarAudio(
        alca: Long, amostras: FloatArray, taxaAmostragem: Int, numAmostras: Int
    )
    private external fun nativeDestruirEnvio(alca: Long)

    private var alca: Long = 0

    @Synchronized
    fun iniciar(nomeFonte: String): Boolean {
        if (!nativeInicializar()) return false
        alca = nativeCriarEnvio(nomeFonte)
        return alca != 0L
    }

    fun mandarQuadro(bufferDireto: ByteBuffer, largura: Int, altura: Int, passoLinha: Int) {
        if (alca != 0L) nativeMandarQuadro(alca, bufferDireto, largura, altura, passoLinha)
    }

    fun mandarAudio(amostras: FloatArray, taxaAmostragem: Int, numAmostras: Int) {
        if (alca != 0L) nativeMandarAudio(alca, amostras, taxaAmostragem, numAmostras)
    }

    @Synchronized
    fun parar() {
        if (alca != 0L) {
            nativeDestruirEnvio(alca)
            alca = 0
        }
    }
}
