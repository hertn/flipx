package app.flipx

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {
    companion object {
        private const val PAIR_REQUEST = 7
        private const val MAX_ATTEMPTS = 4
        private const val CLIENT_NAME = "FlipX"
        private const val PAIR_TEXT = "Pair with your camera\n\n1. On the camera, open the Bluetooth settings and choose Pairing Registration.\n" +
            "2. Tap here and pick the camera.\n\nIf Fujifilm's app is connected to the camera, on this phone or another one, close it first."
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
    private val perms = if (Build.VERSION.SDK_INT >= 31)
        listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION)
    else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    private var askedPerms = false
    @Volatile private var wifiWait: LinkedBlockingQueue<Any>? = null
    @Volatile private var session = 0
    private var wifiCb: ConnectivityManager.NetworkCallback? = null
    private val cm by lazy { getSystemService(ConnectivityManager::class.java) }
    private val ble by lazy { Ble(this, ::log) }
    private val ui = Handler(Looper.getMainLooper())
    private val cmd = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("p", MODE_PRIVATE) }
    private lateinit var img: ImageView
    private lateinit var picWrap: FrameLayout // the picture and its focus box
    private lateinit var rootView: FrameLayout
    /** Extra turn (degrees, 0 or ±90) for text and controls when the phone is upright; the screen itself stays landscape. */
    private var turn = 0
    private var forcedOrientation: Int? = null
    private val tilt by lazy {
        object : android.view.OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) { if (forcedOrientation == null) onTilt(o) }
        }
    }
    private lateinit var ambient: ImageView
    private lateinit var side: LinearLayout
    private lateinit var status: TextView
    private lateinit var count: TextView
    private lateinit var flash: View
    private lateinit var thumb: ImageView
    private lateinit var viewer: FrameLayout
    private lateinit var viewerImg: ImageView
    private lateinit var viewerCount: TextView
    private var viewerIndex = 0
    private lateinit var timerBtn: TextView
    private lateinit var rail: LinearLayout
    private lateinit var pickerBox: FrameLayout
    private lateinit var picker: android.widget.ScrollView
    private lateinit var pickerList: LinearLayout
    private var pickerIndex = -1
    private lateinit var focusBox: View
    private lateinit var info: TextView
    private var picked: Setting? = null
    /** Camera focus grid from property 0xD17C: aspect w, aspect h, columns, rows. */
    @Volatile private var grid: IntArray? = null
    @Volatile private var focusLocked = false

    /** One camera setting. [stepOp] != 0: Fuji's step command is the fallback when setting the value directly is refused. */
    private class Setting(val name: String, val prop: Int, val stepOp: Int, val fmt: (Int) -> String, val about: (Int) -> String? = { null }) {
        @Volatile var value = Int.MIN_VALUE
        @Volatile var type = 6
        @Volatile var list = emptyList<Int>()
        @Volatile var busy = false
        lateinit var valueView: TextView
        lateinit var row: View
        fun text() = if (value == NO_EV) "M mode" else if (value == Int.MIN_VALUE || value == -1 && prop != 0xD02A && prop != 0xD240) "–" else fmt(value)
    }

    private val settings = listOf(
        Setting("Aperture", 0x5007, 0x902D, { if (it <= 0) "–" else "f/" + trim(it / 100.0) }),
        Setting("ISO", 0xD02A, 0, { if (it == -1 || it and 0x80000000.toInt() != 0) "Auto" else "${it and 0xFFFFFF}" },
            { if (it == -1 || it and 0x80000000.toInt() != 0) "Camera picks, up to ${(it and 0xFFFFFF).takeIf { m -> m in 1..99999 } ?: "its limit"}" else null }),
        // read-only: the X-T3 doesn't let the phone change shutter speed (XApp can't either)
        // shortcut: units guessed from logs (0x2710 seen in A mode = 1/100 s), check against the camera if it looks off
        Setting("Shutter", 0xD240, 0, { val us = it and 0x7FFFFFFF; if (it == -1) "Auto" else if (us <= 0) "–" else shutterText(us / 1e6) }),
        Setting("Exposure", 0x5010, 0x902E, { val ev = Math.round(it.toShort() / 1000.0 * 3) / 3.0; if (ev == 0.0) "±0" else "%+.1f".format(Locale.US, ev) }),
        Setting("WB", 0x5005, 0, { WB[it]?.first ?: Fuji.hex(it) }, { WB[it]?.second }),
        Setting("Film", 0xD001, 0, { FILMS[it]?.first ?: Fuji.hex(it) }, { FILMS[it]?.second }),
    )
    private lateinit var shutterBtn: View
    @Volatile private var fuji: Fuji? = null
    private var countdown = 0
    private val timers = intArrayOf(0, 3, 10)
    private val logFile by lazy { File(getExternalFilesDir(null), "log.txt") }
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun log(s: String) {
        Log.d("FlipX", s)
        runCatching { logFile.appendText("${stamp.format(Date())} $s\n") }
    }

    private fun pill(text: String, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
        setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
        background = GradientDrawable().apply { cornerRadius = dp(22f).toFloat(); setColor(0x66000000) }
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        rootView = root

        // the live picture, heavily blurred and dimmed, fills the space around it instead of flat black
        ambient = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setColorFilter(0x9E000000.toInt(), android.graphics.PorterDuff.Mode.SRC_ATOP) }
        root.addView(ambient, FrameLayout.LayoutParams(-1, -1))
        img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER // always the camera's whole frame, never cropped
        }
        picWrap = FrameLayout(this).apply { addView(img, FrameLayout.LayoutParams(-1, -1)) }
        root.addView(picWrap, FrameLayout.LayoutParams(-1, -1, Gravity.START or Gravity.CENTER_VERTICAL))
        // drag the box around (snaps to the camera's grid); the camera focuses where the finger lifts
        img.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { dragging = false; tapFocus(e.x, e.y, send = false) }
                android.view.MotionEvent.ACTION_MOVE -> if (dragging) tapFocus(e.x, e.y, send = false)
                android.view.MotionEvent.ACTION_UP -> if (dragging) tapFocus(e.x, e.y, send = true)
                android.view.MotionEvent.ACTION_CANCEL -> dragging = false
            }
            true
        }

        focusBox = View(this).apply {
            background = GradientDrawable().apply { setStroke(dp(2f), Color.WHITE); setColor(Color.TRANSPARENT) }
            visibility = View.GONE
        }
        picWrap.addView(focusBox, FrameLayout.LayoutParams(0, 0))
        info = TextView(this).apply { setTextColor(0xFF9A9A9A.toInt()); textSize = 12f; setShadowLayer(6f, 0f, 0f, Color.BLACK); visibility = View.GONE } // user doesn't want shots left
        root.addView(info, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.TOP).apply { setMargins(dp(20f), dp(10f), 0, 0) })

        flash = View(this).apply { setBackgroundColor(Color.WHITE); alpha = 0f }
        root.addView(flash, FrameLayout.LayoutParams(-1, -1))

        count = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 160f; gravity = Gravity.CENTER
            setShadowLayer(24f, 0f, 0f, Color.BLACK); visibility = View.GONE
        }
        root.addView(count, FrameLayout.LayoutParams(-1, -1))

        status = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
            setPadding(dp(24f), dp(18f), dp(24f), dp(18f))
            background = GradientDrawable().apply { cornerRadius = dp(18f).toFloat(); setColor(0xCC1C1C1E.toInt()) }
            setOnClickListener { askedPerms = false; if (paired() || !hasPerms()) connect() else pair() }
            setOnLongClickListener { pair(); true }
        }
        root.addView(status, FrameLayout.LayoutParams(dp(420f), -2, Gravity.CENTER))

        shutterBtn = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(5f), 0xFF8E8E93.toInt())
            }
            setOnClickListener { pressShutter() }
        }
        // right column, like a phone camera: menu on top, shutter, last photo underneath
        timerBtn = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 15f; gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x33FFFFFF) }
            contentDescription = "More controls"
            setOnClickListener { toggleMenu() }
        }
        thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply { cornerRadius = dp(10f).toFloat(); setColor(0xFF1C1C1E.toInt()); setStroke(dp(2f), 0x99FFFFFF.toInt()) }
            clipToOutline = true; setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
            contentDescription = "Photos on the camera"
            setOnClickListener { openGallery() }
        }
        side = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(timerBtn, LinearLayout.LayoutParams(dp(52f), dp(52f)))
            addView(shutterBtn, LinearLayout.LayoutParams(dp(84f), dp(84f)).apply { setMargins(0, dp(40f), 0, dp(40f)) })
            addView(thumb, LinearLayout.LayoutParams(dp(60f), dp(60f)))
        }
        root.addView(side, FrameLayout.LayoutParams(dp(100f), -2, Gravity.START or Gravity.CENTER_VERTICAL))
        lastShot()?.let { showThumb(it) }

        menu = buildMenu()
        checkUpdate(true)
        root.addView(menu, FrameLayout.LayoutParams(dp(230f), -2, Gravity.END or Gravity.TOP).apply { setMargins(0, dp(40f), dp(122f), 0) })

        viewer = buildViewer()
        root.addView(viewer, FrameLayout.LayoutParams(-1, -1))

        // left column: the settings, in the black space beside the 3:2 picture
        rail = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
        settings.forEach { st ->
            val label = TextView(this).apply { text = st.name; setTextColor(0xFF9A9A9A.toInt()); textSize = 12f }
            st.valueView = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
            st.row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; minimumHeight = dp(46f)
                setPadding(dp(12f), dp(3f), dp(8f), dp(3f))
                background = GradientDrawable().apply { cornerRadius = dp(12f).toFloat(); setColor(Color.TRANSPARENT) }
                contentDescription = st.name
                addView(label); addView(st.valueView)
                if (st.prop != 0xD240) setOnClickListener { pick(st) } // shutter is read-only: nothing to open
            }
            rail.addView(st.row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2f) })
        }
        root.addView(rail, FrameLayout.LayoutParams(RAIL - dp(8f), -1, Gravity.START or Gravity.CENTER_VERTICAL))

        // the value picker opens beside the setting: a vertical list, the row in the centre band is applied when it settles
        pickerList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        picker = object : android.widget.ScrollView(this) {
            override fun onScrollChanged(l: Int, t: Int, ol: Int, ot: Int) { super.onScrollChanged(l, t, ol, ot); highlight(); settleLater() }
            override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
                super.onSizeChanged(w, h, ow, oh); pickerList.setPadding(0, h / 2 - ROW / 2, 0, h / 2 - ROW / 2)
            }
        }.apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(pickerList, FrameLayout.LayoutParams(-1, -2)) }
        pickerBox = FrameLayout(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(0xE6141414.toInt()) }
            addView(View(context).apply { // centre band
                background = GradientDrawable().apply { cornerRadius = dp(10f).toFloat(); setColor(0x33FFFFFF); setStroke(dp(1f), 0x66FFFFFF) }
            }, FrameLayout.LayoutParams(-1, ROW, Gravity.CENTER_VERTICAL).apply { setMargins(dp(6f), 0, dp(6f), 0) })
            addView(picker, FrameLayout.LayoutParams(-1, -1))
        }
        root.addView(pickerBox, FrameLayout.LayoutParams(dp(250f), -1, Gravity.START or Gravity.CENTER_VERTICAL))

        // Android doesn't re-lay out the app when the phone flips 180°, so measure the cutout on every layout and display change
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placeViews(root) }
        getSystemService(android.hardware.display.DisplayManager::class.java).registerDisplayListener(object : android.hardware.display.DisplayManager.DisplayListener {
            override fun onDisplayChanged(id: Int) { root.post { placeViews(root) } }
            override fun onDisplayAdded(id: Int) {}
            override fun onDisplayRemoved(id: Int) {}
        }, ui)
        setContentView(root)
        setTimer(prefs.getInt("timer", 0))
    }

    private val ROW get() = dp(56f)

    private val RAIL get() = dp(112f)

    /** Rail | full-height 3:2 picture | shutter column, kept clear of the camera cutout on whichever side it is. */
    private fun placeViews(root: FrameLayout) {
        val w = root.width; val h = root.height
        if (w == 0 || h == 0) return
        var cl = 0; var cr = 0
        val at = IntArray(2).also { root.getLocationOnScreen(it) }
        @Suppress("DEPRECATION")
        val rects = if (Build.VERSION.SDK_INT >= 29) windowManager.defaultDisplay.cutout?.boundingRects?.onEach { it.offset(-at[0], -at[1]) }
            else root.rootWindowInsets?.displayCutout?.boundingRects
        rects?.forEach { c ->
            if (c.right <= 0 || c.left >= w || c.bottom <= 0 || c.top >= h) return@forEach
            if (c.centerX() < w / 2) cl = maxOf(cl, c.right) else cr = maxOf(cr, w - c.left)
        }
        val pw = minOf(h * 3 / 2, w - cl - cr - RAIL - dp(96f)); val ph = pw * 2 / 3
        // upright, the settings belong at the viewer's top and the buttons at the bottom; turned +90 the viewer's top is the screen's right
        val swap = turn == 90
        val sideW = w - cl - cr - RAIL - pw
        val railX = if (swap) w - cr - RAIL else cl // left edge of the settings strip
        val picX = if (swap) cl + sideW else cl + RAIL
        val sideX = if (swap) cl else picX + pw
        var changed = false
        // left/right margins, not start/end: start/end set after the first layout are never re-resolved
        fun set(v: View, width: Int = (v.layoutParams as FrameLayout.LayoutParams).width, height: Int = v.layoutParams.height, left: Int = 0, right: Int = 0) {
            val p = v.layoutParams as FrameLayout.LayoutParams
            if (p.width == width && p.height == height && p.leftMargin == left && p.rightMargin == right) return
            p.width = width; p.height = height; p.leftMargin = left; p.rightMargin = right; p.marginStart = left; p.marginEnd = right
            v.layoutParams = p; changed = true
        }
        val up = turn != 0
        val areaX = picX + pw / 2 // centre of the picture area
        // upright: views are laid out at their turned size, then rotated about their centre into place
        set(picWrap, pw, ph, left = picX)
        // the box never changes; the phone faces the subject, so turning the rig 90° turns the subject 180° on screen
        val picTurn = if (up) 180f else 0f
        if (picWrap.rotation != picTurn) picWrap.animate().rotation(picTurn).setDuration(250).start()
        val railW = RAIL - dp(8f); val railH = h - dp(16f)
        if (up) set(rail, railH, railW, left = railX + dp(8f) + railW / 2 - railH / 2) else set(rail, railW, railH, left = railX + dp(8f))
        if (railUp != up) { railUp = up; arrangeRail(up) }
        set(info, left = cl + dp(20f))
        val pk = minOf(dp(320f), pw - dp(24f))
        if (up) set(pickerBox, minOf(dp(210f), ph - dp(40f)), pk, left = areaX - minOf(dp(210f), ph - dp(40f)) / 2) else set(pickerBox, dp(250f), h - dp(52f), left = picX)
        set(side, sideW, left = sideX)
        val mp = menu.layoutParams as FrameLayout.LayoutParams
        val mg = if (up) Gravity.START or Gravity.CENTER_VERTICAL else Gravity.END or Gravity.TOP
        if (mp.gravity != mg) { mp.gravity = mg; mp.topMargin = if (up) 0 else dp(40f); changed = true }
        if (up) set(menu, left = areaX - menu.layoutParams.width / 2) else set(menu, right = w - picX - pw + dp(8f))
        set(status, if (up) minOf(dp(420f), ph - dp(40f)) else dp(420f))
        for (v in listOf(rail, pickerBox, menu, status, count, timerBtn, thumb)) if (v.rotation != turn.toFloat()) v.animate().rotation(turn.toFloat()).setDuration(250).start()
        if (changed) root.requestLayout()
    }

    private var railUp = false

    /** Landscape: one column of settings. Upright: the rail is a short strip, so two rows of three, one line per value. */
    private fun arrangeRail(up: Boolean) {
        rail.removeAllViews()
        settings.forEach { (it.row.parent as? android.view.ViewGroup)?.removeView(it.row); it.valueView.maxLines = if (up) 1 else 2 }
        if (!up) { settings.forEach { rail.addView(it.row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2f) }) }; return }
        settings.chunked(3).forEach { three ->
            rail.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                three.forEach { addView(it.row, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(2f) }) }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2f) })
        }
    }

    /** Phone angle from the motion sensor -> extra turn for the picture and controls (Android itself only flips landscape 180°). */
    private fun onTilt(o: Int) {
        if (o == android.view.OrientationEventListener.ORIENTATION_UNKNOWN) return // lying flat: keep the current turn
        val q = ((o + 45) / 90 % 4) * 90
        val off = Math.abs(((o - q + 540) % 360) - 180)
        if (off > 30) return // near a diagonal: wait until it clearly settles (stops flicker)
        @Suppress("DEPRECATION")
        val screen = windowManager.defaultDisplay.rotation * 90
        var t = ((360 - q) % 360 - screen + 540) % 360 - 180 // -180..179; user confirmed the text direction this gives
        if (t == -180 || t == 180) t = 0 // upside-down landscape: Android flips the screen itself
        if (t != turn) { turn = t; log("turn $t (sensor $o, screen $screen)"); placeViews(rootView) }
    }

    private fun pick(st: Setting) {
        picked = if (picked === st) null else st
        settings.forEach { (it.row.background as GradientDrawable).setColor(if (it === picked) 0xFF2C2C2E.toInt() else Color.TRANSPARENT) }
        pickerBox.visibility = if (picked == null) View.GONE else View.VISIBLE
        if (picked == null) return
        if (st.prop == 0x5007 && !aperturesRead) { readApertures(st); return }
        fillPicker(st)
    }

    private fun fillPicker(st: Setting) {
        pickerList.removeAllViews()
        if (st.list.size <= 1 || st.value == NO_EV) {
            pickerList.addView(TextView(this).apply {
                text = if (st.prop == 0x5010) "The camera doesn't share exposure compensation in M mode. Set shutter speed or aperture to A."
                    else if (st.prop == 0x5007) "Turn the lens aperture ring to A to set it from the phone." else "The camera doesn't let the phone change this."
                setTextColor(Color.WHITE); textSize = 15f; setPadding(dp(16f), 0, dp(16f), 0)
            }, LinearLayout.LayoutParams(-1, -2))
            return
        }
        st.list.forEachIndexed { i, v ->
            pickerList.addView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18f), 0, dp(12f), 0)
                addView(TextView(context).apply { text = st.fmt(v); setTextColor(if (i == nearest(st.list, st.value)) 0xFFFFD60A.toInt() else Color.WHITE); textSize = 17f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                st.about(v)?.let { a -> addView(TextView(context).apply { text = a; setTextColor(0xFFA8A8A8.toInt()); textSize = 12f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }) }
                setOnClickListener { pickerIndex = i; apply(st, v); pick(st) } // tap = set it and close
            }, LinearLayout.LayoutParams(-1, ROW))
        }
        picker.post { centreOn(st) }
    }

    /** Scrolls the picker to the camera's current value without applying anything. */
    private fun centreOn(st: Setting) {
        val i = nearest(st.list, st.value).takeIf { it >= 0 } ?: 0
        pickerIndex = i
        picker.scrollTo(0, i * ROW)
        highlight()
    }

    private fun nearest(list: List<Int>, v: Int): Int {
        if (v == Int.MIN_VALUE || list.isEmpty()) return -1
        list.indexOf(v).let { if (it >= 0) return it }
        if (v == -1 || v and 0x80000000.toInt() != 0) return list.indexOfFirst { it == -1 || it and 0x80000000.toInt() != 0 } // ISO auto variants
        return list.indices.minByOrNull { Math.abs(list[it].toLong() - v) }!!
    }

    private fun highlight() {
        val c = Math.round(picker.scrollY / ROW.toFloat())
        for (i in 0 until pickerList.childCount) pickerList.getChildAt(i).alpha = if (i == c) 1f else 0.45f
    }

    private val settle = Runnable {
        val st = picked ?: return@Runnable
        if (st.list.size <= 1) return@Runnable
        val i = Math.round(picker.scrollY / ROW.toFloat()).coerceIn(0, st.list.size - 1)
        if (picker.scrollY != i * ROW) { picker.smoothScrollTo(0, i * ROW); return@Runnable } // snap, then settle again
        // scrolling only browses; a tap on a row sets it
    }

    private fun settleLater() { ui.removeCallbacks(settle); ui.postDelayed(settle, 300) }

    private fun showSetting(st: Setting) = ui.post { st.valueView.text = st.text() }

    /**
     * Sets one value and confirms it by reading it back. Direct set first; for aperture and exposure, if the camera
     * refuses that, Fuji's step command one notch at a time, re-reading after each, until it lands or stops moving.
     */
    /** A held tap-focus (half-press) makes the camera ignore aperture, film and other changes: let go first. */
    private fun releaseFocus(f: Fuji) {
        if (!focusLocked) return
        runCatching { log("focus release for a setting: ${Fuji.hex(f.unfocus())}") }
        focusLocked = false; ui.post { focusBox.visibility = View.GONE }
    }

    private fun apply(st: Setting, target: Int) {
        val f = fuji ?: return
        st.busy = true
        // show the tapped value at once (dimmed) so a slow link doesn't look like nothing happened
        ui.post { st.valueView.text = st.fmt(target); st.valueView.alpha = 0.5f }
        cmd.execute {
            try {
                releaseFocus(f)
                var now = real(f, st)
                if (now == Int.MIN_VALUE || now == NO_EV) { log("${st.name}: camera reports no value, not stepping"); return@execute }
                if (st.stepOp == 0) {
                    log("set ${st.name} ${Fuji.hex(target)}: ${Fuji.hex(f.setValue(st.prop, st.type, target))}")
                    Thread.sleep(150)
                    now = real(f, st)
                } else {
                    // aperture and EV only really change with Fuji's step command, one notch at a time
                    var n = 0
                    while (now != target && n++ < 40) {
                        val up = now < target
                        f.step(st.stepOp, up)
                        Thread.sleep(150)
                        val next = real(f, st)
                        if (next == now) { log("${st.name} stopped at ${Fuji.hex(now)}"); break } // lens or camera limit
                        now = next
                        if (up == now > target) break // went past: the camera's notches don't hit the target exactly
                    }
                }
                log("${st.name} now ${Fuji.hex(now)} (wanted ${Fuji.hex(target)})")
                st.value = now
                showSetting(st)
                ui.post { if (picked === st && now != target) centreOn(st) }
            } catch (e: Exception) { log("setting failed: $e") } finally {
                st.busy = false
                ui.post { st.valueView.alpha = 1f }
                showSetting(st) // the camera's real value, also when the change failed
            }
        }
    }

    /** The value the camera is really using, from its status list. EV is signed 16-bit there. */
    private fun real(f: Fuji, st: Setting, map: Map<Int, Int> = f.events()): Int {
        if (st.prop == 0x5010 && map.isNotEmpty() && map[0x5010] == null) return NO_EV // M mode: camera leaves EV out
        val v = map[st.prop] ?: return st.value
        return if (st.prop == 0x5010) v.toShort().toInt() else v
    }

    @Volatile private var aperturesRead = false

    /** Finds the f-stops this lens offers: steps to the widest, then up to the narrowest, then back. */
    private fun readApertures(st: Setting) {
        val f = fuji ?: return
        pickerList.removeAllViews()
        pickerList.addView(TextView(this).apply { text = "Reading the lens…"; setTextColor(Color.WHITE); textSize = 15f; setPadding(dp(16f), 0, 0, 0) })
        cmd.execute {
            releaseFocus(f)
            runCatching {
                val start = real(f, st)
                var v = start
                fun stepTo(up: Boolean): Boolean { f.step(st.stepOp, up); Thread.sleep(150); val n = real(f, st); val moved = n != v; v = n; return moved }
                var guard = 0
                while (guard++ < 30 && stepTo(false)) Unit
                val found = mutableListOf(v)
                guard = 0
                while (guard++ < 40 && stepTo(true)) found += v
                log("lens apertures: ${found.joinToString { trim(it / 100.0) }}")
                st.list = found.distinct()
                aperturesRead = st.list.size > 1
                // back to where it was
                guard = 0
                while (v != start && guard++ < 40 && stepTo(v < start)) Unit
                st.value = v; showSetting(st)
            }.onFailure { log("reading apertures failed: $it") }
            ui.post { if (picked === st) fillPicker(st) }
        }
    }

    /** Reads the settings and focus grid once connected. */
    private fun loadSettings(f: Fuji) {
        // the camera's 0xD212 status list stays stale after a change, so values are read directly (see refreshSettings)
        aperturesRead = false
        val status = f.events(dump = true)
        settings.forEach { st ->
            val d = if (st.prop == 0xD240) null else f.desc(st.prop) // read-only, and the camera answers its desc with nothing
            if (d != null) st.type = d.type
            st.value = if (st.prop == 0xD240 && status[0xD240] == null) f.getInt(0xD240).let { if (it == Int.MIN_VALUE) -1 else it } else real(f, st, status) // A mode: not in the list; direct read gives the bare auto flag
            st.list = when (st.prop) {
                0x5007, 0xD240 -> listOf(st.value)
                0xD02A -> listOf(if (st.value and 0x80000000.toInt() != 0) st.value else -1) + ISO_LIST
                0x5010 -> EV_LIST
                0x5005 -> WB.keys.toList()
                else -> FILMS.keys.toList()
            }
            log("${st.name} = ${Fuji.hex(st.value)}")
            showSetting(st)
        }
        log("WB shift ${Fuji.hex(f.getInt(0xD00B))} ${Fuji.hex(f.getInt(0xD00C))}")
        val d = f.desc(0xD17C)
        val cur = d?.current ?: f.getInt(0xD17C)
        log("focus point ${Fuji.hex(cur)}")
        // shortcut: X-T3 has no full desc for 0xD17C here; assume its 13x9 grid (117 points) when the camera gives no size
        val max = d?.max?.takeIf { it and 0xff > 0 } ?: 0x0D09
        // shortcut: aspect 3:2 assumed when the camera doesn't say (X-T3 reports 0 here)
        val asp = if (cur != -1 && cur ushr 24 != 0) cur ushr 16 else 0x0302
        grid = intArrayOf(asp ushr 8 and 0xff, asp and 0xff, max ushr 8 and 0xff, max and 0xff)
        log("shutter (0xD240) ${Fuji.hex(f.getInt(0xD240))}, battery ${Fuji.hex(f.getInt(0x5001))}, shots left ${f.getInt(0xD229)}")
        showInfo(f)
        log("focus grid ${grid?.joinToString()}")
    }

    /** Tap on the picture: focus there (XApp's S1 lock on the tapped grid cell). Tap again to move it. */
    private var dragging = false

    private fun tapFocus(x: Float, y: Float, send: Boolean) {
        val f = fuji ?: return
        val g = grid ?: return
        val d = img.drawable ?: return
        val r = android.graphics.RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        img.imageMatrix.mapRect(r)
        if (!dragging) { if (!r.contains(x, y)) return; dragging = true } // a touch must start on the picture
        if (send) dragging = false
        val cw = r.width() / g[2]; val ch = r.height() / g[3]
        val cx = ((x - r.left) / cw).toInt().coerceIn(0, g[2] - 1)
        val cy = ((y - r.top) / ch).toInt().coerceIn(0, g[3] - 1)
        // the box is one cell of the camera's focus grid, where the camera will actually focus
        focusBox.layoutParams = FrameLayout.LayoutParams(cw.toInt(), ch.toInt()).apply {
            leftMargin = (r.left + cx * cw).toInt(); topMargin = (r.top + cy * ch).toInt()
        }
        (focusBox.background as GradientDrawable).setStroke(dp(2f), Color.WHITE)
        focusBox.visibility = View.VISIBLE
        if (!send) return
        val param = (g[0] shl 24) or (g[1] shl 16) or ((cx + 1) shl 8) or (cy + 1)
        cmd.execute {
            runCatching {
                if (focusLocked) { f.unfocus(); focusLocked = false }
                val code = f.focus(param)
                log("focus ${cx + 1},${cy + 1}: ${Fuji.hex(code)}")
                focusLocked = code == Fuji.OK
                ui.post { (focusBox.background as GradientDrawable).setStroke(dp(2f), if (focusLocked) 0xFF30D158.toInt() else 0xFFFF453A.toInt()) }
            }.onFailure { log("focus failed: $it") }
        }
    }

    private fun demo() {
        listOf(400, 0x80001900.toInt(), -1, 333, 0x8020, 11).zip(settings).forEach { (v, st) ->
            st.value = v
            st.list = when (st.prop) { 0x5007 -> listOf(200, 250, 280, 320, 400, 450, 500); 0xD240 -> listOf(v); 0xD02A -> listOf(v) + ISO_LIST; 0x5010 -> EV_LIST; 0x5005 -> WB.keys.toList(); else -> FILMS.keys.toList() }
            aperturesRead = true
            showSetting(st)
        }
        info.text = "Battery ▮▮▮   1671 shots left"
        showStatus(null)
        intent.getStringExtra("pick")?.let { n -> ui.postDelayed({ settings.firstOrNull { it.name == n }?.let { picked = null; pick(it) } }, 600) }
    }

    /** Picks up changes made with the camera's own dials and buttons. */
    private fun refreshSettings(f: Fuji, map: Map<Int, Int>) {
        settings.forEach { st ->
            if (st.busy || picked === st || map.isEmpty()) return@forEach
            val v = real(f, st, map)
            if (v != st.value) { st.value = v; showSetting(st) }
        }
    }

    private fun showInfo(f: Fuji) {
        val shots = f.getInt(0xD229)
        val bat = f.getInt(0x5001)
        ui.post { info.text = listOfNotNull(if (bat > 0) "Battery ${if (bat <= 5) "▮".repeat(bat) else "$bat%"}" else null, if (shots >= 0) "$shots shots left" else null).joinToString("   ") }
    }

    /** Ends the session properly so the camera is free at once, and stays off until tapped. */
    private fun stop() {
        disconnect()
        showStatus("Stopped. The camera is free.\n\nTap to connect again.")
    }

    private fun setTimer(i: Int) {
        prefs.edit().putInt("timer", i).apply()
        timerBtn.text = if (timers[i] == 0) "•••" else "${timers[i]}s" // the menu button shows a set timer
        timerRows.forEachIndexed { n, row -> row.isSelected = n == i; row.setTextColor(if (n == i) Color.BLACK else Color.WHITE) }
    }

    // ---- menu: the less used controls, behind the button above the shutter ----

    private lateinit var menu: LinearLayout
    private lateinit var stopBtn: TextView
    private val timerRows = ArrayList<TextView>()

    private fun buildMenu() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; visibility = View.GONE; isClickable = true
        setPadding(dp(14f), dp(12f), dp(14f), dp(14f))
        background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(0xE6141414.toInt()) }
        addView(TextView(context).apply { text = "Self-timer"; setTextColor(0xFF9A9A9A.toInt()); textSize = 12f })
        val seg = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8f), 0, dp(16f)) }
        timers.forEachIndexed { i, t ->
            val b = TextView(context).apply {
                text = if (t == 0) "Off" else "$t s"; textSize = 15f; gravity = Gravity.CENTER
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_selected), GradientDrawable().apply { cornerRadius = dp(10f).toFloat(); setColor(Color.WHITE) })
                    addState(intArrayOf(), GradientDrawable().apply { cornerRadius = dp(10f).toFloat(); setColor(0xFF2C2C2E.toInt()) })
                }
                setOnClickListener { setTimer(i) }
            }
            timerRows += b
            seg.addView(b, LinearLayout.LayoutParams(0, dp(44f), 1f).apply { if (i > 0) marginStart = dp(6f) })
        }
        addView(seg)
        addView(TextView(context).apply {
            updateBtn = this
            text = "Check for updates"; textSize = 16f; gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE); setPadding(dp(12f), 0, dp(12f), 0)
            background = GradientDrawable().apply { cornerRadius = dp(10f).toFloat(); setColor(0xFF2C2C2E.toInt()) }
            setOnClickListener { if (updApk != null) downloadUpdate() else checkUpdate(false) }
        }, LinearLayout.LayoutParams(-1, dp(48f)).apply { bottomMargin = dp(8f) })
        addView(TextView(context).also { stopBtn = it }.apply {
            text = "Stop and free the camera"; textSize = 16f; gravity = Gravity.CENTER_VERTICAL
            setTextColor(0xFFFF453A.toInt()); setPadding(dp(12f), 0, dp(12f), 0)
            background = GradientDrawable().apply { cornerRadius = dp(10f).toFloat(); setColor(0xFF2C2C2E.toInt()) }
            setOnClickListener { menu.visibility = View.GONE; stop() }
        }, LinearLayout.LayoutParams(-1, dp(48f)))
        val pi = packageManager.getPackageInfo(packageName, 0)
        addView(TextView(context).apply {
            text = "FlipX ${pi.versionName}"
            setTextColor(0xFF9A9A9A.toInt()); textSize = 12f; gravity = Gravity.CENTER; setPadding(0, dp(12f), 0, 0)
        })
    }

    // ---- app update: newest GitHub release of hertn/flipx, installed with Android's own installer ----

    private lateinit var updateBtn: TextView
    @Volatile private var updApk: String? = null // download link of a newer release, once found
    @Volatile private var updBusy = false

    private fun setUpdateText(t: String) = ui.post { updateBtn.text = t }

    /** "v1.2.0" is newer than "1.1.3"? */
    private fun isNewer(remote: String, local: String): Boolean {
        fun parts(v: String) = v.trim().removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val r = parts(remote); val l = parts(local)
        for (i in 0 until maxOf(r.size, l.size)) { val a = r.getOrElse(i) { 0 }; val b = l.getOrElse(i) { 0 }; if (a != b) return a > b }
        return false
    }

    /** silent = the check at start: only speaks up when there is a new version. */
    private fun checkUpdate(silent: Boolean) {
        if (updBusy) return
        updBusy = true
        if (!silent) setUpdateText("Checking…")
        Thread {
            try {
                val cn = java.net.URL(UPDATE_API).openConnection() as java.net.HttpURLConnection
                cn.connectTimeout = 10000; cn.readTimeout = 10000
                cn.setRequestProperty("Accept", "application/vnd.github+json"); cn.setRequestProperty("User-Agent", "FlipX")
                if (cn.responseCode != 200) throw Exception("GitHub answered ${cn.responseCode}")
                val o = org.json.JSONObject(cn.inputStream.bufferedReader().use { it.readText() })
                val tag = o.getString("tag_name")
                val assets = o.optJSONArray("assets")
                val apk = (0 until (assets?.length() ?: 0)).map { assets!!.getJSONObject(it) }
                    .firstOrNull { it.getString("name").endsWith(".apk", true) }?.getString("browser_download_url")
                val local = packageManager.getPackageInfo(packageName, 0).versionName ?: "0"
                if (isNewer(tag, local) && apk != null) {
                    updApk = apk
                    setUpdateText("Install update $tag")
                    if (silent) ui.post { android.widget.Toast.makeText(this, "FlipX $tag is out. Open the menu to install it.", android.widget.Toast.LENGTH_LONG).show() }
                } else if (!silent) setUpdateText("Up to date")
            } catch (e: Exception) {
                log("update check failed: $e")
                if (!silent) setUpdateText("No internet. Tap to try again")
            } finally { updBusy = false }
        }.start()
    }

    /** Downloads the new APK and hands it to Android's installer, which asks before it installs. */
    private fun downloadUpdate() {
        val url = updApk ?: return
        if (updBusy) return
        updBusy = true
        Thread {
            try {
                val cn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                cn.connectTimeout = 15000; cn.readTimeout = 20000; cn.setRequestProperty("User-Agent", "FlipX")
                if (cn.responseCode != 200) throw Exception("download failed (${cn.responseCode})")
                val total = cn.contentLength.toLong()
                val installer = packageManager.packageInstaller
                val id = installer.createSession(android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL))
                installer.openSession(id).use { session ->
                    session.openWrite("update.apk", 0, total).use { out ->
                        cn.inputStream.use { ins ->
                            val buf = ByteArray(32768); var got = 0L; var last = -1
                            while (true) {
                                val n = ins.read(buf); if (n < 0) break
                                out.write(buf, 0, n); got += n
                                val pc = if (total > 0) (got * 100 / total).toInt() else -1
                                if (pc != last) { last = pc; setUpdateText("Downloading… ${if (pc >= 0) "$pc%" else ""}") }
                            }
                        }
                        session.fsync(out)
                    }
                    // the installer reports back to this activity (onNewIntent), which shows its confirm screen
                    val back = android.app.PendingIntent.getActivity(this, id, Intent(this, MainActivity::class.java).setAction(UPDATE_ACTION),
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE)
                    session.commit(back.intentSender)
                }
                setUpdateText("Installing…")
            } catch (e: Exception) {
                log("update failed: $e")
                setUpdateText("Update failed. Tap to try again")
            } finally { updBusy = false }
        }.start()
    }

    /** What Android's installer said about the update. */
    private fun onInstallResult(intent: Intent) {
        when (val status = intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -999)) {
            android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION ->
                @Suppress("DEPRECATION") (intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))?.let { startActivity(it) }
            android.content.pm.PackageInstaller.STATUS_SUCCESS -> setUpdateText("Updated")
            else -> {
                log("update not installed: $status ${intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                setUpdateText("Install update")
            }
        }
    }

    private fun toggleMenu() {
        menu.visibility = if (menu.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        if (menu.visibility == View.VISIBLE) { picked?.let { pick(it) }; menu.bringToFront() }
        stopBtn.visibility = if (fuji != null) View.VISIBLE else View.GONE // nothing to stop when not connected
    }

    override fun onResume() {
        super.onResume()
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        if (tilt.canDetectOrientation()) tilt.enable()
    }

    override fun onPause() {
        super.onPause()
        tilt.disable()
    }

    /** Connects as soon as Bluetooth is switched on. */
    private val btOn = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0) == BluetoothAdapter.STATE_ON) connect()
        }
    }

    // Start/stop, not resume/pause: Android's own pop-ups (Wi-Fi Connect, device picker, permissions) pause the app
    override fun onStart() {
        super.onStart()
        claimMediaButtons()
        registerReceiver(btOn, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
        if (intent.getBooleanExtra("demo", false)) { demo(); return } // layout check without a camera: adb ... --ez demo true
        connect()
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(btOn)
        media?.release(); media = null
        disconnect()
    }

    private fun showStatus(text: String?) = ui.post {
        status.text = text
        status.visibility = if (text == null) View.GONE else View.VISIBLE
        rail.visibility = if (text == null) View.VISIBLE else View.GONE
        if (text != null) { picked?.let { pick(it) }; focusBox.visibility = View.GONE }
    }

    private fun disconnect() {
        session++
        countdown = 0; count.visibility = View.GONE
        val cb = wifiCb
        wifiCb = null
        wifiWait?.offer(false) // wake a pending Wi-Fi join so the next attempt isn't stuck behind it
        wifiWait = null
        val f = fuji
        fuji = null
        val closeBle = ble.release()
        focusLocked = false; grid = null
        img.setImageDrawable(null); info.text = "" // black screen once disconnected
        // say goodbye to the camera first, then drop its Wi-Fi (the other order cut the goodbye off); not on the UI thread
        Thread { f?.close(); closeBle(); cb?.let { runCatching { cm.unregisterNetworkCallback(it) } } }.start()
    }

    private fun hasPerms() = perms.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun paired() = prefs.getString("mac", null) != null && prefs.getString("token", null) != null

    private fun connect(attempt: Int = 1) {
        disconnect()
        if (!hasPerms()) {
            val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            showStatus("FlipX needs Bluetooth and location access to find the camera.\n\nTap here.")
            if (!askedPerms) { askedPerms = true; requestPermissions(missing.toTypedArray(), 1) }
            return
        }
        val bt = getSystemService(BluetoothManager::class.java).adapter
        if (bt == null || !bt.isEnabled) {
            showStatus("Turn on Bluetooth on this phone.\n\nTap here when done.")
            return
        }
        if (!paired()) { showStatus(PAIR_TEXT); return }
        start(bt.getRemoteDevice(prefs.getString("mac", null)), unhex(prefs.getString("token", null)!!), fresh = false, attempt)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        connect()
    }

    /** Shows Android's own device picker for nearby Fujifilm cameras in pairing mode. */
    private fun pair() {
        disconnect()
        showStatus("Looking for the camera…\n\nIt must be on its Bluetooth pairing screen.")
        val filter = BluetoothLeDeviceFilter.Builder()
            .setScanFilter(ScanFilter.Builder().setManufacturerData(Ble.FUJI_COMPANY_ID, ByteArray(0)).build()).build()
        val req = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(false).build()
        getSystemService(CompanionDeviceManager::class.java).associate(req, object : CompanionDeviceManager.Callback() {
            override fun onDeviceFound(chooser: IntentSender) {
                startIntentSenderForResult(chooser, PAIR_REQUEST, null, 0, 0, 0)
            }
            override fun onFailure(error: CharSequence?) {
                log("pair search failed: $error")
                showStatus("No camera found.\n\nPut the camera on its Bluetooth pairing screen, then tap here.")
            }
        }, null)
    }

    @Deprecated("old API, fine here")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PAIR_REQUEST) return
        @Suppress("DEPRECATION")
        val sr = data?.getParcelableExtra<ScanResult>(CompanionDeviceManager.EXTRA_DEVICE)
        val token = Ble.token(sr?.scanRecord?.getManufacturerSpecificData(Ble.FUJI_COMPANY_ID))
        if (resultCode != RESULT_OK || sr == null || token == null) {
            log("pairing picker: result $resultCode, device ${sr?.device?.address}, token ${token?.let(::hex)}")
            showStatus(if (resultCode == RESULT_OK) "That camera isn't in pairing mode.\n\nTap to try again." else PAIR_TEXT)
            return
        }
        start(sr.device, token, fresh = true)
    }

    /** Bluetooth wake-up, Wi-Fi start, Wi-Fi join, then the live view session. */
    private fun start(dev: BluetoothDevice, token: ByteArray, fresh: Boolean, attempt: Int = 1) {
        lastFrame = 0
        val my = session
        log("--- start ${dev.address} fresh=$fresh attempt=$attempt")
        showStatus(if (fresh) "Pairing with the camera…\n\nAccept on the camera or phone if asked." else "Waking the camera over Bluetooth…")
        cmd.execute {
            if (my != session) return@execute
            var saved = !fresh
            try {
                ble.connect(dev, token, CLIENT_NAME, fresh)
                if (fresh) prefs.edit().putString("mac", dev.address).putString("token", hex(token)).apply()
                saved = true
                if (my != session) { ble.close(); return@execute }
                showStatus("Starting the camera's Wi-Fi…")
                ble.startWifi()
                if (my != session) return@execute
                showStatus("Joining the camera's Wi-Fi…\n\nTap Connect if the phone asks.")
                val net = joinWifi(ble.wifiSsid, ble.wifiPassword, attempt)
                if (my != session) return@execute
                val f = Fuji(net, ::log)
                f.onPostview = ::saveShot
                fuji = f
                showStatus("Connecting to the camera…")
                f.connect(CLIENT_NAME, { showStatus("Press OK on the camera to allow this phone.") }, { showStatus(it) })
                startReaders(f, frames = false)
                runCatching { loadSettings(f) }.onFailure { log("settings unavailable: $it") } // never block live view
                showStatus(null)
                startReaders(f, events = false)
                keepAlive(f)
            } catch (e: Exception) {
                log("start failed: $e")
                if (my == session) {
                    val msg = e.message ?: e.javaClass.simpleName
                    val again = saved && attempt < MAX_ATTEMPTS && e !is CancellationException
                    showStatus(if (again) "Trying again…" else "Couldn't connect: $msg\n\nTap to try again. Hold to pair again.")
                    ui.post {
                        if (my != session) return@post
                        disconnect()
                        val idle = session
                        // from the top, so the camera restarts its Wi-Fi too; the pause lets the old link close
                        if (again) ui.postDelayed({ if (idle == session) connect(attempt + 1) }, 1500)
                    }
                }
            }
        }
    }

    /** Joins the camera's own Wi-Fi network (Android may show a Connect prompt). Blocks. */
    private fun joinWifi(ssid: String, password: String, attempt: Int): Network {
        if (ssid.isEmpty()) error("the camera didn't send its Wi-Fi name")
        log("joining Wi-Fi \"$ssid\"")
        // Android only asks "connect to this device?" once per exact SSID + BSSID; without the BSSID it asks every time
        val bssid = prefs.getString("bssid_$ssid", null)
        val spec = WifiNetworkSpecifier.Builder().setSsid(ssid)
            .apply { bssid?.let { setBssid(android.net.MacAddress.fromString(it)) } }
            .apply { if (password.isNotEmpty()) setWpa2Passphrase(password) }.build()
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(spec).build()
        val result = LinkedBlockingQueue<Any>()
        wifiWait = result
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { result.offer(n) }
            override fun onUnavailable() { result.offer(false) }
        }
        wifiCb = cb
        val asked = System.currentTimeMillis()
        cm.requestNetwork(req, cb, 60_000)
        val net = result.poll(if (bssid != null) 30 else 70, TimeUnit.SECONDS) as? Network
        if (net == null) {
            // Joined but no address from the camera looks the same here, so keep the BSSID for one more try (without it Android
            // asks again). Then forget it: after a camera restart Android can be stuck on the camera's old channel.
            if (bssid != null && attempt > 1 && wifiCb === cb) prefs.edit().remove("bssid_$ssid").apply()
            if (bssid == null && System.currentTimeMillis() - asked < 55_000) throw CancellationException("the phone didn't join the camera's Wi-Fi")
            error("couldn't join the camera's Wi-Fi")
        }
        if (bssid == null) {
            val seen = (cm.getNetworkCapabilities(net)?.transportInfo as? android.net.wifi.WifiInfo)?.bssid
                ?: (applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo?.bssid
            log("camera Wi-Fi BSSID $seen")
            if (seen != null && seen != "02:00:00:00:00:00") prefs.edit().putString("bssid_$ssid", seen).apply()
        }
        return net
    }

    @Volatile private var lastFrame = 0L
    private var polls = 0

    @Volatile private var snapName: String? = null

    /**
     * Debug commands sent over adb while connected, ';'-separated, numbers in hex:
     * read P | set P TYPE V | step OP DIR | call OP [p1 p2] | dump | snap NAME | wait MS
     *   adb shell am start -n app.flipx/.MainActivity --es dbg "read 5005;set 5005 4 8006;wait 800;snap wb"
     */
    // ---- photo viewer: the camera's after-shot previews, kept in files/shots ----

    private fun shotDir() = File(getExternalFilesDir(null), "shots").apply { mkdirs() }
    private fun shots() = shotDir().listFiles { f -> f.name.endsWith(".jpg") }.orEmpty().sortedBy { it.name }
    private fun lastShot() = shots().lastOrNull()

    private fun saveShot(jpeg: ByteArray) {
        val file = File(shotDir(), SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".jpg")
        runCatching { file.writeBytes(jpeg) }.onFailure { log("saving shot failed: $it"); return }
        val b = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        log("shot saved ${file.name} ${b?.width}x${b?.height}")
        ui.post { showThumb(file) }
    }

    private fun showThumb(file: File) {
        thumb.setImageBitmap(BitmapFactory.decodeFile(file.path) ?: return)
        thumb.visibility = View.VISIBLE
    }

    private fun buildViewer(): FrameLayout {
        val v = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE; isClickable = true }
        viewerImg = ImageView(this).apply { scaleType = ImageView.ScaleType.MATRIX }
        v.addView(viewerImg, FrameLayout.LayoutParams(-1, -1))
        // tap: zoom 3x on that spot / back to fit. Drag: pan when zoomed, otherwise swipe to the next or previous photo.
        var downX = 0f; var downY = 0f; var lastX = 0f; var lastY = 0f; var moved = false
        viewerImg.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; lastX = e.x; lastY = e.y; moved = false }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (Math.hypot((e.x - downX).toDouble(), (e.y - downY).toDouble()) > dp(10f)) moved = true
                    if (zoomed && moved) { viewerImg.imageMatrix = android.graphics.Matrix(viewerImg.imageMatrix).apply { postTranslate(e.x - lastX, e.y - lastY) }; viewerImg.invalidate() }
                    lastX = e.x; lastY = e.y
                }
                android.view.MotionEvent.ACTION_UP -> when {
                    !moved -> { if (zoomed) fit() else if (viewerImg.drawable != null) { viewerImg.imageMatrix = android.graphics.Matrix(viewerImg.imageMatrix).apply { postScale(3f, 3f, e.x, e.y) }; viewerImg.invalidate(); zoomed = true } }
                    !zoomed && Math.abs(e.x - downX) > dp(60f) -> showPhoto(viewerIndex + if (e.x < downX) 1 else -1) // swipe left = older
                }
            }
            true
        }
        viewerCount = TextView(this).apply { setTextColor(0xFF9A9A9A.toInt()); textSize = 13f; setShadowLayer(6f, 0f, 0f, Color.BLACK) }
        v.addView(viewerCount, FrameLayout.LayoutParams(-2, -2, Gravity.START or Gravity.TOP).apply { setMargins(dp(20f), dp(14f), 0, 0) })
        v.addView(pill("Done") { closeGallery() }, FrameLayout.LayoutParams(dp(96f), -2, Gravity.END or Gravity.TOP).apply { setMargins(0, dp(12f), dp(20f), 0) })
        return v
    }

    @Volatile private var cardCount = 0

    /** Switches the camera to its gallery (no live view meanwhile) and shows the newest photo on the card. */
    private fun openGallery() {
        val f = fuji ?: return
        menu.visibility = View.GONE; picked?.let { pick(it) }
        viewer.visibility = View.VISIBLE; viewer.bringToFront()
        viewerImg.setImageDrawable(null); viewerCount.text = "Opening the camera's photos…"
        cmd.execute {
            val ok = runCatching { cardCount = f.openGallery() }.onFailure { log("gallery failed: $it") }.isSuccess
            ui.post {
                if (!ok) { viewer.visibility = View.GONE; disconnect(); connect() } // the camera's session is stuck: start over
                else if (cardCount > 0) showPhoto(0) else viewerCount.text = "No photos on the card."
            }
        }
    }

    private fun closeGallery() {
        viewer.visibility = View.GONE
        val f = fuji ?: return
        if (!f.browsing) return
        showStatus("Back to live view…")
        cmd.execute {
            runCatching { f.closeGallery(); lastFrame = System.currentTimeMillis(); showStatus(null) }
                .onFailure { log("live view restart failed: $it"); showStatus("Lost the camera.\n\nTap to reconnect."); ui.post { disconnect() } }
        }
    }

    /** Photo [i] on the card, 0 = newest (camera handle 1). Cached by file name, ~170 KB each at 1776x1184. */
    private fun showPhoto(i: Int) {
        val f = fuji ?: return
        if (i !in 0 until cardCount) return
        viewerIndex = i
        viewerCount.text = "${i + 1} of $cardCount   ·   loading…"
        cmd.execute {
            val bmp = runCatching {
                val info = f.objectInfo(i + 1) ?: error("no info")
                val file = File(cacheDir, "card-${info.name}-${info.size}")
                if (!file.exists()) file.writeBytes(f.download(i + 1))
                BitmapFactory.decodeFile(file.path)
            }.onFailure { log("photo ${i + 1} failed: $it") }.getOrNull()
            ui.post {
                if (viewerIndex != i) return@post
                viewerImg.setImageBitmap(bmp); fit()
                viewerCount.text = if (bmp == null) "${i + 1} of $cardCount   ·   couldn't load" else "${i + 1} of $cardCount   ·   tap to zoom, swipe for older"
                if (i == 0 && bmp != null) thumb.setImageBitmap(bmp)
            }
        }
    }

    private var zoomed = false

    /** Whole photo, centred. */
    private fun fit() {
        val d = viewerImg.drawable ?: return
        val r = android.graphics.RectF(0f, 0f, viewerImg.width.toFloat(), viewerImg.height.toFloat())
        viewerImg.imageMatrix = android.graphics.Matrix().apply {
            setRectToRect(android.graphics.RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat()), r, android.graphics.Matrix.ScaleToFit.CENTER)
        }
        viewerImg.invalidate()
        zoomed = false
    }

    /**
     * Bluetooth earbuds' play/pause goes to the active media session, not the window, so claim one while on screen.
     * Reports "playing" so Android routes the button here rather than to the last music app.
     */
    private var media: android.media.session.MediaSession? = null

    private fun claimMediaButtons() {
        media = android.media.session.MediaSession(this, "shutter").apply {
            setCallback(object : android.media.session.MediaSession.Callback() {
                override fun onMediaButtonEvent(i: Intent): Boolean {
                    @Suppress("DEPRECATION") val k = i.getParcelableExtra<android.view.KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (k?.action == android.view.KeyEvent.ACTION_DOWN && k.repeatCount == 0) { log("remote button ${k.keyCode}"); if (viewer.visibility != View.VISIBLE) pressShutter() }
                    return true
                }
            })
            setPlaybackState(android.media.session.PlaybackState.Builder()
                .setActions(android.media.session.PlaybackState.ACTION_PLAY_PAUSE or android.media.session.PlaybackState.ACTION_PLAY or android.media.session.PlaybackState.ACTION_PAUSE)
                .setState(android.media.session.PlaybackState.STATE_PLAYING, 0, 1f).build())
            isActive = true
        }
    }

    /** Bluetooth selfie remotes and headset buttons press volume up / enter / play: all fire the shutter. */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        val shutterKeys = intArrayOf(android.view.KeyEvent.KEYCODE_VOLUME_UP, android.view.KeyEvent.KEYCODE_VOLUME_DOWN,
            android.view.KeyEvent.KEYCODE_CAMERA, android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_HEADSETHOOK,
            android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
        if (keyCode !in shutterKeys) return super.onKeyDown(keyCode, event)
        if (event.repeatCount == 0 && viewer.visibility != View.VISIBLE) pressShutter()
        return true
    }

    @Deprecated("back closes the viewer first")
    override fun onBackPressed() { if (viewer.visibility == View.VISIBLE) closeGallery() else super.onBackPressed() }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UPDATE_ACTION) { onInstallResult(intent); return }
        val script = intent.getStringExtra("dbg") ?: return
        val f = fuji ?: run { log("dbg: not connected"); return }
        cmd.execute {
            for (line in script.split(";").map { it.trim() }.filter { it.isNotEmpty() }) runCatching {
                val a = line.split(" ")
                fun h(i: Int) = java.lang.Long.parseLong(a[i], 16).toInt()
                when (a[0]) {
                    "read" -> log("dbg read ${a[1]}: desc ${Fuji.hex(f.desc(h(1))?.current ?: -1)} value ${Fuji.hex(f.getInt(h(1)))} real ${f.events()[h(1)]?.let { Fuji.hex(it) }}")
                    "set" -> log("dbg set ${a[1]}=${a[3]}: ${Fuji.hex(f.setValue(h(1), h(2), h(3)))}")
                    "step" -> log("dbg step ${a[1]} ${a[2]}: ${Fuji.hex(f.step(h(1), h(2) != 0))}")
                    "call" -> { val r = f.call(h(1), *IntArray(a.size - 2) { h(it + 2) }); log("dbg call ${a[1]}: ${Fuji.hex(r.code)} ${r.data.joinToString(" ") { "%02x".format(it) }}") }
                    "dump" -> f.events(dump = true)
                    "gallery" -> ui.post { openGallery() }
                    "live" -> ui.post { closeGallery() }
                    "info" -> f.objectInfo(h(1)).let { log("dbg info ${a[1]}: ${it?.name} ${it?.size} ${it?.let { Fuji.hex(it.format) }}") }
                    "thumb" -> f.thumbnail(h(1)).let { log("dbg thumb ${a[1]}: ${it?.size}"); if (it != null) File(getExternalFilesDir(null), "t${a[1]}.jpg").writeBytes(it) }
                    "get" -> f.objectInfo(h(1))?.let { i -> val t = System.currentTimeMillis(); val d = f.download(h(1)); File(getExternalFilesDir(null), "g${a[1]}.jpg").writeBytes(d); log("dbg get ${a[1]}: ${d.size} bytes in ${System.currentTimeMillis() - t} ms") }
                    "snap" -> { snapName = a[1]; Thread.sleep(300) }
                    "wait" -> Thread.sleep(a[1].toLong())
                    "orient" -> ui.post { forcedOrientation = a[1].toIntOrNull(); forcedOrientation?.let { onTilt(it) } } // orient 0 / 270 / off
                    else -> log("dbg ?: $line")
                }
            }.onFailure { log("dbg $line failed: $it") }
        }
    }

    private fun startReaders(f: Fuji, events: Boolean = true, frames: Boolean = true) {
        if (events) Thread { runCatching { f.drainEvents() } }.start()
        if (frames) Thread { readFrames(f) }.start()
    }

    private fun readFrames(f: Fuji) {
        var n = 0
        try {
            f.frames { jpeg ->
                val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return@frames
                // camera letterboxes its 3:2 picture inside 640x480; trim the black bars so the whole frame fills more of the phone
                // shortcut: fixed 3:2 bars, revisit if shooting 16:9 or 1:1
                val h = raw.width * 2 / 3
                val bmp = if (h < raw.height) Bitmap.createBitmap(raw, 0, (raw.height - h) / 2, raw.width, h) else raw
                if (n++ == 0) log("first frame ${bmp.width}x${bmp.height}")
                lastFrame = System.currentTimeMillis()
                snapName?.let { n -> snapName = null; runCatching { File(getExternalFilesDir(null), "$n.jpg").writeBytes(jpeg) } }
                if (f.shooting) return@frames // keep the last live frame up instead of the photo just taken
                val blur = Bitmap.createScaledBitmap(bmp, 16, 11, true) // tiny copy, stretched = soft blur for the background
                ui.post { if (fuji === f) { img.setImageBitmap(bmp); ambient.setImageBitmap(blur) } }
            }
        } catch (e: Exception) {
            if (f.browsing) { log("live view paused for the gallery"); return }
            log("live view ended after $n frames: $e")
            if (fuji === f) { showStatus("Lost the camera.\n\nTap to reconnect."); ui.post { disconnect() } }
        }
    }

    /** Polls the camera's state every 2 s like Fuji's app does; keeps the session alive. */
    private fun keepAlive(f: Fuji) {
        ui.postDelayed({
            if (fuji !== f) return@postDelayed
            val gap = System.currentTimeMillis() - lastFrame
            if (lastFrame > 0 && gap > 5000 && !f.shooting && !f.browsing && status.visibility != View.VISIBLE) {
                log("no live view frames for ${gap / 1000} s, reconnecting")
                connect()
                return@postDelayed
            }
            if (f.browsing) lastFrame = System.currentTimeMillis()
            if (!f.shooting && !f.browsing) cmd.execute { runCatching { if (!f.shooting && !f.browsing) { refreshSettings(f, f.events()); if (++polls % 15 == 0) showInfo(f) } }.onFailure { log("poll failed: $it") } }
            keepAlive(f)
        }, 2000)
    }

    private fun pressShutter() {
        if (fuji == null) { connect(); return }
        if (countdown > 0) { countdown = 0; count.visibility = View.GONE; return } // tap again = cancel
        val secs = timers[prefs.getInt("timer", 0)]
        if (secs == 0) fire() else tick(secs)
    }

    private fun tick(n: Int) {
        countdown = n
        count.text = n.toString(); count.visibility = View.VISIBLE
        ui.postDelayed({
            if (countdown != n) return@postDelayed // cancelled or restarted
            if (n > 1) tick(n - 1) else { countdown = 0; count.visibility = View.GONE; fire() }
        }, 1000)
    }

    private fun fire() {
        fuji ?: return
        lastFrame = System.currentTimeMillis() + 10_000 // allow a pause while the camera saves the photo
        flash.alpha = 0.8f
        flash.animate().alpha(0f).setDuration(350).start()
        cmd.execute {
            // Bluetooth shutter is ignored in remote mode, so the shot goes over Wi-Fi
            runCatching { fuji?.shutter() }.onFailure { log("shutter failed: $it") }
            if (focusLocked) runCatching { log("focus release: ${Fuji.hex(fuji!!.unfocus())}") }.also { focusLocked = false; ui.post { focusBox.visibility = View.GONE } }
            lastFrame = System.currentTimeMillis() // give live view 5 s to come back before reconnecting
        }
    }
}

