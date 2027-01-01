package com.upfire.upcapturemobile

import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * NDI Monitor: acha fontes NDI na rede local e mostra uma delas em tela
 * cheia, com áudio - igual ao "NDI Monitor" do NDI Toolkit.
 */
class NdiMonitorActivity : AppCompatActivity() {

    private lateinit var lista: ListView
    private lateinit var textStatus: TextView
    private lateinit var containerVisualizacao: View
    private lateinit var imagemVideo: ImageView
    private lateinit var textFonteAtual: TextView
    private lateinit var botaoMudo: Button
    private lateinit var botaoFechar: Button
    private lateinit var botaoAtualizar: Button

    private lateinit var adapterFontes: ArrayAdapter<String>
    private var alcaBusca: Long = 0
    private var alcaRecv: Long = 0
    private val rodando = AtomicBoolean(false)
    private var threadRecv: Thread? = null
    private var mudo = false

    private var trackAudio: AudioTrack? = null
    private var taxaAtual = 0
    private var canaisAtuais = 0
    private var bitmap: Bitmap? = null

    private val bufferVideo: ByteBuffer =
        ByteBuffer.allocateDirect(1920 * 1080 * 4).order(ByteOrder.nativeOrder())
    private val infoVideo = IntArray(2)
    private val bufferAudio = FloatArray(96000)
    private val infoAudio = IntArray(3)

    private val handler = Handler(Looper.getMainLooper())
    private val buscaPeriodica = object : Runnable {
        override fun run() {
            atualizarLista()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ndi_monitor)

        lista = findViewById(R.id.listaFontes)
        textStatus = findViewById(R.id.textStatusMonitor)
        containerVisualizacao = findViewById(R.id.containerVisualizacao)
        imagemVideo = findViewById(R.id.imagemVideo)
        textFonteAtual = findViewById(R.id.textFonteAtual)
        botaoMudo = findViewById(R.id.botaoMudo)
        botaoFechar = findViewById(R.id.botaoFecharVisualizacao)
        botaoAtualizar = findViewById(R.id.botaoAtualizarFontes)

        adapterFontes = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        lista.adapter = adapterFontes

        NdiBridge.garantirInicializada()
        alcaBusca = NdiBridge.findCriar()
        if (alcaBusca == 0L) {
            textStatus.text = "Não consegui iniciar a busca de fontes NDI nesse aparelho"
        }

        lista.setOnItemClickListener { _, _, posicao, _ ->
            adapterFontes.getItem(posicao)?.let { conectar(it) }
        }
        botaoAtualizar.setOnClickListener { atualizarLista() }
        botaoFechar.setOnClickListener { desconectar() }
        botaoMudo.setOnClickListener {
            mudo = !mudo
            botaoMudo.text = if (mudo) "Sem som" else "Com som"
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(buscaPeriodica)
    }

    override fun onPause() {
        handler.removeCallbacks(buscaPeriodica)
        super.onPause()
    }

    private fun atualizarLista() {
        if (alcaBusca == 0L) return
        val fontes = NdiBridge.findListar(alcaBusca)
        val selecionadoAntes = if (adapterFontes.count == 0) null else null
        adapterFontes.clear()
        adapterFontes.addAll(fontes.toList())
        adapterFontes.notifyDataSetChanged()
        textStatus.text = if (fontes.isEmpty())
            "Procurando fontes NDI na rede…"
        else
            "${fontes.size} fonte(s) encontrada(s). Toque pra ver."
    }

    private fun conectar(nome: String) {
        desconectar()
        textFonteAtual.text = nome
        alcaRecv = NdiBridge.recvConectar(nome)
        if (alcaRecv == 0L) {
            textStatus.text = "Não consegui conectar em \"$nome\""
            return
        }
        lista.visibility = View.GONE
        containerVisualizacao.visibility = View.VISIBLE
        rodando.set(true)
        threadRecv = thread(name = "up-capture-mobile-ndi-monitor") { loopRecepcao() }
    }

    private fun loopRecepcao() {
        while (rodando.get()) {
            val tipo = NdiBridge.recvCapturar(
                alcaRecv, bufferVideo, infoVideo, bufferAudio, infoAudio, 100
            )
            when (tipo) {
                1 -> desenharQuadro()
                2 -> tocarAudio()
                else -> { /* nada nesse intervalo, segue tentando */ }
            }
        }
    }

    private fun desenharQuadro() {
        val largura = infoVideo[0]
        val altura = infoVideo[1]
        if (largura <= 0 || altura <= 0) return

        bufferVideo.rewind()
        val destino = bitmap
        val preciseBitmap =
            if (destino == null || destino.width != largura || destino.height != altura) {
                Bitmap.createBitmap(largura, altura, Bitmap.Config.ARGB_8888).also { bitmap = it }
            } else destino
        preciseBitmap.copyPixelsFromBuffer(bufferVideo)

        runOnUiThread {
            if (!isFinishing) imagemVideo.setImageBitmap(preciseBitmap)
        }
    }

    private fun tocarAudio() {
        if (mudo) return
        val taxa = infoAudio[0]
        val amostras = infoAudio[1]
        val canais = infoAudio[2]
        if (amostras <= 0) return

        if (trackAudio == null || taxa != taxaAtual || canais != canaisAtuais) {
            trackAudio?.let { try { it.stop(); it.release() } catch (e: Exception) {} }
            val mascara = if (canais >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
            val formato = AudioFormat.Builder()
                .setSampleRate(taxa)
                .setChannelMask(mascara)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .build()
            val tamanhoMinimo = AudioTrack.getMinBufferSize(taxa, mascara, AudioFormat.ENCODING_PCM_FLOAT)
            trackAudio = AudioTrack.Builder()
                .setAudioFormat(formato)
                .setBufferSizeInBytes(maxOf(tamanhoMinimo, 8192))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            trackAudio?.play()
            taxaAtual = taxa
            canaisAtuais = canais
        }

        trackAudio?.write(bufferAudio, 0, amostras * canais, AudioTrack.WRITE_BLOCKING)
    }

    private fun desconectar() {
        rodando.set(false)
        try { threadRecv?.join(500) } catch (e: Exception) {}
        threadRecv = null
        if (alcaRecv != 0L) {
            NdiBridge.recvDestruir(alcaRecv)
            alcaRecv = 0
        }
        trackAudio?.let { try { it.stop(); it.release() } catch (e: Exception) {} }
        trackAudio = null
        taxaAtual = 0
        canaisAtuais = 0
        lista.visibility = View.VISIBLE
        containerVisualizacao.visibility = View.GONE
    }

    override fun onDestroy() {
        desconectar()
        if (alcaBusca != 0L) {
            NdiBridge.findDestruir(alcaBusca)
            alcaBusca = 0
        }
        super.onDestroy()
    }
}
