package com.EntropicSoftwareLab.ClipboardShare.sendvia

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import com.EntropicSoftwareLab.ClipboardShare.AppForeground
import com.EntropicSoftwareLab.ClipboardShare.FILE_BRIDGE_PREFS
import com.EntropicSoftwareLab.ClipboardShare.Net
import com.EntropicSoftwareLab.ClipboardShare.NotificationChannels
import com.EntropicSoftwareLab.ClipboardShare.Ports
import com.EntropicSoftwareLab.ClipboardShare.R
import com.EntropicSoftwareLab.ClipboardShare.TransferDaemon
import com.EntropicSoftwareLab.ClipboardShare.TransferHistoryManager
import com.EntropicSoftwareLab.ClipboardShare.ui.theme.AppTheme
import com.EntropicSoftwareLab.ClipboardShare.ui.theme.AppThemeTokens
import com.EntropicSoftwareLab.ClipboardShare.ui.theme.TabularFigures
import com.EntropicSoftwareLab.ClipboardShare.ui.theme.withOriginalDigits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class SendCodeActivity : ComponentActivity() {

    private var sessionId: String? = null
    private var registeredAlive = false
    private var pollJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val sid = intent.getStringExtra(EXTRA_SESSION_ID)
        val deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME) ?: ""
        val code = intent.getStringExtra(EXTRA_CODE)
        if (sid.isNullOrEmpty() || code.isNullOrEmpty()) {
            finish()
            return
        }
        sessionId = sid
        cancelNotification(this, sid)

        val shouldStayOpen = synchronized(lock) {
            val active = TransferDaemon.activeSessions[sid]
            if (sid in dismissedIds.value || active == null || !active.isPaused) {
                dismissedIds.update { it - sid }
                false
            } else {
                aliveActivities[sid] = (aliveActivities[sid] ?: 0) + 1
                registeredAlive = true
                true
            }
        }
        if (!shouldStayOpen) {
            finish()
            return
        }

        lifecycleScope.launch {
            dismissedIds.collect { ids ->
                if (sid in ids) finish()
            }
        }

        val prefs = getSharedPreferences(FILE_BRIDGE_PREFS, Context.MODE_PRIVATE)
        val savedTheme = prefs.getString("theme_mode", "System Default")

        setContent {
            val darkTheme = when (savedTheme) {
                "Light" -> false
                "Dark" -> true
                else -> isSystemInDarkTheme()
            }
            AppTheme(darkTheme = darkTheme) {
                SendCodeDialogContent(
                    deviceName = deviceName,
                    code = code,
                    onCancel = { cancelAndFinish(sid) },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val sid = sessionId ?: return
        pollJob?.cancel()
        pollJob = lifecycleScope.launch {
            while (isActive) {
                val session = TransferDaemon.activeSessions[sid]
                if (session == null || !session.isPaused) {
                    finish()
                    break
                }
                delay(500)
            }
        }
    }

    override fun onPause() {
        pollJob?.cancel()
        pollJob = null
        super.onPause()
    }

    override fun onDestroy() {
        val sid = sessionId
        if (registeredAlive && sid != null) {
            registeredAlive = false
            synchronized(lock) {
                val remaining = (aliveActivities[sid] ?: 1) - 1
                if (remaining <= 0) {
                    aliveActivities.remove(sid)
                    if (isFinishing || !isChangingConfigurations) {
                        dismissedIds.update { it - sid }
                    }
                } else {
                    aliveActivities[sid] = remaining
                }
            }
        }
        super.onDestroy()
    }

    private fun cancelAndFinish(sid: String) {
        cancelOpenSend(this, sid)
        finish()
    }

    companion object {
        private const val EXTRA_SESSION_ID = "SESSION_ID"
        private const val EXTRA_DEVICE_NAME = "DEVICE_NAME"
        private const val EXTRA_CODE = "OPEN_CODE"
        private const val NOTIF_TAG = "open_send_code"

        private val lock = Any()
        private val aliveActivities = HashMap<String, Int>()
        private val dismissedIds = MutableStateFlow<Set<String>>(emptySet())
        @Volatile private var appContextRef: Context? = null

        fun cancelOpenSend(context: Context, sid: String) {
            val appCtx = context.applicationContext
            val session = TransferDaemon.removeActiveSession(sid)
            val targetIp = session?.targetIp
            if (session != null) {
                session.isCancelled = true
                session.activeSendSocket?.let { s -> runCatching { s.close() } }
                TransferHistoryManager.updateStatus(
                    appCtx,
                    sid,
                    "cancelled",
                    session.currentFileIndex,
                    session.currentOffset,
                )
            } else {
                TransferHistoryManager.updateStatus(appCtx, sid, "cancelled")
            }
            cancelNotification(appCtx, sid)
            if (!targetIp.isNullOrEmpty()) {
                TransferDaemon.daemonScope.launch(Dispatchers.IO) {
                    Net.sendBytes(
                        targetIp,
                        Ports.FILE_TRANSFER,
                        "CANCEL_TRANSFER|$sid\n".toByteArray(Charsets.UTF_8),
                        5000,
                    )
                }
            }
            dismiss(sid)
        }

        fun show(context: Context, sessionId: String, deviceName: String, code: String) {
            val appCtx = context.applicationContext
            appContextRef = appCtx
            if (sessionId in dismissedIds.value) return
            val active = TransferDaemon.activeSessions[sessionId]
            if (active == null || !active.isPaused) return

            val intent = Intent(appCtx, SendCodeActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                data = Uri.parse("offbridge://sendcode/$sessionId")
                putExtra(EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_DEVICE_NAME, deviceName)
                putExtra(EXTRA_CODE, code)
            }

            if (AppForeground.isForeground) {
                try {
                    appCtx.startActivity(intent)
                    return
                } catch (_: Exception) {
                    // fall through to notification path below
                }
            }

            val pending = PendingIntent.getActivity(
                appCtx,
                sessionId.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notification = NotificationCompat.Builder(appCtx, NotificationChannels.TRANSFER_REQUEST)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(appCtx.getString(R.string.open_send_code_title))
                .setContentText(appCtx.getString(R.string.open_send_code_message, deviceName, code))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setContentIntent(pending)
                .setFullScreenIntent(pending, true)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_TAG, sessionId.hashCode(), notification)
            val after = TransferDaemon.activeSessions[sessionId]
            if (sessionId in dismissedIds.value || after == null || !after.isPaused) {
                cancelNotification(appCtx, sessionId)
            }
        }

        fun dismiss(sessionId: String) {
            appContextRef?.let { cancelNotification(it, sessionId) }
            synchronized(lock) {
                if ((aliveActivities[sessionId] ?: 0) > 0) {
                    dismissedIds.update { it + sessionId }
                } else {
                    dismissedIds.update { it - sessionId }
                }
            }
        }

        private fun cancelNotification(context: Context, sessionId: String) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(NOTIF_TAG, sessionId.hashCode())
            }
        }
    }
}

@Composable
private fun SendCodeDialogContent(
    deviceName: String,
    code: String,
    onCancel: () -> Unit,
) {
    val colors = AppThemeTokens.colors
    val dimens = AppThemeTokens.dimens

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .padding(dimens.spaceXl),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 400.dp),
            shape = RoundedCornerShape(dimens.radiusLg),
            color = colors.card,
            border = BorderStroke(1.dp, colors.divider),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(dimens.spaceXl),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = stringResource(R.string.open_send_code_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = colors.textPrimary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(dimens.spaceMd))
                Text(
                    text = code,
                    style = MaterialTheme.typography.displaySmall.merge(TabularFigures),
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 6.sp,
                    color = colors.greenText,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(dimens.spaceMd))
                Text(
                    text = withOriginalDigits(stringResource(R.string.open_send_code_message, deviceName, code)),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.textSecondary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(dimens.spaceXl))
                Button(
                    onClick = onCancel,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(dimens.radiusMd),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.surfaceElevated,
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    border = BorderStroke(1.dp, colors.divider),
                ) {
                    Text(
                        text = stringResource(R.string.action_cancel),
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
            }
        }
    }
}