/** The camera meters exact times (1/59); show the nearest standard third-stop speed like the camera's own screen. */
private val SPEEDS = listOf(4000, 3200, 2500, 2000, 1600, 1250, 1000, 800, 640, 500, 400, 320, 250, 200, 160, 125, 100, 80, 60, 50, 40, 30, 25, 20, 15, 13, 10, 8, 6, 5, 4).map { 1.0 / it } +
    listOf(0.3, 0.4, 0.5, 0.6, 0.8, 1.0, 1.3, 1.6, 2.0, 2.5, 3.2, 4.0, 5.0, 6.5, 8.0, 10.0, 13.0, 15.0, 20.0, 25.0, 30.0)
private fun shutterText(sec: Double): String {
    val s = SPEEDS.minByOrNull { Math.abs(Math.log(it / sec)) }!!
    return if (s < 0.3) "1/" + Math.round(1 / s) else trim(s) + " s"
}
private val shutterSelfCheck = check(shutterText(1 / 59.0) == "1/60" && shutterText(0.01) == "1/100" && shutterText(1.0) == "1 s") // runs when the file loads

private fun trim(x: Double) = "%.1f".format(Locale.US, x).removeSuffix(".0")

/** X-T3 ISO steps (Auto is added in front with the camera's own auto value). */
private val ISO_LIST = listOf(160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800)

