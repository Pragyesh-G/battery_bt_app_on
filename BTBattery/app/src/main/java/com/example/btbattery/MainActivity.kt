package com.example.btbattery

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class MainActivity : Activity() {

    companion object {
        private const val REQ_BLUETOOTH_CONNECT = 1001
        private const val REFRESH_INTERVAL_MS = 5000L
        private const val GATT_RETRY_COOLDOWN_MS = 30_000L

        private const val ACTION_BATTERY_LEVEL_CHANGED =
            "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
        private const val EXTRA_BATTERY_LEVEL =
            "android.bluetooth.device.extra.BATTERY_LEVEL"

        private val BATTERY_SERVICE_UUID =
            UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        private val BATTERY_LEVEL_CHAR_UUID =
            UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")

        private const val METADATA_UNTETHERED_LEFT_BATTERY = 10
        private const val METADATA_UNTETHERED_RIGHT_BATTERY = 11
        private const val METADATA_UNTETHERED_CASE_BATTERY = 12
    }

    private lateinit var rootContainer: LinearLayout
    private lateinit var headerSubtitle: TextView
    private lateinit var deviceList: LinearLayout

    private var bluetoothManager: BluetoothManager? = null
    private var adapter: BluetoothAdapter? = null
    private val proxies = HashMap<Int, BluetoothProfile>()
    private val handler = Handler(Looper.getMainLooper())

    private val broadcastBatteryCache = ConcurrentHashMap<String, Int>()
    private val gattBatteryCache = ConcurrentHashMap<String, Int>()
    private val lastGattProbeMs = ConcurrentHashMap<String, Long>()

    private var isReceiverRegistered = false
    private var isTickerRunning = false
    private var isDarkTheme = false

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            if (isTickerRunning) {
                handler.postDelayed(this, REFRESH_INTERVAL_MS)
            }
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_BATTERY_LEVEL_CHANGED -> {
                    val device = extractDevice(intent)
                    val level = intent.getIntExtra(EXTRA_BATTERY_LEVEL, -1)
                    if (device != null && level in 0..100) {
                        broadcastBatteryCache[device.address] = level
                    }
                    refresh()
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    val device = extractDevice(intent)
                    if (device != null) {
                        broadcastBatteryCache.remove(device.address)
                        gattBatteryCache.remove(device.address)
                        lastGattProbeMs.remove(device.address)
                    }
                    refresh()
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(
                        BluetoothAdapter.EXTRA_STATE,
                        BluetoothAdapter.ERROR
                    )
                    if (state == BluetoothAdapter.STATE_ON) {
                        ensureProxiesAndRefresh()
                    } else if (state == BluetoothAdapter.STATE_OFF) {
                        broadcastBatteryCache.clear()
                        gattBatteryCache.clear()
                        refresh()
                    }
                }
                else -> refresh()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        isDarkTheme = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

        bluetoothManager = getSystemService(BLUETOOTH_SERVICE) as? BluetoothManager
        adapter = bluetoothManager?.adapter

        buildLayout()
        registerBluetoothReceiver()

        if (hasBluetoothPermission()) {
            connectProfileProxies()
        } else if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(
                arrayOf(Manifest.permission.BLUETOOTH_CONNECT),
                REQ_BLUETOOTH_CONNECT
            )
        }
    }

    override fun onStart() {
        super.onStart()
        startTicker()
    }

    override fun onResume() {
        super.onResume()
        if (hasBluetoothPermission()) {
            ensureProxiesAndRefresh()
        } else {
            refresh()
        }
    }

    override fun onStop() {
        super.onStop()
        stopTicker()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopTicker()
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
            isReceiverRegistered = false
        }
        proxies.forEach { (profile, proxy) ->
            adapter?.closeProfileProxy(profile, proxy)
        }
        proxies.clear()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        if (requestCode == REQ_BLUETOOTH_CONNECT &&
            grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            ensureProxiesAndRefresh()
        } else {
            refresh()
        }
    }

    private fun buildLayout() {
        val bgColor = if (isDarkTheme) Color.parseColor("#0F172A") else Color.parseColor("#F8FAFC")
        val textPrimary = if (isDarkTheme) Color.parseColor("#F8FAFC") else Color.parseColor("#0F172A")
        val textSecondary = if (isDarkTheme) Color.parseColor("#94A3B8") else Color.parseColor("#475569")

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }

        // Edge-to-edge WindowInsets handling for Android 15+ (API 35)
        rootContainer.setOnApplyWindowInsetsListener { v, insets ->
            val topInset: Int
            val bottomInset: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars())
                topInset = bars.top
                bottomInset = bars.bottom
            } else {
                @Suppress("DEPRECATION")
                topInset = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                bottomInset = insets.systemWindowInsetBottom
            }
            v.setPadding(dp(20), topInset + dp(16), dp(20), bottomInset + dp(24))
            insets
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleView = TextView(this).apply {
            text = "BT Battery"
            textSize = 24f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(textPrimary)
        }

        headerSubtitle = TextView(this).apply {
            text = "Checking Bluetooth devices..."
            textSize = 13f
            setTextColor(textSecondary)
            setPadding(0, dp(2), 0, 0)
        }

        titleCol.addView(titleView)
        titleCol.addView(headerSubtitle)

        val refreshButton = Button(this).apply {
            text = "Refresh"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedRect(Color.parseColor("#2563EB"), dp(10))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            minHeight = dp(40)
            setOnClickListener {
                lastGattProbeMs.clear()
                refresh()
            }
        }

        headerRow.addView(titleCol)
        headerRow.addView(refreshButton)
        rootContainer.addView(headerRow)

        deviceList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        rootContainer.addView(deviceList)

        val scrollView = ScrollView(this).apply {
            setBackgroundColor(bgColor)
            isFillViewport = true
            addView(rootContainer)
        }
        setContentView(scrollView)
    }

    private fun hasBluetoothPermission(): Boolean {
        return Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun registerBluetoothReceiver() {
        if (isReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(ACTION_BATTERY_LEVEL_CHANGED)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(receiver, filter)
        }
        isReceiverRegistered = true
    }

    private fun ensureProxiesAndRefresh() {
        if (proxies.isEmpty()) {
            connectProfileProxies()
        }
        refresh()
    }

    private fun connectProfileProxies() {
        val btAdapter = adapter ?: return
        if (!btAdapter.isEnabled) return

        val profilesToBind = mutableListOf(
            BluetoothProfile.A2DP,
            BluetoothProfile.HEADSET
        )
        if (Build.VERSION.SDK_INT >= 28) {
            profilesToBind.add(BluetoothProfile.HEARING_AID)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            profilesToBind.add(22) // BluetoothProfile.LE_AUDIO
        }

        for (profile in profilesToBind) {
            if (proxies.containsKey(profile)) continue
            try {
                btAdapter.getProfileProxy(this, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(p: Int, proxy: BluetoothProfile) {
                        proxies[p] = proxy
                        refresh()
                    }

                    override fun onServiceDisconnected(p: Int) {
                        proxies.remove(p)
                        refresh()
                    }
                }, profile)
            } catch (_: Exception) {
            }
        }
    }

    private fun startTicker() {
        if (isTickerRunning) return
        isTickerRunning = true
        handler.post(tick)
    }

    private fun stopTicker() {
        isTickerRunning = false
        handler.removeCallbacks(tick)
    }

    private fun refresh() {
        if (!hasBluetoothPermission()) {
            headerSubtitle.text = "Permission required"
            showEmptyState(
                title = "Bluetooth permission needed",
                subtitle = "Allow Nearby Devices access so the app can inspect connected Bluetooth hardware.",
                actionLabel = "Grant Permission"
            ) {
                if (Build.VERSION.SDK_INT >= 31) {
                    if (shouldShowRequestPermissionRationale(Manifest.permission.BLUETOOTH_CONNECT)) {
                        requestPermissions(
                            arrayOf(Manifest.permission.BLUETOOTH_CONNECT),
                            REQ_BLUETOOTH_CONNECT
                        )
                    } else {
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", packageName, null)
                        }
                        startActivity(intent)
                    }
                }
            }
            return
        }

        val btAdapter = adapter
        if (btAdapter == null) {
            headerSubtitle.text = "Hardware unavailable"
            showEmptyState(
                title = "Bluetooth unavailable",
                subtitle = "This device does not report an active Bluetooth radio.",
                actionLabel = null,
                onAction = null
            )
            return
        }

        if (!btAdapter.isEnabled) {
            headerSubtitle.text = "Bluetooth is turned off"
            showEmptyState(
                title = "Bluetooth is off",
                subtitle = "Turn Bluetooth on to list connected headphones, watches, and peripherals.",
                actionLabel = "Open Bluetooth Settings"
            ) {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            }
            return
        }

        val devices = LinkedHashMap<String, BluetoothDevice>()
        val sourceLabels = HashMap<String, MutableSet<String>>()

        fun record(device: BluetoothDevice, label: String) {
            devices[device.address] = device
            sourceLabels.getOrPut(device.address) { LinkedHashSet() }.add(label)
        }

        try {
            proxies.forEach { (profileId, proxy) ->
                val profileName = when (profileId) {
                    BluetoothProfile.A2DP -> "A2DP Audio"
                    BluetoothProfile.HEADSET -> "Hands-Free"
                    21 -> "Hearing Aid"
                    22 -> "LE Audio"
                    else -> "Profile $profileId"
                }
                proxy.connectedDevices.forEach { record(it, profileName) }
            }

            bluetoothManager?.getConnectedDevices(BluetoothProfile.GATT)
                ?.forEach { record(it, "BLE GATT") }
            bluetoothManager?.getConnectedDevices(BluetoothProfile.GATT_SERVER)
                ?.forEach { record(it, "GATT Server") }

            btAdapter.bondedDevices?.forEach { bonded ->
                if (isDeviceConnected(bonded)) {
                    record(bonded, "Bonded Link")
                }
            }
        } catch (_: SecurityException) {
            headerSubtitle.text = "Permission denied"
            showEmptyState(
                title = "Bluetooth access denied",
                subtitle = "Please grant Nearby Devices permission in system settings.",
                actionLabel = "Open Settings"
            ) {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                }
                startActivity(intent)
            }
            return
        }

        val timeText = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        headerSubtitle.text = "${devices.size} connected · Updated $timeText · Every 5s"

        deviceList.removeAllViews()
        if (devices.isEmpty()) {
            showEmptyState(
                title = "No connected Bluetooth devices",
                subtitle = "Connect earbuds, headphones, a watch, or a controller to read live battery levels.",
                actionLabel = null,
                onAction = null
            )
            return
        }

        devices.values.forEach { device ->
            val name = try {
                device.name?.takeIf { it.isNotBlank() } ?: device.address
            } catch (_: SecurityException) {
                device.address
            }
            val tags = sourceLabels[device.address]?.joinToString(" · ") ?: "Bluetooth"
            val batteryInfo = resolveBattery(device)

            if (batteryInfo.level !in 0..100 && shouldProbeGatt(device)) {
                probeGattBattery(device)
            }

            deviceList.addView(buildDeviceCard(name, device.address, tags, batteryInfo))
        }
    }

    private data class BatteryInfo(
        val level: Int,
        val source: String,
        val left: Int?,
        val right: Int?,
        val caseLevel: Int?
    )

    private fun resolveBattery(device: BluetoothDevice): BatteryInfo {
        val systemLevel = getSystemBatteryLevel(device)
        val cachedBroadcast = broadcastBatteryCache[device.address] ?: -1
        val cachedGatt = gattBatteryCache[device.address] ?: -1

        val (bestLevel, source) = when {
            systemLevel in 0..100 -> systemLevel to "System API"
            cachedBroadcast in 0..100 -> cachedBroadcast to "Broadcast"
            cachedGatt in 0..100 -> cachedGatt to "BLE GATT 0x180F"
            else -> -1 to "Not reported"
        }

        val left = readMetadataInt(device, METADATA_UNTETHERED_LEFT_BATTERY)
        val right = readMetadataInt(device, METADATA_UNTETHERED_RIGHT_BATTERY)
        val caseLevel = readMetadataInt(device, METADATA_UNTETHERED_CASE_BATTERY)

        return BatteryInfo(bestLevel, source, left, right, caseLevel)
    }

    private fun buildDeviceCard(
        name: String,
        address: String,
        profileTags: String,
        info: BatteryInfo
    ): View {
        val cardBg = if (isDarkTheme) Color.parseColor("#1E293B") else Color.WHITE
        val borderColor = if (isDarkTheme) Color.parseColor("#334155") else Color.parseColor("#E2E8F0")
        val textPrimary = if (isDarkTheme) Color.parseColor("#F8FAFC") else Color.parseColor("#0F172A")
        val textMuted = if (isDarkTheme) Color.parseColor("#94A3B8") else Color.parseColor("#64748B")
        val trackColor = if (isDarkTheme) Color.parseColor("#334155") else Color.parseColor("#E2E8F0")

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (true) {
                background = roundedRectWithBorder(cardBg, borderColor, dp(14))
                setPadding(dp(18), dp(16), dp(18), dp(16))
            } else {
                setPadding(0, dp(12), 0, dp(12))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12)
            }
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val nameView = TextView(this).apply {
            text = name
            textSize = 17f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(textPrimary)
        }

        val metaView = TextView(this).apply {
            text = "$profileTags · $address"
            textSize = 12f
            setTextColor(textMuted)
            setPadding(0, dp(2), 0, 0)
        }

        infoCol.addView(nameView)
        infoCol.addView(metaView)

        val hasLevel = info.level in 0..100
        val levelColor = when {
            !hasLevel -> textMuted
            info.level <= 19 -> Color.parseColor("#DC2626")
            info.level <= 49 -> Color.parseColor("#D97706")
            else -> Color.parseColor("#16A34A")
        }

        val levelView = TextView(this).apply {
            text = if (hasLevel) "${info.level}%" else "—"
            textSize = if (hasLevel) 26f else 20f
            typeface = Typeface.MONOSPACE
            setTextColor(levelColor)
            setPadding(dp(12), 0, 0, 0)
        }

        topRow.addView(infoCol)
        topRow.addView(levelView)
        card.addView(topRow)

        if (hasLevel && true) {
            val barTrack = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                background = roundedRect(trackColor, dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(6)
                ).apply {
                    topMargin = dp(12)
                }
            }
            val fillView = View(this).apply {
                background = roundedRect(levelColor, dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    info.level.toFloat()
                )
            }
            val emptyView = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (100 - info.level).coerceAtLeast(0).toFloat()
                )
            }
            barTrack.addView(fillView)
            barTrack.addView(emptyView)
            card.addView(barTrack)
        }

        val footerParts = mutableListOf<String>()
        if (hasLevel) {
            footerParts.add("Source: ${info.source}")
        } else {
            footerParts.add("Battery not reported by device")
        }
        val buds = listOfNotNull(
            info.left?.let { "Left $it%" },
            info.right?.let { "Right $it%" },
            info.caseLevel?.let { "Case $it%" }
        )
        if (buds.isNotEmpty()) {
            footerParts.add(buds.joinToString(" · "))
        }

        val footerView = TextView(this).apply {
            text = footerParts.joinToString(" · ")
            textSize = 12f
            setTextColor(textMuted)
            setPadding(0, dp(10), 0, 0)
        }
        card.addView(footerView)

        return card
    }

    private fun showEmptyState(
        title: String,
        subtitle: String,
        actionLabel: String?,
        onAction: (() -> Unit)?
    ) {
        val cardBg = if (isDarkTheme) Color.parseColor("#1E293B") else Color.WHITE
        val borderColor = if (isDarkTheme) Color.parseColor("#334155") else Color.parseColor("#E2E8F0")
        val textPrimary = if (isDarkTheme) Color.parseColor("#F8FAFC") else Color.parseColor("#0F172A")
        val textMuted = if (isDarkTheme) Color.parseColor("#94A3B8") else Color.parseColor("#475569")

        deviceList.removeAllViews()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedRectWithBorder(cardBg, borderColor, dp(14))
            setPadding(dp(20), dp(22), dp(20), dp(22))
        }
        box.addView(TextView(this).apply {
            text = title
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(textPrimary)
        })
        box.addView(TextView(this).apply {
            text = subtitle
            textSize = 14f
            setTextColor(textMuted)
            setPadding(0, dp(6), 0, 0)
        })
        if (actionLabel != null && onAction != null) {
            box.addView(Button(this).apply {
                text = actionLabel
                textSize = 14f
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = roundedRect(Color.parseColor("#2563EB"), dp(10))
                setPadding(dp(16), dp(10), dp(16), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(14)
                }
                setOnClickListener { onAction() }
            })
        }
        deviceList.addView(box)
    }

    private fun shouldProbeGatt(device: BluetoothDevice): Boolean {
        val type = try {
            device.type
        } catch (_: SecurityException) {
            return false
        }
        if (type != BluetoothDevice.DEVICE_TYPE_LE && type != BluetoothDevice.DEVICE_TYPE_DUAL) {
            return false
        }
        val now = System.currentTimeMillis()
        val last = lastGattProbeMs[device.address] ?: 0L
        return now - last > GATT_RETRY_COOLDOWN_MS
    }

    private fun probeGattBattery(device: BluetoothDevice) {
        lastGattProbeMs[device.address] = System.currentTimeMillis()
        try {
            device.connectGatt(this, false, object : BluetoothGattCallback() {
                override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                    if (status == BluetoothGatt.GATT_SUCCESS &&
                        newState == BluetoothProfile.STATE_CONNECTED
                    ) {
                        try {
                            gatt.discoverServices()
                        } catch (_: SecurityException) {
                            gatt.close()
                        }
                    } else {
                        try {
                            gatt.close()
                        } catch (_: SecurityException) {
                        }
                    }
                }

                override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        closeGatt(gatt)
                        return
                    }
                    val service = gatt.getService(BATTERY_SERVICE_UUID)
                    val char = service?.getCharacteristic(BATTERY_LEVEL_CHAR_UUID)
                    if (char == null) {
                        closeGatt(gatt)
                        return
                    }
                    try {
                        gatt.readCharacteristic(char)
                    } catch (_: SecurityException) {
                        closeGatt(gatt)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    status: Int
                ) {
                    if (status == BluetoothGatt.GATT_SUCCESS &&
                        characteristic.uuid == BATTERY_LEVEL_CHAR_UUID
                    ) {
                        @Suppress("DEPRECATION")
                        val bytes = characteristic.value
                        if (bytes != null && bytes.isNotEmpty()) {
                            val pct = bytes[0].toInt() and 0xFF
                            if (pct in 0..100) {
                                gattBatteryCache[device.address] = pct
                                handler.post { refresh() }
                            }
                        }
                    }
                    closeGatt(gatt)
                }

                override fun onCharacteristicRead(
                    gatt: BluetoothGatt,
                    characteristic: BluetoothGattCharacteristic,
                    value: ByteArray,
                    status: Int
                ) {
                    if (status == BluetoothGatt.GATT_SUCCESS &&
                        characteristic.uuid == BATTERY_LEVEL_CHAR_UUID &&
                        value.isNotEmpty()
                    ) {
                        val pct = value[0].toInt() and 0xFF
                        if (pct in 0..100) {
                            gattBatteryCache[device.address] = pct
                            handler.post { refresh() }
                        }
                    }
                    closeGatt(gatt)
                }
            })
        } catch (_: SecurityException) {
        }
    }

    private fun closeGatt(gatt: BluetoothGatt) {
        try {
            gatt.disconnect()
            gatt.close()
        } catch (_: SecurityException) {
        }
    }

    private fun getSystemBatteryLevel(device: BluetoothDevice): Int = try {
        device.javaClass.getMethod("getBatteryLevel").invoke(device) as? Int ?: -1
    } catch (_: Exception) {
        -1
    }

    private fun isDeviceConnected(device: BluetoothDevice): Boolean = try {
        device.javaClass.getMethod("isConnected").invoke(device) as? Boolean ?: false
    } catch (_: Exception) {
        false
    }

    private fun readMetadataInt(device: BluetoothDevice, key: Int): Int? = try {
        if (Build.VERSION.SDK_INT < 29) {
            null
        } else {
            val bytes = device.javaClass
                .getMethod("getMetadata", Int::class.javaPrimitiveType)
                .invoke(device, key) as? ByteArray
            bytes?.toString(Charsets.UTF_8)?.trim()?.toIntOrNull()?.takeIf { it in 0..100 }
        }
    } catch (_: Exception) {
        null
    }

    private fun extractDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    private fun roundedRect(color: Int, radiusPx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx.toFloat()
            setColor(color)
        }

    private fun roundedRectWithBorder(
        fillColor: Int,
        strokeColor: Int,
        radiusPx: Int
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx.toFloat()
        setColor(fillColor)
        setStroke(dp(1), strokeColor)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
