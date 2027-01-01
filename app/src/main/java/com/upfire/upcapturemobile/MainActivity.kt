package com.upfire.upcapturemobile

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

enum class FonteAudio { INTERNO, MICROFONE, AMBOS, NENHUM }

class MainActivity : AppCompatActivity() {

    private lateinit var editNomeFonte: EditText
    private lateinit var grupoAudio: RadioGroup
    private lateinit var grupoTela: RadioGroup
    private lateinit var textAvisoApp: TextView
    private lateinit var botaoIniciar: Button
    private lateinit var textStatus: TextView

    private lateinit var prefs: android.content.SharedPreferences
    private var transmitindo = false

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
            solicitarProjecao()
        } else {
            textStatus.text = "Preciso da permissão de áudio pra continuar"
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
        if (prefs.getString("tela", "inteira") == "app") {
            grupoTela.check(R.id.radioTelaApp)
            textAvisoApp.visibility = android.view.View.VISIBLE
        }

        grupoTela.setOnCheckedChangeListener { _, checkedId ->
            textAvisoApp.visibility =
                if (checkedId == R.id.radioTelaApp) android.view.View.VISIBLE
                else android.view.View.GONE
        }

        botaoIniciar.setOnClickListener {
            if (transmitindo) {
                pararServico()
            } else {
                salvarConfig()
                iniciarFluxo()
            }
        }

        findViewById<Button>(R.id.botaoLog).setOnClickListener { compartilharLog() }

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
            .putString("tela", if (grupoTela.checkedRadioButtonId == R.id.radioTelaApp) "app" else "inteira")
            .apply()
    }

    private fun iniciarFluxo() {
        val nomeFonte = editNomeFonte.text.toString().trim()
        if (nomeFonte.isEmpty()) {
            textStatus.text = "Dê um nome pra fonte NDI"
            return
        }

        val fonteAudio = when (grupoAudio.checkedRadioButtonId) {
            R.id.radioAudioMic -> FonteAudio.MICROFONE
            R.id.radioAudioAmbos -> FonteAudio.AMBOS
            R.id.radioAudioNenhum -> FonteAudio.NENHUM
            else -> FonteAudio.INTERNO
        }

        val permissoesNecessarias = mutableListOf<String>()
        if (fonteAudio == FonteAudio.MICROFONE || fonteAudio == FonteAudio.AMBOS) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissoesNecessarias.add(Manifest.permission.RECORD_AUDIO)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                permissoesNecessarias.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (permissoesNecessarias.isNotEmpty()) {
            pedirPermissoes.launch(permissoesNecessarias.toTypedArray())
        } else {
            solicitarProjecao()
        }
    }

    private fun solicitarProjecao() {
        val gerenciador = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        pedirProjecao.launch(gerenciador.createScreenCaptureIntent())
    }

    private fun iniciarServico(resultCode: Int, data: Intent) {
        val nomeFonte = editNomeFonte.text.toString().trim()
        val fonteAudio = when (grupoAudio.checkedRadioButtonId) {
            R.id.radioAudioMic -> FonteAudio.MICROFONE
            R.id.radioAudioAmbos -> FonteAudio.AMBOS
            R.id.radioAudioNenhum -> FonteAudio.NENHUM
            else -> FonteAudio.INTERNO
        }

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

    private fun compartilharLog() {
        val arquivo = Logger.arquivo(this)
        if (!arquivo.exists() || arquivo.length() == 0L) {
            Toast.makeText(this, "Ainda não tem log - inicia a transmissão uma vez primeiro", Toast.LENGTH_LONG).show()
            return
        }
        val uri: Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", arquivo)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Compartilhar log do UP Capture Mobile"))
    }

    private fun pararServico() {
        startService(Intent(this, CaptureService::class.java).apply {
            action = CaptureService.ACAO_PARAR
        })
        transmitindo = false
        botaoIniciar.text = "Iniciar transmissão"
        textStatus.text = "Parado"
    }
}