/** Fujifilm white balance codes (PTP 0x5005 plus Fuji's own 0x80xx): name and what it does. */
private val WB = linkedMapOf(
    2 to ("Auto" to "Camera decides"),
    0x8020 to ("Auto White Priority" to "Keeps whites white under warm light"),
    0x8021 to ("Auto Ambience Priority" to "Keeps the warm glow of lamps"),
    0x800C to ("Custom 1" to "White balance measured on the camera"),
    0x800D to ("Custom 2" to "White balance measured on the camera"),
    0x800E to ("Custom 3" to "White balance measured on the camera"),
    0x800B to ("Color Temperature" to "Kelvin value set on the camera"),
    4 to ("Daylight" to "Sunlight, about 5500 K"),
    0x8006 to ("Shade" to "Open shade, warms it up"),
    0x8001 to ("Fluorescent 1" to "Daylight fluorescent tubes"),
    0x8002 to ("Fluorescent 2" to "Warm white fluorescent tubes"),
    0x8003 to ("Fluorescent 3" to "Cool white fluorescent tubes"),
    6 to ("Incandescent" to "Light bulbs, about 3000 K"),
    0x800A to ("Underwater" to "Cuts the blue under water"),
)

/** Fujifilm film simulations (0xD001) on the X-T3, in the camera's menu order. Codes per libgphoto2's Fuji table. */
private val FILMS = linkedMapOf(
    1 to ("Provia / Standard" to "Natural colour, all-round"),
    2 to ("Velvia / Vivid" to "Strong colour and contrast"),
    3 to ("Astia / Soft" to "Gentle colour, good for skin"),
    11 to ("Classic Chrome" to "Muted colour, hard shadows"),
    6 to ("Pro Neg. Hi" to "Portrait, a bit more contrast"),
    7 to ("Pro Neg. Std" to "Portrait, soft and flat"),
    16 to ("Eterna / Cinema" to "Film look, low contrast and colour"),
    12 to ("Acros" to "Fine black and white with grain"),
    13 to ("Acros + Ye Filter" to "Acros, slightly darker skies"),
    14 to ("Acros + R Filter" to "Acros, dark skies, strong contrast"),
    15 to ("Acros + G Filter" to "Acros, softer skin tones"),
    4 to ("Monochrome" to "Plain black and white"),
    8 to ("Monochrome + Ye Filter" to "Black and white, darker skies"),
    9 to ("Monochrome + R Filter" to "Black and white, dark skies"),
    10 to ("Monochrome + G Filter" to "Black and white, softer skin"),
    5 to ("Sepia" to "Brown-toned black and white"),
)

/** Standard third-stop lists for the settings moved with Fuji's step command (the camera clamps to what the lens allows). */
private const val UPDATE_API = "https://api.github.com/repos/hertn/flipx/releases/latest"
private const val UPDATE_ACTION = "app.flipx.UPDATE"

/** Exposure value when the camera leaves it out of its status list (M mode). */
private const val NO_EV = Int.MIN_VALUE + 1
private val EV_LIST = (-15..15).map { Math.round(it * 1000 / 3.0).toInt() }
