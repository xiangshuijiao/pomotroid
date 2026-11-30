package com.splode.pomotroid.floating

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.splode.pomotroid.MainActivity
import com.splode.pomotroid.PomotroidApp
import com.splode.pomotroid.R
import com.splode.pomotroid.timer.RoundType
import com.splode.pomotroid.timer.TimerState
import com.splode.pomotroid.ui.components.TimerRing
import com.splode.pomotroid.ui.theme.PomotroidTheme
import com.splode.pomotroid.ui.theme.Themes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 悬浮球：在其他应用上层显示环形进度与剩余时间。
 *
 * 需要 SYSTEM_ALERT_WINDOW 权限。拖动时用原始坐标差直接更新 LayoutParams，
 * 不做任何 DPI 换算（Android 的 WindowManager 坐标本身就是物理像素），
 * 因此不会出现桌面版那种「鼠标移出去老远才动一点点」的问题。
 */
class FloatingBallService : Service(), LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val store = ViewModelStore()
    private val savedStateController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private lateinit var wm: WindowManager
    private var view: ComposeView? = null
    private var params: WindowManager.LayoutParams? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 监听真实显示变化。
     *
     * 为什么需要这个：悬浮球覆盖在别的应用之上，用户在看视频时转横屏，
     * 我们进程的 `Configuration` 完全不会更新 —— `Service.onConfigurationChanged`
     * 也不会被调用。唯一可靠的通知源是 `DisplayManager`。
     */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            scheduleRelayout()
        }
    }

    /**
     * 兜底：本进程 Configuration 变化（例如自己 Activity 旋转、分屏切换）时
     * 也重新落位。Display 回调偶有延迟，两条路径互补。
     */
    private val configCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) = scheduleRelayout()
        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = Unit
    }

    /**
     * 多次回调合并成一次重排：旋转过程中系统会连发多个事件，
     * 立即重排会抢在系统完成尺寸切换前算出旧的边界。
     */
    private fun scheduleRelayout() {
        mainHandler.removeCallbacks(relayoutRunnable)
        mainHandler.postDelayed(relayoutRunnable, 120)
    }

    private val relayoutRunnable = Runnable { runCatching { relayout() } }

    private var state by mutableStateOf(TimerState())
    private var opacity by mutableStateOf(0.9f)
    private var ballSize by mutableStateOf(120)
    private var countdown by mutableStateOf(true)

    /** 是否处于「吸附到边缘、缩略为侧向横条」状态。 */
    private var collapsed by mutableStateOf(false)

    /** 折叠时贴靠的边：-1 左，1 右。 */
    private var collapsedSide by mutableStateOf(-1)

    /**
     * 实时屏幕几何。
     *
     * 关键：悬浮球覆盖在**别的应用**之上。用户在看视频 App 里转横屏时，
     * 我们进程的 `Configuration` 不会跟着变（只有自己的前台 Activity 旋转才会），
     * 所以 `resources.displayMetrics` 会一直停留在旋转前的值 —— 贴边坐标全错，
     * 表现为「横屏时只能上下贴边」「转竖屏后球跑丢」。
     *
     * 必须从当前**显示**（default display）现取，它反映了设备真实方向。
     */
    private fun screenSize(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        val display = currentDisplay()
        if (display != null) {
            @Suppress("DEPRECATION")
            display.getRealMetrics(dm)
        } else {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
        }
        return dm.widthPixels to dm.heightPixels
    }

    private fun currentDisplay(): Display? {
        val displayManager = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        return displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
    }

    /**
     * 状态栏 / 导航栏 / 刘海等系统装饰占用的内缩区域。
     *
     * 悬浮窗用 `FLAG_LAYOUT_NO_LIMITS` 可以画到状态栏下面，但「贴边」应该是
     * 贴到**可用区域**的边，否则球会被状态栏或手势条压住一半。
     */
    private fun safeInsets(): Rect {
        val out = Rect()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Service 上下文不一定是 visual context，某些机型上会抛异常或返回
            // 空数据，失败时退回真实屏幕尺寸。
            val metrics = runCatching {
                val b = wm.currentWindowMetrics.bounds
                val i = wm.currentWindowMetrics.windowInsets
                    .getInsetsIgnoringVisibility(
                        android.view.WindowInsets.Type.systemBars() or
                            android.view.WindowInsets.Type.displayCutout()
                    )
                Rect(i.left, i.top, b.width() - i.right, b.height() - i.bottom)
            }.getOrNull()
            if (metrics != null && metrics.width() > 0 && metrics.height() > 0) {
                return metrics
            }
        }
        @Suppress("DEPRECATION")
        val display = currentDisplay() ?: wm.defaultDisplay
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        display.getRealMetrics(dm)
        // 老系统 / 取不到 insets 时退回整屏
        out.set(0, 0, dm.widthPixels, dm.heightPixels)
        return out
    }

    /**
     * 悬浮窗坐标的**参考系**。
     *
     * `FLAG_LAYOUT_NO_LIMITS` 下 `LayoutParams.x/y` 仍然相对窗口的 parent frame，
     * 而 parent frame 已经是扣掉状态栏/导航栏后的可用区域。也就是说系统已经
     * 帮我们减过一次 insets，再减一次会让球被推到屏幕外（表现为「球跑丢」）。
     *
     * 横屏时 parent 变成 `[128,63][2400,1017]` 这种，所以这里必须按
     * **当前方向**的可用尺寸算，不能沿用竖屏的整屏值。
     */
    private fun layoutBounds(): Rect {
        val (sw, sh) = screenSize()
        val insets = safeInsets()
        val w = insets.width().takeIf { it > 0 } ?: sw
        val h = insets.height().takeIf { it > 0 } ?: sh
        return Rect(0, 0, w, h)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        savedStateController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        startForegroundCompat(buildNotification())
        addBall()

        // 旋转/分屏后重新落位。悬浮球在别人的应用上，本进程 Configuration
        // 不会更新，必须直接监听 Display。
        (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
            ?.registerDisplayListener(displayListener, mainHandler)
        registerComponentCallbacks(configCallbacks)

        val app = applicationContext as PomotroidApp
        scope.launch {
            app.timerEngine.state.collectLatest { state = it }
        }
        scope.launch {
            app.settings.collectLatest { s ->
                opacity = (s.floatingBallOpacity / 100f).coerceIn(0.2f, 1f)
                ballSize = s.floatingBallSize
                countdown = s.dialCountdown
                updateSize()
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        mainHandler.removeCallbacks(relayoutRunnable)
        runCatching {
            (getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager)
                ?.unregisterDisplayListener(displayListener)
        }
        runCatching { unregisterComponentCallbacks(configCallbacks) }
        view?.let { runCatching { wm.removeView(it) } }
        view = null
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        super.onDestroy()
    }

    private fun addBall() {
        val sizePx = dp(ballSize)
        val bounds = layoutBounds()
        val margin = dp(4)
        val p = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 初始位置按可用区域算，横屏启动时也不会偏出去
            x = margin
            y = (bounds.height() / 4)
                .coerceAtMost((bounds.height() - sizePx - margin).coerceAtLeast(margin))
        }
        params = p

        val cv = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@FloatingBallService)
            setViewTreeViewModelStoreOwner(this@FloatingBallService)
            setViewTreeSavedStateRegistryOwner(this@FloatingBallService)
            setContent {
                PomotroidTheme(spec = Themes.Dark) {
                    FloatingBallContent(
                        state = state,
                        opacity = opacity,
                        ballSize = ballSize,
                        countdown = countdown,
                        collapsed = collapsed,
                        collapsedSide = collapsedSide,
                        onTap = { openMain() },
                    )
                }
            }
        }
        attachDrag(cv)
        view = cv
        wm.addView(cv, p)
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
    }

    private fun updateSize() {
        val v = view ?: return
        val p = params ?: return
        if (collapsed) {
            // 折叠态窗口是窄横条，尺寸由 relayout 统一决定
            relayout()
            return
        }
        val px = dp(ballSize)
        if (p.width == px && p.height == px) return
        p.width = px
        p.height = px
        runCatching { wm.updateViewLayout(v, p) }
        // 尺寸变化后可能超出可用区域，重新夹一次
        relayout()
    }

    /**
     * 拖动：记录按下时的窗口坐标与手指原始坐标，移动时用差值直接更新。
     * 不做 DPI 换算，也不做异步查询，因此完全跟手。
     *
     * 松手后只在**靠近边缘**时才吸附折叠；拖到屏幕中间就停在中间，
     * 不能强行靠边——那违背用户预期（用户明确把球拖到中间就是要它待在中间）。
     */
    private fun attachDrag(v: View) {
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var moved = false
        var wasCollapsedOnDown = false
        val longPressTimeout = android.view.ViewConfiguration.getLongPressTimeout().toLong()
        var longPressFired = false
        val longPressRunnable = Runnable {
            if (dragging && !moved) {
                longPressFired = true
                showBallMenu(v)
            }
        }

        v.setOnTouchListener { _, e ->
            val p = params ?: return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = e.rawX
                    downRawY = e.rawY
                    wasCollapsedOnDown = collapsed
                    // 折叠态按下就立刻还原成完整球，拖动全程都是完整球，不会拖着一根细条
                    if (collapsed) expandInPlace()
                    startX = p.x
                    startY = p.y
                    dragging = true
                    moved = false
                    longPressFired = false
                    v.postDelayed(longPressRunnable, longPressTimeout)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return@setOnTouchListener false
                    val dx = e.rawX - downRawX
                    val dy = e.rawY - downRawY
                    if (!moved && (kotlin.math.abs(dx) > 8f || kotlin.math.abs(dy) > 8f)) {
                        moved = true
                        v.removeCallbacks(longPressRunnable)
                    }
                    if (moved) {
                        p.x = startX + dx.toInt()
                        p.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(v, p) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPressRunnable)
                    dragging = false
                    if (longPressFired) {
                        // 长按已弹菜单，这次抬手不再当作点击
                        longPressFired = false
                        return@setOnTouchListener true
                    }
                    if (!moved) {
                        // 折叠状态下点击 → 只展开，不打开主界面
                        if (wasCollapsedOnDown) {
                            expand()
                        } else {
                            v.performClick()
                        }
                    } else {
                        settleAfterDrag()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPressRunnable)
                    dragging = false
                    true
                }
                else -> false
            }
        }
        v.setOnClickListener { openMain() }
    }

    /**
     * 长按悬浮球弹出的功能菜单。
     *
     * 悬浮窗内不能使用 Dialog（会因 window token 类型不匹配崩溃），
     * 因此用 PopupWindow 承载。
     */
    private fun showBallMenu(anchor: View) {
        val app = applicationContext as? PomotroidApp ?: return
        val items = mutableListOf<Pair<String, () -> Unit>>()

        // 开始 / 暂停 / 继续 —— 最高频
        val snap = app.timerEngine.state.value
        val toggleLabel = when {
            snap.isRunning -> "暂停计时"
            snap.isPaused -> "继续计时"
            else -> if (snap.roundType == RoundType.WORK) "开始专注" else "开始休息"
        }
        items += toggleLabel to {
            if (snap.isRunning) app.timerEngine.pause() else app.timerEngine.start()
        }

        // 跳过当前阶段
        items += "跳过本轮" to { app.timerEngine.skip() }
        // 重置当前阶段
        items += "重置本轮" to { app.timerEngine.reset() }
        // 打开主界面
        items += "打开主界面" to { openMain() }
        // 历史统计
        items += "历史统计" to {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_STATS)
                }
            )
        }
        // 设置
        items += "设置" to {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_SETTINGS)
                }
            )
        }
        // 关闭悬浮球
        items += "关闭悬浮球" to {
            kotlinx.coroutines.runBlocking {
                app.settingsStore.setBool("floating_ball_enabled", false)
            }
            stopSelf()
        }

        showPopup(anchor, items)
    }

    private fun showPopup(anchor: View, items: List<Pair<String, () -> Unit>>) {
        val palette = com.splode.pomotroid.ui.theme.Themes.Dark.colors
        val bgArgb = palette.background.toArgb()
        val fgArgb = palette.foreground.toArgb()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(bgArgb)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }

        val popup = android.widget.PopupWindow(
            container,
            dp(196),
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            true,
        ).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
            )
            elevation = dp(10).toFloat()
        }

        items.forEach { (label, action) ->
            val row = android.widget.TextView(this).apply {
                text = label
                setTextColor(fgArgb)
                textSize = 14f
                setPadding(dp(14), dp(11), dp(14), dp(11))
                isClickable = true
                setOnClickListener {
                    popup.dismiss()
                    runCatching { action() }
                }
            }
            val rippleColor = android.content.res.ColorStateList.valueOf(0x33FFFFFF)
            row.background = android.graphics.drawable.RippleDrawable(rippleColor, null, null)
            container.addView(row)
        }

        // 弹在球旁边，避免超出屏幕
        val (screenW, screenH) = screenSize()
        val loc = IntArray(2)
        anchor.getLocationOnScreen(loc)
        val pw = dp(196)
        val x = if (loc[0] + anchor.width + pw + dp(8) < screenW) {
            loc[0] + anchor.width + dp(8)
        } else {
            (loc[0] - pw - dp(8)).coerceAtLeast(0)
        }
        val y = loc[1].coerceIn(0, (screenH - dp(220)).coerceAtLeast(0))
        runCatching { popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y) }
    }

    /** 折叠横条的宽度（dp）。 */
    private val collapsedBarWidthDp = 16

    /**
     * 松手后的落位：
     * - 球心落在屏幕左右各 15% 的「吸附区」内 → 缩略为该侧的竖向横条；
     * - 否则完全留在屏幕内，保持用户拖到的位置。
     *
     * 坐标一律基于**当前方向的可用区域**（[layoutBounds]），因此横竖屏切换后
     * 仍然贴到当前方向的正确边上。
     */
    private fun settleAfterDrag() {
        val v = view ?: return
        val p = params ?: return
        val bounds = layoutBounds()
        val sizePx = dp(ballSize)
        val margin = dp(4)

        // 纵向始终夹在可用区域内，避免拖出可视区或被状态栏压住
        p.y = p.y.coerceIn(
            margin,
            (bounds.bottom - sizePx - margin).coerceAtLeast(margin),
        )

        val centerX = p.x + p.width / 2
        val edgeZone = (bounds.width() * 0.15f).toInt()

        when {
            centerX < edgeZone -> collapseTo(-1)
            centerX > bounds.width() - edgeZone -> collapseTo(1)
            else -> {
                // 中间区域：完全可见，不折叠
                p.width = sizePx
                p.height = sizePx
                p.x = p.x.coerceIn(
                    margin,
                    (bounds.width() - sizePx - margin).coerceAtLeast(margin),
                )
                collapsed = false
                runCatching { wm.updateViewLayout(v, p) }
            }
        }
    }

    /**
     * 缩略为贴边的竖向横条：窗口本身变成窄条（不是把圆裁掉一半），
     * 因此不会出现「半球只显示一半时间」的畸形效果。
     */
    private fun collapseTo(side: Int) {
        val v = view ?: return
        val p = params ?: return
        val bounds = layoutBounds()
        val sizePx = dp(ballSize)
        val barW = dp(collapsedBarWidthDp)
        val margin = dp(4)

        // 横屏时可用高度只有竖屏的一半左右，球本身可能比它高，
        // 这里把横条高度夹进可用区域，避免上下被裁掉。
        val barH = sizePx.coerceAtMost((bounds.height() - margin * 2).coerceAtLeast(dp(48)))

        p.width = barW
        p.height = barH
        p.y = p.y.coerceIn(
            margin,
            (bounds.height() - barH - margin).coerceAtLeast(margin),
        )
        p.x = if (side < 0) 0 else bounds.width() - barW
        collapsedSide = side
        collapsed = true
        runCatching { wm.updateViewLayout(v, p) }
    }

    /** 拖动开始时把折叠横条就地还原成完整球（保持球心位置，避免跳动）。 */
    private fun expandInPlace() {
        val v = view ?: return
        val p = params ?: return
        val sizePx = dp(ballSize)
        val barW = dp(collapsedBarWidthDp)
        // 让球心落在横条中心，避免展开瞬间跳动
        p.x = p.x + (barW - sizePx) / 2
        p.width = sizePx
        p.height = sizePx
        collapsed = false
        runCatching { wm.updateViewLayout(v, p) }
    }

    /** 从折叠状态展开到屏幕内。 */
    private fun expand() {
        val v = view ?: return
        val p = params ?: return
        val bounds = layoutBounds()
        val sizePx = dp(ballSize)
        val margin = dp(8)

        val wasLeft = collapsedSide < 0
        p.width = sizePx
        p.height = sizePx
        p.x = if (wasLeft) margin else bounds.width() - sizePx - margin
        collapsed = false
        runCatching { wm.updateViewLayout(v, p) }
    }

    /**
     * 屏幕方向/尺寸变化后重新落位。
     *
     * 悬浮球是覆盖在别人应用上的，用户在看视频时转横屏我们收不到任何回调
     * （本进程 Configuration 不变），因此主要靠 [DisplayListener] 触发。
     * 这里保证：
     * - 折叠态永远重新贴到**当前**方向的正确边（横屏也能左右贴边）；
     * - 展开态夹回可用区域内，不会跑到屏幕外而「消失」。
     */
    private fun relayout() {
        val v = view ?: return
        val p = params ?: return
        val bounds = layoutBounds()
        val sizePx = dp(ballSize)
        val margin = dp(4)

        if (collapsed) {
            val barW = dp(collapsedBarWidthDp)
            // 横屏可用高度变矮时同样要夹，否则横条会伸出上下边界
            val barH = sizePx.coerceAtMost(
                (bounds.height() - margin * 2).coerceAtLeast(dp(48))
            )
            p.width = barW
            p.height = barH
            p.x = if (collapsedSide < 0) 0 else bounds.width() - barW
            p.y = p.y.coerceIn(
                margin,
                (bounds.height() - barH - margin).coerceAtLeast(margin),
            )
        } else {
            p.width = sizePx
            p.height = sizePx
            // 球宽度可能因方向变化而改变，先夹回再用「贴边优先」逻辑复位
            p.x = p.x.coerceIn(
                margin,
                (bounds.width() - sizePx - margin).coerceAtLeast(margin),
            )
            p.y = p.y.coerceIn(
                margin,
                (bounds.height() - sizePx - margin).coerceAtLeast(margin),
            )
        }
        runCatching { wm.updateViewLayout(v, p) }
    }

    private fun openMain() {
        val i = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        startActivity(i)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, PomotroidApp.CHANNEL_FLOATING)
            .setContentTitle("悬浮球运行中")
            .setContentText("点击回到 Pomotroid")
            .setSmallIcon(R.drawable.ic_stat_timer)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val NOTIF_ID = 2002

        fun start(context: Context) {
            val i = Intent(context, FloatingBallService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingBallService::class.java))
        }
    }
}

