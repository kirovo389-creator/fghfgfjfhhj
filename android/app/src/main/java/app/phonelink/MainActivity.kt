package app.phonelink

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.media.projection.MediaProjectionConfig
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.zxing.integration.android.IntentIntegrator
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private lateinit var status: TextView
    private var pendingQr: JSONObject? = null

    private val cameraPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startScanner()
        else status.text = "Без разрешения камеры сканирование QR невозможно."
    }

    private val notificationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) status.text = "Уведомления отключены. Android всё равно может показывать системный индикатор трансляции."
    }

    private val projectionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val qr = pendingQr
        if (result.resultCode == RESULT_OK && result.data != null && qr != null) {
            val intent = Intent(this, PhoneLinkService::class.java).apply {
                action = PhoneLinkService.ACTION_CONNECT_AND_CAPTURE
                putExtra("host", qr.getString("host"))
                putExtra("port", qr.getInt("port"))
                putExtra("token", qr.getString("token"))
                putExtra("fingerprint", qr.getString("fingerprint"))
                putExtra("resultCode", result.resultCode)
                putExtra("projectionData", result.data)
            }
            ContextCompat.startForegroundService(this, intent)
            status.text = "Подключение запущено. Уведомление PhoneLink видно в строке состояния."
        } else {
            status.text = "Трансляция экрана не разрешена — подключение не запущено."
        }
        pendingQr = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(28, 36, 28, 24) }
        layout.addView(TextView(this).apply { text = "PhoneLink"; textSize = 28f })
        layout.addView(TextView(this).apply { text = "Связь телефона с вашим ПК в одной Wi‑Fi сети. Подключение видно на экране и всегда может быть остановлено."; textSize = 15f; setPadding(0, 8, 0, 18) })
        layout.addView(button("Сканировать QR-код") { scan() })
        layout.addView(button("Включить управление касаниями") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        layout.addView(button("Остановить сессию") {
            stopService(Intent(this, PhoneLinkService::class.java))
            status.text = "Сессия остановлена."
        })
        status = TextView(this).apply { text = "Не подключено"; textSize = 15f; setPadding(0, 20, 0, 12) }
        layout.addView(status)
        layout.addView(TextView(this).apply {
            text = "Нужны только камера для QR, системное разрешение трансляции экрана и ручное включение Accessibility для касаний. SMS, фото, файлы и контакты не запрашиваются."
            textSize = 13f
        })
        setContentView(layout)
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; setOnClickListener { action() } }

    private fun scan() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        } else startScanner()
    }

    private fun startScanner() {
        IntentIntegrator(this).apply {
            setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            setPrompt("Наведите камеру на QR-код PhoneLink на вашем ПК")
            setBeepEnabled(false)
            setOrientationLocked(false)
            initiateScan()
        }
    }

    @Deprecated("ZXing embedded uses startActivityForResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data) ?: return
        val contents = result.contents ?: return
        try {
            val qr = JSONObject(contents)
            require(qr.getString("app") == "PhoneLink" && qr.getInt("version") == 1)
            val host = qr.getString("host")
            val port = qr.getInt("port")
            val token = qr.getString("token")
            val fingerprint = qr.getString("fingerprint")
            require(host.matches(Regex("[0-9.]{7,15}")) && port in 1024..65535)
            require(token.length >= 32 && fingerprint.matches(Regex("[0-9a-fA-F]{64}")))
            pendingQr = qr
            AlertDialog.Builder(this)
                .setTitle("Подключить этот ПК?")
                .setMessage("Локальный адрес: $host:$port\n\nПосле подтверждения Android отдельно спросит разрешение на трансляцию экрана. Не сканируйте чужие QR-коды.")
                .setNegativeButton("Отмена") { _, _ -> pendingQr = null }
                .setPositiveButton("Продолжить") { _, _ ->
                    val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    val captureIntent = if (Build.VERSION.SDK_INT >= 34) {
                        manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    } else manager.createScreenCaptureIntent()
                    projectionLauncher.launch(captureIntent)
                }.show()
        } catch (_: Exception) {
            Toast.makeText(this, "Некорректный QR-код PhoneLink", Toast.LENGTH_LONG).show()
        }
    }
}
