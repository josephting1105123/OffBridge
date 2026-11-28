package com.EntropicSoftwareLab.ClipboardShare.quickshare

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import com.EntropicSoftwareLab.ClipboardShare.AppForeground
import com.EntropicSoftwareLab.ClipboardShare.FILE_BRIDGE_PREFS
import com.EntropicSoftwareLab.ClipboardShare.NotificationChannels
import com.EntropicSoftwareLab.ClipboardShare.R
import com.EntropicSoftwareLab.ClipboardShare.TransferDaemon
import com.EntropicSoftwareLab.ClipboardShare.ui.components.AppButton
import com.EntropicSoftwareLab.ClipboardShare.ui.components.AppCard
import com.EntropicSoftwareLab.ClipboardShare.ui.components.AppDestructiveButton
import com.EntropicSoftwareLab.ClipboardShare.ui.theme.AppTheme
import com.EntropicSoftwareLab.ClipboardShare.ui.theme.AppThemeTokens
import com.EntropicSoftwareLab.ClipboardShare.ui.theme.TabularFigures
import com.EntropicSoftwareLab.ClipboardShare.ui.theme.withOriginalDigits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference

/**
 * Dialog-styled Compose prompt for an incoming Quick Share offer: displays the sender's name,
 * file count, and the 4-digit UKEY2 verification PIN (in tabular numerals) with Accept / Decline.
 */
class QuickShareRequestActivity : AppCompatActivity() {

    private var requestIdState by mutableStateOf<String?>(null)