@Composable
private fun FloatingBallContent(
    state: TimerState,
    opacity: Float,
    ballSize: Int,
    countdown: Boolean,
    collapsed: Boolean,
    collapsedSide: Int,
    onTap: () -> Unit,
) {
    val accent = when (state.roundType) {
        RoundType.WORK -> Color(0xFFE4573D)
        RoundType.SHORT_BREAK -> Color(0xFF4A9E8F)
        RoundType.LONG_BREAK -> Color(0xFF5B8FC7)
    }

    // 与主界面表盘保持一致：倒计时模式下弧从满到空，否则从空到满。
    val ringProgress = if (countdown) 1f - state.progress else state.progress

    if (collapsed) {
        // 折叠态：贴边竖向横条，只表达「状态色 + 进度」，不显示时间文字
        val barShape = if (collapsedSide < 0) {
            RoundedCornerShape(topEnd = 8.dp, bottomEnd = 8.dp)
        } else {
            RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp)
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(barShape)
                .background(Color(0xFF1C1C1E).copy(alpha = opacity)),
            contentAlignment = Alignment.Center,
        ) {
            // 竖向进度条：从底部向上填充，直观表达剩余/已用进度
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(ringProgress.coerceIn(0f, 1f))
                    .align(Alignment.BottomCenter)
                    .background(accent.copy(alpha = 0.85f)),
            )
        }
        return
    }

    val timeText = "%02d:%02d".format(state.remainingSecs / 60, state.remainingSecs % 60)

    // 环尺寸跟随窗口尺寸，留出一点内边距避免描边被裁切
    val ringSize = (ballSize - 8).coerceAtLeast(40).dp
    val stroke = (ballSize * 0.06f).coerceIn(2f, 8f).dp

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(CircleShape)
            .background(Color(0xFF1C1C1E).copy(alpha = opacity)),
        contentAlignment = Alignment.Center,
    ) {
        TimerRing(
            progress = ringProgress,
            timeText = timeText,
            label = "",
            accent = accent,
            size = ringSize,
            strokeWidth = stroke,
        )
    }
}
