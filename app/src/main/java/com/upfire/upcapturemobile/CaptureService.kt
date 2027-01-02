package com.upfire.upcapturemobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class CaptureService : Service() {

    companion object {
        const val ACAO_INICIAR = "iniciar"
        const val ACAO_PARAR = "parar"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val EXTRA_NOME_FONTE = "nomeFonte"
        const val EXTRA_FONTE_AUDIO = "fonteAudio"
        private const val CANAL_NOTIFICACAO = "up_capture_mobile_canal"
        private const val ID_NOTIFICACAO = 1
        private const val AMOSTRAS_POR_PACOTE = 960 // 20ms a 48kHz mono

        // broadcast pra MainActivity saber de verdade se a NDI subiu ou nao
        // (antes o app so mostrava "No ar" na cara, sem confirmar nada)
        const val ACAO_STATUS = "com.upfire.upcapturemobile.STATUS"
        const val EXTRA_STATUS_OK = "ok"
        const val EXTRA_STATUS_MENSAGEM = "mensagem"
    }

    private fun avisarStatus(ok: Boolean, mensagem: String) {
        Logger.log(this, "CaptureService", "status: ok=$ok mensagem=$mensagem")
        val intent = Intent(ACAO_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_STATUS_OK, ok)
            putExtra(EXTRA_STATUS_MENSAGEM, mensagem)
        }
        sendBroadcast(intent)
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val rodando = AtomicBoolean(false)

    // largura/altura atuais da VirtualDisplay - guardadas pra saber quando o
    // celular girou (deitou/levantou) e precisa recriar tudo no tamanho novo
    private var larguraAtual = 0
    private var alturaAtual = 0
    private var ouvinteDisplay: DisplayManager.DisplayListener? = null

    private var gravadorMic: AudioRecord? = null
    private var gravadorInterno: AudioRecord? = null

    // a NDI usa o NsdManager do Android pra se anunciar na rede (mDNS) -
    // segundo a documentação oficial, ele precisa existir ANTES de criar
    // qualquer emissor NDI, e precisa continuar vivo enquanto o emissor
    // existir (por isso a referência aqui na classe, não uma variável
    // local que o coletor de lixo poderia derrubar).
    private var nsdManager: NsdManager? = null

    // em muitos roteadores/celulares, o pacote de anúncio mDNS da NDI (multicast)
    // só sai de verdade com essa trava ligada - sem ela a fonte às vezes fica
    // "no ar" no app mas não aparece pra ninguém na rede
    private var travaMulticast: WifiManager.MulticastLock? = null

    // se o celular tiver Wi-Fi E dados móveis/5G ligados ao mesmo tempo, o Android
    // pode mandar o tráfego da NDI pela rede móvel em vez do Wi-Fi (já que o Wi-Fi
    // de evento costuma não ter internet, o Android marca ele como "ruim" e prefere
    // o 5G) - aí ninguém na rede local enxerga a fonte. Isso aqui força tudo do app
    // a sair pelo Wi-Fi mesmo.
    private var callbackRede: ConnectivityManager.NetworkCallback? = null

    private fun travarNaRedeWifi() {
        try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            val pedido = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val ok = cm.bindProcessToNetwork(network)
                    Logger.log(this@CaptureService, "CaptureService", "rede Wi-Fi disponivel, bindProcessToNetwork=$ok")
                }
                override fun onUnavailable() {
                    Logger.log(this@CaptureService, "CaptureService", "nenhuma rede Wi-Fi disponivel pro bind (onUnavailable)")
                }
            }
            callbackRede = callback
            cm.requestNetwork(pedido, callback)
        } catch (erro: Exception) {
            // isso aqui e so uma otimizacao (evitar roteamento por dados moveis);
            // se nao der, segue em frente sem travar na rede Wi-Fi mesmo assim
            Logger.logErro(this, "CaptureService", "nao deu pra travar na rede Wi-Fi, seguindo sem isso", erro)
        }
    }

    private fun soltarRedeWifi() {
        val cm = getSystemService(ConnectivityManager::class.java)
        callbackRede?.let { try { cm?.unregisterNetworkCallback(it) } catch (e: Exception) {} }
        callbackRede = null
        try { cm?.bindProcessToNetwork(null) } catch (e: Exception) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACAO_PARAR -> {
                parar()
                stopSelf()
            }
            ACAO_INICIAR -> {
                criarCanalNotificacao()
                val notificacao = construirNotificacao("Enviando tela e áudio por NDI")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(
                        ID_NOTIFICACAO,
                        notificacao,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    )
                } else {
                    startForeground(ID_NOTIFICACAO, notificacao)
                }

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val resultData: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                val nomeFonte = intent.getStringExtra(EXTRA_NOME_FONTE) ?: "UP Capture Mobile"
                val fonteAudio = FonteAudio.valueOf(
                    intent.getStringExtra(EXTRA_FONTE_AUDIO) ?: FonteAudio.INTERNO.name
                )

                if (resultData != null) {
                    iniciar(resultCode, resultData, nomeFonte, fonteAudio)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun criarCanalNotificacao() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val gerenciador = getSystemService(NotificationManager::class.java)
            val canal = NotificationChannel(
                CANAL_NOTIFICACAO, "UP Capture Mobile",
                NotificationManager.IMPORTANCE_LOW
            )
            gerenciador.createNotificationChannel(canal)
        }
    }

    private fun construirNotificacao(texto: String): Notification {
        return NotificationCompat.Builder(this, CANAL_NOTIFICACAO)
            .setContentTitle("UP Capture Mobile")
            .setContentText(texto)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }

    private fun iniciar(
        resultCode: Int,
        resultData: Intent,
        nomeFonte: String,
        fonteAudio: FonteAudio
    ) {
        rodando.set(true)

        thread(name = "up-capture-mobile-ndi") {
            Logger.limpar(this)
            Logger.log(this, "CaptureService", "=== iniciando, nomeFonte=$nomeFonte fonteAudio=$fonteAudio ===")
            try {
                Logger.log(this, "CaptureService", "criando NsdManager")
                nsdManager = getSystemService(NSD_SERVICE) as NsdManager

                Logger.log(this, "CaptureService", "travando processo na rede Wi-Fi")
                travarNaRedeWifi()

                val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
                val trava = wifi.createMulticastLock("up_capture_mobile_mdns")
                trava.setReferenceCounted(false)
                trava.acquire()
                travaMulticast = trava
                Logger.log(this, "CaptureService", "trava de multicast adquirida")

                Logger.log(this, "CaptureService", "chamando NdiBridge.iniciar")
                val ndiOk = NdiBridge.iniciar(nomeFonte)
                Logger.log(this, "CaptureService", "NdiBridge.iniciar retornou $ndiOk")
                if (!ndiOk) {
                    avisarStatus(false, "A biblioteca NDI não conseguiu criar a fonte (NDIlib_initialize/send_create retornou falha)")
                    parar()
                    return@thread
                }

                val gerenciadorProjecao =
                    getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projecao = gerenciadorProjecao.getMediaProjection(resultCode, resultData)
                mediaProjection = projecao
                Logger.log(this, "CaptureService", "MediaProjection obtida")

                // obrigatorio a partir do Android 14: tem que registrar um callback
                // antes de comecar a capturar, senao createVirtualDisplay da erro
                projecao.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        Logger.log(this@CaptureService, "CaptureService", "MediaProjection parada (onStop) -> parando servico")
                        parar()
                    }
                }, Handler(Looper.getMainLooper()))
                Logger.log(this, "CaptureService", "callback da MediaProjection registrado")

                iniciarCapturaTela(projecao)
                Logger.log(this, "CaptureService", "captura de tela iniciada")
                iniciarCapturaAudio(projecao, fonteAudio)
                Logger.log(this, "CaptureService", "captura de audio iniciada (ou pulada, se fonteAudio=NENHUM)")

                avisarStatus(true, "No ar como \"$nomeFonte\" (fonte NDI)")
            } catch (erro: Throwable) {
                Logger.logErro(this, "CaptureService", "falhou ao iniciar", erro)
                avisarStatus(false, "Erro ao iniciar: ${erro.javaClass.simpleName}: ${erro.message}")
                parar()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun metricsAtuais(): DisplayMetrics {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        wm.defaultDisplay.getRealMetrics(metrics)
        return metrics
    }

    private fun criarLeitorEListener(): ImageReader {
        // 2 buffers é suficiente: a NDI copia o quadro internamente antes
        // de devolver o controle (clock_video = false, então send_video_v2
        // não bloqueia esperando um receptor consumir)
        val leitor = ImageReader.newInstance(larguraAtual, alturaAtual, PixelFormat.RGBA_8888, 2)
        leitor.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plano = image.planes[0]
                NdiBridge.mandarQuadro(
                    plano.buffer, image.width, image.height, plano.rowStride
                )
            } catch (e: Exception) {
                // quadro perdido não derruba a transmissão
            } finally {
                image.close()
            }
        }, Handler(Looper.getMainLooper()))
        return leitor
    }

    private fun iniciarCapturaTela(projecao: MediaProjection) {
        val metrics = metricsAtuais()
        larguraAtual = metrics.widthPixels
        alturaAtual = metrics.heightPixels
        val densidade = metrics.densityDpi

        val leitor = criarLeitorEListener()
        imageReader = leitor

        virtualDisplay = projecao.createVirtualDisplay(
            "UPCaptureMobile",
            larguraAtual, alturaAtual, densidade,
            android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            leitor.surface, null, null
        )

        // Sem isso, quando o usuário deita/levanta o celular a VirtualDisplay
        // continuava presa no tamanho de quando a captura começou - o Android
        // só encaixava a tela nova (já na orientação virada) dentro daquele
        // retângulo antigo, então no receptor NDI aparecia pequena e "sobrando"
        // fundo preto em volta. Esse escutador detecta a virada e recria o
        // ImageReader+VirtualDisplay já no tamanho novo.
        val dm = getSystemService(DisplayManager::class.java)
        val ouvinte = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != android.view.Display.DEFAULT_DISPLAY) return
                val novasMetrics = metricsAtuais()
                val novaLargura = novasMetrics.widthPixels
                val novaAltura = novasMetrics.heightPixels
                if (novaLargura == larguraAtual && novaAltura == alturaAtual) return
                Logger.log(
                    this@CaptureService, "CaptureService",
                    "tela girou: ${larguraAtual}x${alturaAtual} -> ${novaLargura}x${novaAltura}, recriando captura"
                )
                larguraAtual = novaLargura
                alturaAtual = novaAltura
                try { imageReader?.close() } catch (e: Exception) {}
                val novoLeitor = criarLeitorEListener()
                imageReader = novoLeitor
                try {
                    virtualDisplay?.resize(novaLargura, novaAltura, novasMetrics.densityDpi)
                    virtualDisplay?.setSurface(novoLeitor.surface)
                } catch (e: Exception) {
                    Logger.logErro(this@CaptureService, "CaptureService", "falha ao redimensionar a VirtualDisplay", e)
                }
            }
        }
        ouvinteDisplay = ouvinte
        dm?.registerDisplayListener(ouvinte, Handler(Looper.getMainLooper()))
    }

    @Suppress("DEPRECATION")
    private fun iniciarCapturaAudio(projecao: MediaProjection, fonteAudio: FonteAudio) {
        if (fonteAudio == FonteAudio.NENHUM) return

        val taxaAmostragem = 48000
        val formato = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(taxaAmostragem)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val tamanhoMinimo = AudioRecord.getMinBufferSize(
            taxaAmostragem, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )

        if ((fonteAudio == FonteAudio.INTERNO || fonteAudio == FonteAudio.AMBOS) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        ) {
            val config = AudioPlaybackCaptureConfiguration.Builder(projecao)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            gravadorInterno = AudioRecord.Builder()
                .setAudioFormat(formato)
                .setBufferSizeInBytes(tamanhoMinimo * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build()
        }

        if (fonteAudio == FonteAudio.MICROFONE || fonteAudio == FonteAudio.AMBOS) {
            gravadorMic = AudioRecord(
                MediaRecorder.AudioSource.MIC, taxaAmostragem,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, tamanhoMinimo * 2
            )
        }

        gravadorInterno?.startRecording()
        gravadorMic?.startRecording()

        thread(name = "up-capture-mobile-audio") {
            val bufInterno = ShortArray(AMOSTRAS_POR_PACOTE)
            val bufMic = ShortArray(AMOSTRAS_POR_PACOTE)
            val saida = FloatArray(AMOSTRAS_POR_PACOTE)

            while (rodando.get()) {
                var lidosInterno = 0
                var lidosMic = 0
                gravadorInterno?.let { lidosInterno = it.read(bufInterno, 0, AMOSTRAS_POR_PACOTE) }
                gravadorMic?.let { lidosMic = it.read(bufMic, 0, AMOSTRAS_POR_PACOTE) }

                val total = maxOf(lidosInterno, lidosMic)
                if (total <= 0) continue

                for (i in 0 until total) {
                    val a = if (i < lidosInterno) bufInterno[i].toInt() else 0
                    val b = if (i < lidosMic) bufMic[i].toInt() else 0
                    val soma = (a + b).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    saida[i] = soma / 32768.0f
                }

                NdiBridge.mandarAudio(saida, taxaAmostragem, total)
            }
        }
    }

    private fun parar() {
        rodando.set(false)
        ouvinteDisplay?.let {
            try { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(it) } catch (e: Exception) {}
        }
        ouvinteDisplay = null
        try { gravadorInterno?.stop() } catch (e: Exception) {}
        try { gravadorInterno?.release() } catch (e: Exception) {}
        try { gravadorMic?.stop() } catch (e: Exception) {}
        try { gravadorMic?.release() } catch (e: Exception) {}
        try { imageReader?.close() } catch (e: Exception) {}
        try { virtualDisplay?.release() } catch (e: Exception) {}
        try { mediaProjection?.stop() } catch (e: Exception) {}
        try { NdiBridge.parar() } catch (e: Exception) {}
        try { travaMulticast?.release() } catch (e: Exception) {}
        travaMulticast = null
        soltarRedeWifi()
        nsdManager = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        parar()
        super.onDestroy()
    }
}