    private val finishObserver: (String) -> Unit = { finishedId ->
        if (requestIdState == finishedId && !isFinishing) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.OffGridSlideUpTheme)
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)

        val prefs = getSharedPreferences(FILE_BRIDGE_PREFS, Context.MODE_PRIVATE)
        val nightMode = when (prefs.getString("theme_mode", "System Default")) {
            "Light" -> AppCompatDelegate.MODE_NIGHT_NO
            "Dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)

        val id = intent.getStringExtra(EXTRA_REQUEST_ID)
        requestIdState = id
        finishListeners.add(finishObserver)
        val entry = id?.let { pendingOffers[it] }
        if (id == null || entry == null || entry.connection.isFinished) {
            if (id != null) {
                shownRequestId.compareAndSet(id, null)
                pendingOffers.remove(id)?.let { cancelNotification(this, it.notificationId) }
            }
            finish()
            return
        }

        cancelNotification(this, entry.notificationId)

        setContent {
            AppTheme {
                val activeId = requestIdState
                val current = activeId?.let { pendingOffers[it] }
                if (current != null) {
                    QuickShareRequestDialog(
                        offer = current.offer,
                        onAccept = { respond(activeId, accept = true) },
                        onDecline = { respond(activeId, accept = false) },
                    )
                } else {
                    LaunchedEffect(activeId) {
                        if (!isFinishing) finish()
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val newId = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return
        val currentId = requestIdState
        if (currentId != null && currentId != newId && pendingOffers.containsKey(currentId)) {
            return
        }
        val entry = pendingOffers[newId]
        if (entry == null || entry.connection.isFinished) {
            shownRequestId.compareAndSet(newId, null)
            pendingOffers.remove(newId)?.let { cancelNotification(this, it.notificationId) }
            if (currentId == null || currentId == newId) {
                finish()
            }
            return
        }
        setIntent(intent)
        cancelNotification(this, entry.notificationId)
        requestIdState = newId
    }

    override fun onDestroy() {
        finishListeners.remove(finishObserver)
        // Only decline on a genuine activity finish (never on rotation / config change).
        if (isFinishing) {
            val id = requestIdState
            if (id != null) {
                shownRequestId.compareAndSet(id, null)
                pendingOffers.remove(id)?.let { entry ->
                    cancelNotification(this, entry.notificationId)
                    TransferDaemon.daemonScope.launch(Dispatchers.IO) { entry.connection.decline() }
                }
            }
        }
        super.onDestroy()
    }

    private fun respond(requestId: String, accept: Boolean) {
        shownRequestId.compareAndSet(requestId, null)
        val entry = pendingOffers.remove(requestId)
        if (entry != null) {
            cancelNotification(this, entry.notificationId)
            // Socket writes must run off the Main thread to avoid NetworkOnMainThreadException.
            TransferDaemon.daemonScope.launch(Dispatchers.IO) {
                if (accept) entry.connection.accept() else entry.connection.decline()
            }
        }
        finish()
    }

    companion object {
        const val EXTRA_REQUEST_ID = "QS_REQUEST_ID"

        internal class PendingOffer(
            val id: String,
            val connection: QuickShareConnection,
            val offer: QuickShareOffer,
            val notificationId: Int,
        )

        private val pendingOffers = ConcurrentHashMap<String, PendingOffer>()
        private val shownRequestId = AtomicReference<String?>(null)
        private val finishListeners = CopyOnWriteArraySet<(String) -> Unit>()
        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * Registers [connection] in the process-wide pending map and surfaces the prompt:
         * launches [QuickShareRequestActivity] directly when the app is visible, or raises a
         * high-priority full-screen-intent notification on [NotificationChannels.TRANSFER_REQUEST].
         * A new offer never replaces or declines a prompt already on screen; the newcomer is declined.
         */
        fun presentOffer(context: Context, connection: QuickShareConnection, offer: QuickShareOffer) {
            val appContext = context.applicationContext
            val requestId = UUID.randomUUID().toString()
            val notificationId = requestId.hashCode()
            val entry = PendingOffer(requestId, connection, offer, notificationId)
            pendingOffers[requestId] = entry
            if (!shownRequestId.compareAndSet(null, requestId)) {
                pendingOffers.remove(requestId)
                TransferDaemon.daemonScope.launch(Dispatchers.IO) { connection.decline() }
                return
            }
            if (connection.isFinished) {
                shownRequestId.compareAndSet(requestId, null)
                pendingOffers.remove(requestId)
                return
            }

            val requestIntent = Intent(appContext, QuickShareRequestActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(EXTRA_REQUEST_ID, requestId)
            }

            if (AppForeground.isForeground) {
                try {
                    appContext.startActivity(requestIntent)
                    return
                } catch (_: Exception) {
                    // Fall through to the full-screen notification path below.
                }
            }

            val pendingRequest = PendingIntent.getActivity(
                appContext,
                notificationId,
                requestIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notificationManager =
                appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val notification = NotificationCompat.Builder(appContext, NotificationChannels.TRANSFER_REQUEST)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(appContext.getString(R.string.qs_request_title))
                .setContentText(
                    appContext.getString(R.string.qs_request_message, offer.senderName, offer.files.size)
                )
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setContentIntent(pendingRequest)
                .setFullScreenIntent(pendingRequest, true)
                .setAutoCancel(true)
                .build()

            notificationManager.notify(notificationId, notification)
            if (connection.isFinished) {
                shownRequestId.compareAndSet(requestId, null)
                pendingOffers.remove(requestId)
                cancelNotification(appContext, notificationId)
            }
        }

        /** Cleans up any pending prompt/notification once [sessionId] ends (cancel, timeout, etc.). */
        fun onConnectionFinished(context: Context, sessionId: String) {
            val appContext = context.applicationContext
            val iterator = pendingOffers.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next().value
                if (entry.connection.sessionId == sessionId) {
                    iterator.remove()
                    val finishedId = entry.id
                    shownRequestId.compareAndSet(finishedId, null)
                    cancelNotification(appContext, entry.notificationId)
                    mainHandler.post {
                        finishListeners.forEach { it(finishedId) }
                    }
                }
            }
        }

        private fun cancelNotification(context: Context, notificationId: Int) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(notificationId)
            }
        }
    }
}

@Composable
private fun QuickShareRequestDialog(
    offer: QuickShareOffer,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    BackHandler(onBack = onDecline)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(AppThemeTokens.colors.scrim)
            .pointerInput(Unit) { detectTapGestures { /* keep modal until answered */ } }
            .padding(AppThemeTokens.dimens.spaceLg),
        contentAlignment = Alignment.Center,
    ) {
        AppCard(
            modifier = Modifier
                .widthIn(max = 360.dp)
                .fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = stringResource(R.string.qs_request_title),
                    style = MaterialTheme.typography.headlineSmall,
                    color = AppThemeTokens.colors.textPrimary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(AppThemeTokens.dimens.spaceSm))
                Text(
                    text = withOriginalDigits(stringResource(R.string.qs_request_message, offer.senderName, offer.files.size)),
                    style = MaterialTheme.typography.bodyLarge,
                    color = AppThemeTokens.colors.textSecondary,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(AppThemeTokens.dimens.spaceLg))
                Box(
                    modifier = Modifier
                        .background(
                            color = AppThemeTokens.colors.accentMuted,
                            shape = RoundedCornerShape(AppThemeTokens.dimens.radiusMd),
                        )
                        .border(
                            border = BorderStroke(AppThemeTokens.dimens.hairlineWidth, AppThemeTokens.colors.divider),
                            shape = RoundedCornerShape(AppThemeTokens.dimens.radiusMd),
                        )
                        .padding(
                            horizontal = AppThemeTokens.dimens.spaceLg,
                            vertical = AppThemeTokens.dimens.spaceMd,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.qs_pin, offer.pin),
                        style = MaterialTheme.typography.headlineSmall.merge(TabularFigures),
                        color = AppThemeTokens.colors.greenText,
                        textAlign = TextAlign.Center,
                    )
                }
                Spacer(Modifier.height(AppThemeTokens.dimens.spaceLg))
                AppButton(
                    text = stringResource(R.string.action_accept),
                    onClick = onAccept,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(AppThemeTokens.dimens.spaceSm))
                AppDestructiveButton(
                    text = stringResource(R.string.action_decline),
                    onClick = onDecline,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
