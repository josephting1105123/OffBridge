package com.EntropicSoftwareLab.ClipboardShare

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity

/**
 * Hosts the Pairing (System Status) screen, opened from Settings and the send screens' empty state.
 */
class PairingHostActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settingsFragmentContainer, SystemStatusFragment())
                .commit()
        }
    }
}
