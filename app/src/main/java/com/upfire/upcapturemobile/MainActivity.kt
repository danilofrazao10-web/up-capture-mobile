package com.upfire.upcapturemobile

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

enum class FonteAudio { INTERNO, MICROFONE, AMBOS, NENHUM }
enum class ModoCaptura { TELA_INTEIRA, TELA_APP, CAMERA }

class MainActivity : AppCompatActivity() {

    private lateinit var editNomeFonte: EditText
    private lateinit var grupoAudio: RadioGroup
    private lateinit var grupoTela: RadioGroup
    private lateinit var textAvisoApp: TextView
    private lateinit var botaoIniciar: Button
    private lateinit var textStatus: TextView
    private lateinit var botaoAbrirMonitor: Button

    // painel da câmera
    private lateinit var painelCamera: android.view.View
    private lateinit var previewCamera: PreviewView
    private lateinit var gradeCamera: GradeOverlayView
    private lateinit var botaoTrocarLente: Button
    private lateinit var botaoLanterna: Button
    private lateinit var botaoMudoCamera: Button
    private lateinit var checkGrade: CheckBox
    private lateinit var seekZoom: SeekBar
    private lateinit var seekExposicao: SeekBar
    private lateinit var grupoResolucao: RadioGroup
    private lateinit var grupoFps: RadioGroup

    private lateinit var prefs: android.content.SharedPreferences
    private var transmitindo = false
    private var lanternaLigada = false
    private var mudoCamera = false
    private var lenteTraseira = true

    private var gerenciadorCamera: CameraCaptureManager? = null

