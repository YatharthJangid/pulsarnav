package com.pulsarnav.app.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.pulsarnav.app.R
import com.pulsarnav.app.data.AppSettings
import com.pulsarnav.app.data.VehicleCatalog
import com.pulsarnav.app.databinding.BottomSheetNavigationHubBinding
import com.pulsarnav.app.navigation.NavigationIntentLauncher
import com.pulsarnav.app.service.BikeBleForegroundService
import com.pulsarnav.app.service.GoogleMapsNotificationListener
import com.pulsarnav.app.wifi.PlaceSuggestion
import com.pulsarnav.app.wifi.TftMapMathAndParser
import com.pulsarnav.app.wifi.TftMediaFpsPreset
import com.pulsarnav.app.wifi.TftMediaScaleMode
import com.pulsarnav.app.wifi.TftMediaViewportPreset
import com.pulsarnav.app.wifi.TftMirrorStatus
import com.pulsarnav.app.wifi.TftNavigationMapEngine
import com.pulsarnav.app.wifi.TftPasswordGenerator
import com.pulsarnav.app.wifi.TftWifiMirrorManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class NavigationHubController(
    private val activity: AppCompatActivity,
    private val appSettings: AppSettings,
    private val isAccountTabVisible: StateFlow<Boolean>,
    private val isFullscreenShowing: () -> Boolean,
    private val themeProvider: () -> CockpitTheme,
    private val createThemedEditText: (String?, String?, Int?) -> EditText,
    private val isWifiEnabled: () -> Boolean,
    private val isLocationEnabled: () -> Boolean,
    private val isTftUiEnabled: () -> Boolean,
    private val promptEnableWifiForConfig: (onReady: () -> Unit) -> Unit,
    private val isNotificationAccessGranted: () -> Boolean,
    private val onLaunchGoogleMapsRide: () -> Unit,
    private val onLaunchNavigationDestination: (String) -> Unit,
    private val onLaunchVoiceSearch: ((String) -> Unit) -> Unit = {},
    private val onClearVoiceSearchCallback: () -> Unit = {},
    private val onPickCustomMedia: ((() -> Unit)?) -> Unit = {},
    private val onConsoleTypeChanged: () -> Unit,
    private val onHaptic: () -> Unit,
    private val onFeedback: (String, Boolean) -> Unit
) {

    fun showTftWifiConfigDialog() {
        val theme = themeProvider()
        val dp = { v: Int -> CockpitThemeApplier.dpToPx(activity, v) }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, dp(12), pad, 0)
        }

        if (!isWifiEnabled()) {
            val wifiWarningCard = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val padH = dp(12)
                val padV = dp(8)
                setPadding(padH, padV, padH, padV)
                val amberColor = ContextCompat.getColor(activity, R.color.amber_accent)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(8).toFloat()
                    setColor(ColorUtils.setAlphaComponent(amberColor, 35))
                    setStroke(dp(1), amberColor)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, dp(12)) }
            }
            val tvWarn = TextView(activity).apply {
                text = "Wi-Fi is turned off on your phone. Turn on Wi-Fi to connect and cast to your cluster."
                textSize = 12f
                setTextColor(ContextCompat.getColor(activity, R.color.amber_accent))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val btnEnable = MaterialButton(activity, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
                text = "Turn On"
                textSize = 12f
                setTextColor(ContextCompat.getColor(activity, R.color.amber_accent))
                setOnClickListener {
                    promptEnableWifiForConfig { showTftWifiConfigDialog() }
                }
            }
            wifiWarningCard.addView(tvWarn)
            wifiWarningCard.addView(btnEnable)
            container.addView(wifiWarningCard)
        }

        val infoText = TextView(activity).apply {
            text = "For Bajaj NS400Z / TFT clusters. Leave SSID blank to auto-use the connected PULSAR device name. Enter your 17-char VIN to derive the OEM SoftAP WPA2 password automatically."
            textSize = 12f
            setTextColor(theme.textSecondaryColor)
        }
        container.addView(infoText)

        val etSsid = createThemedEditText("Custom Wi-Fi SSID (optional, e.g. PULSAR1854)", null, null).apply {
            setText(appSettings.tftWifiSsid)
        }
        container.addView(etSsid)

        val etVin = createThemedEditText("17-char Bike VIN (for auto WPA2 password)", null, null).apply {
            setText(appSettings.tftWifiVin)
        }
        container.addView(etVin)

        val etPass = createThemedEditText("Or manual WPA2 passphrase (optional)", null, null).apply {
            setText(appSettings.tftWifiPassphrase)
        }
        container.addView(etPass)

        val tvPreview = TextView(activity).apply {
            textSize = 11f
            setTextColor(theme.accentColor)
            setPadding(0, dp(8), 0, 0)
        }
        fun refreshPreview() {
            val vin = etVin.text.toString().trim()
            val manual = etPass.text.toString().trim()
            tvPreview.text = when {
                manual.isNotEmpty() -> "Using custom WPA2 passphrase (${manual.length} chars)"
                vin.isNotEmpty() -> "Derived OEM PSK: ${TftPasswordGenerator.deriveSoftApPassword(vin)}"
                else -> "Tip: Joining PULSAR Wi-Fi manually in Android Settings works without VIN too."
            }
        }
        refreshPreview()
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { refreshPreview() }
        }
        etVin.addTextChangedListener(watcher)
        etPass.addTextChangedListener(watcher)
        container.addView(tvPreview)

        val tvConsoleHeader = TextView(activity).apply {
            text = "Cluster Hardware Type (LCD vs TFT):"
            textSize = 12f
            setPadding(0, dp(12), 0, dp(4))
            setTextColor(theme.textPrimaryColor)
        }
        container.addView(tvConsoleHeader)

        val rgConsoleType = RadioGroup(activity).apply { orientation = RadioGroup.VERTICAL }
        val rbConsoleAuto = RadioButton(activity).apply {
            text = "Auto-Detect (GATT Hardware Check • Any Bajaj Model)"
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        val rbConsoleTft = RadioButton(activity).apply {
            text = "Force Color TFT (NS400Z / NS200 TFT / N250 TFT)"
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        val rbConsoleLcd = RadioButton(activity).apply {
            text = "Force Monochrome LCD (NS200 LCD / N250 LCD / Dominar)"
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        rgConsoleType.addView(rbConsoleAuto)
        rgConsoleType.addView(rbConsoleTft)
        rgConsoleType.addView(rbConsoleLcd)
        when (appSettings.clusterConsoleType) {
            AppSettings.CLUSTER_CONSOLE_TFT -> rbConsoleTft.isChecked = true
            AppSettings.CLUSTER_CONSOLE_LCD -> rbConsoleLcd.isChecked = true
            else -> rbConsoleAuto.isChecked = true
        }
        container.addView(rgConsoleType)

        val tvModeHeader = TextView(activity).apply {
            text = "Mirror Mode (Screen-Off Safe):"
            textSize = 12f
            setPadding(0, dp(12), 0, dp(4))
            setTextColor(theme.textPrimaryColor)
        }
        container.addView(tvModeHeader)

        val rgMirrorMode = RadioGroup(activity).apply { orientation = RadioGroup.VERTICAL }
        val rbLiveMap = RadioButton(activity).apply {
            text = "PulsarNav Live Map (Google Maps TBT Sync • Full 800×480 • Lock-Proof)"
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        val rbHud = RadioButton(activity).apply {
            text = "Cockpit HUD (Minimalist TBT Dashboard • Lock-Proof)"
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        val rbCustomMedia = RadioButton(activity).apply {
            text = "Custom Media (Photo / Video • Lock-Proof)"
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        rgMirrorMode.addView(rbLiveMap)
        rgMirrorMode.addView(rbHud)
        rgMirrorMode.addView(rbCustomMedia)
        when (appSettings.tftMirrorMode) {
            AppSettings.TFT_MODE_HUD -> rbHud.isChecked = true
            AppSettings.TFT_MODE_CUSTOM_MEDIA -> rbCustomMedia.isChecked = true
            else -> rbLiveMap.isChecked = true
        }
        container.addView(rgMirrorMode)

        val tvMediaHeader = TextView(activity).apply {
            text = "Custom Media & Safe Viewport (NS400Z):"
            textSize = 12f
            setPadding(0, dp(12), 0, dp(4))
            setTextColor(theme.textPrimaryColor)
        }
        container.addView(tvMediaHeader)

        val tvMediaStatus = TextView(activity).apply {
            textSize = 11f
            setTextColor(theme.accentColor)
            setPadding(0, 0, 0, dp(6))
        }
        fun refreshMediaStatusText() {
            val savedUri = appSettings.customMediaUri
            tvMediaStatus.text = if (savedUri.isNullOrBlank()) {
                "No media selected yet. Pick a photo (JPG/PNG) or video (MP4/MKV)."
            } else {
                val parsed = Uri.parse(savedUri)
                val readable = try {
                    activity.contentResolver.openFileDescriptor(parsed, "r")?.use { true } ?: false
                } catch (_: Exception) {
                    false
                }
                val kind = if (appSettings.customMediaType == com.pulsarnav.app.wifi.TftMediaViewportConfig.MEDIA_TYPE_VIDEO) {
                    "Video"
                } else {
                    "Photo"
                }
                if (readable) {
                    val queriedName = try {
                        activity.contentResolver.query(
                            parsed,
                            arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                            null,
                            null,
                            null
                        )?.use { c ->
                            if (c.moveToFirst()) {
                                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                                if (idx >= 0) c.getString(idx) else null
                            } else {
                                null
                            }
                        }
                    } catch (_: Exception) {
                        null
                    }
                    val label = (queriedName ?: parsed.lastPathSegment)
                        ?.substringAfterLast('/')
                        ?.ifBlank { "Selected $kind" }
                        ?: "Selected $kind"
                    "Selected $kind: $label"
                } else {
                    "Persisted $kind unreadable (re-pick JPG/PNG/MP4/MKV)."
                }
            }
        }
        refreshMediaStatusText()
        container.addView(tvMediaStatus)

        val btnPickMedia = MaterialButton(activity).apply {
            text = "Pick Photo / Video"
            textSize = 12f
            setTextColor(theme.textPrimaryColor)
            backgroundTintList = ColorStateList.valueOf(theme.subtleColor)
            strokeColor = ColorStateList.valueOf(theme.cardBorderColor)
            strokeWidth = dp(1)
            setOnClickListener {
                onHaptic()
                onPickCustomMedia {
                    refreshMediaStatusText()
                }
            }
        }
        container.addView(btnPickMedia)

        val tvMediaViewportLabel = TextView(activity).apply {
            text = "Media Viewport:"
            textSize = 11f
            setPadding(0, dp(8), 0, dp(2))
            setTextColor(theme.textSecondaryColor)
        }
        container.addView(tvMediaViewportLabel)

        val rgMediaViewport = RadioGroup(activity).apply { orientation = RadioGroup.VERTICAL }
        val rbVpLeft = RadioButton(activity).apply {
            text = TftMediaViewportPreset.LEFT_COCKPIT.label
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        val rbVpTop = RadioButton(activity).apply {
            text = TftMediaViewportPreset.TOP_PANORAMA.label
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        val rbVpFull = RadioButton(activity).apply {
            text = TftMediaViewportPreset.FULL_CANVAS.label
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        rgMediaViewport.addView(rbVpLeft)
        rgMediaViewport.addView(rbVpTop)
        rgMediaViewport.addView(rbVpFull)
        when (TftMediaViewportPreset.fromKey(appSettings.customMediaViewportPreset)) {
            TftMediaViewportPreset.TOP_PANORAMA -> rbVpTop.isChecked = true
            TftMediaViewportPreset.FULL_CANVAS -> rbVpFull.isChecked = true
            TftMediaViewportPreset.LEFT_COCKPIT -> rbVpLeft.isChecked = true
        }
        container.addView(rgMediaViewport)

        val tvMediaScaleLabel = TextView(activity).apply {
            text = "Media Scaling:"
            textSize = 11f
            setPadding(0, dp(6), 0, dp(2))
            setTextColor(theme.textSecondaryColor)
        }
        container.addView(tvMediaScaleLabel)

        val rgMediaScale = RadioGroup(activity).apply { orientation = RadioGroup.VERTICAL }
        val rbScaleCrop = RadioButton(activity).apply {
            text = TftMediaScaleMode.CENTER_CROP.label
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        val rbScaleFit = RadioButton(activity).apply {
            text = TftMediaScaleMode.FIT_LETTERBOX.label
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        rgMediaScale.addView(rbScaleCrop)
        rgMediaScale.addView(rbScaleFit)
        when (TftMediaScaleMode.fromKey(appSettings.customMediaScaleMode)) {
            TftMediaScaleMode.FIT_LETTERBOX -> rbScaleFit.isChecked = true
            TftMediaScaleMode.CENTER_CROP -> rbScaleCrop.isChecked = true
        }
        container.addView(rgMediaScale)

        val tvMediaFpsLabel = TextView(activity).apply {
            text = "Video FPS Cap:"
            textSize = 11f
            setPadding(0, dp(6), 0, dp(2))
            setTextColor(theme.textSecondaryColor)
        }
        container.addView(tvMediaFpsLabel)

        val tvMediaFpsHint = TextView(activity).apply {
            text = "15–20 FPS is safest on cluster Wi-Fi; 24–30 FPS lowers per-frame JPEG detail to fit the 550 µs UDP budget."
            textSize = 10.5f
            setPadding(0, 0, 0, dp(2))
            setTextColor(theme.textSecondaryColor)
        }
        container.addView(tvMediaFpsHint)

        val rgMediaFps = RadioGroup(activity).apply { orientation = RadioGroup.VERTICAL }
        val rbFps15 = RadioButton(activity).apply {
            text = TftMediaFpsPreset.FPS_15.label
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        val rbFps20 = RadioButton(activity).apply {
            text = TftMediaFpsPreset.FPS_20.label
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        val rbFps24 = RadioButton(activity).apply {
            text = TftMediaFpsPreset.FPS_24.label
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        val rbFps30 = RadioButton(activity).apply {
            text = TftMediaFpsPreset.FPS_30.label
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        rgMediaFps.addView(rbFps15)
        rgMediaFps.addView(rbFps20)
        rgMediaFps.addView(rbFps24)
        rgMediaFps.addView(rbFps30)
        when (TftMediaFpsPreset.fromKey(appSettings.customMediaFpsPreset)) {
            TftMediaFpsPreset.FPS_20 -> rbFps20.isChecked = true
            TftMediaFpsPreset.FPS_24 -> rbFps24.isChecked = true
            TftMediaFpsPreset.FPS_30 -> rbFps30.isChecked = true
            TftMediaFpsPreset.FPS_15 -> rbFps15.isChecked = true
        }
        container.addView(rgMediaFps)

        val resolveSelectedFpsKey = {
            when {
                rbFps20.isChecked -> TftMediaFpsPreset.FPS_20.key
                rbFps24.isChecked -> TftMediaFpsPreset.FPS_24.key
                rbFps30.isChecked -> TftMediaFpsPreset.FPS_30.key
                else -> TftMediaFpsPreset.FPS_15.key
            }
        }

        val liveMediaApply = {
            appSettings.customMediaViewportPreset = when {
                rbVpTop.isChecked -> TftMediaViewportPreset.TOP_PANORAMA.key
                rbVpFull.isChecked -> TftMediaViewportPreset.FULL_CANVAS.key
                else -> TftMediaViewportPreset.LEFT_COCKPIT.key
            }
            appSettings.customMediaScaleMode = if (rbScaleFit.isChecked) {
                TftMediaScaleMode.FIT_LETTERBOX.key
            } else {
                TftMediaScaleMode.CENTER_CROP.key
            }
            appSettings.customMediaFpsPreset = resolveSelectedFpsKey()
            TftWifiMirrorManager.getInstance(activity).updateCustomMediaConfigIfActive()
        }
        rgMediaViewport.setOnCheckedChangeListener { _, _ -> liveMediaApply() }
        rgMediaScale.setOnCheckedChangeListener { _, _ -> liveMediaApply() }
        rgMediaFps.setOnCheckedChangeListener { _, _ -> liveMediaApply() }

        val tvCastHeader = TextView(activity).apply {
            text = "Cast App NS400Z Safe Viewport & Landscape:"
            textSize = 12f
            setPadding(0, dp(10), 0, dp(4))
            setTextColor(theme.textPrimaryColor)
        }
        container.addView(tvCastHeader)

        val rgCastLayout = RadioGroup(activity).apply { orientation = RadioGroup.VERTICAL }
        val rbCastFit = RadioButton(activity).apply {
            text = "Fit Viewport (Uncropped • Above Speedo)"
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        val rbCastFill = RadioButton(activity).apply {
            text = "Fill Safe Viewport (Top-Anchored • Above Speedo)"
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        val rbCastRot90 = RadioButton(activity).apply {
            text = "Auto-Panorama (Full 784px Wide • Above Speedo)"
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        rgCastLayout.addView(rbCastFit)
        rgCastLayout.addView(rbCastFill)
        rgCastLayout.addView(rbCastRot90)
        when (appSettings.tftCastLayoutMode) {
            AppSettings.CAST_LAYOUT_FILL -> rbCastFill.isChecked = true
            AppSettings.CAST_LAYOUT_ROT90 -> rbCastRot90.isChecked = true
            else -> rbCastFit.isChecked = true
        }
        container.addView(rgCastLayout)

        val cbAutoOpenMaps = CheckBox(activity).apply {
            text = "Auto-open Google Maps when starting Live Cast"
            isChecked = appSettings.isTftCastAutoOpenMapsEnabled
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
            setPadding(0, dp(8), 0, 0)
        }
        container.addView(cbAutoOpenMaps)

        val cbAlignLeft = CheckBox(activity).apply {
            text = "Reposition Cast to Left (Split Cockpit • Anti-Tachometer)"
            isChecked = appSettings.isTftCastAlignLeftEnabled
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
        }
        container.addView(cbAlignLeft)

        val canWriteRotation = Settings.System.canWrite(activity)
        val cbForceLandscape = CheckBox(activity).apply {
            text = if (canWriteRotation) {
                "Auto-lock phone to Landscape during Live Cast"
            } else {
                "Auto-lock phone to Landscape during Cast (tap to allow)"
            }
            isChecked = appSettings.isTftCastForceLandscapeEnabled
            setTextColor(theme.textSecondaryColor)
            textSize = 12f
            setOnClickListener {
                if (isChecked && !Settings.System.canWrite(activity)) {
                    try {
                        activity.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                                Uri.parse("package:${activity.packageName}")
                            )
                        )
                    } catch (_: Exception) {}
                }
            }
        }
        container.addView(cbForceLandscape)

        val etDebugHost: EditText? = if (com.pulsarnav.app.BuildConfig.DEBUG) {
            val tvDebugHostHeader = TextView(activity).apply {
                text = "Debug Mock Cluster IP (Home Wi-Fi Test • Debug Only):"
                textSize = 12f
                setPadding(0, dp(12), 0, dp(2))
                setTextColor(theme.accentColor)
            }
            container.addView(tvDebugHostHeader)
            createThemedEditText(
                "Mock host IP (e.g. 192.168.1.42, blank = bike)",
                appSettings.tftDebugHostOverride,
                android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            ).also {
                container.addView(it)
            }
        } else {
            null
        }

        val scrollWrapper = ScrollView(activity).apply { addView(container) }

        MaterialAlertDialogBuilder(activity)
            .setTitle("TFT Wi-Fi & Display Config")
            .setView(scrollWrapper)
            .setPositiveButton("Save") { _, _ ->
                appSettings.tftWifiSsid = etSsid.text.toString().trim()
                appSettings.tftWifiVin = etVin.text.toString().trim()
                appSettings.tftWifiPassphrase = etPass.text.toString().trim()
                if (com.pulsarnav.app.BuildConfig.DEBUG) {
                    appSettings.tftDebugHostOverride = etDebugHost?.text?.toString()?.trim().orEmpty()
                }
                appSettings.clusterConsoleType = when {
                    rbConsoleTft.isChecked -> AppSettings.CLUSTER_CONSOLE_TFT
                    rbConsoleLcd.isChecked -> AppSettings.CLUSTER_CONSOLE_LCD
                    else -> AppSettings.CLUSTER_CONSOLE_AUTO
                }
                val nextMode = when {
                    rbHud.isChecked -> AppSettings.TFT_MODE_HUD
                    rbCustomMedia.isChecked -> AppSettings.TFT_MODE_CUSTOM_MEDIA
                    else -> AppSettings.TFT_MODE_LIVE_MAP
                }
                appSettings.tftMirrorMode = nextMode
                appSettings.customMediaViewportPreset = when {
                    rbVpTop.isChecked -> TftMediaViewportPreset.TOP_PANORAMA.key
                    rbVpFull.isChecked -> TftMediaViewportPreset.FULL_CANVAS.key
                    else -> TftMediaViewportPreset.LEFT_COCKPIT.key
                }
                appSettings.customMediaScaleMode = if (rbScaleFit.isChecked) {
                    TftMediaScaleMode.FIT_LETTERBOX.key
                } else {
                    TftMediaScaleMode.CENTER_CROP.key
                }
                appSettings.customMediaFpsPreset = resolveSelectedFpsKey()
                appSettings.tftCastLayoutMode = when {
                    rbCastFill.isChecked -> AppSettings.CAST_LAYOUT_FILL
                    rbCastRot90.isChecked -> AppSettings.CAST_LAYOUT_ROT90
                    else -> AppSettings.CAST_LAYOUT_FIT
                }
                appSettings.isTftCastAutoOpenMapsEnabled = cbAutoOpenMaps.isChecked
                appSettings.isTftCastAlignLeftEnabled = cbAlignLeft.isChecked
                appSettings.isTftCastForceLandscapeEnabled = cbForceLandscape.isChecked
                val wifiMgr = TftWifiMirrorManager.getInstance(activity)
                wifiMgr.switchHeadlessModeIfActive(nextMode)
                wifiMgr.updateCustomMediaConfigIfActive()
                onConsoleTypeChanged()
                if (!isWifiEnabled()) {
                    onFeedback("TFT settings saved • Remember to turn on Wi-Fi before casting", true)
                } else {
                    onFeedback("TFT settings saved", false)
                }
            }
            .setNeutralButton("Clear Wi-Fi") { _, _ ->
                appSettings.tftWifiSsid = ""
                appSettings.tftWifiVin = ""
                appSettings.tftWifiPassphrase = ""
                if (com.pulsarnav.app.BuildConfig.DEBUG) {
                    appSettings.tftDebugHostOverride = ""
                }
                onFeedback("TFT Wi-Fi credentials cleared", false)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun showNavigationHubBottomSheet(initialInput: String? = null, autoStart: Boolean = false) {
        val mapEngine = TftNavigationMapEngine.getInstance(activity)
        val tftEnabled = isTftUiEnabled()
        if (tftEnabled) {
            mapEngine.startLocationTracking()
        }
        val dialog = BottomSheetDialog(activity, R.style.ObsidianBottomSheetDialog)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val sheetBinding = BottomSheetNavigationHubBinding.inflate(LayoutInflater.from(activity))
        dialog.setContentView(sheetBinding.root)

        val theme = themeProvider()
        val dp = { v: Int -> CockpitThemeApplier.dpToPx(activity, v) }
        sheetBinding.layoutNavHubRoot.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            val r = dp(24).toFloat()
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setColor(theme.surfaceColor)
            setStroke(dp(1), theme.cardBorderColor)
        }
        sheetBinding.ivNavHubIcon.apply {
            backgroundTintList = ColorStateList.valueOf(theme.subtleColor)
            imageTintList = ColorStateList.valueOf(theme.accentColor)
        }
        sheetBinding.layoutNavSearchBox.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(14).toFloat()
            setColor(theme.cardColor)
            setStroke(dp(1), theme.cardBorderColor)
        }
        sheetBinding.etNavDestination.setTextColor(theme.textPrimaryColor)
        sheetBinding.etNavDestination.setHintTextColor(theme.textSecondaryColor)
        sheetBinding.ivNavVoiceSearch.imageTintList = ColorStateList.valueOf(theme.accentColor)
        sheetBinding.cardClipboardSuggestion.apply {
            setCardBackgroundColor(theme.subtleColor)
            strokeColor = theme.borderColor
        }
        sheetBinding.tvClipboardPinLabel.setTextColor(theme.textPrimaryColor)
        sheetBinding.tvClipboardRouteAction.setTextColor(theme.accentColor)
        sheetBinding.cardSearchResults.apply {
            setCardBackgroundColor(theme.cardColor)
            strokeColor = theme.cardBorderColor
        }
        sheetBinding.cardNavPreview.setCardBackgroundColor(theme.cardColor)
        sheetBinding.cardNavPreview.strokeColor = theme.cardBorderColor
        sheetBinding.btnStartTftRoute.apply {
            backgroundTintList = ColorStateList.valueOf(theme.primaryColor)
            setTextColor(theme.onPrimaryColor)
            iconTint = ColorStateList.valueOf(theme.onPrimaryColor)
        }
        sheetBinding.btnLaunchGoogleMaps.apply {
            strokeColor = ColorStateList.valueOf(theme.cardBorderColor)
            setTextColor(theme.textPrimaryColor)
        }
        sheetBinding.btnStopTftRoute.apply {
            strokeColor = ColorStateList.valueOf(theme.borderColor)
            setTextColor(theme.accentColor)
        }

        val bikeName = VehicleCatalog.getLocalizedBikeName(
            appSettings.getActiveBikeProfile(),
            appSettings.getActiveCountryProfile()
        )
        if (tftEnabled) {
            sheetBinding.tvNavHubTitle.text = "TFT Motorcycle Navigation"
            sheetBinding.tvNavHubSubtitle.text = "$bikeName 800×480 Live Map & Cluster TBT"
            sheetBinding.btnStartTftRoute.visibility = View.VISIBLE
        } else {
            sheetBinding.tvNavHubTitle.text = "Motorcycle Navigation"
            sheetBinding.tvNavHubSubtitle.text = "$bikeName Turn-by-Turn & Quick Destinations"
            sheetBinding.btnStartTftRoute.visibility = View.GONE
            sheetBinding.btnLaunchGoogleMaps.text = if (appSettings.preferredNavApp == AppSettings.NAV_APP_WAZE) {
                "Start Waze Navigation"
            } else {
                "Start Google Maps"
            }
        }

        val savedQuickPlaces = buildList {
            if (NavigationIntentLauncher.hasValidCoordinates(appSettings.homeLat, appSettings.homeLng)) {
                val lbl = appSettings.homeAddress.trim().ifBlank { "Home" }
                add(PlaceSuggestion("Home", lbl, appSettings.homeLat, appSettings.homeLng, source = "saved"))
            }
            if (NavigationIntentLauncher.hasValidCoordinates(appSettings.workLat, appSettings.workLng)) {
                val lbl = appSettings.workAddress.trim().ifBlank { "Work" }
                add(PlaceSuggestion("Work", lbl, appSettings.workLat, appSettings.workLng, source = "saved"))
            }
            if (NavigationIntentLauncher.hasValidCoordinates(appSettings.favPlaceLat, appSettings.favPlaceLng)) {
                val lbl = appSettings.favPlaceAddress.trim().ifBlank { "Favorite" }
                add(PlaceSuggestion(lbl, "Saved favorite", appSettings.favPlaceLat, appSettings.favPlaceLng, source = "saved"))
            }
        }

        var searchJob: Job? = null
        var selectedExactTarget: PlaceSuggestion? = null
        var suppressNextSearch = false

        sheetBinding.ivDismissNavHub.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            searchJob?.cancel()
            onClearVoiceSearchCallback()
        }

        fun ensureTftMirrorReadyForRoute() {
            val wifiMgr = TftWifiMirrorManager.getInstance(activity)
            BikeBleForegroundService.startForLocationNavigation(activity)
            if (wifiMgr.mirrorState.value.status == TftMirrorStatus.IDLE) {
                appSettings.tftMirrorMode = AppSettings.TFT_MODE_LIVE_MAP
                if (isAccountTabVisible.value || isFullscreenShowing()) {
                    wifiMgr.startLocalDebugPreview()
                }
            }
        }

        fun onRouteResolvedUi(ok: Boolean, fallbackLabel: String, message: String, autoDismissSheet: Boolean) {
            activity.runOnUiThread {
                sheetBinding.pbNavResolving.visibility = View.GONE
                sheetBinding.btnStartTftRoute.isEnabled = true
                if (ok) {
                    val state = mapEngine.uiState.value
                    sheetBinding.tvNavPreviewTitle.text = state.destinationLabel.ifBlank { fallbackLabel }
                    sheetBinding.tvNavPreviewStats.text = listOfNotNull(
                        state.remainingDistanceText.ifBlank { null },
                        state.remainingEtaText.ifBlank { null }
                    ).joinToString(" • ").ifBlank { "Route ready" }
                    sheetBinding.btnStopTftRoute.visibility = View.VISIBLE
                    if (!isLocationEnabled()) {
                        onFeedback("GPS is OFF — $message (turn ON Location for live tracking)", true)
                    } else {
                        onFeedback(message, false)
                    }
                    if (autoDismissSheet) {
                        activity.lifecycleScope.launch {
                            delay(850)
                            if (dialog.isShowing) dialog.dismiss()
                        }
                    }
                } else {
                    sheetBinding.tvNavPreviewStats.text = message
                    onFeedback(message, true)
                }
            }
        }

        fun performStartExactTarget(place: PlaceSuggestion, autoDismissSheet: Boolean = true) {
            if (!tftEnabled) {
                onLaunchNavigationDestination("${place.lat},${place.lng}")
                dialog.dismiss()
                return
            }
            selectedExactTarget = place
            suppressNextSearch = true
            sheetBinding.etNavDestination.setText(place.title)
            sheetBinding.etNavDestination.setSelection(place.title.length)
            sheetBinding.cardSearchResults.visibility = View.GONE
            sheetBinding.layoutRecentSection.visibility = View.VISIBLE
            sheetBinding.cardNavPreview.visibility = View.VISIBLE
            sheetBinding.pbNavResolving.visibility = View.VISIBLE
            sheetBinding.tvNavPreviewTitle.text = place.title
            sheetBinding.tvNavPreviewStats.text = "Calculating Open TFT Map route..."
            sheetBinding.btnStartTftRoute.isEnabled = false
            sheetBinding.btnStopTftRoute.visibility = View.GONE

            ensureTftMirrorReadyForRoute()
            mapEngine.startRouteToExactCoordinates(place.lat, place.lng, place.title) { ok, message ->
                onRouteResolvedUi(ok, place.title, message, autoDismissSheet)
            }
        }

        fun performStartRoute(targetInput: String, autoDismissSheet: Boolean = autoStart) {
            val q = targetInput.trim()
            if (q.isBlank()) {
                onFeedback("Please enter a destination or address", true)
                return
            }
            if (!tftEnabled) {
                onLaunchNavigationDestination(q)
                dialog.dismiss()
                return
            }
            val exact = selectedExactTarget
            if (exact != null && exact.title.equals(q, ignoreCase = true)) {
                performStartExactTarget(exact, autoDismissSheet)
                return
            }
            sheetBinding.cardSearchResults.visibility = View.GONE
            sheetBinding.layoutRecentSection.visibility = View.VISIBLE
            val parsedPreview = TftMapMathAndParser.parseSharedMapInput(q)
            val displayLabel = parsedPreview?.label?.takeIf {
                it.isNotBlank() && !it.startsWith("http", ignoreCase = true)
            } ?: q.take(40)

            sheetBinding.cardNavPreview.visibility = View.VISIBLE
            sheetBinding.pbNavResolving.visibility = View.VISIBLE
            sheetBinding.tvNavPreviewTitle.text = displayLabel
            sheetBinding.tvNavPreviewStats.text = if (parsedPreview?.urlToResolve != null) {
                "Extracting exact Google Maps pin..."
            } else {
                "Resolving coordinates over mobile data..."
            }
            sheetBinding.btnStartTftRoute.isEnabled = false
            sheetBinding.btnStopTftRoute.visibility = View.GONE

            ensureTftMirrorReadyForRoute()
            mapEngine.startRouteFromInput(q) { ok, message ->
                onRouteResolvedUi(ok, displayLabel, message, autoDismissSheet)
            }
        }

        fun renderSuggestionRows(results: List<PlaceSuggestion>) {
            sheetBinding.layoutSearchResults.removeAllViews()
            if (results.isEmpty()) {
                sheetBinding.cardSearchResults.visibility = View.GONE
                sheetBinding.layoutRecentSection.visibility = View.VISIBLE
                return
            }
            sheetBinding.cardSearchResults.visibility = View.VISIBLE
            sheetBinding.layoutRecentSection.visibility = View.GONE
            results.take(5).forEachIndexed { index, item ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    minimumHeight = dp(50)
                    isClickable = true
                    isFocusable = true
                    setBackgroundResource(R.drawable.rounded_box)
                    backgroundTintList = ColorStateList.valueOf(theme.surfaceColor)
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    setOnClickListener {
                        onHaptic()
                        performStartExactTarget(item, autoDismissSheet = true)
                    }
                }
                val iconRes = when (item.source) {
                    "saved" -> R.drawable.ic_home
                    "recent" -> R.drawable.ic_trips
                    else -> R.drawable.ic_navigation
                }
                val icon = ImageView(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                    setImageResource(iconRes)
                    imageTintList = ColorStateList.valueOf(theme.accentColor)
                }
                val textCol = LinearLayout(activity).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(10)
                        marginEnd = dp(8)
                    }
                    orientation = LinearLayout.VERTICAL
                }
                val tvTitle = TextView(activity).apply {
                    text = item.title
                    textSize = 13.5f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(theme.textPrimaryColor)
                }
                val tvSub = TextView(activity).apply {
                    text = item.subtitle
                    textSize = 11f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(theme.textSecondaryColor)
                }
                textCol.addView(tvTitle)
                textCol.addView(tvSub)
                row.addView(icon)
                row.addView(textCol)

                val distText = item.distanceMeters?.let { d ->
                    TftMapMathAndParser.formatDistanceMeters(d.toInt())
                }
                if (!distText.isNullOrBlank()) {
                    val tvDist = TextView(activity).apply {
                        text = distText
                        textSize = 11f
                        setTypeface(null, android.graphics.Typeface.BOLD)
                        setTextColor(theme.accentColor)
                        setPadding(dp(8), dp(3), dp(8), dp(3))
                        setBackgroundResource(R.drawable.pill_badge)
                        backgroundTintList = ColorStateList.valueOf(theme.subtleColor)
                    }
                    row.addView(tvDist)
                }
                sheetBinding.layoutSearchResults.addView(row)
                if (index < results.take(5).lastIndex) {
                    sheetBinding.layoutSearchResults.addView(View(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(5))
                    })
                }
            }
        }

        fun scheduleLivePlaceSearch(rawText: String) {
            searchJob?.cancel()
            val q = rawText.trim()
            val looksLikeRawUrl = q.startsWith("http", ignoreCase = true) ||
                q.startsWith("geo:", ignoreCase = true) ||
                q.startsWith("google.navigation:", ignoreCase = true)
            if (q.isEmpty() || looksLikeRawUrl) {
                sheetBinding.pbNavSearch.visibility = View.GONE
                sheetBinding.cardSearchResults.visibility = View.GONE
                sheetBinding.layoutRecentSection.visibility = View.VISIBLE
                return
            }
            searchJob = activity.lifecycleScope.launch {
                val recents = TftMapMathAndParser.parseRecentDests(appSettings.navV2RecentDestsJson)
                if (q.length < 2) {
                    val quick = mapEngine.searchPlaces(q, savedQuickPlaces, recents, limit = 5)
                    sheetBinding.pbNavSearch.visibility = View.GONE
                    renderSuggestionRows(quick)
                    return@launch
                }
                sheetBinding.pbNavSearch.visibility = View.VISIBLE
                delay(280L)
                val results = mapEngine.searchPlaces(q, savedQuickPlaces, recents, limit = 6)
                sheetBinding.pbNavSearch.visibility = View.GONE
                if (dialog.isShowing && sheetBinding.etNavDestination.text.toString().trim() == q) {
                    renderSuggestionRows(results)
                }
            }
        }

        sheetBinding.ivNavVoiceSearch.setOnClickListener {
            onHaptic()
            onLaunchVoiceSearch { spoken ->
                if (dialog.isShowing) {
                    selectedExactTarget = null
                    suppressNextSearch = false
                    sheetBinding.etNavDestination.setText(spoken)
                    sheetBinding.etNavDestination.setSelection(spoken.length)
                }
            }
        }

        if (initialInput.isNullOrBlank()) {
            val cm = activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            val clipText = try {
                cm?.primaryClip?.getItemAt(0)?.coerceToText(activity)?.toString()?.trim()
            } catch (_: Exception) {
                null
            }
            val parsedClip = if (!clipText.isNullOrBlank() && (
                    clipText.contains("maps.app.goo.gl", ignoreCase = true) ||
                        clipText.contains("google.com/maps", ignoreCase = true) ||
                        clipText.startsWith("geo:", ignoreCase = true) ||
                        Regex("""^\s*-?\d+\.\d+\s*,\s*-?\d+\.\d+\s*$""").matches(clipText)
                    )
            ) {
                TftMapMathAndParser.parseSharedMapInput(clipText)
            } else null

            if (parsedClip != null && !parsedClip.label.equals(mapEngine.uiState.value.destinationLabel, ignoreCase = true)) {
                sheetBinding.cardClipboardSuggestion.visibility = View.VISIBLE
                sheetBinding.tvClipboardPinLabel.text = parsedClip.label.ifBlank { "Copied Map Pin" }
                sheetBinding.cardClipboardSuggestion.setOnClickListener {
                    onHaptic()
                    sheetBinding.cardClipboardSuggestion.visibility = View.GONE
                    if (parsedClip.lat != null && parsedClip.lng != null) {
                        performStartExactTarget(
                            PlaceSuggestion(
                                title = parsedClip.label,
                                subtitle = "Copied pin",
                                lat = parsedClip.lat,
                                lng = parsedClip.lng,
                                source = "saved"
                            ),
                            autoDismissSheet = true
                        )
                    } else {
                        performStartRoute(clipText!!, autoDismissSheet = true)
                    }
                }
            }
        }

        sheetBinding.etNavDestination.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                sheetBinding.ivNavClearInput.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
            override fun afterTextChanged(s: Editable?) {
                val text = s?.toString().orEmpty()
                if (suppressNextSearch) {
                    suppressNextSearch = false
                    return
                }
                if (selectedExactTarget != null && !selectedExactTarget!!.title.equals(text.trim(), ignoreCase = true)) {
                    selectedExactTarget = null
                }
                scheduleLivePlaceSearch(text)
            }
        })
        sheetBinding.ivNavClearInput.setOnClickListener {
            selectedExactTarget = null
            sheetBinding.etNavDestination.setText("")
        }

        val currentState = mapEngine.uiState.value
        val isAlreadyRunning = tftEnabled && (currentState.routeActive || mapEngine.hasPendingRoute())
        if (isAlreadyRunning) {
            sheetBinding.cardNavPreview.visibility = View.VISIBLE
            sheetBinding.tvNavPreviewTitle.text = currentState.destinationLabel.ifBlank { "Active Route" }
            sheetBinding.tvNavPreviewStats.text = listOfNotNull(
                currentState.remainingDistanceText.ifBlank { null },
                currentState.remainingEtaText.ifBlank { null }
            ).joinToString(" • ").ifBlank { "Active on TFT Cluster" }
            sheetBinding.btnStopTftRoute.visibility = View.VISIBLE
        }

        fun refreshRecentList() {
            sheetBinding.layoutRecentList.removeAllViews()
            val recents = TftMapMathAndParser.parseRecentDests(appSettings.navV2RecentDestsJson)
            if (recents.isEmpty()) {
                val emptyTv = TextView(activity).apply {
                    text = if (tftEnabled) {
                        "No recent trips yet. Search above or tap Share → PulsarNav in Google Maps."
                    } else {
                        "No recent trips yet. Search above to start turn-by-turn navigation."
                    }
                    textSize = 12f
                    setTextColor(theme.textSecondaryColor)
                    setPadding(0, dp(4), 0, dp(8))
                }
                sheetBinding.layoutRecentList.addView(emptyTv)
            } else {
                for (dest in recents.take(5)) {
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            dp(44)
                        )
                        isClickable = true
                        isFocusable = true
                        setBackgroundResource(R.drawable.rounded_box)
                        backgroundTintList = ColorStateList.valueOf(theme.cardColor)
                        setPadding(dp(12), dp(8), dp(12), dp(8))
                        setOnClickListener {
                            onHaptic()
                            if (tftEnabled && NavigationIntentLauncher.hasValidCoordinates(dest.lat, dest.lng)) {
                                performStartExactTarget(
                                    PlaceSuggestion(
                                        title = dest.name,
                                        subtitle = "Recent trip",
                                        lat = dest.lat,
                                        lng = dest.lng,
                                        source = "recent"
                                    ),
                                    autoDismissSheet = true
                                )
                            } else if (tftEnabled) {
                                suppressNextSearch = true
                                sheetBinding.etNavDestination.setText(dest.name)
                                sheetBinding.etNavDestination.setSelection(dest.name.length)
                                performStartRoute(dest.name, autoDismissSheet = true)
                            } else {
                                onLaunchNavigationDestination(dest.name)
                                dialog.dismiss()
                            }
                        }
                    }
                    val icon = ImageView(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(20), dp(20))
                        setImageResource(R.drawable.ic_trips)
                        imageTintList = ColorStateList.valueOf(theme.accentColor)
                    }
                    val label = TextView(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = dp(10)
                        }
                        text = dest.name
                        textSize = 13f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        setTextColor(theme.textPrimaryColor)
                    }
                    val arrow = ImageView(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
                        setImageResource(R.drawable.ic_navigation)
                        imageTintList = ColorStateList.valueOf(theme.textSecondaryColor)
                        rotation = 45f
                    }
                    row.addView(icon)
                    row.addView(label)
                    row.addView(arrow)
                    sheetBinding.layoutRecentList.addView(row)
                    sheetBinding.layoutRecentList.addView(View(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(6))
                    })
                }
            }
        }
        refreshRecentList()

        fun startForActiveCluster(query: String) {
            if (tftEnabled) {
                performStartRoute(query, autoDismissSheet = true)
            } else {
                onLaunchNavigationDestination(query)
                dialog.dismiss()
            }
        }

        sheetBinding.chipNavHome.setOnClickListener {
            onHaptic()
            if (tftEnabled && NavigationIntentLauncher.hasValidCoordinates(appSettings.homeLat, appSettings.homeLng)) {
                val lbl = appSettings.homeAddress.trim().ifBlank { "Home" }
                performStartExactTarget(
                    PlaceSuggestion("Home", lbl, appSettings.homeLat, appSettings.homeLng, source = "saved"),
                    autoDismissSheet = true
                )
            } else {
                val addr = appSettings.homeAddress.ifBlank { "Home" }
                suppressNextSearch = addr != "Home"
                sheetBinding.etNavDestination.setText(addr)
                sheetBinding.etNavDestination.setSelection(sheetBinding.etNavDestination.text.length)
                if (addr != "Home" || !tftEnabled) startForActiveCluster(addr)
            }
        }
        sheetBinding.chipNavWork.setOnClickListener {
            onHaptic()
            if (tftEnabled && NavigationIntentLauncher.hasValidCoordinates(appSettings.workLat, appSettings.workLng)) {
                val lbl = appSettings.workAddress.trim().ifBlank { "Work" }
                performStartExactTarget(
                    PlaceSuggestion("Work", lbl, appSettings.workLat, appSettings.workLng, source = "saved"),
                    autoDismissSheet = true
                )
            } else {
                val addr = appSettings.workAddress.ifBlank { "Work" }
                suppressNextSearch = addr != "Work"
                sheetBinding.etNavDestination.setText(addr)
                sheetBinding.etNavDestination.setSelection(sheetBinding.etNavDestination.text.length)
                if (addr != "Work" || !tftEnabled) startForActiveCluster(addr)
            }
        }
        sheetBinding.chipNavPetrol.setOnClickListener {
            onHaptic()
            sheetBinding.etNavDestination.setText("Petrol Pump")
            sheetBinding.etNavDestination.setSelection(sheetBinding.etNavDestination.text.length)
            if (!tftEnabled) startForActiveCluster("Petrol Pump")
        }
        sheetBinding.chipNavHospital.setOnClickListener {
            onHaptic()
            sheetBinding.etNavDestination.setText("Hospital")
            sheetBinding.etNavDestination.setSelection(sheetBinding.etNavDestination.text.length)
            if (!tftEnabled) startForActiveCluster("Hospital")
        }
        sheetBinding.chipNavService.setOnClickListener {
            onHaptic()
            sheetBinding.etNavDestination.setText("Bajaj Service Center")
            sheetBinding.etNavDestination.setSelection(sheetBinding.etNavDestination.text.length)
            if (!tftEnabled) startForActiveCluster("Bajaj Service Center")
        }

        sheetBinding.btnStartTftRoute.setOnClickListener {
            onHaptic()
            performStartRoute(sheetBinding.etNavDestination.text.toString(), autoDismissSheet = true)
        }

        sheetBinding.etNavDestination.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_SEARCH) {
                startForActiveCluster(sheetBinding.etNavDestination.text.toString())
                true
            } else false
        }

        sheetBinding.btnLaunchGoogleMaps.setOnClickListener {
            val q = sheetBinding.etNavDestination.text.toString().trim()
            if (q.isNotBlank()) {
                onLaunchNavigationDestination(q)
                dialog.dismiss()
            } else {
                onLaunchGoogleMapsRide()
                dialog.dismiss()
            }
        }

        sheetBinding.btnStopTftRoute.setOnClickListener {
            mapEngine.clearActiveRoute()
            sheetBinding.cardNavPreview.visibility = View.GONE
            sheetBinding.btnStopTftRoute.visibility = View.GONE
            onFeedback("PulsarNav Live Map route cleared", false)
        }

        if (!initialInput.isNullOrBlank()) {
            val parsedShared = TftMapMathAndParser.parseSharedMapInput(initialInput)
            val cleanFieldText = parsedShared?.label?.takeIf {
                it.isNotBlank() && !it.startsWith("http", ignoreCase = true)
            } ?: initialInput
            suppressNextSearch = true
            sheetBinding.etNavDestination.setText(cleanFieldText)
            sheetBinding.etNavDestination.setSelection(cleanFieldText.length)
            if (autoStart) {
                performStartRoute(initialInput, autoDismissSheet = true)
            }
        } else {
            sheetBinding.etNavDestination.requestFocus()
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }

        dialog.show()
    }

    fun showMapsTbtTroubleshooterDialog() {
        val granted = isNotificationAccessGranted()
        val diag = GoogleMapsNotificationListener.diagnostics.value
        val activeRoute = TftNavigationMapEngine.getInstance(activity).uiState.value

        val tftEnabled = isTftUiEnabled()
        val statusLines = buildString {
            append("• Notification Access: ${if (granted) "GRANTED" else "MISSING"}\n")
            append("• Listener Service: ${if (diag.isConnected) "CONNECTED" else "DISCONNECTED"}\n")
            append("• Maps Notif in Shade: ${if (diag.mapsActiveInShade) "DETECTED" else "NOT FOUND"}\n")
            if (diag.lastNavSummary.isNotBlank()) {
                append("• Last TBT: ${diag.lastNavSummary}\n")
            }
            if (activeRoute.routeActive) {
                append("• Built-in Live Map Route: ${activeRoute.destinationLabel} (${activeRoute.remainingDistanceText})\n")
            }
            append("\nIf Google Maps is in mini PiP window with NO notification in the top shade (common on ColorOS / OxygenOS / RealmeUI):\n")
            append("1. Tap \"Maps Notifs\" below and turn ON Notifications -> \"Navigation\".\n")
            append("2. Tap \"Maps Battery\" and set to Unrestricted / Allow background activity.\n")
            if (tftEnabled) {
                append("3. Or inside Google Maps, tap Share -> PulsarNav to route directly on our 800×480 Live Map (works locked & needs zero Maps notification).")
            }
        }

        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle("Google Maps TBT Diagnostics")
            .setMessage(statusLines)
            .setPositiveButton("Maps Notifs") { _, _ ->
                openAppNotificationSettings("com.google.android.apps.maps")
            }
            .setNeutralButton("Maps Battery") { _, _ ->
                openAppDetailsSettings("com.google.android.apps.maps")
            }
        if (tftEnabled) {
            builder.setNegativeButton("Route in App") { _, _ ->
                showNavigationHubBottomSheet()
            }
        } else {
            builder.setNegativeButton("Close", null)
        }
        builder.show()
    }

    private fun openAppNotificationSettings(targetPackage: String) {
        try {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, targetPackage)
            }
            activity.startActivity(intent)
        } catch (_: Exception) {
            openAppDetailsSettings(targetPackage)
        }
    }

    private fun openAppDetailsSettings(targetPackage: String) {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$targetPackage")
            }
            activity.startActivity(intent)
        } catch (e: Exception) {
            onFeedback("Unable to open settings: ${e.message}", true)
        }
    }
}
