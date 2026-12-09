package app.phonelink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class PhoneLinkService : Service() {
    private var socket: WebSocket? = null
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var busyFrame = false
    private var sourceWidth = 1
    private var sourceHeight = 1
    private var streamWidth = 1
    private var streamHeight = 1
    private var pendingCaptureIntent: Intent? = null
    private var captureStarted = false
    private var paired = false
    private var lastFrameAt = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pairingTimeout = Runnable { if (!paired) stopSelf() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (intent?.action != ACTION_CONNECT_AND_CAPTURE) { stopSelf(); return START_NOT_STICKY }
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NOTIFICATION_ID, notification)
        pendingCaptureIntent = Intent(intent)
        mainHandler.postDelayed(pairingTimeout, 30_000)
        connect(intent)
        return START_NOT_STICKY
    }

    private fun connect(intent: Intent) {
        val host = intent.getStringExtra("host") ?: return
        val port = intent.getIntExtra("port", 0)
        val token = intent.getStringExtra("token") ?: return
        val fingerprint = intent.getStringExtra("fingerprint") ?: return
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) { throw java.security.cert.CertificateException("Client auth unused") }
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull() ?: throw java.security.cert.CertificateException("Missing certificate")
                val actual = MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                if (!actual.equals(fingerprint, true)) throw java.security.cert.CertificateException("TLS fingerprint mismatch")
            }
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trust), SecureRandom()) }
        val client = OkHttpClient.Builder().sslSocketFactory(ssl.socketFactory, trust).hostnameVerifier { _, _ -> true }.build()
        val request = Request.Builder().url("wss://$host:$port").build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("type", "pair").put("token", token).toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val msg = JSONObject(text)
                    if (msg.optString("type") == "paired" && !paired) {
                        paired = true
                        mainHandler.removeCallbacks(pairingTimeout)
                        val captureIntent = pendingCaptureIntent
                        pendingCaptureIntent = null
                        if (captureIntent != null && !captureStarted) {
                            captureStarted = true
                            mainHandler.post { startCapture(captureIntent) }
                        } else stopSelf()
                    } else if (msg.optString("type") == "tap" && paired && captureStarted) {
                        val service = PhoneLinkAccessibilityService.instance
                        val frameX = msg.optInt("x")
                        val frameY = msg.optInt("y")
                        val screenX = (frameX.toFloat() * sourceWidth / streamWidth).toInt()
                        val screenY = (frameY.toFloat() * sourceHeight / streamHeight).toInt()
                        val ok = service?.tap(screenX, screenY) ?: false
                        if (!ok) webSocket.send(JSONObject().put("type", "error").put("message", "Включите службу PhoneLink в настройках Accessibility").toString())
                    }
                } catch (_: Exception) { }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                socket = null
                mainHandler.post { stopSelf() }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                socket = null
                mainHandler.post { stopSelf() }
            }
        })
    }

    private fun startCapture(intent: Intent) {
        val resultCode = intent.getIntExtra("resultCode", 0)
        @Suppress("DEPRECATION")
        val data = intent.getParcelableExtra<Intent>("projectionData")
        if (data == null) { stopSelf(); return }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = manager.getMediaProjection(resultCode, data)
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(metrics)
        sourceWidth = metrics.widthPixels
        sourceHeight = metrics.heightPixels
        val width = sourceWidth.coerceAtMost(1440)
        val height = (sourceHeight * (width.toFloat() / sourceWidth)).toInt()
        streamWidth = width
        streamHeight = height
        thread = HandlerThread("PhoneLinkCapture").apply { start() }
        handler = Handler(thread!!.looper)
        reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        reader!!.setOnImageAvailableListener({ source -> sendLatestFrame(source) }, handler)
        projection!!.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)
        display = projection!!.createVirtualDisplay("PhoneLink", width, height, metrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, handler)
    }

    private fun sendLatestFrame(source: ImageReader) {
        val image = source.acquireLatestImage() ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (busyFrame || now - lastFrameAt < 90L) { image.close(); return }
        busyFrame = true
        lastFrameAt = now
        try {
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val paddedWidth = image.width + (rowStride - pixelStride * image.width) / pixelStride
            val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(plane.buffer)
            val bitmap = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 55, out)
            socket?.send(ByteString.of(*out.toByteArray()))
            bitmap.recycle(); padded.recycle(); out.close()
        } catch (_: Exception) { }
        finally { image.close(); busyFrame = false }
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "PhoneLink session", NotificationManager.IMPORTANCE_LOW))
        val stop = Intent(this, PhoneLinkService::class.java).setAction(ACTION_STOP)
        val pending = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder.setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("PhoneLink подключён")
            .setContentText("Экран транслируется на ваш ПК. Нажмите «Остановить», чтобы завершить.")
            .setOngoing(true).addAction(Notification.Action.Builder(null, "Остановить", pending).build()).build()
    }

    override fun onDestroy() {
        display?.release(); reader?.close(); projection?.stop()
        socket?.close(1000, "User stopped"); socket = null
        thread?.quitSafely(); thread = null
        mainHandler.removeCallbacks(pairingTimeout)
        pendingCaptureIntent = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        const val ACTION_CONNECT_AND_CAPTURE = "app.phonelink.CONNECT_AND_CAPTURE"
        const val ACTION_STOP = "app.phonelink.STOP"
        private const val CHANNEL_ID = "phonelink-session"
        private const val NOTIFICATION_ID = 41
    }
}
