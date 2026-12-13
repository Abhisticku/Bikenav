package com.bikenav.mirror

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView

    private val capLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        if (r.resultCode == Activity.RESULT_OK && data != null) {
            val i = Intent(this, MirrorService::class.java)
                .putExtra("code", r.resultCode).putExtra("data", data)
            startForegroundService(i)
            status.text = "Mirroring. Switch to Google Maps now."
        } else status.text = "Screen capture was refused."
    }

    private val permLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        capLauncher.launch(mpm.createScreenCaptureIntent())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 96, 48, 48) }
        status = TextView(this).apply { text = "Ready"; textSize = 16f }
        val thLabel = TextView(this).apply { text = "Brightness threshold: ${MirrorService.threshold}" }
        val th = SeekBar(this).apply {
            max = 255; progress = MirrorService.threshold
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    MirrorService.threshold = p; thLabel.text = "Brightness threshold: $p"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        val inv = Switch(this).apply {
            text = "Invert (use for light/day map)"
            setOnCheckedChangeListener { _, c -> MirrorService.invert = c }
        }
        val start = Button(this).apply {
            text = "Start mirroring"
            setOnClickListener {
                val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
                if (Build.VERSION.SDK_INT >= 31) {
                    perms += Manifest.permission.BLUETOOTH_SCAN
                    perms += Manifest.permission.BLUETOOTH_CONNECT
                }
                if (Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
                permLauncher.launch(perms.toTypedArray())
            }
        }
        val stop = Button(this).apply {
            text = "Stop"
            setOnClickListener { stopService(Intent(this@MainActivity, MirrorService::class.java)); status.text = "Stopped" }
        }
        listOf(status, thLabel, th, inv, start, stop).forEach { root.addView(it) }
        setContentView(root)
    }
}
