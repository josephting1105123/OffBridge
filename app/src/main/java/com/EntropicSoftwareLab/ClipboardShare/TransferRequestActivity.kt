package com.EntropicSoftwareLab.ClipboardShare

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.EntropicSoftwareLab.ClipboardShare.R
import android.app.NotificationManager
import android.content.Context
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.view.View
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.res.ResourcesCompat

class TransferRequestActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CODE = "OPEN_CODE"
        @Volatile var shownSessionId: String? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        
        val prefs = getSharedPreferences(FILE_BRIDGE_PREFS, Context.MODE_PRIVATE)
        val savedTheme = prefs.getString("theme_mode", "System Default")
        val nightMode = when (savedTheme) {
            "Light" -> AppCompatDelegate.MODE_NIGHT_NO
            "Dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
        
        setContentView(R.layout.activity_file_receive)

        val sessionId = intent.getStringExtra("SESSION_ID")
        val senderName = intent.getStringExtra("SENDER_NAME") ?: "Unknown"
        val totalFiles = intent.getIntExtra("TOTAL_FILES", 0)

        if (sessionId == null) {
            finish()
            return
        }
        shownSessionId = sessionId

        // Hide progress layer, show request layer
        findViewById<View>(R.id.receivingProgressLayer).visibility = View.GONE
        findViewById<View>(R.id.incomingRequestLayer).visibility = View.VISIBLE

        val tvIncomingDeviceName = findViewById<TextView>(R.id.tvIncomingDeviceName)
        val tvIncomingCode = findViewById<TextView>(R.id.tvIncomingCode)
        val btnAccept = findViewById<Button>(R.id.btnAcceptTransfer)
        val btnDecline = findViewById<Button>(R.id.btnDeclineTransfer)

        tvIncomingDeviceName.text = getString(R.string.transfer_incoming_from, senderName, totalFiles)

        val openCode = intent.getStringExtra(EXTRA_CODE)
        if (!openCode.isNullOrEmpty()) {
            val plexFace = ResourcesCompat.getFont(this, R.font.ibm_plex_sans_variable)
            val codeTypeface = if (plexFace != null) {
                Typeface.create(plexFace, Typeface.BOLD)
            } else {
                Typeface.DEFAULT_BOLD
            }
            val marker = "\uE000"
            val safeSender = senderName.replace(marker, "")
            val template = getString(R.string.open_receive_code_message, safeSender, marker)
            val codeIndex = template.indexOf(marker)
            val fullMsg = template.replace(marker, openCode)
            val spannable = SpannableString(fullMsg)
            if (codeIndex >= 0) {
                spannable.setSpan(
                    object : MetricAffectingSpan() {
                        override fun updateDrawState(tp: TextPaint) { applyCodeStyle(tp) }
                        override fun updateMeasureState(tp: TextPaint) { applyCodeStyle(tp) }
                        private fun applyCodeStyle(tp: TextPaint) {
                            tp.typeface = codeTypeface
                            tp.fontFeatureSettings = "tnum"
                            tp.letterSpacing = 0.2f
                        }
                    },
                    codeIndex,
                    codeIndex + openCode.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            tvIncomingCode.fontFeatureSettings = "tnum"
            tvIncomingCode.text = spannable
            tvIncomingCode.visibility = View.VISIBLE
        } else {
            tvIncomingCode.visibility = View.GONE
        }

        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(sessionId.hashCode())

        btnAccept.setOnClickListener {
            if (TransferDaemon.activeSessions[sessionId] == null) {
                finish()
                return@setOnClickListener
            }
            DownloadEngine.acceptOffer(this, sessionId)
            val uiIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra("SHOW_HISTORY", true)
                putExtra("HISTORY_SESSION_ID", sessionId)
            }
            startActivity(uiIntent)
            finish()
        }

        btnDecline.setOnClickListener {
            DownloadEngine.declineOffer(this, sessionId)
            finish()
        }
    }

    override fun onDestroy() {
        if (shownSessionId == intent.getStringExtra("SESSION_ID")) {
            shownSessionId = null
        }
        super.onDestroy()
    }
}
