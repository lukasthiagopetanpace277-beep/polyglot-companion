package dev.polyglot.companion

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val captureRequest = 4101
    private lateinit var endpoint: EditText
    private lateinit var pairingCode: EditText
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 36, 40, 32) }
        layout.addView(TextView(this).apply { text = "Polyglot Companion\n\nPareie somente com um servidor HTTPS que você controla. O código é de uso único e expira em cinco minutos."; textSize = 17f })
        endpoint = EditText(this).apply { hint = "https://seu-servidor.example"; setSingleLine(true) }
        pairingCode = EditText(this).apply { hint = "Código de pareamento de uso único"; setSingleLine(true) }
        status = TextView(this).apply { text = "Não pareado"; textSize = 14f }
        layout.addView(endpoint); layout.addView(pairingCode)
        layout.addView(Button(this).apply {
            text = "Parear com servidor HTTPS"
            setOnClickListener {
                val base = endpoint.text.toString().trim(); val code = pairingCode.text.toString().trim()
                if (base.isBlank() || code.isBlank()) { status.text = "Informe o endereço HTTPS e o código."; return@setOnClickListener }
                isEnabled = false; status.text = "Pareando…"
                thread {
                    val result = runCatching { SecurePairingClient(this@MainActivity).pair(base, code, android.os.Build.MODEL) }
                    runOnUiThread {
                        isEnabled = true
                        result.onSuccess { status.text = "Pareado. ID do dispositivo: ${it.deviceId}"; pairingCode.text.clear() }
                            .onFailure { status.text = "Falha no pareamento: ${it.message}" }
                    }
                }
            }
        })
        layout.addView(status)
        layout.addView(Button(this).apply {
            text = "Iniciar agente autenticado"
            setOnClickListener {
                startForegroundService(Intent(this@MainActivity, AndroidCommandAgent::class.java).setAction(AndroidCommandAgent.ACTION_START))
                status.text = "Agente iniciado; conexão autenticada em segundo plano."
            }
        })
        layout.addView(Button(this).apply {
            text = "Parar agente / desconectar"
            setOnClickListener {
                RemoteActionGate.setArmed(this@MainActivity, false)
                startService(Intent(this@MainActivity, AndroidCommandAgent::class.java).setAction(AndroidCommandAgent.ACTION_STOP))
                status.text = "Ações remotas desativadas; solicitação para parar o agente enviada."
            }
        })
        layout.addView(Button(this).apply { text = "Autorizar captura de tela"; setOnClickListener {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(manager.createScreenCaptureIntent(), captureRequest)
        } })
        layout.addView(Button(this).apply { text = "Configurar acessibilidade"; setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) } })
        layout.addView(Button(this).apply {
            text = "Ativar / desativar ações remotas (local)"
            setOnClickListener {
                val next = !RemoteActionGate.isArmed(this@MainActivity)
                RemoteActionGate.setArmed(this@MainActivity, next)
                status.text = if (next) "Ações remotas ARMADAS localmente. Desative quando terminar." else "Ações remotas desativadas."
            }
        })
        layout.addView(Button(this).apply { text = "Parar captura"; setOnClickListener { startService(Intent(this@MainActivity, CaptureService::class.java).setAction(CaptureService.ACTION_STOP)) } })
        layout.addView(Button(this).apply {
            text = "Revogar pareamento"
            setOnClickListener {
                thread {
                    val result = runCatching { SecurePairingClient(this@MainActivity).revoke() }
                    runOnUiThread { status.text = if (result.isSuccess) "Pareamento revogado." else "Falha ao revogar: ${result.exceptionOrNull()?.message}" }
                }
            }
        })
        setContentView(layout)
    }

    @Deprecated("Android result callback retained for broad API compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == captureRequest && resultCode == RESULT_OK && data != null) {
            startForegroundService(Intent(this, CaptureService::class.java).apply {
                action = CaptureService.ACTION_START
                putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(CaptureService.EXTRA_DATA, data)
            })
        }
    }
}
