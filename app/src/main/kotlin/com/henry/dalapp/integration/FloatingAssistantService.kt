package com.henry.dalapp.integration

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.henry.dalapp.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.roundToInt

internal enum class FloatingAssistantState { Off, Starting, Running, Failed }

class FloatingAssistantService : Service() {
    private lateinit var windows: WindowManager
    private var bubble: LinearLayout? = null
    private var layout: WindowManager.LayoutParams? = null
    private var screenReceiverRegistered = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> detachBubble()
                Intent.ACTION_USER_PRESENT -> showBubble()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> stopSelf()
            START -> activate()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun activate() {
        if (!Settings.canDrawOverlays(this)) return fail()
        if (screenReceiverRegistered) return
        try {
            startForeground(NOTIFICATION, notification())
            windows = getSystemService(WindowManager::class.java) ?: return fail()
            ContextCompat.registerReceiver(this, screenReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
            if (assistantDeviceUnlocked(this)) showBubble() else status.value = FloatingAssistantState.Running
        } catch (_: Exception) {
            fail()
        }
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.quick_assistant_floating), NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(this, 0, Intent(this, FloatingAssistantService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.quick_assistant_overlay_notification))
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.quick_assistant_close), stop).build())
            .build()
    }

    @Suppress("RtlHardcoded") // Screen x comes from MotionEvent.rawX, measured from the physical left.
    private fun showBubble() {
        if (!screenReceiverRegistered || bubble != null || !assistantDeviceUnlocked(this)) return
        if (!Settings.canDrawOverlays(this)) return fail()
        val size = dp(48)
        val window = layout ?: WindowManager.LayoutParams(2 * size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = screenSize().x - width - dp(8)
            y = dp(96)
            setTitle(getString(R.string.quick_assistant_floating))
            layout = this
        }
        val view = LinearLayout(this).apply {
            background = GradientDrawable().apply { cornerRadius = size / 2f }
            elevation = dp(4).toFloat()
            clipToOutline = true
            addView(button(android.R.drawable.ic_dialog_email, R.string.quick_assistant_expand).apply {
                setOnClickListener { expand() }
                bindMove(this, window)
            }, size, size)
            addView(button(android.R.drawable.ic_menu_close_clear_cancel, R.string.quick_assistant_close).apply {
                setOnClickListener { stopSelf() }
            }, size, size)
        }
        paint(view)
        try {
            clamp(window)
            windows.addView(view, window)
            bubble = view
            status.value = FloatingAssistantState.Running
        } catch (_: Exception) {
            fail()
        }
    }

    private fun button(icon: Int, label: Int) = ImageButton(this, null, android.R.attr.borderlessButtonStyle).apply {
        contentDescription = getString(label)
        setImageResource(icon)
    }

    /** Colors come from res/values(-night), so the bubble follows the system light or dark mode. */
    private fun paint(view: LinearLayout) {
        (view.background as GradientDrawable).setColor(getColor(R.color.floating_bubble_background))
        val icon = getColor(R.color.floating_bubble_icon)
        for (i in 0 until view.childCount) (view.getChildAt(i) as ImageButton).setColorFilter(icon)
    }

    private fun expand() {
        if (!assistantDeviceUnlocked(this) || bubble == null) return
        if (!Settings.canDrawOverlays(this)) return fail()
        try {
            startActivity(Intent(this, FloatingAssistantActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            Toast.makeText(this, R.string.quick_assistant_overlay_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun bindMove(button: ImageButton, window: WindowManager.LayoutParams) {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var startingX = 0
        var startingY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = false
        button.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startingX = window.x
                    startingY = window.y
                    touchX = event.rawX
                    touchY = event.rawY
                    dragging = false
                    view.isPressed = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - touchX
                    val dy = event.rawY - touchY
                    if (dragging || abs(dx) > slop || abs(dy) > slop) {
                        dragging = true
                        view.isPressed = false
                        window.x = startingX + dx.roundToInt()
                        window.y = startingY + dy.roundToInt()
                        updatePosition()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    view.isPressed = false
                    if (!dragging) view.performClick()
                }
                MotionEvent.ACTION_CANCEL -> view.isPressed = false
                MotionEvent.ACTION_POINTER_DOWN -> {
                    dragging = true
                    view.isPressed = false
                }
            }
            true
        }
    }

    @Suppress("DEPRECATION")
    private fun screenSize(): Point = if (Build.VERSION.SDK_INT >= 30) {
        val metrics = windows.currentWindowMetrics
        val inset = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        Point(metrics.bounds.width() - inset.left - inset.right, metrics.bounds.height() - inset.top - inset.bottom)
    } else Point().also { windows.defaultDisplay.getSize(it) }

    private fun clamp(window: WindowManager.LayoutParams) {
        val size = screenSize()
        window.x = window.x.coerceIn(0, (size.x - window.width).coerceAtLeast(0))
        window.y = window.y.coerceIn(0, (size.y - window.height).coerceAtLeast(0))
    }

    private fun updatePosition() {
        val view = bubble ?: return
        val window = layout ?: return
        try {
            clamp(window)
            windows.updateViewLayout(view, window)
        } catch (_: Exception) {
            fail()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        bubble?.let(::paint)
        updatePosition()
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()

    private fun detachBubble() {
        val view = bubble ?: return
        bubble = null
        try {
            windows.removeViewImmediate(view)
        } catch (_: IllegalArgumentException) {
            // Android already detached the overlay (for example, after revoking its permission).
        }
    }

    private fun fail() {
        status.value = FloatingAssistantState.Failed
        Toast.makeText(this, R.string.quick_assistant_overlay_unavailable, Toast.LENGTH_SHORT).show()
        stopSelf()
    }

    override fun onDestroy() {
        if (screenReceiverRegistered) unregisterReceiver(screenReceiver)
        detachBubble()
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (status.value != FloatingAssistantState.Failed) status.value = FloatingAssistantState.Off
        super.onDestroy()
    }

    companion object {
        private const val START = "com.henry.dalapp.integration.START_FLOATING_ASSISTANT"
        private const val STOP = "com.henry.dalapp.integration.STOP_FLOATING_ASSISTANT"
        private const val CHANNEL = "floating_assistant"
        private const val NOTIFICATION = 18442
        private val status = MutableStateFlow(FloatingAssistantState.Off)
        internal val state = status.asStateFlow()

        internal fun start(context: Context) {
            if (status.value == FloatingAssistantState.Starting || status.value == FloatingAssistantState.Running) return
            if (!assistantDeviceUnlocked(context) || !Settings.canDrawOverlays(context)) {
                status.value = FloatingAssistantState.Failed
                return
            }
            status.value = FloatingAssistantState.Starting
            try {
                ContextCompat.startForegroundService(context, Intent(context, FloatingAssistantService::class.java).setAction(START))
            } catch (_: Exception) {
                status.value = FloatingAssistantState.Failed
            }
        }

        internal fun stop(context: Context) {
            if (!context.stopService(Intent(context, FloatingAssistantService::class.java))) status.value = FloatingAssistantState.Off
        }
    }
}
