package com.example.share

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    companion object {
        const val PREFS = "share_prefs"
        const val KEY_PREFER_MP3 = "prefer_mp3"
    }

    private val notifPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* granted or not */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Разрешение на уведомления (Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        val radioMp4 = findViewById<RadioButton>(R.id.radioMp4)
        val radioMp3 = findViewById<RadioButton>(R.id.radioMp3)
        val group = findViewById<RadioGroup>(R.id.formatGroup)

        if (prefs.getBoolean(KEY_PREFER_MP3, false)) radioMp3.isChecked = true
        else radioMp4.isChecked = true

        group.setOnCheckedChangeListener { _, checkedId ->
            prefs.edit().putBoolean(KEY_PREFER_MP3, checkedId == R.id.radioMp3).apply()
        }
    }
}