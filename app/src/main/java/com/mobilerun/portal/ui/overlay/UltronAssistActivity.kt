package com.mobilerun.portal.ui.overlay

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.mobilerun.portal.service.MobilerunAccessibilityService
import com.mobilerun.portal.ui.LocalAgentActivity

/**
 * Transparent system-wide assistant trigger (ACTION_ASSIST / long-press home or power).
 * Launches the OLED Dot-Matrix Globe overlay over Home Screen, any app, or Lock Screen.
 */
class UltronAssistActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val overlay = MobilerunAccessibilityService.getInstance()?.getUltronOverlayManager()
        if (overlay != null) {
            overlay.showListening()
        } else {
            Toast.makeText(
                this,
                "Enable ULTRON Accessibility Service for system-wide overlay.",
                Toast.LENGTH_SHORT,
            ).show()
            startActivity(
                Intent(this, LocalAgentActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP,
                ),
            )
        }
        finish()
    }
}
