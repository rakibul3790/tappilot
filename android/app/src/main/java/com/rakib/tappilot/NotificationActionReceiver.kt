package com.rakib.tappilot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            STOP -> ModeManager.set(Mode.OFF, "notification")
            VIEW -> ModeManager.set(Mode.VIEW, "notification")
            AI_ALLOW, AI_DENY -> {
                Notifications.clearAiApproval(context)
                RelayService.answerAiApproval(
                    intent.getStringExtra("req_id") ?: return,
                    intent.action == AI_ALLOW,
                    intent.getStringExtra("name") ?: ""
                )
            }
        }
    }

    companion object {
        const val STOP = "com.rakib.tappilot.STOP"
        const val VIEW = "com.rakib.tappilot.VIEW"
        const val AI_ALLOW = "com.rakib.tappilot.AI_ALLOW"
        const val AI_DENY = "com.rakib.tappilot.AI_DENY"
    }
}
