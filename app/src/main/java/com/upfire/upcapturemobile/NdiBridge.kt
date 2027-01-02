package com.upfire.upcapturemobile

import java.nio.ByteBuffer

/**
 * Ponte pra libndi.so oficial (baixada pelo usuário em ndi.video).
 * O código nativo fica em app/src/main/cpp/ndi_jni.cpp.
 *
 * Cobre 3 coisas:
 *  - ENVIO: este celular vira uma fonte NDI (tela ou câmera).
 *  - BUSCA: encontrar outras fontes NDI na rede (pro NDI Monitor).
 *  - RECEPÇÃO: ver uma dessas fontes em tela cheia, com áudio.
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
    private external fun nativeMandarQuadroNV12(
        alca: Long, bufferDireto: ByteBuffer, largura: Int, altura: Int, fps: Int
    )
    private external fun nativeMandarAudio(
        alca: Long, amostras: FloatArray, taxaAmostragem: Int, numAmostras: Int
    )
    private external fun nativeDestruirEnvio(alca: Long)

    private external fun nativeFindCriar(): Long
    private external fun nativeFindListar(alcaBusca: Long): Array<String>
    private external fun nativeFindDestruir(alcaBusca: Long)

    private external fun nativeRecvConectar(nomeFonte: String): Long
    private external fun nativeRecvCapturar(
        alcaRecv: Long,
        bufferVideo: ByteBuffer, infoVideo: IntArray,
        bufferAudio: FloatArray, infoAudio: IntArray,
        timeoutMs: Int
    ): Int
    private external fun nativeRecvDestruir(alcaRecv: Long)

    private var alca: Long = 0

    /** Garante que a lib NDI está pronta, sem precisar criar uma fonte de envio. */
    fun garantirInicializada(): Boolean = nativeInicializar()

    // ---------- ENVIO ----------

    @Synchronized
    fun iniciar(nomeFonte: String): Boolean {
        if (!nativeInicializar()) return false
        // se sobrou uma fonte de uma transmissão anterior que não foi
        // encerrada direito (ex: app derrubado pelo Android em segundo
        // plano sem chamar parar()), destrói ela antes de criar a nova -
        // senão a criação nova às vezes falha por causa da antiga presa.
        if (alca != 0L) {
            nativeDestruirEnvio(alca)
            alca = 0
        }
        alca = nativeCriarEnvio(nomeFonte)
        return alca != 0L
    }

    fun mandarQuadro(bufferDireto: ByteBuffer, largura: Int, altura: Int, passoLinha: Int) {
        if (alca != 0L) nativeMandarQuadro(alca, bufferDireto, largura, altura, passoLinha)
    }

    fun mandarQuadroNV12(bufferDireto: ByteBuffer, largura: Int, altura: Int, fps: Int) {
        if (alca != 0L) nativeMandarQuadroNV12(alca, bufferDireto, largura, altura, fps)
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

    // ---------- BUSCA (NDI Monitor) ----------

    fun findCriar(): Long = nativeFindCriar()
    fun findListar(alcaBusca: Long): Array<String> = nativeFindListar(alcaBusca)
    fun findDestruir(alcaBusca: Long) = nativeFindDestruir(alcaBusca)

    // ---------- RECEPÇÃO (NDI Monitor) ----------

    fun recvConectar(nomeFonte: String): Long = nativeRecvConectar(nomeFonte)

    /** 0 = nada chegou, 1 = veio vídeo (em bufferVideo/infoVideo), 2 = veio áudio (em bufferAudio/infoAudio). */
    fun recvCapturar(
        alcaRecv: Long,
        bufferVideo: ByteBuffer, infoVideo: IntArray,
        bufferAudio: FloatArray, infoAudio: IntArray,
        timeoutMs: Int
    ): Int = nativeRecvCapturar(alcaRecv, bufferVideo, infoVideo, bufferAudio, infoAudio, timeoutMs)

    fun recvDestruir(alcaRecv: Long) = nativeRecvDestruir(alcaRecv)
}
