package com.bikenav.mirror

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import java.util.UUID

@SuppressLint("MissingPermission")
class MirrorService : Service() {
    companion object {
        @Volatile var threshold = 100
        @Volatile var invert = false
        val SVC: UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e")
        val FRAME: UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e")
        const val CHUNK = 120
    }

    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vd: VirtualDisplay? = null
    private var gatt: BluetoothGatt? = null
    private var frameChar: BluetoothGattCharacteristic? = null
    private var scanner: BluetoothLeScanner? = null
    @Volatile private var ready = false
    @Volatile private var busy = false
    private val frame = ByteArray(1024)
    private var chunkIdx = 0
    private var lastSent = 0L
    private val thread = HandlerThread("bikenav-capture").apply { start() }
    private val handler by lazy { Handler(thread.looper) }

    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val data = intent?.getParcelableExtra<Intent>("data")
        if (intent == null || data == null) { stopSelf(); return START_NOT_STICKY }
        startFg()
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(intent.getIntExtra("code", 0), data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, handler)
        val dm = resources.displayMetrics
        val w = dm.widthPixels / 3
        val h = dm.heightPixels / 3
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        vd = projection?.createVirtualDisplay("bikenav", w, h, maxOf(dm.densityDpi / 3, 1),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader!!.surface, null, handler)
        reader!!.setOnImageAvailableListener({ onImage(it) }, handler)
        startScan()
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("mirror", "BikeNav mirror", NotificationManager.IMPORTANCE_LOW))
        val n: Notification = Notification.Builder(this, "mirror")
            .setContentTitle("BikeNav mirror running")
            .setSmallIcon(android.R.drawable.ic_menu_mapmode).build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    // ---------- screen -> 128x64 1-bit frame ----------
    private fun onImage(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        try {
            val now = SystemClock.uptimeMillis()
            if (!ready || busy || now - lastSent < 200) return
            val pl = img.planes[0]
            val rowPad = pl.rowStride - pl.pixelStride * img.width
            val full = Bitmap.createBitmap(img.width + rowPad / pl.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            full.copyPixelsFromBuffer(pl.buffer)
            // 2:1 strip of the screen around where the rider arrow sits (~62% down)
            val cw = img.width
            val ch = cw / 2
            val top = (img.height * 0.62 - ch / 2).toInt().coerceIn(0, img.height - ch)
            val crop = Bitmap.createBitmap(full, 0, top, cw, ch)
            val small = Bitmap.createScaledBitmap(crop, 128, 64, true)
            pack(small)
            sendFrame()
        } finally { img.close() }
    }

    private fun pack(b: Bitmap) {
        val px = IntArray(128 * 64)
        b.getPixels(px, 0, 128, 0, 0, 128, 64)
        java.util.Arrays.fill(frame, 0)
        val t = threshold
        val inv = invert
        for (y in 0 until 64) for (x in 0 until 128) {
            val c = px[y * 128 + x]
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val bl = c and 255
            val luma = (r * 30 + g * 59 + bl * 11) / 100
            val route = bl > 150 && bl > r + 60 && bl > g + 30      // blue route line: always on
            var on = if (inv) luma < t else luma > t
            if (route) on = true
            if (on) {
                val i = (y shr 3) * 128 + x
                frame[i] = (frame[i].toInt() or (1 shl (y and 7))).toByte()
            }
        }
    }

    // ---------- BLE ----------
    private fun startScan() {
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        scanner = adapter.bluetoothLeScanner
        val f = ScanFilter.Builder().setServiceUuid(ParcelUuid(SVC)).build()
        val s = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner?.startScan(listOf(f), s, scanCb)
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(type: Int, res: ScanResult) {
            scanner?.stopScan(this)
            gatt = res.device.connectGatt(this@MirrorService, false, gattCb, BluetoothDevice.TRANSPORT_LE)
        }
    }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) {
            if (state == BluetoothProfile.STATE_CONNECTED) g.requestMtu(185)
            else { ready = false; busy = false; g.close(); handler.postDelayed({ startScan() }, 1500) }
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { g.discoverServices() }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            frameChar = g.getService(SVC)?.getCharacteristic(FRAME)
            frameChar?.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            ready = frameChar != null
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { sendNext() }
    }

    private fun sendFrame() { chunkIdx = 0; busy = true; sendNext() }

    private fun sendNext() {
        val g = gatt
        val c = frameChar
        if (g == null || c == null || chunkIdx > 8) {
            busy = false; lastSent = SystemClock.uptimeMillis(); return
        }
        val off = chunkIdx * CHUNK
        val len = minOf(CHUNK, 1024 - off)
        val buf = ByteArray(len + 1)
        buf[0] = chunkIdx.toByte()
        System.arraycopy(frame, off, buf, 1, len)
        chunkIdx++
        c.value = buf
        if (!g.writeCharacteristic(c)) busy = false
    }

    override fun onDestroy() {
        ready = false
        try { scanner?.stopScan(scanCb) } catch (_: Exception) {}
        vd?.release(); reader?.close(); projection?.stop()
        gatt?.close()
        thread.quitSafely()
        super.onDestroy()
    }
}
