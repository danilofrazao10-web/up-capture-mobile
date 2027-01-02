package com.upfire.upcapturemobile

import android.hardware.camera2.CaptureRequest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Modo "Câmera" do UP Capture Mobile: usa a câmera (frontal ou traseira) do
 * celular como fonte NDI, com preview ao vivo e os mesmos controles do
 * NDI Toolkit (zoom, exposição, lanterna, grade, resolução, fps, mudo).
 *
 * Roda enquanto o app estiver aberto em primeiro plano (a câmera do Android
 * não continua capturando em segundo plano como a captura de tela faz).
 */
class CameraCaptureManager(
    private val dono: LifecycleOwner,
    private val contexto: android.content.Context,
    private val previewView: PreviewView
) {
    companion object {
        private const val TAG = "UPCaptureCamera"
        private const val AMOSTRAS_POR_PACOTE = 960 // 20ms a 48kHz mono
    }

    private var provedor: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var analiseImagem: ImageAnalysis? = null

    // o tamanho real que a câmera entrega às vezes é um pouco maior que a
    // resolução pedida (ex: pede 1920x1080 e vem 1920x1088, por alinhamento
    // interno) - por isso o buffer é (re)alocado do tamanho certo a cada vez
    // que muda, em vez de um tamanho fixo que podia estourar e derrubar TODO
    // quadro em silêncio (o app achava que tinha iniciado, mas nenhum quadro
    // de vídeo saía de verdade, então a fonte aparecia "offline" no receptor).
    private var bufferNV12: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())

    private fun bufferNV12Para(largura: Int, altura: Int): ByteBuffer {
        val necessario = largura * altura * 3 / 2
        if (bufferNV12.capacity() < necessario) {
            bufferNV12 = ByteBuffer.allocateDirect(necessario).order(ByteOrder.nativeOrder())
        }
        return bufferNV12
    }

    private var usandoTraseira = true
    private var fpsAtual = 30
    private var resolucaoAtual = Size(1920, 1080)

    private var mudo = false
    private var gravadorMic: AudioRecord? = null
    private val rodandoAudio = AtomicBoolean(false)

    private var travaMulticast: WifiManager.MulticastLock? = null
    private var callbackRede: ConnectivityManager.NetworkCallback? = null

    fun definirMudo(valor: Boolean) { mudo = valor }

    // mesma trava/travamento de rede que o modo "tela" já usa (CaptureService):
    // sem isso, o NDIlib_send_create às vezes falha ou a fonte fica "no ar" no
    // app mas invisível pra rede, se o Wi-Fi ainda não tiver terminado de
    // associar, ou se o celular tiver dados móveis ligados junto com o Wi-Fi.
    private fun travarNaRedeWifi() {
        try {
            val cm = contexto.getSystemService(ConnectivityManager::class.java) ?: return
            val pedido = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    cm.bindProcessToNetwork(network)
                }
            }
            callbackRede = callback
            cm.requestNetwork(pedido, callback)
        } catch (erro: Exception) {
            Log.w(TAG, "não deu pra travar na rede Wi-Fi, seguindo sem isso", erro)
        }
    }

    private fun soltarRedeWifi() {
        val cm = contexto.getSystemService(ConnectivityManager::class.java)
        callbackRede?.let { try { cm?.unregisterNetworkCallback(it) } catch (e: Exception) {} }
        callbackRede = null
        try { cm?.bindProcessToNetwork(null) } catch (e: Exception) {}
    }

    /** true = câmera traseira, false = frontal. */
    fun iniciar(
        traseira: Boolean,
        resolucao: Size,
        fps: Int,
        nomeFonte: String,
        comMicrofone: Boolean,
        aoStatus: (ok: Boolean, mensagem: String) -> Unit
    ) {
        usandoTraseira = traseira
        fpsAtual = fps
        resolucaoAtual = resolucao

        if (!NdiBridge.garantirInicializada()) {
            aoStatus(false, "A biblioteca NDI não conseguiu inicializar")
            return
        }

        travarNaRedeWifi()
        try {
            val wifi = contexto.applicationContext.getSystemService(android.content.Context.WIFI_SERVICE) as WifiManager
            val trava = wifi.createMulticastLock("up_capture_mobile_camera_mdns")
            trava.setReferenceCounted(false)
            trava.acquire()
            travaMulticast = trava
        } catch (e: Exception) {
            Log.w(TAG, "não consegui a trava de multicast, seguindo sem ela", e)
        }

        // NDIlib_send_create pode falhar numa primeira tentativa logo depois
        // do Wi-Fi acabar de associar (ou logo após parar uma transmissão
        // anterior) - tenta de novo uma vez antes de desistir.
        var criouEnvio = NdiBridge.iniciar(nomeFonte)
        if (!criouEnvio) {
            try { Thread.sleep(400) } catch (e: InterruptedException) {}
            criouEnvio = NdiBridge.iniciar(nomeFonte)
        }
        if (!criouEnvio) {
            aoStatus(false, "Não consegui criar a fonte NDI (câmera) - tente iniciar de novo")
            soltarRedeWifi()
            try { travaMulticast?.release() } catch (e: Exception) {}
            travaMulticast = null
            return
        }

        val futuro = ProcessCameraProvider.getInstance(contexto)
        futuro.addListener({
            try {
                provedor = futuro.get()
                ligarCasos(aoStatus)
                if (comMicrofone) iniciarMic()
                aoStatus(true, "No ar como \"$nomeFonte\" (câmera)")
            } catch (erro: Exception) {
                Log.e(TAG, "falha ao obter ProcessCameraProvider", erro)
                aoStatus(false, "Erro ao abrir a câmera: ${erro.message}")
            }
        }, androidx.core.content.ContextCompat.getMainExecutor(contexto))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun ligarCasos(aoStatus: (Boolean, String) -> Unit) {
        val prov = provedor ?: return
        prov.unbindAll()

        val seletorResolucao = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(resolucaoAtual, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
            ).build()

        val preview = Preview.Builder()
            .setResolutionSelector(seletorResolucao)
            .build()
        preview.setSurfaceProvider(previewView.surfaceProvider)

        val construtorAnalise = ImageAnalysis.Builder()
            .setResolutionSelector(seletorResolucao)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)

        try {
            Camera2Interop.Extender(construtorAnalise).setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(fpsAtual, fpsAtual)
            )
        } catch (e: Exception) {
            Log.w(TAG, "não deu pra fixar o fps via Camera2Interop, seguindo no automático", e)
        }

        val analise = construtorAnalise.build()
        analise.setAnalyzer(androidx.core.content.ContextCompat.getMainExecutor(contexto)) { imagem ->
            processarQuadro(imagem)
        }
        analiseImagem = analise

        val seletorLente = if (usandoTraseira) CameraSelector.DEFAULT_BACK_CAMERA
        else CameraSelector.DEFAULT_FRONT_CAMERA

        try {
            camera = prov.bindToLifecycle(dono, seletorLente, preview, analise)
        } catch (erro: Exception) {
            Log.e(TAG, "falha ao vincular a câmera", erro)
            aoStatus(false, "Erro ao ligar a câmera: ${erro.message}")
        }
    }

    private var avisouErroQuadro = false

    // buffer intermediário: NV12 na orientação crua do sensor, antes de girar
    private var bufferCru: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())
    private fun bufferCruPara(largura: Int, altura: Int): ByteBuffer {
        val necessario = largura * altura * 3 / 2
        if (bufferCru.capacity() < necessario) {
            bufferCru = ByteBuffer.allocateDirect(necessario).order(ByteOrder.nativeOrder())
        }
        return bufferCru
    }

    private fun processarQuadro(imagem: ImageProxy) {
        try {
            if (imagem.format == android.graphics.ImageFormat.YUV_420_888 && imagem.planes.size == 3) {
                val largura = imagem.width
                val altura = imagem.height
                val cru = bufferCruPara(largura, altura)
                empacotarNV12(imagem, cru)

                // o preview na tela já sai corrigido sozinho (CameraX faz isso
                // pro Preview/PreviewView), mas o quadro "cru" da ImageAnalysis
                // continua na orientação do sensor - sem girar aqui, o vídeo
                // chega deitado/de cabeça pra baixo em quem recebe por NDI.
                val graus = imagem.imageInfo.rotationDegrees
                val larguraFinal: Int
                val alturaFinal: Int
                if (graus == 90 || graus == 270) {
                    larguraFinal = altura; alturaFinal = largura
                } else {
                    larguraFinal = largura; alturaFinal = altura
                }
                val destino = bufferNV12Para(larguraFinal, alturaFinal)
                if (graus == 0) {
                    destino.clear()
                    cru.rewind()
                    destino.put(cru)
                    destino.flip()
                } else {
                    aplicarRotacaoNV12(cru, largura, altura, graus, destino)
                }

                NdiBridge.mandarQuadroNV12(destino, larguraFinal, alturaFinal, fpsAtual)
            }
        } catch (e: Exception) {
            // um quadro perdido de vez em quando não derruba a transmissão,
            // mas loga pra dar pra ver no "Compartilhar log" se virar rotina
            if (!avisouErroQuadro) {
                avisouErroQuadro = true
                Log.e(TAG, "falha ao empacotar/mandar quadro da câmera", e)
            }
        } finally {
            imagem.close()
        }
    }

    private fun empacotarNV12(imagem: ImageProxy, destino: ByteBuffer) {
        val largura = imagem.width
        val altura = imagem.height
        destino.clear()

        val planoY = imagem.planes[0]
        val bufY = planoY.buffer
        val passoLinhaY = planoY.rowStride
        val passoPixelY = planoY.pixelStride
        for (linha in 0 until altura) {
            val baseLinha = linha * passoLinhaY
            if (passoPixelY == 1) {
                for (col in 0 until largura) destino.put(bufY.get(baseLinha + col))
            } else {
                for (col in 0 until largura) destino.put(bufY.get(baseLinha + col * passoPixelY))
            }
        }

        val planoU = imagem.planes[1]
        val planoV = imagem.planes[2]
        val bufU = planoU.buffer
        val bufV = planoV.buffer
        val passoLinhaU = planoU.rowStride
        val passoPixelU = planoU.pixelStride
        val passoLinhaV = planoV.rowStride
        val passoPixelV = planoV.pixelStride
        val alturaChroma = altura / 2
        val larguraChroma = largura / 2
        for (linha in 0 until alturaChroma) {
            val baseU = linha * passoLinhaU
            val baseV = linha * passoLinhaV
            for (col in 0 until larguraChroma) {
                destino.put(bufU.get(baseU + col * passoPixelU))
                destino.put(bufV.get(baseV + col * passoPixelV))
            }
        }
        destino.flip()
    }

    /**
     * Gira um quadro NV12 já empacotado (origem, w x h) por 90/180/270 graus
     * no sentido horário, escrevendo o resultado em destino (sem .flip() no
     * final - quem chama manda o tamanho certo direto pro NdiBridge).
     */
    private fun aplicarRotacaoNV12(origem: ByteBuffer, largura: Int, altura: Int, graus: Int, destino: ByteBuffer) {
        val larguraFinal = if (graus == 90 || graus == 270) altura else largura

        // luma (Y): um byte por pixel
        for (i in 0 until altura) {
            val baseOrigem = i * largura
            for (j in 0 until largura) {
                val valor = origem.get(baseOrigem + j)
                val (di, dj) = when (graus) {
                    90 -> j to (altura - 1 - i)
                    180 -> (altura - 1 - i) to (largura - 1 - j)
                    else -> (largura - 1 - j) to i // 270
                }
                destino.put(di * larguraFinal + dj, valor)
            }
        }

        // chroma (UV intercalado, metade da resolução em cada eixo)
        val largC = largura / 2
        val altC = altura / 2
        val largCFinal = larguraFinal / 2
        val offsetYOrigem = largura * altura
        val offsetYFinal = larguraFinal * (if (graus == 90 || graus == 270) largura else altura)
        for (i in 0 until altC) {
            val baseLinhaOrigem = offsetYOrigem + i * largC * 2
            for (j in 0 until largC) {
                val baseOrigem = baseLinhaOrigem + j * 2
                val u = origem.get(baseOrigem)
                val v = origem.get(baseOrigem + 1)
                val (di, dj) = when (graus) {
                    90 -> j to (altC - 1 - i)
                    180 -> (altC - 1 - i) to (largC - 1 - j)
                    else -> (largC - 1 - j) to i // 270
                }
                val baseDestino = offsetYFinal + (di * largCFinal + dj) * 2
                destino.put(baseDestino, u)
                destino.put(baseDestino + 1, v)
            }
        }
    }

    // ---------- controles ----------

    fun zoomMaximo(): Float = camera?.cameraInfo?.zoomState?.value?.maxZoomRatio ?: 1f

    fun definirZoom(valor: Float) {
        camera?.cameraControl?.setZoomRatio(valor)
    }

    fun faixaExposicao(): Range<Int> =
        camera?.cameraInfo?.exposureState?.exposureCompensationRange ?: Range(0, 0)

    fun definirExposicao(indice: Int) {
        camera?.cameraControl?.setExposureCompensationIndex(indice)
    }

    fun temLanterna(): Boolean = camera?.cameraInfo?.hasFlashUnit() ?: false

    fun alternarLanterna(ligar: Boolean) {
        camera?.cameraControl?.enableTorch(ligar)
    }

    fun trocarLente(traseira: Boolean, aoStatus: (Boolean, String) -> Unit) {
        usandoTraseira = traseira
        ligarCasos(aoStatus)
    }

    // ---------- áudio (microfone) ----------

    @Suppress("DEPRECATION")
    private fun iniciarMic() {
        val taxaAmostragem = 48000
        val tamanhoMinimo = AudioRecord.getMinBufferSize(
            taxaAmostragem, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val gravador = AudioRecord(
            MediaRecorder.AudioSource.MIC, taxaAmostragem,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, tamanhoMinimo * 2
        )
        gravadorMic = gravador
        rodandoAudio.set(true)
        gravador.startRecording()

        thread(name = "up-capture-mobile-camera-audio") {
            val buf = ShortArray(AMOSTRAS_POR_PACOTE)
            val saida = FloatArray(AMOSTRAS_POR_PACOTE)
            while (rodandoAudio.get()) {
                val lidos = gravador.read(buf, 0, AMOSTRAS_POR_PACOTE)
                if (lidos <= 0) continue
                if (mudo) continue
                for (i in 0 until lidos) saida[i] = buf[i] / 32768.0f
                NdiBridge.mandarAudio(saida, taxaAmostragem, lidos)
            }
        }
    }

    private fun pararMic() {
        rodandoAudio.set(false)
        try { gravadorMic?.stop() } catch (e: Exception) {}
        try { gravadorMic?.release() } catch (e: Exception) {}
        gravadorMic = null
    }

    fun parar() {
        pararMic()
        try { provedor?.unbindAll() } catch (e: Exception) {}
        analiseImagem = null
        camera = null
        NdiBridge.parar()
        try { travaMulticast?.release() } catch (e: Exception) {}
        travaMulticast = null
        soltarRedeWifi()
    }
}