    private val receptorStatus = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val ok = intent?.getBooleanExtra(CaptureService.EXTRA_STATUS_OK, false) ?: false
            val mensagem = intent?.getStringExtra(CaptureService.EXTRA_STATUS_MENSAGEM) ?: ""
            textStatus.text = mensagem
            if (!ok) {
                transmitindo = false
                botaoIniciar.text = "Iniciar transmissão"
            }
        }
    }

    private val pedirProjecao = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { resultado ->
        if (resultado.resultCode == Activity.RESULT_OK && resultado.data != null) {
            iniciarServico(resultado.resultCode, resultado.data!!)
        } else {
            textStatus.text = "Permissão de captura de tela negada"
        }
    }

    private val pedirPermissoes = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { resultados ->
        if (resultados.values.all { it }) {
            if (modoSelecionado() == ModoCaptura.CAMERA) iniciarCamera() else solicitarProjecao()
        } else {
            textStatus.text = "Preciso das permissões pra continuar"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("up_capture_mobile", Context.MODE_PRIVATE)

        editNomeFonte = findViewById(R.id.editNomeFonte)
        grupoAudio = findViewById(R.id.grupoAudio)
        grupoTela = findViewById(R.id.grupoTela)
        textAvisoApp = findViewById(R.id.textAvisoApp)
        botaoIniciar = findViewById(R.id.botaoIniciar)
        textStatus = findViewById(R.id.textStatus)
        botaoAbrirMonitor = findViewById(R.id.botaoAbrirMonitor)

        painelCamera = findViewById(R.id.painelCamera)
        previewCamera = findViewById(R.id.previewCamera)
        gradeCamera = findViewById(R.id.gradeCamera)
        botaoTrocarLente = findViewById(R.id.botaoTrocarLente)
        botaoLanterna = findViewById(R.id.botaoLanterna)
        botaoMudoCamera = findViewById(R.id.botaoMudoCamera)
        checkGrade = findViewById(R.id.checkGrade)
        seekZoom = findViewById(R.id.seekZoom)
        seekExposicao = findViewById(R.id.seekExposicao)
        grupoResolucao = findViewById(R.id.grupoResolucao)
        grupoFps = findViewById(R.id.grupoFps)

        val textVersao = findViewById<TextView>(R.id.textVersao)
        val versaoNome = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) { null }
        textVersao.text = "UP Fire Produções • v$versaoNome"

        val nomePadrao = "UP Capture Mobile - ${Build.MODEL}"
        editNomeFonte.setText(prefs.getString("nomeFonte", nomePadrao))
        when (prefs.getString("audio", "interno")) {
            "mic" -> grupoAudio.check(R.id.radioAudioMic)
            "ambos" -> grupoAudio.check(R.id.radioAudioAmbos)
            "nenhum" -> grupoAudio.check(R.id.radioAudioNenhum)
            else -> grupoAudio.check(R.id.radioAudioInterno)
        }
        when (prefs.getString("tela", "inteira")) {
            "app" -> grupoTela.check(R.id.radioTelaApp)
            "camera" -> grupoTela.check(R.id.radioTelaCamera)
            else -> {}
        }
        atualizarVisibilidadePainel()

        grupoTela.setOnCheckedChangeListener { _, _ -> atualizarVisibilidadePainel() }

        botaoIniciar.setOnClickListener {
            if (transmitindo) {
                pararTudo()
            } else {
                salvarConfig()
                iniciarFluxo()
            }
        }

        botaoAbrirMonitor.setOnClickListener {
            startActivity(Intent(this, NdiMonitorActivity::class.java))
        }

        botaoTrocarLente.setOnClickListener {
            lenteTraseira = !lenteTraseira
            botaoTrocarLente.text = if (lenteTraseira) "Trocar p/ frontal" else "Trocar p/ traseira"
            gerenciadorCamera?.trocarLente(lenteTraseira) { ok, msg -> textStatus.text = msg }
        }

        botaoLanterna.setOnClickListener {
            lanternaLigada = !lanternaLigada
            gerenciadorCamera?.alternarLanterna(lanternaLigada)
            botaoLanterna.text = if (lanternaLigada) "Lanterna (ligada)" else "Lanterna"
        }

        botaoMudoCamera.setOnClickListener {
            mudoCamera = !mudoCamera
            gerenciadorCamera?.definirMudo(mudoCamera)
            botaoMudoCamera.text = if (mudoCamera) "Com som" else "Mudo"
        }

        checkGrade.setOnCheckedChangeListener { _, marcado ->
            gradeCamera.visibility = if (marcado) android.view.View.VISIBLE else android.view.View.GONE
        }

        seekZoom.progress = 0
        seekZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progresso: Int, porUsuario: Boolean) {
                val gerenciador = gerenciadorCamera ?: return
                val maximo = gerenciador.zoomMaximo()
                val valor = 1f + (maximo - 1f) * (progresso / 100f)
                gerenciador.definirZoom(valor)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekExposicao.progress = 50
        seekExposicao.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progresso: Int, porUsuario: Boolean) {
                val gerenciador = gerenciadorCamera ?: return
                val faixa = gerenciador.faixaExposicao()
                if (faixa.lower == 0 && faixa.upper == 0) return
                val indice = faixa.lower + ((faixa.upper - faixa.lower) * (progresso / 100f)).toInt()
                gerenciador.definirExposicao(indice)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        val filtro = IntentFilter(CaptureService.ACAO_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receptorStatus, filtro, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receptorStatus, filtro)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(receptorStatus) } catch (e: Exception) {}
        // no modo câmera, se a Activity for encerrada (girar a tela, o Android
        // derrubar o app em segundo plano, etc) sem o usuário apertar "Parar",
        // garante que a fonte NDI e a câmera não fiquem presas pra próxima vez
        if (gerenciadorCamera != null) {
            gerenciadorCamera?.parar()
            gerenciadorCamera = null
        }
    }

    private fun modoSelecionado(): ModoCaptura = when (grupoTela.checkedRadioButtonId) {
        R.id.radioTelaApp -> ModoCaptura.TELA_APP
        R.id.radioTelaCamera -> ModoCaptura.CAMERA
        else -> ModoCaptura.TELA_INTEIRA
    }

    private fun atualizarVisibilidadePainel() {
        val modo = modoSelecionado()
        textAvisoApp.visibility =
            if (modo == ModoCaptura.TELA_APP) android.view.View.VISIBLE else android.view.View.GONE
        painelCamera.visibility =
            if (modo == ModoCaptura.CAMERA) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun salvarConfig() {
        prefs.edit()
            .putString("nomeFonte", editNomeFonte.text.toString().trim())
            .putString("audio", when (grupoAudio.checkedRadioButtonId) {
                R.id.radioAudioMic -> "mic"
                R.id.radioAudioAmbos -> "ambos"
                R.id.radioAudioNenhum -> "nenhum"
                else -> "interno"
            })
            .putString("tela", when (modoSelecionado()) {
                ModoCaptura.TELA_APP -> "app"
                ModoCaptura.CAMERA -> "camera"
                ModoCaptura.TELA_INTEIRA -> "inteira"
            })
            .apply()
    }

    private fun iniciarFluxo() {
        val nomeFonte = editNomeFonte.text.toString().trim()
        if (nomeFonte.isEmpty()) {
            textStatus.text = "Dê um nome pra fonte NDI"
            return
        }

        val modo = modoSelecionado()
        val fonteAudio = fonteAudioSelecionada()

        val permissoesNecessarias = mutableListOf<String>()
        if (modo == ModoCaptura.CAMERA) {
            permissoesNecessarias.add(Manifest.permission.CAMERA)
            if (fonteAudio == FonteAudio.MICROFONE || fonteAudio == FonteAudio.AMBOS || fonteAudio == FonteAudio.INTERNO) {
                permissoesNecessarias.add(Manifest.permission.RECORD_AUDIO)
            }
        } else if (fonteAudio == FonteAudio.MICROFONE || fonteAudio == FonteAudio.AMBOS) {
            permissoesNecessarias.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissoesNecessarias.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val faltando = permissoesNecessarias.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (faltando.isNotEmpty()) {
            pedirPermissoes.launch(faltando.toTypedArray())
        } else if (modo == ModoCaptura.CAMERA) {
            iniciarCamera()
        } else {
            solicitarProjecao()
        }
    }

    private fun fonteAudioSelecionada(): FonteAudio = when (grupoAudio.checkedRadioButtonId) {
        R.id.radioAudioMic -> FonteAudio.MICROFONE
        R.id.radioAudioAmbos -> FonteAudio.AMBOS
        R.id.radioAudioNenhum -> FonteAudio.NENHUM
        else -> FonteAudio.INTERNO
    }

    private fun iniciarCamera() {
        val nomeFonte = editNomeFonte.text.toString().trim()
        val fonteAudio = fonteAudioSelecionada()
        // no modo câmera só existe microfone (não há "áudio interno" sem MediaProjection)
        val comMicrofone = fonteAudio == FonteAudio.MICROFONE || fonteAudio == FonteAudio.AMBOS || fonteAudio == FonteAudio.INTERNO

        val resolucao = if (grupoResolucao.checkedRadioButtonId == R.id.radioRes720)
            Size(1280, 720) else Size(1920, 1080)
        val fps = if (grupoFps.checkedRadioButtonId == R.id.radioFps60) 60 else 30

        val gerenciador = CameraCaptureManager(this, this, previewCamera)
        gerenciadorCamera = gerenciador
        transmitindo = true
        botaoIniciar.text = "Parar transmissão"
        textStatus.text = "Iniciando \"$nomeFonte\" (câmera)…"

        gerenciador.iniciar(lenteTraseira, resolucao, fps, nomeFonte, comMicrofone) { ok, msg ->
            runOnUiThread {
                textStatus.text = msg
                if (!ok) {
                    transmitindo = false
                    botaoIniciar.text = "Iniciar transmissão"
                }
            }
        }
    }

    private fun solicitarProjecao() {
        val gerenciador = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        pedirProjecao.launch(gerenciador.createScreenCaptureIntent())
    }

    private fun iniciarServico(resultCode: Int, data: Intent) {
        val nomeFonte = editNomeFonte.text.toString().trim()
        val fonteAudio = fonteAudioSelecionada()

        val intent = Intent(this, CaptureService::class.java).apply {
            action = CaptureService.ACAO_INICIAR
            putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(CaptureService.EXTRA_RESULT_DATA, data)
            putExtra(CaptureService.EXTRA_NOME_FONTE, nomeFonte)
            putExtra(CaptureService.EXTRA_FONTE_AUDIO, fonteAudio.name)
        }
        ActivityCompat.startForegroundService(this, intent)

        transmitindo = true
        botaoIniciar.text = "Parar transmissão"
        textStatus.text = "Iniciando \"$nomeFonte\"…"
    }

    private fun pararTudo() {
        if (modoSelecionado() == ModoCaptura.CAMERA || gerenciadorCamera != null) {
            gerenciadorCamera?.parar()
            gerenciadorCamera = null
        } else {
            startService(Intent(this, CaptureService::class.java).apply {
                action = CaptureService.ACAO_PARAR
            })
        }
        transmitindo = false
        botaoIniciar.text = "Iniciar transmissão"
        textStatus.text = "Parado"
    }
}
