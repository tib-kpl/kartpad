package dev.kartpad.android

import android.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.net.Uri
import android.system.Os
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.RelativeLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.libsdl.app.KartPadJoystickHandler
import org.libsdl.app.SDLActivity
import org.libsdl.app.SDLSurface

class KartPadActivity : SDLActivity() {
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(KartPadStorageLocation.wrap(newBase))
    }

    private lateinit var kartPadOverlay: KartPadOverlayView
    private lateinit var menuButton: Button
    private lateinit var editorBar: LinearLayout
    private lateinit var editorLabel: TextView
    private lateinit var editorSize: SeekBar
    private lateinit var editorVisibility: Button
    private lateinit var editorBack: Button
    private lateinit var resetTouchLayoutButton: Button
    private var updatingEditorControls = false
    private var touchSettingsDialog: AlertDialog? = null
    private var resetTouchLayoutDialog: AlertDialog? = null
    private var kartPadMenu: PopupWindow? = null
    private var activityResumed = false
    private var activityHasFocus = false
    private var thermalMonitor: KartPadThermalMonitor? = null
    private var shaderPrecompilePlan: KartPadShaderPrecompile.LaunchPlan? = null
    private var shaderPrecompileController: KartPadShaderPrecompileController? = null
    private var shaderPrecompileOverlay: View? = null
    private var shaderPrecompileProgress: android.widget.ProgressBar? = null
    private var shaderPrecompileStatus: TextView? = null
    private val shaderPrecompilePoll = object : Runnable {
        override fun run() {
            val controller = shaderPrecompileController ?: return
            if (isFinishing || isDestroyed) return
            val raw = runCatching { nativeGetShaderPrecompileProgress() }.getOrNull()
            val snapshot = if (raw != null && raw.size >= 5) {
                KartPadShaderPrecompileController.ProgressSnapshot(
                    prewarmActive = raw[0] != 0,
                    prewarmRemaining = raw[1].coerceAtLeast(0),
                    prewarmTotal = raw[2].coerceAtLeast(0),
                    queuedPipelines = raw[3].coerceAtLeast(0),
                    createdPipelines = raw[4].coerceAtLeast(0),
                )
            } else {
                KartPadShaderPrecompileController.ProgressSnapshot(false, 0, 0, 0, 0)
            }
            val result = controller.step(android.os.SystemClock.elapsedRealtime(), snapshot)
            applyShaderPrecompileStep(result)
            if (result.phase != KartPadShaderPrecompileController.Phase.DONE) {
                window.decorView.postDelayed(this, KartPadShaderPrecompile.POLL_INTERVAL_MS)
            }
        }
    }
    private val slowRaceOffer = KartPadSlowRaceOffer()
    private val slowRaceCheck = object : Runnable {
        override fun run() {
            if (isFinishing || KartPadTouchSettings.thirtyFpsRaces(this@KartPadActivity) ||
                KartPadSlowRaceOffer.offered(this@KartPadActivity)) return
            val slowRaceFps = slowRaceOffer.sample(nativeRaceFramesPerSecond())
            if (slowRaceFps != null) offerThirtyFpsRaces(slowRaceFps)
            else window.decorView.postDelayed(this, KartPadSlowRaceOffer.POLL_MS)
        }
    }
    private var routedControllerButtons = 0
    // #402: with a controller connected and "hide touch controls" on, the ⋯ button
    // fades out too; any touch or mouse click brings it back for a few seconds.
    private var menuHiddenForController = false
    private val rehideMenu = Runnable { if (menuHiddenForController) setMenuShown(false) }
    private val loggedRoutedControllers = mutableSetOf<Int>()
    private var menuSafeInsetTop = 0
    private var menuSafeInsetEnd = 0
    private var menuSafeInsetBottom = 0
    private var menuSafeInsetsInitialized = false
    private var runtimeProfile = "base"
    private var ghostLicense = -1
    private var ghostSlot = -1
    private var ghostDownloaded = false
    private var retroGhostSelection: String? = null
    private var retroGhostStartupError: String? = null
    private var saveDocumentProfile: String? = null
    private var saveRestoreStartupError: String? = null
    private lateinit var inputManager: InputManager
    private lateinit var motionSteering: KartPadMotionSteering
    private var inputListenerRegistered = false
    private var debugLifecycleClearArmed = false
    private var debugActivityRecreateRequested = false
    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = refreshControllerHandoff()
        override fun onInputDeviceRemoved(deviceId: Int) = refreshControllerHandoff()
        override fun onInputDeviceChanged(deviceId: Int) = refreshControllerHandoff()
    }

    override fun createSDLSurface(context: Context): SDLSurface = KartPadSurface(context)

    // Classic or WiiCompiled graphics; see KartPadNativeRuntime.
    override fun getLibraries(): Array<String> = arrayOf("SDL3", KartPadNativeRuntime.libraryFor(this))

    override fun loadLibraries() {
        saveRestoreStartupError?.let { throw IllegalStateException(it) }
        super.loadLibraries()
        // SDL catches library/startup failures and does not start the guest.
        // Resume never runs this hook, so pending edits apply only at cold launch.
        if (BuildConfig.GAME_RUNTIME && !identityStartupChecked) {
            // The installer may have loaded libmain before updating Config.toml.
            // Reload once before guest startup; resume retains its live settings.
            nativeReloadRuntimeConfig()
            KartPadIdentityStorage.applyConsoleRecovery(filesDir)?.let { error ->
                throw IllegalStateException(error)
            }
            KartPadIdentityStorage.applyPending(filesDir)?.let { error ->
                throw IllegalStateException(error)
            }
            if (KartPadSaveStorage.hasPendingRetroGhost(filesDir)) {
                // Failure retains the request and the existing ghost collection.
                // Continue to the menu so the player can cancel or retry it.
                runCatching { nativeRetroGhostPending(retroGhostRoot(), true) }
                    .onFailure { retroGhostStartupError = it.message ?: getString(R.string.gm_the_pending_import_remains_staged_9e5a) }
            }
            identityStartupChecked = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Mark before recovery, resource install and SDL/native library loading.
        KartPadExitDiagnostics.mark(this, requestedRuntimeProfile())
        Os.setenv("KARTPAD_DIAGNOSTIC_BUILD", "${BuildConfig.VERSION_NAME}/${BuildConfig.VERSION_CODE}", true)
        saveDocumentProfile = savedInstanceState?.getString("save_document_profile")
            ?.takeIf { it in KartPadSaveStorage.profiles }
        ghostLicense = savedInstanceState?.getInt("ghost_license", -1) ?: -1
        ghostSlot = savedInstanceState?.getInt("ghost_slot", -1) ?: -1
        ghostDownloaded = savedInstanceState?.getBoolean("ghost_downloaded", false) ?: false
        retroGhostSelection = savedInstanceState?.getString("retro_ghost_selection")
        Os.setenv("KARTPAD_ANDROID_FILES_DIR", filesDir.absolutePath, true)
        Os.setenv("KARTPAD_ANDROID_CACHE_DIR", cacheDir.absolutePath, true)
        if (KartPadGamePack.required) {
            Os.setenv("KARTPAD_GAME_PACK", KartPadGamePack.file(this).absolutePath, true)
        }
        KartPadRendererDiagnostics.configure(this)
        if (BuildConfig.VERSION_NAME.contains("diagnostics")) Os.setenv("KARTPAD_FUNCTION_TIMING", "1", true)
        KartPadCharacterGraphicsTest.configure(this)
        if (BuildConfig.GAME_RUNTIME) {
            RetroRewindInstallStorage.recoverForLaunch(filesDir, requestedRuntimeProfile())
            if (!identityStartupChecked) {
                saveRestoreStartupError = KartPadProfileTransfer.applyPending(filesDir) { code ->
                    KartPadCountrySetting.setSavedCountry(this, code)
                }
                saveRestoreStartupError = saveRestoreStartupError ?: KartPadSaveStorage.applyPending(filesDir)
                saveRestoreStartupError = saveRestoreStartupError ?: KartPadMiiStorage.applyPending(filesDir)
            }
            KartPadRuntimeResources.install(this)
            KartPadTextureReplacements.recoverInterruptedImport(filesDir)
            configureRuntimeProfile()
            KartPadRetroRewindMods.syncForLaunch(filesDir, runtimeProfile)
            shaderPrecompilePlan = KartPadShaderPrecompile.prepareForLaunch(this, runtimeProfile)
            if (!identityStartupChecked) {
                KartPadPrivateServerSettings.configureLaunch(this)
                KartPadCountrySetting.configureLaunch(this)
                KartPadGameLanguage.configureLaunch(this)
                KartPadGpuDriverSettings.configureLaunch(this)
            }
            configureDebugLocalWfcRoute()
            configureDebugRkgInput()
            configureDebugStateTrace()
        }
        KartPadJoystickHandler.install()
        super.onCreate(savedInstanceState)
        KartPadPhoneAdviceDialog.warmUp()
        KartPadExitDiagnostics.mark(this, runtimeProfile)
        if (mBrokenLibraries) return
        if (KartPadNativeRuntime.fellBackToClassic) {
            android.widget.Toast.makeText(this,
                getString(R.string.gm_the_wiicompiled_graphics_beta_closed_4518), android.widget.Toast.LENGTH_LONG).show()
        }
        if (KartPadGpuDriverSettings.fellBackToSystem) {
            android.widget.Toast.makeText(this,
                getString(R.string.gm_the_gpu_driver_you_chose_8a32), android.widget.Toast.LENGTH_LONG).show()
        }
        // 120 FPS Races is experimental: if the game crashed last time with it on, turn it off.
        if (KartPadTouchSettings.activeFrameInterpolationFps(this) != 0 && KartPadExitDiagnostics.previousRunCrashed(this)) {
            KartPadTouchSettings.setFrameInterpolationFps(this, 0)
            android.widget.Toast.makeText(this,
                getString(R.string.gm_kartpad_closed_unexpectedly_with_fps_5e0b), android.widget.Toast.LENGTH_LONG).show()
        }
        // A minute of play means this start worked; see KartPadNativeRuntime.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
            {
                KartPadNativeRuntime.markStarted(filesDir)
                KartPadGpuDriverSettings.markStarted(this)
            }, KartPadNativeRuntime.HEALTHY_RUN_MS)
        // On the driver behind missing characters, point to Turnip once, after the game is up.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
            {
                if (!isFinishing && !isDestroyed) {
                    KartPadPhoneAdviceDialog.showOnceIfDriverNeeded(this) { showGpuDriverSettings() }
                }
            }, PHONE_ADVICE_DELAY_MS)
        // The runtime decides within seconds whether the chosen GPU driver loaded; say so if it didn't.
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
            {
                if (!isFinishing && KartPadGpuDriverSettings.loadProblem(this) != null) {
                    android.widget.Toast.makeText(this,
                        getString(R.string.gm_the_gpu_driver_you_chose_2e6f), android.widget.Toast.LENGTH_LONG).show()
                }
            }, 8_000)
        nativeEnableActivityRecreation()
        KartPadThermalScaler.setEnabled(KartPadTouchSettings.thermalAutoScale(this))
        thermalMonitor = KartPadThermalMonitor(
            context = this,
            onFactorChanged = { applyDisplaySettings() },
            onThermalNotice = { note ->
                if (!isFinishing && activityResumed) {
                    android.widget.Toast.makeText(this, note, android.widget.Toast.LENGTH_LONG).show()
                }
            },
        )
        applyDisplayRefreshMode()
        inputManager = getSystemService(InputManager::class.java)
        runDebugRetroRewindExtractionFixture()
        runDebugRetroRewindWorkerFixture()
        kartPadOverlay = KartPadOverlayView(this)
        val debugMotionSensorMode = if (BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME) {
            intent.getStringExtra(DEBUG_EXTRA_MOTION_SENSOR)?.also {
                check(it == "standard" || it == "inverted") {
                    "unsupported motion sensor fixture mode $it"
                }
                KartPadTouchSettings.setMotionEnabled(this, true)
                KartPadTouchSettings.setMotionInverted(this, it == "inverted")
                KartPadTouchSettings.setMotionSensitivity(this, 1f)
            }
        } else {
            null
        }
        motionSteering = KartPadMotionSteering(this, onShakeTrick = {
            kartPadOverlay.triggerShakeTrick()
        }) { value ->
            kartPadOverlay.post {
                if (kartPadOverlay.hasWindowFocus()) kartPadOverlay.setMotionSteering(value)
                if (debugMotionSensorMode != null) {
                    Log.i(
                        TAG,
                        "A4 motion sensor sample mode=$debugMotionSensorMode steering=$value",
                    )
                }
            }
        }
        val debugTouchOverlay = BuildConfig.DEBUG &&
            intent.getBooleanExtra(DEBUG_EXTRA_TOUCH_OVERLAY, false)
        val debugMultiPointer = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_MULTI_POINTER, false)
        val debugHitMap = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_HIT_MAP, false)
        val debugAccessibilityActions = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_ACCESSIBILITY_ACTIONS, false)
        val debugControllerSetup = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_CONTROLLER_SETUP, false)
        val debugMenu = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_MENU, false)
        val debugModalClear = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_MODAL_CLEAR, false)
        val debugLifecycleClear = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_LIFECYCLE_CLEAR, false)
        val debugActivityRecreate = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_ACTIVITY_RECREATE, false)
        val debugActivityRecreateRestored = debugActivityRecreate &&
            savedInstanceState?.getBoolean(DEBUG_STATE_ACTIVITY_RECREATE) == true
        val debugPersistence = if (BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME) {
            intent.getStringExtra(DEBUG_EXTRA_TOUCH_PERSISTENCE)
        } else {
            null
        }
        val debugTouchSettings = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_TOUCH_SETTINGS, false)
        val debugTouchSettingsFlow = if (BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME) {
            intent.getStringExtra(DEBUG_EXTRA_TOUCH_SETTINGS_FLOW)
        } else {
            null
        }
        val debugTouchEditor = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_TOUCH_EDITOR, false)
        val debugGasLock = BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME &&
            intent.getBooleanExtra(DEBUG_EXTRA_GAS_LOCK, false)
        kartPadOverlay.visibility = if (
            BuildConfig.GAME_RUNTIME || debugTouchOverlay || debugModalClear ||
                debugLifecycleClear || debugActivityRecreate || debugPersistence != null || debugTouchSettings ||
                debugTouchEditor || debugGasLock || debugHitMap || debugAccessibilityActions ||
                debugMotionSensorMode != null || debugTouchSettingsFlow != null
        ) {
            android.view.View.VISIBLE
        } else {
            android.view.View.GONE
        }
        mLayout.addView(
            kartPadOverlay,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        if (BuildConfig.GAME_RUNTIME) {
            addMenuButton()
            addLayoutEditorBar()
            KartPadDeviceRumble.attach(applicationContext)
            applyControllerMapping()
            applyDisplaySettings()
            kartPadOverlay.postDelayed({ applyDisplaySettings() }, 1_000L)
        } else if (debugControllerSetup) {
            addMenuButton()
            menuButton.postDelayed({ showControllerPlayers() }, 1_000L)
        } else if (debugMenu) {
            addMenuButton()
            menuButton.postDelayed({ showKartPadMenu() }, 1_000L)
        } else if (debugModalClear) {
            addMenuButton()
            kartPadOverlay.post {
                runCatching {
                    val held = kartPadOverlay.runDebugHoldAForModalFixture()
                    showKartPadMenu()
                    check(kartPadOverlay.debugTouchStateIsNeutral()) {
                        "touch state remained active after menu presentation"
                    }
                    Log.i(TAG, "A4 modal clear fixture passed $held neutral=0x0 owners=0")
                }.onFailure { Log.e(TAG, "A4 modal clear fixture failed", it) }
            }
        } else if (debugTouchSettings) {
            kartPadOverlay.postDelayed({ showTouchControlSettings() }, 1_000L)
        } else if (debugTouchSettingsFlow != null) {
            kartPadOverlay.postDelayed(
                { showTouchControlSettings(debugSettingsFlow = debugTouchSettingsFlow) },
                1_000L,
            )
        } else if (debugTouchEditor) {
            addMenuButton()
            addLayoutEditorBar()
            kartPadOverlay.postDelayed({ showTouchControlSettings(debugEditorFlow = true) }, 1_000L)
        } else if (debugGasLock) {
            kartPadOverlay.post {
                kartPadOverlay.runDebugGasLockFixture(
                    onSuccess = { Log.i(TAG, "A4 gas lock fixture passed $it") },
                    onFailure = { Log.e(TAG, "A4 gas lock fixture failed", it) },
                )
            }
        }
        if (debugTouchOverlay && debugMultiPointer) {
            kartPadOverlay.post {
                runCatching { kartPadOverlay.runDebugMultiPointerFixture() }
                    .onSuccess { Log.i(TAG, "A4 multi-pointer fixture passed $it") }
                    .onFailure { Log.e(TAG, "A4 multi-pointer fixture failed", it) }
            }
        }
        if (debugTouchOverlay && debugHitMap) {
            kartPadOverlay.post {
                runCatching { kartPadOverlay.runDebugHitMapFixture() }
                    .onSuccess { Log.i(TAG, "A4 hit-map fixture passed $it") }
                    .onFailure { Log.e(TAG, "A4 hit-map fixture failed", it) }
            }
        }
        if (debugTouchOverlay && debugAccessibilityActions) {
            kartPadOverlay.post {
                kartPadOverlay.runDebugAccessibilityActionsFixture(
                    onSuccess = { Log.i(TAG, "A4 accessibility actions passed $it") },
                    onFailure = { Log.e(TAG, "A4 accessibility actions failed", it) },
                )
            }
        }
        if (debugLifecycleClear) {
            kartPadOverlay.post {
                runCatching {
                    val held = kartPadOverlay.runDebugHoldAForModalFixture()
                    debugLifecycleClearArmed = true
                    Log.i(TAG, "A4 lifecycle clear fixture armed $held")
                }.onFailure { Log.e(TAG, "A4 lifecycle clear fixture failed", it) }
            }
        }
        if (debugActivityRecreate) {
            kartPadOverlay.post {
                if (debugActivityRecreateRestored) {
                    runCatching {
                        check(kartPadOverlay.debugTouchStateIsNeutral()) {
                            "recreated touch overlay did not start neutral"
                        }
                        val persisted = kartPadOverlay.runDebugPersistenceFixture()
                        "new=neutral $persisted"
                    }.onSuccess {
                        KartPadTouchSettings.resetTouchControls(this)
                        Log.i(TAG, "A4 activity recreation fixture passed $it")
                    }.onFailure {
                        KartPadTouchSettings.resetTouchControls(this)
                        Log.e(TAG, "A4 activity recreation fixture failed", it)
                    }
                } else {
                    runCatching {
                        KartPadTouchSettings.resetTouchControls(this)
                        KartPadTouchSettings.setOrigin(
                            this,
                            "A",
                            android.graphics.PointF(0.55f, 0.55f),
                        )
                        KartPadTouchSettings.setControlSize(this, "A", 1.25f)
                        KartPadTouchSettings.setHidden(this, "B", true)
                        val held = kartPadOverlay.runDebugHoldAForModalFixture()
                        debugActivityRecreateRequested = true
                        Log.i(TAG, "A4 activity recreation fixture armed $held")
                        recreate()
                    }.onFailure {
                        KartPadTouchSettings.resetTouchControls(this)
                        Log.e(TAG, "A4 activity recreation fixture failed", it)
                    }
                }
            }
        }
        when (debugPersistence) {
            "seed" -> {
                KartPadTouchSettings.resetTouchControls(this)
                KartPadTouchSettings.setOrigin(this, "A", android.graphics.PointF(0.55f, 0.55f))
                KartPadTouchSettings.setControlSize(this, "A", 1.25f)
                KartPadTouchSettings.setHidden(this, "B", true)
                Log.i(TAG, "A4 touch persistence fixture seeded a=0.55,0.55 size=1.25 b=hidden")
            }
            "verify" -> kartPadOverlay.post {
                runCatching { kartPadOverlay.runDebugPersistenceFixture() }
                    .onSuccess {
                        Log.i(TAG, "A4 touch persistence fixture passed $it")
                        KartPadTouchSettings.resetTouchControls(this)
                    }
                    .onFailure { Log.e(TAG, "A4 touch persistence fixture failed", it) }
            }
        }
        mLayout.bringChildToFront(kartPadOverlay)
        if (::menuButton.isInitialized) mLayout.bringChildToFront(menuButton)
        if (::editorBar.isInitialized) mLayout.bringChildToFront(editorBar)
        if (BuildConfig.GAME_RUNTIME) {
            shaderPrecompilePlan?.takeIf { it.enabled }?.let(::startShaderPrecompileOverlay)
        }
        Log.i(TAG, "A0 SDLActivity shell created")
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val device = event.device
        val external = device != null && !device.isVirtual &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && device.isExternal
        val routed = KartPadControllerKeys.routes(
                event.keyCode, event.source, event.deviceId, device != null,
                device?.sources ?: 0, external,
            )
        KartPadControllerLog.record(
            event, KartPadControllerKeys.sdlReadsDevice(event.deviceId, device != null, device?.sources ?: 0), routed,
        )
        if (device != null && KartPadControllerKeys.dropsKey(event.keyCode, device.sources, device.keyboardType)) {
            return true
        }
        if (!routed) {
            return super.dispatchKeyEvent(event)
        }
        val mask = KartPadControllerKeys.classicMask(event.keyCode, KartPadControllerMapping.load(this))
        routedControllerButtons = when (event.action) {
            KeyEvent.ACTION_DOWN -> routedControllerButtons or mask
            KeyEvent.ACTION_UP -> routedControllerButtons and mask.inv()
            else -> routedControllerButtons
        }
        if (::kartPadOverlay.isInitialized) kartPadOverlay.setControllerKeyButtons(routedControllerButtons)
        if (loggedRoutedControllers.add(event.deviceId)) {
            Log.i(TAG, "Routing controller keys SDL does not read: device=${device?.name ?: "virtual"} " +
                "sources=0x${Integer.toHexString(device?.sources ?: event.source)}")
        }
        return true
    }

    override fun onResume() {
        super.onResume()
        if (mBrokenLibraries) return
        if (::inputManager.isInitialized && !inputListenerRegistered) {
            inputManager.registerInputDeviceListener(inputDeviceListener, null)
            inputListenerRegistered = true
        }
        refreshControllerHandoff()
        KartPadDeviceRumble.setPaused(false)
        if (::motionSteering.isInitialized) motionSteering.start()
        if (BuildConfig.GAME_RUNTIME) KartPadRuntimeHealth.start(this, runtimeProfile)
        if (BuildConfig.GAME_RUNTIME) window.decorView.postDelayed(slowRaceCheck, KartPadSlowRaceOffer.POLL_MS)
        if (BuildConfig.GAME_RUNTIME && shaderPrecompileController?.phase != KartPadShaderPrecompileController.Phase.DONE &&
            shaderPrecompileOverlay?.visibility == View.VISIBLE) {
            window.decorView.removeCallbacks(shaderPrecompilePoll)
            window.decorView.postDelayed(shaderPrecompilePoll, KartPadShaderPrecompile.POLL_INTERVAL_MS)
        }
        activityResumed = true
        KartPadThermalScaler.setEnabled(KartPadTouchSettings.thermalAutoScale(this))
        thermalMonitor?.start()
        applyDisplayRefreshMode()
        syncGameState()
        hideGameSystemBars()
    }

    override fun onPause() {
        activityResumed = false
        thermalMonitor?.stop()
        syncGameState()
        routedControllerButtons = 0
        KartPadDeviceRumble.setPaused(true)
        KartPadRuntimeHealth.stop()
        window.decorView.removeCallbacks(slowRaceCheck)
        window.decorView.removeCallbacks(shaderPrecompilePoll)
        kartPadMenu?.dismiss()
        if (::editorBar.isInitialized && editorBar.visibility == View.VISIBLE) {
            finishLayoutEditing(returnToSettings = false)
        }
        if (::inputManager.isInitialized && inputListenerRegistered) {
            inputManager.unregisterInputDeviceListener(inputDeviceListener)
            inputListenerRegistered = false
        }
        if (::kartPadOverlay.isInitialized) {
            kartPadOverlay.clearTouchInput()
            verifyDebugLifecycleClear("pause")
            if (debugActivityRecreateRequested) {
                check(kartPadOverlay.debugTouchStateIsNeutral()) {
                    "touch state remained active while recreating activity"
                }
                Log.i(TAG, "A4 activity recreation fixture outgoing old=neutral")
            }
        }
        if (::motionSteering.isInitialized) motionSteering.stop()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("save_document_profile", saveDocumentProfile)
        outState.putInt("ghost_license", ghostLicense)
        outState.putInt("ghost_slot", ghostSlot)
        outState.putBoolean("ghost_downloaded", ghostDownloaded)
        outState.putString("retro_ghost_selection", retroGhostSelection)
        if (debugActivityRecreateRequested) {
            outState.putBoolean(DEBUG_STATE_ACTIVITY_RECREATE, true)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        if (!hasFocus && ::kartPadOverlay.isInitialized) {
            kartPadOverlay.clearTouchInput()
            verifyDebugLifecycleClear("focus-loss")
        }
        super.onWindowFocusChanged(hasFocus)
        if (::motionSteering.isInitialized) {
            if (hasFocus) motionSteering.start() else motionSteering.stop()
        }
        activityHasFocus = hasFocus
        syncGameState()
        if (hasFocus) hideGameSystemBars()
    }

    override fun sendCommand(command: Int, data: Any?): Boolean {
        // SDL queues a windowed-style command during startup and native window
        // creation. It can run after onResume/onWindowFocusChanged and restore
        // the system bars (#202). Keep SDL's own immersive-mode state in sync
        // with this game Activity, including its automatic re-hide after a swipe.
        return super.sendCommand(command, if (command == COMMAND_CHANGE_WINDOW_STYLE) 1 else data)
    }

    @Suppress("DEPRECATION")
    private fun hideGameSystemBars() {
        // SDL creates the game window non-fullscreen on Android, which sets
        // FLAG_FORCE_NOT_FULLSCREEN. Hiding the bars alone can leave their area
        // reserved on devices without enforced edge-to-edge (Android 14 and
        // earlier), showing a black band where the status bar was.
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_FORCE_NOT_FULLSCREEN)
        // Fill Screen also draws into display cutouts. Some handhelds (the AYN
        // Thor, #202) report one along a long edge, which otherwise stays a
        // black band; other aspect modes keep phones' camera cutouts clear.
        val cutoutMode = when {
            KartPadTouchSettings.aspectMode(this) != 2 ->
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            Build.VERSION.SDK_INT >= 30 ->
                android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else -> android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (window.attributes.layoutInDisplayCutoutMode != cutoutMode) {
            window.attributes = window.attributes.also { it.layoutInDisplayCutoutMode = cutoutMode }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let { controller ->
                controller.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsets.Type.systemBars())
            }
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        kartPadMenu?.dismiss()
        if (::kartPadOverlay.isInitialized) kartPadOverlay.clearTouchInput()
        super.onConfigurationChanged(newConfig)
        if (::menuButton.isInitialized) menuButton.requestApplyInsets()
    }

    private fun verifyDebugLifecycleClear(reason: String) {
        if (!debugLifecycleClearArmed) return
        check(kartPadOverlay.debugTouchStateIsNeutral()) {
            "touch state remained active after $reason"
        }
        debugLifecycleClearArmed = false
        Log.i(TAG, "A4 lifecycle clear fixture passed reason=$reason neutral=0x0 owners=0")
    }

    private fun refreshControllerHandoff() {
        if (!BuildConfig.GAME_RUNTIME || !::kartPadOverlay.isInitialized ||
            !::inputManager.isInitialized
        ) return
        val controllerCount = inputManager.inputDeviceIds.count { deviceId ->
            inputManager.getInputDevice(deviceId)?.let(::isGameController) == true
        }
        if (controllerCount > 0) kartPadOverlay.clearTouchInput()
        kartPadOverlay.setControllerConnected(controllerCount > 0)
        kartPadOverlay.setHiddenForController(
            controllerCount > 0 && KartPadTouchSettings.hideOnController(this),
        )
        menuHiddenForController = controllerCount > 0 && KartPadTouchSettings.hideOnController(this)
        if (::menuButton.isInitialized) {
            menuButton.removeCallbacks(rehideMenu)
            setMenuShown(!menuHiddenForController)
        }
        Log.i(TAG, "A4 controller handoff count=$controllerCount")
    }

    private fun setMenuShown(shown: Boolean) {
        menuButton.animate().cancel()
        menuButton.animate().alpha(if (shown) 1f else 0f).setDuration(200L).start()
        menuButton.isEnabled = shown
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (menuHiddenForController && event.actionMasked == MotionEvent.ACTION_DOWN &&
            ::menuButton.isInitialized
        ) {
            setMenuShown(true)
            menuButton.removeCallbacks(rehideMenu)
            menuButton.postDelayed(rehideMenu, 5_000L)
        }
        return super.dispatchTouchEvent(event)
    }

    private fun addMenuButton() {
        menuButton = Button(this).apply {
            text = "⋯"
            textSize = 24f
            setTextColor(Color.WHITE)
            contentDescription = getString(R.string.gm_menu_57f5)
            gravity = Gravity.CENTER
            minWidth = 0
            minHeight = 0
            setPadding(0, 0, 0, dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(190, 20, 20, 20))
                setStroke(dp(1), Color.argb(100, 255, 255, 255))
            }
            setOnClickListener { showKartPadMenu() }
        }
        val params = RelativeLayout.LayoutParams(dp(44), dp(44)).apply {
            addRule(RelativeLayout.ALIGN_PARENT_END)
            addRule(RelativeLayout.ALIGN_PARENT_TOP)
            setMargins(0, dp(8), dp(12), 0)
        }
        mLayout.addView(menuButton, params)
        menuButton.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reportMenuButtonFrame() }
        if (::kartPadOverlay.isInitialized) {
            kartPadOverlay.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reportMenuButtonFrame() }
        }
        menuButton.setOnApplyWindowInsetsListener { _, insets ->
            applyMenuSafeInsets(insets)
            insets
        }
        menuButton.requestApplyInsets()
    }

    /** Start on the touch overlay keeps clear of the ⋯ button wherever the insets put it. */
    private fun reportMenuButtonFrame() {
        if (!::menuButton.isInitialized || !::kartPadOverlay.isInitialized) return
        val button = IntArray(2)
        val overlay = IntArray(2)
        menuButton.getLocationInWindow(button)
        kartPadOverlay.getLocationInWindow(overlay)
        val left = (button[0] - overlay[0]).toFloat()
        val top = (button[1] - overlay[1]).toFloat()
        kartPadOverlay.setMenuButtonFrame(left, top, left + menuButton.width, top + menuButton.height)
    }

    @Suppress("DEPRECATION")
    private fun applyMenuSafeInsets(insets: WindowInsets) {
        val priorTop = menuSafeInsetTop
        val priorEnd = menuSafeInsetEnd
        val priorBottom = menuSafeInsetBottom
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val safe = insets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            menuSafeInsetTop = safe.top
            menuSafeInsetEnd = safe.right
            menuSafeInsetBottom = safe.bottom
        } else {
            menuSafeInsetTop = maxOf(
                insets.stableInsetTop,
                insets.systemWindowInsetTop,
                insets.displayCutout?.safeInsetTop ?: 0,
            )
            menuSafeInsetEnd = maxOf(
                insets.stableInsetRight,
                insets.systemWindowInsetRight,
                insets.displayCutout?.safeInsetRight ?: 0,
            )
            menuSafeInsetBottom = maxOf(
                insets.stableInsetBottom,
                insets.systemWindowInsetBottom,
                insets.displayCutout?.safeInsetBottom ?: 0,
            )
        }
        (menuButton.layoutParams as? RelativeLayout.LayoutParams)?.let { params ->
            params.topMargin = menuSafeInsetTop + dp(8)
            params.marginEnd = menuSafeInsetEnd + dp(12)
            menuButton.layoutParams = params
        }
        if (
            menuSafeInsetsInitialized &&
            (priorTop != menuSafeInsetTop || priorEnd != menuSafeInsetEnd ||
                priorBottom != menuSafeInsetBottom)
        ) {
            kartPadMenu?.dismiss()
            if (::kartPadOverlay.isInitialized) {
                kartPadOverlay.clearTouchInput()
                if (BuildConfig.DEBUG && !BuildConfig.GAME_RUNTIME) {
                    check(kartPadOverlay.debugTouchStateIsNeutral())
                    Log.i(TAG, "A4 menu inset transition passed neutral=0x0 owners=0")
                }
            }
        }
        menuSafeInsetsInitialized = true
    }

    private fun showKartPadMenu() {
        kartPadOverlay.clearTouchInput()
        showKartPadMenuPage(
            "KartPad",
            listOf(
                MenuRow(getString(R.string.gm_return_to_kartpad_menu_63cb), R.drawable.ic_kartpad_gobackward) {
                    closeKartPadMenu {
                        startActivity(Intent(this, KartPadPausedMenuActivity::class.java)
                            .putExtra(EXTRA_RUNTIME_PROFILE, runtimeProfile))
                    }
                },
                MenuRow(getString(R.string.gm_multiplayer_d9b8), R.drawable.ic_kartpad_multiplayer) {
                    closeKartPadMenu(::showMultiplayer)
                },
                MenuRow(getString(R.string.gm_controls_bee7), R.drawable.ic_kartpad_gamecontroller, submenu = true) {
                    showControlsMenu()
                },
                MenuRow(getString(R.string.gm_speed_graphics_8a7f), R.drawable.ic_kartpad_speedometer, submenu = true) {
                    showGraphicsMenu()
                },
                MenuRow(getString(R.string.gm_display_574f), R.drawable.ic_kartpad_display, submenu = true) {
                    showDisplayMenu()
                },
                MenuRow(getString(R.string.gm_sound_eea5), R.drawable.ic_kartpad_speaker) {
                    closeKartPadMenu(::showSoundSettings)
                },
                MenuRow(getString(R.string.gm_game_data_saves_4f9b), R.drawable.ic_kartpad_folder, submenu = true) {
                    showGameDataMenu()
                },
                MenuRow(getString(R.string.gm_report_a_problem_1bbe), R.drawable.ic_kartpad_report) {
                    closeKartPadMenu(::showReportProblem)
                },
            ) + if (BuildConfig.VERSION_NAME.contains("diagnostics")) listOf(
                MenuRow(getString(R.string.gm_test_native_crash_6ffc), R.drawable.ic_kartpad_report) {
                    closeKartPadMenu {
                        AlertDialog.Builder(this).setTitle(getString(R.string.gm_test_native_crash_5a89))
                            .setMessage(getString(R.string.gm_this_intentionally_closes_kartpad_to_3354))
                            .setNegativeButton(getString(R.string.gm_cancel_77df), null)
                            .setPositiveButton(getString(R.string.gm_crash_test_6ad9)) { _, _ -> nativeTestDiagnosticCrash() }.show()
                    }
                }
            ) else emptyList(),
        )
    }

    private fun showControlsMenu() = showKartPadMenuPage(
        getString(R.string.gm_controls_bee7),
        listOf(
            MenuRow(getString(R.string.gm_controller_button_mapping_5fb6), R.drawable.ic_kartpad_gamecontroller) {
                closeKartPadMenu(::showControllerMapping)
            },
            MenuRow(getString(R.string.gm_touch_control_settings_9a5d), R.drawable.ic_kartpad_hand) {
                closeKartPadMenu(::showTouchControlSettings)
            },
            MenuRow(getString(R.string.gm_controller_player_setup_afc0), R.drawable.ic_kartpad_gamecontroller) {
                closeKartPadMenu(::showControllerPlayers)
            },
            MenuRow(getString(R.string.gm_shake_to_trick_f522), R.drawable.ic_kartpad_gyroscope) {
                closeKartPadMenu(::showShakeTricks)
            },
            MenuRow(getString(R.string.gm_motion_steering_22b9), R.drawable.ic_kartpad_gyroscope) {
                closeKartPadMenu(::showMotionSteering)
            },
            MenuRow(getString(R.string.gm_experimental_wii_remote_nunchuk_7419), R.drawable.ic_kartpad_antenna) {
                closeKartPadMenu {
                    showParityBoundary(
                        getString(R.string.gm_experimental_wii_remote_nunchuk_cc49),
                        getString(R.string.gm_direct_wii_remote_pairing_is_2ead),
                    )
                }
            },
        ),
        showBack = true,
    )

    // Display holds the same settings as on iPhone, iPad and Mac.
    private fun showDisplayMenu(): Unit = showKartPadMenuPage(
        getString(R.string.gm_display_574f), listOf(
            MenuRow(getString(R.string.gm_show_fps_counter_c79d), R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.showFps(this)) {
                setShowFps(!KartPadTouchSettings.showFps(this))
                showDisplayMenu()
            },
            MenuRow(getString(R.string.gm_fps_counter_size_8931), R.drawable.ic_kartpad_speedometer, submenu = true,
                detail = fpsSizeLabels()[KartPadTouchSettings.fpsSize(this).coerceIn(fpsSizeLabels().indices)]) {
                closeKartPadMenu(::showFpsSizeSettings)
            },
            MenuRow(getString(R.string.gm_aspect_ratio_5313), R.drawable.ic_kartpad_display, submenu = true,
                detail = aspectLabels()[KartPadTouchSettings.aspectMode(this).coerceIn(aspectLabels().indices)]) {
                closeKartPadMenu(::showAspectRatioSettings)
            },
            MenuRow(getString(R.string.gm_render_resolution_a31a), R.drawable.ic_kartpad_display, submenu = true,
                detail = resolutionLabels()[resolutionIndex()]) {
                closeKartPadMenu(::showResolutionSettings)
            },
            MenuRow(getString(R.string.gm_disable_bloom_dbb2), R.drawable.ic_kartpad_display,
                switchOn = nativeIsBloomDisabled(),
                detail = getString(R.string.gm_removes_bright_area_glow_applies_fa32)) {
                if (nativeSetBloomDisabled(!nativeIsBloomDisabled())) {
                    showDisplayMenu()
                } else {
                    closeKartPadMenu {
                        AlertDialog.Builder(this).setTitle(getString(R.string.gm_could_not_save_setting_a60a))
                            .setMessage(getString(R.string.gm_the_bloom_setting_could_not_ee25))
                            .setPositiveButton("OK", null).show()
                    }
                }
            },
            MenuRow(getString(R.string.gm_app_icon_f54c), R.drawable.ic_kartpad_display, submenu = true,
                detail = KartPadAppIcon.titles[KartPadAppIcon.current(this)]) {
                closeKartPadMenu(::showAppIconSettings)
            },
        ), showBack = true,
    )

    // The Speed choice and its two switches match iPhone and iPad; the rows after them are Android-only.
    private fun showGraphicsMenu(): Unit = showKartPadMenuPage(
        getString(R.string.gm_speed_graphics_8a7f), listOfNotNull(
            MenuRow(getString(R.string.gm_speed_2d2c), R.drawable.ic_kartpad_speedometer, submenu = true,
                detail = KartPadTouchSettings.speedPreset(this)?.label ?: KartPadSpeedPreset.CUSTOM_LABEL) {
                closeKartPadMenu(::showSpeedPresetSettings)
            },
            MenuRow(getString(R.string.gm_recommended_for_this_phone_f9a2), R.drawable.ic_kartpad_display,
                detail = KartPadPhoneAdviceDialog.menuDetail(this)) {
                closeKartPadMenu { KartPadPhoneAdviceDialog.show(this) { showGpuDriverSettings() } }
            },
            MenuRow(getString(R.string.gm_check_this_phone_s_speed_24a0), R.drawable.ic_kartpad_speedometer,
                detail = getString(R.string.gm_measure_frame_time_clocks_and_75ad)) {
                closeKartPadMenu(::showSpeedCheckDialog)
            },
            MenuRow(getString(R.string.gm_fps_races_5b5e), R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.thirtyFpsRaces(this),
                detail = getString(R.string.gm_races_at_normal_speed_drawn_1652)) {
                val on = !KartPadTouchSettings.thirtyFpsRaces(this)
                KartPadTouchSettings.setThirtyFpsRaces(this, on)
                // In-between frames assume 60 FPS races, so the two switches exclude each other.
                if (on) KartPadTouchSettings.setFrameInterpolationFps(this, 0)
                applyDisplaySettings()
                showGraphicsMenu()
            },
            MenuRow(getString(R.string.gm_simpler_computer_karts_ca7d), R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.simplerComputerKarts(this),
                detail = getString(R.string.gm_computer_karts_use_split_screen_98a4)) {
                KartPadTouchSettings.setSimplerComputerKarts(this, !KartPadTouchSettings.simplerComputerKarts(this))
                applyDisplaySettings()
                showGraphicsMenu()
            },
            if (KartPadNativeRuntime.isAvailable()) MenuRow(getString(R.string.gm_graphics_engine_a1c1), R.drawable.ic_kartpad_display,
                submenu = true, detail = KartPadNativeRuntime.label(filesDir)) {
                closeKartPadMenu(::showGraphicsEngineSettings)
            } else null,
            if (KartPadNativeRuntime.runningBeta()) MenuRow(getString(R.string.gm_fps_races_experimental_c5a9), R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.frameInterpolationFps(this) == 120,
                detail = getString(R.string.gm_adds_in_between_frames_in_d62e)) {
                val on = KartPadTouchSettings.frameInterpolationFps(this) != 120
                KartPadTouchSettings.setFrameInterpolationFps(this, if (on) 120 else 0)
                if (on) KartPadTouchSettings.setThirtyFpsRaces(this, false)
                applyDisplaySettings()
                showGraphicsMenu()
            } else null,
            if (KartPadNativeRuntime.isLikelyAdreno() || KartPadGpuDriverSettings.selectedName(this) != null) {
                MenuRow(getString(R.string.gm_gpu_driver_75f0), R.drawable.ic_kartpad_display, submenu = true,
                    detail = KartPadGpuDriverSettings.menuDetail(this)) {
                    closeKartPadMenu(::showGpuDriverSettings)
                }
            } else null,
            MenuRow(getString(R.string.gm_vulkan_driver_options_96c8), R.drawable.ic_kartpad_display, submenu = true,
                detail = vulkanOptionsMenuDetail()) {
                closeKartPadMenu(::showVulkanOptionsMenu)
            },
            MenuRow(getString(R.string.gm_hd_textures_dac6), R.drawable.ic_kartpad_display,
                detail = KartPadTextureReplacements.menuDetail(filesDir)) {
                closeKartPadMenu(::showTextureReplacements)
            },
            MenuRow(getString(R.string.gm_precompile_shaders_at_launch_d76c), R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.precompileShadersAtLaunch(this),
                detail = KartPadShaderPrecompile.menuDetail(this)) {
                val on = !KartPadTouchSettings.precompileShadersAtLaunch(this)
                KartPadTouchSettings.setPrecompileShadersAtLaunch(this, on)
                showGraphicsMenu()
            },
            MenuRow(getString(R.string.gm_graphics_diagnostics_a04a), R.drawable.ic_kartpad_display,
                // Where the GPU Driver row is shown, it is the fix to try before these tests (#104).
                detail = if (KartPadNativeRuntime.isLikelyAdreno() || KartPadGpuDriverSettings.selectedName(this) != null)
                    getString(R.string.gm_character_tests_for_snapdragon_phones_15bf)
                else getString(R.string.gm_character_fixes_for_snapdragon_phones_facb)) {
                closeKartPadMenu { KartPadCharacterGraphicsTestDialog.show(this) }
            },
        ), showBack = true,
    )

    private fun resolutionIndex(): Int = RESOLUTION_SCALES.indices.firstOrNull {
        kotlin.math.abs(RESOLUTION_SCALES[it] - KartPadTouchSettings.resolutionScale(this)) < 0.01f
    } ?: RESOLUTION_SCALES.indexOfFirst { it == 1f }

    private fun showGameDataMenu() = showKartPadMenuPage(
        getString(R.string.gm_game_data_saves_4f9b), listOf(
            MenuRow(getString(R.string.gm_player_identity_5c51), R.drawable.ic_kartpad_mii) { closeKartPadMenu(::showPlayerIdentity) },
            MenuRow(getString(R.string.gm_time_trial_ghosts_rkg_97ac), R.drawable.ic_kartpad_folder) { closeKartPadMenu(::showGhostManager) },
            MenuRow(getString(R.string.gm_manage_saves_40b1), R.drawable.ic_kartpad_folder) { closeKartPadMenu(::showSaveManager) },
            MenuRow(getString(R.string.gm_transfer_full_profile_58aa), R.drawable.ic_kartpad_folder,
                detail = if (KartPadProfileTransfer.hasPending(filesDir)) getString(R.string.gm_pending_import_on_restart_c48e) else getString(R.string.gm_saves_miis_ratings_and_console_d9b1)) {
                closeKartPadMenu(::showProfileTransfer)
            },
            MenuRow(getString(R.string.gm_manage_retro_rewind_d61e), R.drawable.ic_kartpad_gobackward) { closeKartPadMenu { startActivity(Intent(this, RetroRewindInstallActivity::class.java)) } },
            MenuRow(getString(R.string.gm_retro_rewind_music_5408), R.drawable.ic_kartpad_speaker) { closeKartPadMenu(::showRetroMusic) },
            MenuRow(getString(R.string.gm_retro_rewind_mods_3d67), R.drawable.ic_kartpad_folder,
                detail = KartPadRetroRewindMods.menuDetail(filesDir)) { closeKartPadMenu(::showRetroMods) },
            MenuRow(getString(R.string.gm_import_from_extracted_folder_1c17), R.drawable.ic_kartpad_folder) { closeKartPadMenu { openGameDataManager(KartPadGameDataActivity.ACTION_IMPORT_FOLDER) } },
            MenuRow(getString(R.string.gm_import_or_reimport_wii_disc_f3b2), R.drawable.ic_kartpad_refresh) { closeKartPadMenu { openGameDataManager(KartPadGameDataActivity.ACTION_IMPORT) } },
            MenuRow(getString(R.string.gm_remove_stored_game_data_63c3), R.drawable.ic_kartpad_trash) { closeKartPadMenu { openGameDataManager(KartPadGameDataActivity.ACTION_REMOVE) } },
        ), showBack = true,
    )

    private fun showKartPadMenuPage(
        title: String,
        rows: List<MenuRow>,
        showBack: Boolean = false,
        onBack: () -> Unit = ::showKartPadMenu,
    ) {
        kartPadMenu?.dismiss()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.argb(246, 238, 238, 240))
                setStroke(dp(1), Color.argb(80, 255, 255, 255))
            }
            clipToOutline = true
        }
        val heading = TextView(this).apply {
            text = if (showBack) "‹  $title" else title
            contentDescription = title
            textSize = 14f
            setTextColor(Color.rgb(92, 92, 98))
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), 0, dp(18), 0)
            isClickable = showBack
            isFocusable = showBack
            if (showBack) setOnClickListener { onBack() }
        }
        card.addView(heading, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(38),
        ))
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rowHeights = rows.map(::kartPadMenuRowHeight)
        rows.forEachIndexed { index, row ->
            if (index > 0) list.addView(View(this).apply {
                setBackgroundColor(Color.argb(44, 60, 60, 67))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                marginStart = dp(52)
            })
            list.addView(kartPadMenuRow(row), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                rowHeights[index],
            ))
        }
        card.addView(ScrollView(this).apply {
            isFillViewport = false
            addView(list)
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        ))
        // Keep the whole iOS-sized menu card inside the short landscape viewport.
        // It intentionally covers its trigger while open, like an anchored system menu.
        val popupTop = menuSafeInsetTop + dp(8)
        val popupEnd = menuSafeInsetEnd + dp(12)
        val availableHeight = (
            resources.displayMetrics.heightPixels - popupTop - menuSafeInsetBottom - dp(16)
        ).coerceAtLeast(dp(88))
        val desiredHeight = dp(38) + rowHeights.sum() + (rows.size - 1).coerceAtLeast(0)
        kartPadMenu = PopupWindow(card, dp(320), minOf(availableHeight, desiredHeight), true).apply {
            isOutsideTouchable = true
            elevation = dp(12).toFloat()
            setBackgroundDrawable(GradientDrawable().apply { setColor(Color.TRANSPARENT) })
            setOnDismissListener {
                if (kartPadMenu === this) {
                    kartPadMenu = null
                    syncGameState()
                }
            }
            showAtLocation(mLayout, Gravity.TOP or Gravity.END, popupEnd, popupTop)
        }
        syncGameState()
    }

    private fun kartPadMenuRow(row: MenuRow): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(13), 0, dp(10), 0)
        contentDescription = when (row.switchOn) {
            null -> listOfNotNull(row.title, row.detail).joinToString(", ")
            else -> "${row.title}, ${if (row.switchOn) "on" else "off"}"
        }
        isClickable = true
        isFocusable = true
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                GradientDrawable().apply { setColor(Color.argb(42, 60, 60, 67)) },
            )
            addState(intArrayOf(), GradientDrawable().apply { setColor(Color.TRANSPARENT) })
        }
        addView(ImageView(this@KartPadActivity).apply {
            setImageResource(row.icon)
            imageTintList = android.content.res.ColorStateList.valueOf(Color.rgb(38, 38, 40))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(12) })
        val texts = LinearLayout(this@KartPadActivity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(TextView(this@KartPadActivity).apply {
                text = row.title
                textSize = 16f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.rgb(22, 22, 24))
            })
            row.detail?.let { detail ->
                addView(TextView(this@KartPadActivity).apply {
                    text = detail
                    textSize = 13f
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(Color.rgb(98, 98, 104))
                })
            }
        }
        addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        when {
            row.switchOn != null -> addView(Switch(this@KartPadActivity).apply {
                // Shows the state only; the whole row is the control.
                isChecked = row.switchOn
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(8) })
            row.submenu -> addView(TextView(this@KartPadActivity).apply {
                text = "›"
                textSize = 28f
                setTextColor(Color.rgb(55, 55, 58))
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(24), ViewGroup.LayoutParams.MATCH_PARENT))
        }
        setOnClickListener { row.action() }
    }

    private fun kartPadMenuRowHeight(row: MenuRow): Int {
        val trailingWidth = when {
            row.switchOn != null -> 60
            row.submenu -> 24
            else -> 0
        }
        val availableTextWidth = dp(320 - 13 - 10 - 22 - 12 - trailingWidth).toFloat()
        fun lines(text: String, size: Float) = ceil(Paint().apply { textSize = sp(size) }.measureText(text) /
            availableTextWidth).toInt().coerceIn(1, 2)
        val titleHeight = sp(21f) * lines(row.title, 16f)
        val detailHeight = row.detail?.let { sp(17f) * lines(it, 13f) } ?: 0f
        return maxOf(dp(44), dp(12) + (titleHeight + detailHeight).roundToInt())
    }

    private fun closeKartPadMenu(action: () -> Unit) {
        kartPadMenu?.dismiss()
        action()
    }

    private fun setShowFps(show: Boolean) {
        KartPadTouchSettings.setShowFps(this, show)
        applyDisplaySettings()
    }

    private fun showFpsSizeSettings() {
        val labels = fpsSizeLabels()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_fps_counter_size_8931))
            .setSingleChoiceItems(labels, KartPadTouchSettings.fpsSize(this)) { dialog, which ->
                KartPadTouchSettings.setFpsSize(this, which)
                applyDisplaySettings()
                dialog.dismiss()
            }
            .setNegativeButton(getString(R.string.gm_back_b52b)) { _, _ -> showDisplayMenu() }
            .show()
    }

    /** Music and game-sound levels (#411). Off by default: everything plays at full volume. */
    private fun showSoundSettings() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(4), dp(18), dp(4))
        }
        val custom = Switch(this).apply {
            text = getString(R.string.gm_adjust_music_and_game_sounds_def1)
            setTextColor(Color.WHITE)
            isChecked = KartPadSoundSettings.enabled(this@KartPadActivity)
            contentDescription = getString(R.string.gm_adjust_music_and_game_sounds_53c1)
        }
        val hint = settingsLabel(
            getString(R.string.gm_when_this_is_off_everything_cca4),
        ).apply { textSize = 14f }
        val musicLabel = settingsLabel("")
        val music = SeekBar(this).apply {
            max = 100
            progress = KartPadSoundSettings.musicPercent(this@KartPadActivity)
            contentDescription = getString(R.string.gm_music_volume_0d49)
        }
        val soundsLabel = settingsLabel("")
        val sounds = SeekBar(this).apply {
            max = 100
            progress = KartPadSoundSettings.soundsPercent(this@KartPadActivity)
            contentDescription = getString(R.string.gm_game_sounds_volume_effects_voices_8782)
        }
        fun refresh() {
            musicLabel.text = if (music.progress == 0) getString(R.string.gm_music_off_beaf) else getString(R.string.gm_music_af4a, music.progress)
            soundsLabel.text = if (sounds.progress == 0) getString(R.string.gm_game_sounds_off_b238) else getString(R.string.gm_game_sounds_a174, sounds.progress)
            for (view in listOf(musicLabel, music, soundsLabel, sounds)) {
                view.isEnabled = custom.isChecked
                view.alpha = if (custom.isChecked) 1f else 0.4f
            }
        }
        fun changed() {
            KartPadSoundSettings.set(this, custom.isChecked, music.progress, sounds.progress)
            applySoundLevels(persist = false)
            refresh()
        }
        custom.setOnCheckedChangeListener { _, _ -> changed() }
        music.setOnSeekBarChangeListener(simpleSeekListener { changed() })
        sounds.setOnSeekBarChangeListener(simpleSeekListener { changed() })
        refresh()
        content.addView(custom)
        content.addView(hint)
        content.addView(musicLabel)
        content.addView(music)
        content.addView(soundsLabel)
        content.addView(sounds)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_sound_b4e3))
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton(getString(R.string.gm_done_e9b4), null)
            // Saved once, when the dialog closes; the runtime applies the saved levels at every start.
            .setOnDismissListener { applySoundLevels(persist = true) }
            .show()
    }

    private fun applySoundLevels(persist: Boolean) {
        val (music, sounds) = KartPadSoundSettings.effective(this)
        nativeApplySoundLevels(music, sounds)
        if (persist) {
            runCatching { KartPadSoundSettings.persist(filesDir, music, sounds) }
                .onFailure { Log.w("KartPadSound", getString(R.string.gm_sound_levels_were_not_saved_3938), it) }
        }
    }

    private fun confirmSwitchGameVersion() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_switch_game_version_d1fa))
            .setMessage(
                getString(R.string.gm_kartpad_must_restart_the_game_3dca),
            )
            .setPositiveButton(getString(R.string.gm_restart_to_selector_7cf5)) { _, _ -> restartToGameSelector() }
            .setNegativeButton(getString(R.string.gm_cancel_77df), null)
            .show()
    }

    private fun restartToGameSelector() {
        KartPadNativeRuntime.markStarted(filesDir)
        KartPadGpuDriverSettings.markStarted(this)
        kartPadOverlay.clearTouchInput()
        val chooser = Intent(this, KartPadChooserActivity::class.java).apply {
            putExtra(KartPadChooserActivity.EXTRA_SKIP_PREFERRED_GAME, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        startActivity(chooser)
        menuButton.postDelayed({ kotlin.system.exitProcess(0) }, SELECTOR_RESTART_DELAY_MS)
    }

    private fun openGameDataManager(action: String) {
        startActivityForResult(
            Intent(this, KartPadGameDataActivity::class.java)
                .putExtra(KartPadGameDataActivity.EXTRA_ACTION, action),
            REQUEST_MANAGE_GAME_DATA,
        )
    }

    private fun vulkanOptionsMenuDetail(): String {
        val parts = mutableListOf<String>()
        if (KartPadVulkanOptions.skipUnreadyPipelines(filesDir)) parts += getString(R.string.gm_async_shaders_9dfe)
        if (KartPadTouchSettings.matchDisplayRefresh(this)) {
            val hz = KartPadDisplayRefresh.targetFps(KartPadTouchSettings.activeFrameInterpolationFps(this))
            parts += getString(R.string.gm_hz_lock_d014, hz)
        }
        if (KartPadTouchSettings.thermalAutoScale(this)) parts += "Auto-cool"
        return if (parts.isEmpty()) getString(R.string.gm_vulkan_pipelines_display_refresh_thermal_fa97)
        else parts.joinToString(" · ")
    }

    /** Android-only Vulkan, display pacing, thermal scaling and shader cache options. */
    private fun showVulkanOptionsMenu(): Unit = showKartPadMenuPage(
        getString(R.string.gm_vulkan_driver_options_96c8), listOfNotNull(
            MenuRow(getString(R.string.gm_skip_unready_shaders_cfcb), R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadVulkanOptions.skipUnreadyPipelines(filesDir),
                detail = getString(R.string.gm_avoids_vulkan_shader_stutter_by_30fa)) {
                val next = !KartPadVulkanOptions.skipUnreadyPipelines(filesDir)
                KartPadVulkanOptions.setSkipUnreadyPipelines(filesDir, next)
                if (BuildConfig.GAME_RUNTIME) nativeApplySkipUnreadyPipelines(next)
                showVulkanOptionsMenu()
            },
            MenuRow(getString(R.string.gm_disable_wii_copy_filter_a066), R.drawable.ic_kartpad_display,
                switchOn = KartPadVulkanOptions.disableCopyFilter(filesDir),
                detail = getString(R.string.gm_sharper_picture_without_the_wii_4661)) {
                val next = !KartPadVulkanOptions.disableCopyFilter(filesDir)
                KartPadVulkanOptions.setDisableCopyFilter(filesDir, next)
                if (BuildConfig.GAME_RUNTIME) nativeApplyDisableCopyFilter(next)
                showVulkanOptionsMenu()
            },
            MenuRow(getString(R.string.gm_match_display_refresh_rate_05ec), R.drawable.ic_kartpad_display,
                switchOn = KartPadTouchSettings.matchDisplayRefresh(this),
                detail = getString(R.string.gm_locks_hz_screens_to_hz_c1ef)) {
                KartPadTouchSettings.setMatchDisplayRefresh(this, !KartPadTouchSettings.matchDisplayRefresh(this))
                applyDisplayRefreshMode()
                showVulkanOptionsMenu()
            },
            MenuRow(getString(R.string.gm_sustained_performance_070a), R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.sustainedPerformance(this),
                detail = getString(R.string.gm_asks_android_for_steady_clocks_21c4)) {
                KartPadTouchSettings.setSustainedPerformance(this, !KartPadTouchSettings.sustainedPerformance(this))
                applyDisplayRefreshMode()
                showVulkanOptionsMenu()
            },
            MenuRow(getString(R.string.gm_thermal_resolution_scaling_48a1), R.drawable.ic_kartpad_speedometer,
                switchOn = KartPadTouchSettings.thermalAutoScale(this),
                detail = KartPadThermalScaler.menuDetail(KartPadTouchSettings.thermalAutoScale(this))) {
                val next = !KartPadTouchSettings.thermalAutoScale(this)
                KartPadTouchSettings.setThermalAutoScale(this, next)
                val factorChanged = KartPadThermalScaler.setEnabled(next)
                thermalMonitor?.refreshPolling()
                if (factorChanged) applyDisplaySettings()
                showVulkanOptionsMenu()
            },
            MenuRow(getString(R.string.gm_vulkan_shader_cache_1880), R.drawable.ic_kartpad_trash,
                detail = KartPadVulkanOptions.cacheMenuDetail(cacheDir)) {
                closeKartPadMenu(::showClearShaderCacheDialog)
            },
            if (KartPadNativeRuntime.isLikelyAdreno() || KartPadGpuDriverSettings.selectedName(this) != null) {
                MenuRow(getString(R.string.gm_gpu_driver_c13e), R.drawable.ic_kartpad_display,
                    detail = KartPadGpuDriverSettings.menuDetail(this)) {
                    closeKartPadMenu(::showGpuDriverSettings)
                }
            } else null,
            MenuRow(getString(R.string.gm_character_graphics_test_ef26), R.drawable.ic_kartpad_display,
                detail = KartPadCharacterGraphicsTest.mode(this).label) {
                closeKartPadMenu { KartPadCharacterGraphicsTestDialog.show(this) }
            },
        ), showBack = true, onBack = ::showGraphicsMenu,
    )

    private fun showClearShaderCacheDialog() {
        val stats = KartPadVulkanOptions.inspectCaches(cacheDir)
        val message = getString(R.string.gm_vulkan_driver_cache_recorded_shader_d8d6, KartPadVulkanOptions.formatBytes(stats.vulkanBytes), KartPadVulkanOptions.formatBytes(stats.shaderListBytes))
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_clear_vulkan_shader_cache_eb84))
            .setMessage(message)
            .setPositiveButton(getString(R.string.gm_clear_vulkan_cache_2681)) { _, _ ->
                val count = KartPadVulkanOptions.clearVulkanDriverCache(cacheDir)
                val note = if (count > 0) getString(R.string.gm_cleared_vulkan_driver_cache_files_f353, count)
                else getString(R.string.gm_vulkan_driver_cache_is_already_da29)
                android.widget.Toast.makeText(this, note, android.widget.Toast.LENGTH_LONG).show()
            }
            .setNeutralButton(getString(R.string.gm_clear_all_caches_24c4)) { _, _ ->
                val count = KartPadVulkanOptions.clearAllShaderCaches(cacheDir, filesDir)
                val note = if (count > 0) getString(R.string.gm_cleared_all_shader_caches_files_ab97, count)
                else getString(R.string.gm_all_shader_caches_are_already_f1ab)
                android.widget.Toast.makeText(this, note, android.widget.Toast.LENGTH_LONG).show()
            }
            .setNegativeButton(getString(R.string.gm_cancel_77df), null)
            .show()
    }

    private fun applyDisplayRefreshMode() {
        KartPadDisplayRefresh.apply(
            activity = this,
            matchDisplayRefresh = KartPadTouchSettings.matchDisplayRefresh(this),
            activeFrameInterpolationFps = KartPadTouchSettings.activeFrameInterpolationFps(this),
            sustainedPerformance = KartPadTouchSettings.sustainedPerformance(this),
        )
    }

    private fun applyDisplaySettings() {
        val effectiveScale = KartPadThermalScaler.effectiveScale(KartPadTouchSettings.resolutionScale(this))
        nativeApplyDisplaySettings(
            KartPadTouchSettings.showFps(this),
            KartPadTouchSettings.fpsSize(this),
            KartPadTouchSettings.aspectMode(this),
            effectiveScale,
        )
        if (BuildConfig.GAME_RUNTIME) nativeApplyThirtyFpsRaces(KartPadTouchSettings.thirtyFpsRaces(this))
        if (BuildConfig.GAME_RUNTIME) nativeApplySimplerComputerKarts(KartPadTouchSettings.simplerComputerKarts(this))
        if (BuildConfig.GAME_RUNTIME) nativeApplyFrameInterpolation(KartPadTouchSettings.activeFrameInterpolationFps(this))
        if (BuildConfig.GAME_RUNTIME) nativeApplySkipUnreadyPipelines(KartPadVulkanOptions.skipUnreadyPipelines(filesDir))
        if (BuildConfig.GAME_RUNTIME) nativeApplyDisableCopyFilter(KartPadVulkanOptions.disableCopyFilter(filesDir))
        applyDisplayRefreshMode()
        (mSurface as? KartPadSurface)?.refreshFrameRate()
    }

    /** One-tap speed summary from live/recent telemetry (#339, #576, #609, #566). */
    private fun showSpeedCheckDialog() {
        val liveFps = if (BuildConfig.GAME_RUNTIME) runCatching { nativeRaceFramesPerSecond() }.getOrNull()?.takeIf { it > 0f } else null
        val snapshot = KartPadSpeedCheck.evaluate(
            filesDir = filesDir,
            deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL}",
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            speedPresetLabel = KartPadTouchSettings.speedPreset(this)?.label ?: KartPadSpeedPreset.CUSTOM_LABEL,
            engineLabel = KartPadNativeRuntime.label(filesDir),
            driverLabel = KartPadGpuDriverSettings.menuDetail(this),
            resolutionScale = KartPadTouchSettings.resolutionScale(this),
            thirtyFpsRaces = KartPadTouchSettings.thirtyFpsRaces(this),
            simplerKarts = KartPadTouchSettings.simplerComputerKarts(this),
            liveRaceFps = liveFps,
        )
        val builder = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_phone_speed_check_565b))
            .setMessage(snapshot.detail)
            .setPositiveButton(getString(R.string.gm_copy_result_a0ba)) { _, _ ->
                val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                clipboard?.setPrimaryClip(
                    android.content.ClipData.newPlainText("KartPad Speed Check", snapshot.clipboardLine),
                )
                android.widget.Toast.makeText(this, getString(R.string.gm_speed_check_result_copied_9ad7), android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(getString(R.string.gm_done_e9b4), null)
        if (snapshot.recommendation == KartPadSpeedCheck.Recommendation.SMOOTHEST &&
            KartPadTouchSettings.speedPreset(this) != KartPadSpeedPreset.SMOOTHEST) {
            builder.setNeutralButton(getString(R.string.gm_use_smoothest_2873)) { _, _ ->
                KartPadTouchSettings.setSpeedPreset(this, KartPadSpeedPreset.SMOOTHEST)
                applyDisplaySettings()
                android.widget.Toast.makeText(this, getString(R.string.gm_speed_set_to_smoothest_d388), android.widget.Toast.LENGTH_SHORT).show()
            }
        } else if (snapshot.recommendation == KartPadSpeedCheck.Recommendation.BALANCED &&
            KartPadTouchSettings.speedPreset(this) == KartPadSpeedPreset.BEST_QUALITY) {
            builder.setNeutralButton(getString(R.string.gm_use_balanced_5bf0)) { _, _ ->
                KartPadTouchSettings.setSpeedPreset(this, KartPadSpeedPreset.BALANCED)
                applyDisplaySettings()
                android.widget.Toast.makeText(this, getString(R.string.gm_speed_set_to_balanced_8cb0), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    /** Shown once, after a race that ran mostly below 50 FPS; see KartPadSlowRaceOffer. */
    private fun offerThirtyFpsRaces(averageFps: Float) {
        KartPadSlowRaceOffer.markOffered(this)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_races_are_running_slow_a8ff))
            .setMessage(getString(R.string.gm_that_race_averaged_about_fps_8a28, averageFps.toInt()))
            .setPositiveButton(getString(R.string.gm_use_smoothest_2873)) { _, _ ->
                KartPadTouchSettings.setSpeedPreset(this, KartPadSpeedPreset.SMOOTHEST)
                applyDisplaySettings()
            }
            .setNegativeButton(getString(R.string.gm_not_now_b1e5), null)
            .show()
    }

    private fun showSpeedPresetSettings() {
        val presets = KartPadSpeedPreset.entries
        val labels = presets.map { "${it.label}\n${it.description}" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_speed_2d2c))
            // No item is checked while the switches are Custom.
            .setSingleChoiceItems(labels, presets.indexOf(KartPadTouchSettings.speedPreset(this))) { dialog, which ->
                KartPadTouchSettings.setSpeedPreset(this, presets[which])
                applyDisplaySettings()
                dialog.dismiss()
                showGraphicsMenu()
            }
            .setNegativeButton(getString(R.string.gm_back_b52b)) { _, _ -> showGraphicsMenu() }
            .show()
    }

    private fun showAspectRatioSettings() {
        val labels = aspectLabels()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_aspect_ratio_5313))
            .setSingleChoiceItems(labels, KartPadTouchSettings.aspectMode(this)) { dialog, which ->
                KartPadTouchSettings.setAspectMode(this, which)
                applyDisplaySettings()
                hideGameSystemBars()
                dialog.dismiss()
            }
            .setNegativeButton(getString(R.string.gm_back_b52b), null)
            .show()
    }

    private fun showGraphicsEngineSettings() {
        val current = KartPadNativeRuntime.engines.indexOf(KartPadNativeRuntime.engine(filesDir))
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_graphics_engine_a1c1))
            .setSingleChoiceItems(KartPadNativeRuntime.labels, current) { dialog, which ->
                dialog.dismiss()
                if (which == current) return@setSingleChoiceItems
                runCatching { KartPadNativeRuntime.setEngine(filesDir, KartPadNativeRuntime.engines[which]) }
                    .onFailure {
                        AlertDialog.Builder(this).setTitle(getString(R.string.gm_graphics_engine_a1c1))
                            .setMessage(getString(R.string.gm_the_setting_could_not_be_9f0e))
                            .setPositiveButton("OK", null).show()
                        return@setSingleChoiceItems
                    }
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.gm_restart_to_switch_f681))
                    .setMessage(getString(R.string.gm_the_game_starts_again_with_776b, KartPadNativeRuntime.labels[which]) +
                        (if (which == 1 && KartPadNativeRuntime.isLikelyAdreno())
                            getString(R.string.gm_this_phone_has_a_qualcomm_406c) else ""))
                    .setPositiveButton(getString(R.string.gm_restart_to_selector_7cf5)) { _, _ -> restartToGameSelector() }
                    .setNegativeButton(getString(R.string.gm_later_56e2), null)
                    .show()
            }
            .setNegativeButton(getString(R.string.gm_back_b52b), null)
            .show()
    }

    private fun showGpuDriverSettings() = KartPadGpuDriverSettings.show(this, ::onGpuDriverChanged)

    private fun onGpuDriverChanged() {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_restart_to_switch_f681))
            .setMessage(getString(R.string.gm_the_game_starts_again_with_4edc))
            .setPositiveButton(getString(R.string.gm_restart_to_selector_7cf5)) { _, _ -> restartToGameSelector() }
            .setNegativeButton(getString(R.string.gm_later_56e2), null)
            .show()
    }

    private fun showAppIconSettings() {
        val current = KartPadAppIcon.current(this)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_app_icon_f54c))
            .setSingleChoiceItems(KartPadAppIcon.titles, current) { dialog, which ->
                dialog.dismiss()
                if (which == current) return@setSingleChoiceItems
                // Android closes the app when its launcher entry changes, so ask first.
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.gm_change_the_app_icon_254e))
                    .setMessage(getString(R.string.gm_kartpad_closes_to_apply_the_29cc))
                    .setPositiveButton(getString(R.string.gm_change_icon_f2bb)) { _, _ -> KartPadAppIcon.select(this, which) }
                    .setNegativeButton(getString(R.string.gm_cancel_77df), null)
                    .show()
            }
            .setNegativeButton(getString(R.string.gm_back_b52b), null)
            .show()
    }

    // Option labels, resolved in the chosen language (they cannot be constants).
    private fun fpsSizeLabels() = arrayOf(
        getString(R.string.option_size_small), getString(R.string.option_size_medium), getString(R.string.option_size_large),
    )

    private fun aspectLabels() = arrayOf(
        getString(R.string.option_aspect_original), getString(R.string.option_aspect_wide), getString(R.string.option_aspect_fill),
    )

    private fun resolutionLabels() = arrayOf(
        getString(R.string.option_res_lowest), getString(R.string.option_res_lower), getString(R.string.option_res_native),
        "1.5×", "2×", "3×", "4×",
    )

    private fun showResolutionSettings() {
        val labels = resolutionLabels()
        val scales = RESOLUTION_SCALES
        val selected = scales.indexOfFirst {
            kotlin.math.abs(it - KartPadTouchSettings.resolutionScale(this)) < 0.01f
        }.let { if (it >= 0) it else scales.indexOfFirst { scale -> scale == 1f } }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_render_resolution_a31a))
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                KartPadTouchSettings.setResolutionScale(this, scales[which])
                applyDisplaySettings()
                dialog.dismiss()
            }
            .setNegativeButton(getString(R.string.gm_back_b52b), null)
            .show()
    }

    private fun showMultiplayer() {
        val retro = runtimeProfile == "retro_rewind"
        val choices = mutableListOf(getString(R.string.gm_local_split_screen_1adb), getString(R.string.gm_controller_setup_4ab8))
        if (retro) choices += getString(R.string.gm_retro_wfc_friend_rooms_2a53)
        choices += getString(R.string.gm_country_8fe0)
        choices += getString(R.string.gm_experimental_server_settings_2aab)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_multiplayer_21bd))
            .setItems(choices.toTypedArray()) { dialog, index ->
                dialog.dismiss()
                menuButton.post {
                    when (choices[index]) {
                        getString(R.string.gm_controller_setup_4ab8) -> showControllerPlayers()
                        getString(R.string.gm_country_8fe0) -> KartPadCountrySetting.show(this) {
                            AlertDialog.Builder(this)
                                .setTitle(getString(R.string.gm_country_saved_b0b0))
                                .setMessage(getString(R.string.gm_your_flag_and_globe_position_cbd2))
                                .setNegativeButton(getString(R.string.gm_later_56e2), null)
                                .setPositiveButton(getString(R.string.gm_restart_to_selector_7cf5)) { _, _ -> restartToGameSelector() }
                                .show()
                        }
                        getString(R.string.gm_experimental_server_settings_2aab) -> KartPadPrivateServerSettings.show(this)
                        getString(R.string.gm_local_split_screen_1adb) -> showParityBoundary(getString(R.string.gm_local_split_screen_dd61),
                            getString(R.string.gm_pair_android_supported_controllers_assign_abdf))
                        else -> showParityBoundary(getString(R.string.gm_retro_wfc_friend_rooms_c446),
                            getString(R.string.gm_use_nintendo_wfc_friends_in_a9b7))
                    }
                }
            }
            .setNegativeButton(getString(R.string.gm_back_b52b), null)
            .show()
    }

    private fun nativeControllers(): List<NativeController> =
        nativeControllerDevices().mapNotNull { row ->
            val parts = row.split('\t', limit = 3)
            if (parts.size != 3) return@mapNotNull null
            val instance = parts[0].toLongOrNull() ?: return@mapNotNull null
            val player = parts[1].toIntOrNull() ?: return@mapNotNull null
            NativeController(instance, player, parts[2].ifBlank { getString(R.string.gm_controller_a36a) })
        }

    private fun showControllerPlayers() {
        kartPadOverlay.clearTouchInput()
        val controllers = nativeControllers()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        content.addView(settingsLabel(if (controllers.isEmpty()) {
            getString(R.string.gm_no_sdl_game_controller_is_898b)
        } else {
            getString(R.string.gm_assign_each_connected_controller_to_3fc2)
        }))
        lateinit var dialog: AlertDialog
        for (player in 0 until 4) {
            val assigned = controllers.firstOrNull { it.player == player }
            content.addView(Button(this).apply {
                text = getString(R.string.gm_player_2365, player + 1, assigned?.name ?: playerEmptyLabel(player))
                contentDescription =
                    getString(R.string.gm_player_b5a2, player + 1, assigned?.name ?: playerEmptyLabel(player))
                setOnClickListener {
                    dialog.dismiss()
                    showControllerPlayerChoices(player)
                }
            })
        }
        content.addView(Button(this).apply {
            text = getString(R.string.gm_done_e9b4)
            contentDescription = getString(R.string.gm_close_controller_player_setup_e44a)
            setOnClickListener { dialog.dismiss() }
        })
        dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_controller_player_setup_2e10))
            .setView(ScrollView(this).apply { addView(content) })
            .create()
        dialog.show()
    }

    private fun showControllerPlayerChoices(player: Int) {
        val controllers = nativeControllers()
        val labels = ArrayList<String>().apply {
            add(playerEmptyLabel(player))
            controllers.forEach { controller ->
                add(if (controller.player in 0 until 4) {
                    getString(R.string.gm_currently_player_c84c, controller.name, controller.player + 1)
                } else {
                    getString(R.string.gm_unassigned_7afe, controller.name)
                })
            }
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_player_dcb5, player + 1))
            .setSingleChoiceItems(
                labels.toTypedArray(),
                controllers.indexOfFirst { it.player == player } + 1,
            ) { dialog, which ->
                val success = if (which == 0) {
                    nativeClearControllerPlayer(player)
                } else {
                    nativeAssignControllerPlayer(controllers[which - 1].instance, player)
                }
                dialog.dismiss()
                if (!success) {
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.gm_controller_changed_3d0f))
                        .setMessage(
                            getString(R.string.gm_that_controller_disconnected_before_the_fbc1),
                        )
                        .setPositiveButton("OK") { _, _ -> showControllerPlayers() }
                        .show()
                } else {
                    kartPadOverlay.clearTouchInput()
                    refreshControllerHandoff()
                    menuButton.post { showControllerPlayers() }
                }
            }
            .setNegativeButton(getString(R.string.gm_back_b52b)) { _, _ -> showControllerPlayers() }
            .show()
    }

    private fun playerEmptyLabel(player: Int): String = if (player == 0) {
        getString(R.string.gm_automatic_ac90)
    } else {
        getString(R.string.gm_no_controller_448d)
    }

    private fun showControllerMapping() {
        val controllers = inputManager.inputDeviceIds.toList().mapNotNull { id ->
            inputManager.getInputDevice(id)?.takeIf(::isGameController)?.name
        }
        val mapping = KartPadControllerMapping.load(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        content.addView(settingsLabel(if (controllers.isEmpty()) {
            getString(R.string.gm_no_extended_controller_is_connected_2011)
        } else {
            getString(R.string.gm_connected_buttons_d_pad_directions_bf93, controllers.joinToString())
        }))
        lateinit var dialog: AlertDialog
        content.addView(Switch(this).apply {
            text = getString(R.string.gm_controller_auto_accelerate_hold_a_f687)
            isChecked = KartPadTouchSettings.controllerAutoAccelerate(this@KartPadActivity)
            contentDescription = getString(R.string.gm_controller_auto_accelerate_hold_a_a849)
            setOnCheckedChangeListener { _, checked ->
                KartPadTouchSettings.setControllerAutoAccelerate(this@KartPadActivity, checked)
                nativeApplyControllerAutoAccelerate(checked)
            }
        })
        val rumble = Switch(this).apply {
            text = getString(R.string.gm_rumble_vibrates_this_device_when_fda9)
            isChecked = KartPadTouchSettings.controllerRumble(this@KartPadActivity)
            contentDescription = getString(R.string.gm_rumble_uses_the_controller_s_69f2)
        }
        val rumbleStrengthLabel = settingsLabel("")
        val rumbleStrength = SeekBar(this).apply {
            max = 200
            progress = KartPadTouchSettings.controllerRumbleStrength(this@KartPadActivity)
            contentDescription = getString(R.string.gm_rumble_strength_from_zero_to_10b6)
        }
        fun refreshRumble() {
            rumbleStrengthLabel.text = if (rumbleStrength.progress == 0) {
                getString(R.string.gm_rumble_strength_off_ca81)
            } else {
                getString(R.string.gm_rumble_strength_58e5, rumbleStrength.progress)
            }
            for (view in listOf(rumbleStrengthLabel, rumbleStrength)) {
                view.isEnabled = rumble.isChecked
                view.alpha = if (rumble.isChecked) 1f else 0.4f
            }
        }
        rumble.setOnCheckedChangeListener { _, checked ->
            KartPadTouchSettings.setControllerRumble(this@KartPadActivity, checked)
            applyControllerRumble()
            refreshRumble()
        }
        rumbleStrength.setOnSeekBarChangeListener(simpleSeekListener {
            KartPadTouchSettings.setControllerRumbleStrength(this, rumbleStrength.progress)
            applyControllerRumble()
            refreshRumble()
        })
        refreshRumble()
        content.addView(rumble)
        content.addView(rumbleStrengthLabel)
        content.addView(rumbleStrength)
        content.addView(settingsLabel(getString(R.string.gm_is_standard_strength_higher_settings_898f)))
        KartPadControllerMapping.gameButtonNames.forEachIndexed { game, gameName ->
            content.addView(Button(this).apply {
                val physical = KartPadControllerMapping.physicalButtonNames[mapping[game]]
                text = "$gameName — $physical"
                contentDescription = getString(R.string.gm_game_mapped_to_physical_a8e0, gameName, physical)
                setOnClickListener {
                    dialog.dismiss()
                    showControllerMappingChoices(game)
                }
            })
        }
        content.addView(Button(this).apply {
            text = getString(R.string.gm_use_l_for_tricks_b4b3)
            contentDescription = getString(R.string.gm_map_left_stick_click_to_4b8f)
            setOnClickListener {
                KartPadControllerMapping.assign(this@KartPadActivity, 6, 12)
                applyControllerMapping()
                dialog.dismiss()
                menuButton.post { showControllerMapping() }
            }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.gm_use_l_for_items_1b24)
            setOnClickListener {
                KartPadControllerMapping.assign(this@KartPadActivity, 10, 4)
                applyControllerMapping()
                dialog.dismiss()
                menuButton.post { showControllerMapping() }
            }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.gm_reset_to_default_eef3)
            contentDescription = getString(R.string.gm_reset_controller_mapping_to_default_183f)
            setOnClickListener {
                KartPadControllerMapping.reset(this@KartPadActivity)
                applyControllerMapping()
                dialog.dismiss()
                menuButton.post { showControllerMapping() }
            }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.gm_done_e9b4)
            contentDescription = getString(R.string.gm_close_controller_button_mapping_51eb)
            setOnClickListener { dialog.dismiss() }
        })
        dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_controller_button_mapping_1435))
            .setView(ScrollView(this).apply { addView(content) })
            .create()
        dialog.show()
    }

    private fun showControllerMappingChoices(game: Int) {
        val gameName = KartPadControllerMapping.gameButtonNames[game]
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        content.addView(settingsLabel(
            getString(R.string.gm_choose_the_physical_controller_button_bd07),
        ))
        val keepOtherAssignments = android.widget.CheckBox(this).apply {
            text = getString(R.string.gm_keep_other_actions_on_this_4d83)
            contentDescription = getString(R.string.gm_allow_one_physical_button_to_38cd)
        }
        content.addView(keepOtherAssignments)
        lateinit var dialog: AlertDialog
        KartPadControllerMapping.physicalButtonNames.forEachIndexed { physical, name ->
            content.addView(Button(this).apply {
                text = name
                contentDescription = getString(R.string.gm_map_game_to_physical_4f36, gameName, name)
                setOnClickListener {
                    KartPadControllerMapping.assign(this@KartPadActivity, game, physical, keepOtherAssignments.isChecked)
                    applyControllerMapping()
                    dialog.dismiss()
                    menuButton.post { showControllerMapping() }
                }
            })
        }
        content.addView(Button(this).apply {
            text = getString(R.string.gm_cancel_77df)
            setOnClickListener {
                dialog.dismiss()
                menuButton.post { showControllerMapping() }
            }
        })
        dialog = AlertDialog.Builder(this)
            .setTitle(gameName)
            .setView(ScrollView(this).apply { addView(content) })
            .create()
        dialog.show()
    }

    private fun applyControllerMapping() {
        nativeApplyControllerMapping(KartPadControllerMapping.load(this))
        nativeApplyControllerAutoAccelerate(KartPadTouchSettings.controllerAutoAccelerate(this))
        applyControllerRumble()
    }

    private fun applyControllerRumble() {
        val enabled = KartPadTouchSettings.controllerRumble(this)
        val strength = KartPadTouchSettings.controllerRumbleStrength(this)
        KartPadDeviceRumble.configure(enabled, strength)
        nativeApplyControllerRumble(enabled, strength)
    }

    private fun showShakeTricks() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
            addView(settingsLabel(if (motionSteering.shakeSensorAvailable) {
                getString(R.string.gm_shake_the_device_to_press_4032)
            } else {
                getString(R.string.gm_shake_input_is_unavailable_on_816a)
            }))
            addView(Switch(this@KartPadActivity).apply {
                text = getString(R.string.gm_shake_to_trick_b0e5)
                isChecked = motionSteering.shakeTricksEnabled
                isEnabled = motionSteering.shakeSensorAvailable
                setOnCheckedChangeListener { _, checked ->
                    kartPadOverlay.clearTouchInput()
                    motionSteering.setShakeTricksEnabled(checked)
                    // The dialog owns focus; sampling resumes when gameplay regains it.
                    motionSteering.stop()
                }
            })
            addView(Switch(this@KartPadActivity).apply {
                text = getString(R.string.gm_shake_with_a_controller_d257)
                isChecked = KartPadTouchSettings.shakeWithController(this@KartPadActivity)
                isEnabled = motionSteering.shakeSensorAvailable
                setOnCheckedChangeListener { _, checked ->
                    KartPadTouchSettings.setShakeWithController(this@KartPadActivity, checked)
                }
            })
            // Same four steps as iPhone/iPad; a higher sensitivity needs a lighter shake.
            addView(Button(this@KartPadActivity).apply {
                fun label() = getString(R.string.gm_sensitivity_eef3, KartPadShakeDetector.NAMES[motionSteering.shakeSensitivity])
                text = label()
                isEnabled = motionSteering.shakeSensorAvailable
                setOnClickListener {
                    motionSteering.setShakeSensitivity(
                        (motionSteering.shakeSensitivity + 1) % KartPadShakeDetector.LEVELS.size,
                    )
                    text = label()
                }
            })
        }
        AlertDialog.Builder(this).setTitle(getString(R.string.gm_shake_to_trick_b0e5)).setView(content)
            .setPositiveButton(getString(R.string.gm_continue_playing_4a8e), null).show()
    }

    private fun showMotionSteering() {
        val available = motionSteering.sensorAvailable
        val state = when {
            !available -> getString(R.string.gm_unavailable_on_this_device_1d48)
            motionSteering.enabled -> "On"
            else -> getString(R.string.gm_off_e3de)
        }
        val actions = if (!available) {
            arrayOf(getString(R.string.gm_continue_playing_4a8e))
        } else if (motionSteering.enabled) {
            arrayOf(
                getString(R.string.gm_turn_off_17a3),
                getString(R.string.gm_recenter_now_a293),
                if (motionSteering.inverted) getString(R.string.gm_use_standard_direction_9aae) else getString(R.string.gm_invert_direction_1e6a),
                getString(R.string.gm_cycle_sensitivity_7518),
                getString(R.string.gm_continue_playing_4a8e),
            )
        } else {
            arrayOf(
                getString(R.string.gm_turn_on_recenter_a4fd),
                if (motionSteering.inverted) getString(R.string.gm_use_standard_direction_9aae) else getString(R.string.gm_invert_direction_1e6a),
                getString(R.string.gm_cycle_sensitivity_7518),
                getString(R.string.gm_continue_playing_4a8e),
            )
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        content.addView(settingsLabel(if (available) {
            getString(R.string.gm_tilt_the_device_like_a_8eee, state, motionSteering.sensitivity)
        } else {
            getString(R.string.gm_motion_data_is_unavailable_on_74be)
        }))
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_motion_steering_43b7))
            .setView(ScrollView(this).apply { addView(content) })
            .create()
        actions.forEach { action ->
            content.addView(Button(this).apply {
                text = action
                contentDescription = action
                setOnClickListener {
                    dialog.dismiss()
                    when (action) {
                    getString(R.string.gm_turn_off_17a3) -> motionSteering.setEnabled(false)
                    getString(R.string.gm_recenter_now_a293) -> motionSteering.recenter()
                    getString(R.string.gm_invert_direction_1e6a) -> motionSteering.setInverted(true)
                    getString(R.string.gm_use_standard_direction_9aae) -> motionSteering.setInverted(false)
                    getString(R.string.gm_cycle_sensitivity_7518) -> motionSteering.setSensitivity(
                        when (motionSteering.sensitivity) {
                            0.5f -> 1f
                            1f -> 2f
                            else -> 0.5f
                        },
                    )
                    getString(R.string.gm_turn_on_recenter_a4fd) -> {
                        motionSteering.setEnabled(true)
                        motionSteering.recenter()
                    }
                    }
                    if (action != getString(R.string.gm_continue_playing_4a8e)) {
                        menuButton.post { showMotionSteering() }
                    }
                }
            })
        }
        dialog.show()
    }

    private fun showPlayerIdentity() {
        val choices = arrayOf(getString(R.string.gm_rename_or_delete_licenses_8011), getString(R.string.gm_edit_mii_name_3a30), getString(R.string.gm_mii_appearance_67b8), getString(R.string.gm_restore_previous_console_identity_939f), getString(R.string.gm_about_player_identity_35e1))
        AlertDialog.Builder(this).setTitle(if (KartPadIdentityStorage.hasPending(filesDir))
                getString(R.string.gm_player_identity_change_scheduled_da1b) else getString(R.string.gm_player_identity_5231))
            .setItems(choices) { dialog, which ->
                dialog.dismiss()
                menuButton.post {
                    when (which) {
                        0 -> showIdentityRecords(false)
                        1 -> showIdentityRecords(true)
                        2 -> showMiiManager()
                        3 -> AlertDialog.Builder(this).setTitle(getString(R.string.gm_restore_previous_console_identity_337a))
                            .setMessage(getString(R.string.gm_for_error_after_an_update_1e1b))
                            .setPositiveButton(getString(R.string.gm_restore_previous_identity_bc25)) { _, _ ->
                                runCatching { KartPadIdentityStorage.stageConsoleRecovery(filesDir) }
                                    .onSuccess { identityScheduled() }
                                    .onFailure { showParityBoundary(getString(R.string.gm_recovery_not_scheduled_c31c), it.message ?: getString(R.string.gm_identity_could_not_be_verified_431d)) }
                            }.setNegativeButton(getString(R.string.gm_cancel_77df), null).show()
                        else -> showParityBoundary(getString(R.string.gm_player_identity_5231),
                            getString(R.string.gm_a_mii_is_your_identity_247a))
                    }
                }
            }.setNegativeButton(getString(R.string.gm_back_b52b), null).show()
    }

    private fun showIdentityRecords(miis: Boolean) {
        val records = runCatching { KartPadIdentityStorage.records(filesDir, miis) }.getOrElse {
            showParityBoundary(getString(R.string.gm_identity_could_not_be_read_15b0), getString(R.string.gm_the_save_or_mii_database_a949))
            return
        }
        if (records.isEmpty()) {
            showParityBoundary("No Existing ${if (miis) "Miis" else "Licenses"}",
                getString(R.string.gm_start_the_game_once_create_e733))
            return
        }
        AlertDialog.Builder(this).setTitle(if (miis) getString(R.string.gm_edit_mii_name_3be0) else getString(R.string.gm_rename_or_delete_licenses_0292))
            .setItems(records.map { "${KartPadIdentityStorage.titles[it.profile]} • Slot ${it.slot + 1} — ${it.name}${if (it.missingLinkedMii) " (Mii missing)" else ""}" }.toTypedArray()) { dialog, index ->
                dialog.dismiss()
                val record = records[index]
                menuButton.post {
                    if (miis) editIdentityName(record)
                    else AlertDialog.Builder(this).setTitle(getString(R.string.gm_slot_7cc3, KartPadIdentityStorage.titles[record.profile], record.slot + 1))
                        .setMessage(if (record.missingLinkedMii)
                            getString(R.string.gm_this_license_s_mii_is_fcab)
                            else getString(R.string.gm_rename_the_name_shown_in_78e0))
                        .setPositiveButton(if (record.missingLinkedMii) getString(R.string.gm_choose_mii_8b92) else getString(R.string.gm_rename_license_a3ce)) { _, _ -> menuButton.post {
                            if (record.missingLinkedMii) chooseLicenseMii(record) else editIdentityName(record)
                        } }
                        .setNeutralButton(getString(R.string.gm_delete_license_08c9)) { _, _ -> menuButton.post {
                            AlertDialog.Builder(this).setTitle(getString(R.string.gm_delete_this_license_f8c6))
                                .setMessage(getString(R.string.gm_delete_from_slot_other_licenses_53ad, record.name, KartPadIdentityStorage.titles[record.profile], record.slot + 1))
                                .setNegativeButton(getString(R.string.gm_cancel_77df), null)
                                .setPositiveButton(getString(R.string.gm_delete_license_7c20)) { _, _ -> stageIdentity(record, true, "") }.show()
                        } }.setNegativeButton(getString(R.string.gm_cancel_77df), null).show()
                }
            }.setNegativeButton(getString(R.string.gm_back_b52b), null).show()
    }

    private fun chooseLicenseMii(record: KartPadIdentityStorage.Record) {
        val miis = runCatching { KartPadIdentityStorage.records(filesDir, true) }.getOrElse {
            showParityBoundary(getString(R.string.gm_miis_could_not_be_read_7332), getString(R.string.gm_no_changes_were_made_try_e7a3))
            return
        }
        if (miis.isEmpty()) {
            showParityBoundary(getString(R.string.gm_no_miis_available_88f1), getString(R.string.gm_import_a_mii_in_player_af32))
            return
        }
        AlertDialog.Builder(this).setTitle(getString(R.string.gm_choose_mii_for_this_license_8d85))
            .setItems(miis.map { it.name }.toTypedArray()) { dialog, index ->
                dialog.dismiss()
                val mii = miis[index]
                menuButton.post {
                    AlertDialog.Builder(this).setTitle(getString(R.string.gm_use_9d77, mii.name))
                        .setMessage(getString(R.string.gm_slot_will_use_this_mii_e41f, KartPadIdentityStorage.titles[record.profile], record.slot + 1))
                        .setNegativeButton(getString(R.string.gm_cancel_77df), null)
                        .setPositiveButton(getString(R.string.gm_save_for_next_launch_b981)) { _, _ ->
                            runCatching { KartPadIdentityStorage.stageLicenseMii(filesDir, record, mii) }
                                .onSuccess { menuButton.post { identityScheduled() } }
                                .onFailure { error -> menuButton.post { showParityBoundary(getString(R.string.gm_mii_link_not_scheduled_dea6), error.message ?: getString(R.string.gm_no_changes_were_made_c5d5)) } }
                        }.show()
                }
            }.setNegativeButton(getString(R.string.gm_cancel_77df), null).show()
    }

    private fun editIdentityName(record: KartPadIdentityStorage.Record) {
        if (record.missingLinkedMii) { chooseLicenseMii(record); return }
        val field = EditText(this).apply {
            isSingleLine = true
            setText(record.name)
            setSelection(text.length)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (record.profile == "mii") getString(R.string.gm_edit_mii_name_3be0) else getString(R.string.gm_rename_existing_license_110e))
            .setMessage(getString(R.string.gm_use_characters_fully_close_kartpad_9d93))
            .setView(field).setNegativeButton(getString(R.string.gm_cancel_77df), null)
            .setPositiveButton(getString(R.string.gm_save_for_next_launch_b981), null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = field.text.toString().trim()
                runCatching { KartPadIdentityStorage.stage(filesDir, record, false, name) }
                    .onFailure { field.error = it.message ?: getString(R.string.gm_the_name_could_not_be_9ea1) }
                    .onSuccess { dialog.dismiss(); menuButton.post { identityScheduled() } }
            }
        }
        dialog.show()
    }

    private fun stageIdentity(record: KartPadIdentityStorage.Record, delete: Boolean, name: String) {
        val failure = runCatching { KartPadIdentityStorage.stage(filesDir, record, delete, name) }.exceptionOrNull()
        menuButton.post {
            if (failure == null) identityScheduled()
            else showParityBoundary(getString(R.string.gm_identity_change_not_scheduled_7cef), failure.message ?: getString(R.string.gm_no_changes_were_made_c5d5))
        }
    }

    private fun identityScheduled() = showParityBoundary(getString(R.string.gm_identity_change_scheduled_15dc),
        getString(R.string.gm_fully_close_kartpad_from_recents_15e0))

    private fun showMiiManager() {
        kartPadOverlay.clearTouchInput()
        val database = runCatching { KartPadMiiStorage.readWorking(filesDir) }
            .getOrElse { error ->
                showParityBoundary(
                    getString(R.string.gm_manage_miis_experimental_5e84),
                    safeMiiError(error, getString(R.string.gm_the_mii_database_could_not_ab3a)),
                )
                return
            }
        val records = runCatching { parseMiiRecords(nativeListMiis(database)) }
            .getOrElse { error ->
                showParityBoundary(
                    getString(R.string.gm_miis_could_not_be_read_7332),
                    safeMiiError(error, getString(R.string.gm_the_mii_database_failed_validation_3ff0)),
                )
                return
            }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        lateinit var dialog: AlertDialog
        val pending = if (KartPadMiiStorage.hasPending(filesDir)) {
            getString(R.string.gm_changes_are_staged_for_the_97bb)
        } else {
            ""
        }
        content.addView(settingsLabel(
            "${records.size} Mii${if (records.size == 1) "" else "s"} available.$pending",
        ))
        content.addView(Button(this).apply {
            text = getString(R.string.gm_import_mii_6c5b)
            contentDescription = getString(R.string.gm_import_a_standard_mii_file_215a)
            setOnClickListener {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/octet-stream"
                    },
                    REQUEST_IMPORT_MII,
                )
            }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.gm_remove_a_mii_4c90)
            contentDescription = getString(R.string.gm_remove_a_mii_1f9f)
            isEnabled = records.isNotEmpty()
            setOnClickListener { showMiiRemoval(records) }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.gm_create_a_mii_17db)
            contentDescription = getString(R.string.gm_learn_how_to_create_a_6010)
            setOnClickListener {
                AlertDialog.Builder(this@KartPadActivity)
                    .setTitle(getString(R.string.gm_create_a_mii_6c36))
                    .setMessage(
                        getString(R.string.gm_kartpad_does_not_include_the_7a91),
                    )
                    .setNegativeButton(getString(R.string.gm_back_b52b), null)
                    .show()
            }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.gm_done_e9b4)
            contentDescription = getString(R.string.gm_close_mii_manager_de78)
            setOnClickListener { dialog.dismiss() }
        })
        dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_manage_miis_experimental_5e84))
            .setView(ScrollView(this).apply { addView(content) })
            .create()
        dialog.show()
    }

    private fun showGhostManager() {
        retroGhostStartupError?.let {
            retroGhostStartupError = null
            showParityBoundary(getString(R.string.gm_retro_ghost_import_retained_e3bd), getString(R.string.gm_cancel_the_pending_import_here_df1a, it))
        }
        val actions = mutableListOf(getString(R.string.gm_original_mario_kart_wii_d027), getString(R.string.gm_retro_rewind_3631))
        if (KartPadSaveStorage.hasPendingRetroGhost(filesDir)) actions.add(getString(R.string.gm_cancel_pending_retro_ghost_import_8ab9))
        AlertDialog.Builder(this).setTitle(getString(R.string.gm_time_trial_ghosts_3dd1))
            .setItems(actions.toTypedArray()) { _, index ->
                when (index) {
                    0 -> showOriginalGhostManager()
                    1 -> showRetroGhostManager()
                    else -> runCatching { nativeRetroGhostPending(retroGhostRoot(), false) }
                        .onFailure { showParityBoundary(getString(R.string.gm_cancel_failed_bf6c), it.message ?: getString(R.string.gm_the_pending_import_was_retained_f384)) }
                }
            }.setNegativeButton(getString(R.string.gm_done_e9b4), null).show()
    }

    private fun retroGhostRoot() = File(filesDir, "KartPad").absolutePath

    private fun showRetroGhostManager() {
        val catalog = runCatching { org.json.JSONObject(nativeRetroGhostCatalog(retroGhostRoot())) }
            .getOrElse { showParityBoundary(getString(R.string.gm_retro_ghosts_unavailable_2db2), it.message ?: getString(R.string.gm_install_the_supported_retro_rewind_6ac8)); return }
        val tracks = catalog.getJSONArray("tracks")
        val ordered = (0 until tracks.length()).map { tracks.getJSONObject(it) }.sortedBy { it.getString("label") }
        AlertDialog.Builder(this).setTitle(getString(R.string.gm_choose_retro_track_db28))
            .setItems(ordered.map { it.getString("label") }.toTypedArray()) { _, index ->
                val track = ordered[index]
                val variants = track.getJSONArray("variants")
                fun selectVariant(variant: Int) {
                    AlertDialog.Builder(this).setTitle(getString(R.string.gm_choose_time_trial_mode_7186))
                        .setItems(arrayOf("150cc", "200cc", getString(R.string.gm_cc_feather_2438), getString(R.string.gm_cc_feather_71f7))) { _, mode ->
                            val selection = org.json.JSONObject().put("identity", catalog.getString("identity"))
                                .put("track", track.getInt("id")).put("variant", variants.getJSONObject(variant).getInt("index"))
                                .put("mode", mode).put("label", variants.getJSONObject(variant).getString("label"))
                            showRetroGhostActions(selection)
                        }.setNegativeButton(getString(R.string.gm_cancel_77df), null).show()
                }
                if (variants.length() == 1) selectVariant(0)
                else AlertDialog.Builder(this).setTitle(getString(R.string.gm_choose_track_variant_9b48))
                    .setItems((0 until variants.length()).map { variants.getJSONObject(it).getString("label") }.toTypedArray()) { _, variant -> selectVariant(variant) }
                    .setNegativeButton(getString(R.string.gm_cancel_77df), null).show()
            }.setNegativeButton(getString(R.string.gm_cancel_77df), null).show()
    }

    private fun showRetroGhostActions(selection: org.json.JSONObject) {
        AlertDialog.Builder(this).setTitle(selection.getString("label"))
            .setItems(arrayOf(getString(R.string.gm_export_a_ghost_3e9e), getString(R.string.gm_import_comparison_ghost_3e1b))) { _, action ->
                if (action == 0) {
                    val records = runCatching { nativeRetroGhostFiles(retroGhostRoot(), selection.getInt("track"), selection.getInt("variant"), selection.getInt("mode"), selection.getString("identity")) }
                        .getOrElse { showParityBoundary(getString(R.string.gm_ghost_export_failed_7f4c), it.message ?: getString(R.string.gm_the_collection_could_not_be_17f5)); return@setItems }
                    if (records.isEmpty()) { showParityBoundary(getString(R.string.gm_no_saved_ghosts_17cb), getString(R.string.gm_no_valid_comparison_or_personal_13f3)); return@setItems }
                    AlertDialog.Builder(this).setTitle(getString(R.string.gm_choose_ghost_1cfd))
                        .setItems(records) { _, index ->
                            retroGhostSelection = selection.put("filename", records[index]).toString()
                            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE); type = "application/octet-stream"
                                putExtra(Intent.EXTRA_TITLE, "KartPad-Retro-${records[index]}")
                            }, REQUEST_EXPORT_RETRO_GHOST)
                        }.setNegativeButton(getString(R.string.gm_cancel_77df), null).show()
                } else AlertDialog.Builder(this).setTitle(getString(R.string.gm_import_retro_comparison_ghost_65fb))
                    .setMessage("Destination: ${selection.getString("label")} • ${arrayOf("150cc", "200cc", "150cc Feather", "200cc Feather")[selection.getInt("mode")]}. Use a ghost recorded for this Retro Rewind version, track, variant and mode. Importing does not convert ghosts between games or modes. A new comparison file is added after restart. Existing ghosts, records and both saves stay unchanged.")
                    .setPositiveButton(getString(R.string.gm_choose_rkg_c52e)) { _, _ ->
                        retroGhostSelection = selection.toString()
                        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                        }, REQUEST_IMPORT_RETRO_GHOST)
                    }.setNegativeButton(getString(R.string.gm_cancel_77df), null).show()
            }.setNegativeButton(getString(R.string.gm_done_e9b4), null).show()
    }

    private fun showOriginalGhostManager() {
        val records = runCatching { KartPadIdentityStorage.records(filesDir, false).filter { it.profile == "original" } }.getOrDefault(emptyList())
        if (records.isEmpty()) { showParityBoundary(getString(R.string.gm_no_original_licenses_f7b5), getString(R.string.gm_create_a_license_in_original_e4fe)); return }
        AlertDialog.Builder(this).setTitle(getString(R.string.gm_original_time_trial_ghosts_106c))
            .setItems(records.map { getString(R.string.gm_license_c3c5, it.slot + 1, it.name) }.toTypedArray()) { _, index ->
                ghostLicense = records[index].slot
                showGhostActions()
            }.setNegativeButton(getString(R.string.gm_cancel_77df), null).show()
    }

    private fun showGhostActions() {
        AlertDialog.Builder(this).setTitle(getString(R.string.gm_original_ghosts_license_7ef4, ghostLicense + 1))
            .setItems(arrayOf(getString(R.string.gm_export_a_ghost_3e9e), getString(R.string.gm_import_comparison_ghost_3e1b))) { _, action ->
                if (action == 0) {
                    val save = runCatching { KartPadSaveStorage.readActive(filesDir) }.getOrNull()
                    if (save == null) { showParityBoundary(getString(R.string.gm_ghost_export_failed_7f4c), getString(R.string.gm_no_valid_original_save_is_a3af)); return@setItems }
                    val choices = mutableListOf<Pair<Int, Boolean>>()
                    var unreadable = 0
                    var firstError: String? = null
                    for (downloaded in listOf(false, true)) for (slot in 0 until 32) {
                        val offset = 8 + ghostLicense * 0x8cc0 + if (downloaded) 8 else 4
                        val bitfield = java.nio.ByteBuffer.wrap(save, offset, 4).int
                        if ((bitfield and (1 shl slot)) == 0) continue
                        val exported = runCatching { nativeGhostTransfer(save, null, ghostLicense, slot, downloaded) }
                        if (exported.getOrNull() != null) choices.add(slot to downloaded)
                        else {
                            unreadable += 1
                            if (firstError == null) firstError = exported.exceptionOrNull()?.message
                        }
                    }
                    if (choices.isEmpty()) {
                        if (unreadable > 0) showParityBoundary(getString(R.string.gm_ghost_export_unavailable_771b),
                            getString(R.string.gm_this_license_lists_saved_ghosts_d81e, unreadable) +
                                (firstError ?: getString(R.string.gm_the_ghost_data_could_not_cfa3)) + getString(R.string.gm_your_save_has_not_been_13dd))
                        else showParityBoundary(getString(R.string.gm_no_saved_ghosts_17cb), getString(R.string.gm_this_original_license_has_no_51a7))
                        return@setItems
                    }
                    AlertDialog.Builder(this).setTitle(getString(R.string.gm_choose_ghost_1cfd))
                        .setItems(choices.map { "${GHOST_COURSES[it.first]} — ${if (it.second) "Downloaded" else "Personal Best"}" }.toTypedArray()) { _, choice ->
                            ghostSlot = choices[choice].first; ghostDownloaded = choices[choice].second
                            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE); type = "application/octet-stream"
                                putExtra(Intent.EXTRA_TITLE, "KartPad-${GHOST_COURSES[ghostSlot]}.rkg")
                            }, REQUEST_EXPORT_GHOST)
                        }.setNegativeButton(getString(R.string.gm_cancel_77df), null).show()
                } else {
                    AlertDialog.Builder(this).setTitle(getString(R.string.gm_import_original_comparison_ghost_aee9))
                        .setMessage(getString(R.string.gm_the_course_is_read_from_6b49))
                        .setPositiveButton(getString(R.string.gm_choose_rkg_c52e)) { _, _ ->
                            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                            }, REQUEST_IMPORT_GHOST)
                        }.setNegativeButton(getString(R.string.gm_cancel_77df), null).show()
                }
            }.setNegativeButton(getString(R.string.gm_done_e9b4), null).show()
    }

    private fun showRetroMusic() {
        val count = runCatching { RetroRewindMusic.count(filesDir) }.getOrDefault(0)
        val summary = if (count == 0) getString(R.string.gm_no_custom_music_yet_42a7) else "$count custom ${if (count == 1) "track" else "tracks"}."
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.gm_retro_rewind_music_cfac))
            .setMessage(getString(R.string.gm_add_brstm_files_or_a_3c49, summary))
            .setPositiveButton(getString(R.string.gm_add_music_0c29)) { _, _ ->
                startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }, REQUEST_IMPORT_MUSIC)
            }
            .setNegativeButton(getString(R.string.gm_done_e9b4), null)
        if (count > 0) dialog.setNeutralButton(getString(R.string.gm_remove_all_47e2)) { _, _ ->
            AlertDialog.Builder(this).setTitle(getString(R.string.gm_remove_custom_music_4dcf))
                .setMessage(getString(R.string.gm_retro_rewind_goes_back_to_5e3f))
                .setPositiveButton(getString(R.string.gm_remove_e963)) { _, _ ->
                    runCatching { RetroRewindMusic.removeAll(filesDir) }
                        .onSuccess { showParityBoundary(getString(R.string.gm_custom_music_removed_bc1c), getString(R.string.gm_restart_kartpad_to_hear_retro_ae01)) }
                        .onFailure { showParityBoundary(getString(R.string.gm_music_not_removed_e338), it.message ?: getString(R.string.gm_the_music_could_not_be_82f9)) }
                }.setNegativeButton(getString(R.string.gm_cancel_77df), null).show()
        }
        dialog.show()
    }

    private fun showTextureReplacements() {
        val enabled = KartPadTextureReplacements.isEnabled(filesDir)
        val info = runCatching { KartPadTextureReplacements.summary(filesDir) }
            .getOrElse { KartPadTextureReplacements.Summary(0, 0, 0L) }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        val statusView = settingsLabel(
            if (info.textures == 0) getString(R.string.gm_no_hd_texture_replacements_installed_707e)
            else "${info.textures} replacement ${if (info.textures == 1) "texture" else "textures"}" +
                (if (info.sidecarMips > 0) getString(R.string.gm_mipmaps_0063, info.sidecarMips) else "") +
                " (${KartPadTextureReplacements.formatBytes(info.bytes)}).",
        )
        content.addView(statusView)
        content.addView(settingsLabel(
            getString(R.string.gm_import_dolphin_wiicompiled_png_or_b1b3),
        ))
        var toggled = false
        val toggle = Switch(this).apply {
            text = getString(R.string.gm_use_hd_texture_replacements_c382)
            isChecked = enabled
            setOnCheckedChangeListener { button, checked ->
                runCatching { KartPadTextureReplacements.setEnabled(filesDir, checked) }
                    .onSuccess { toggled = true }
                    .onFailure {
                        button.isChecked = !checked
                        showParityBoundary(getString(R.string.gm_could_not_save_setting_a60a), it.message ?: getString(R.string.gm_the_hd_texture_setting_could_b204))
                    }
            }
        }
        content.addView(toggle)
        lateinit var dialog: AlertDialog
        content.addView(Button(this).apply {
            text = getString(R.string.gm_add_folder_4437)
            setOnClickListener {
                dialog.dismiss()
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    REQUEST_IMPORT_TEXTURES_TREE,
                )
            }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.gm_add_zip_or_texture_files_715e)
            setOnClickListener {
                dialog.dismiss()
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    REQUEST_IMPORT_TEXTURES_FILES,
                )
            }
        })
        if (info.totalFiles > 0) {
            content.addView(Button(this).apply {
                text = getString(R.string.gm_remove_all_47e2)
                setOnClickListener {
                    dialog.dismiss()
                    AlertDialog.Builder(this@KartPadActivity)
                        .setTitle(getString(R.string.gm_remove_hd_texture_replacements_0f4b))
                        .setMessage(getString(R.string.gm_all_installed_hd_texture_files_090a))
                        .setPositiveButton(getString(R.string.gm_remove_e963)) { _, _ ->
                            runCatching { KartPadTextureReplacements.removeAll(filesDir) }
                                .onSuccess {
                                    AlertDialog.Builder(this@KartPadActivity)
                                        .setTitle(getString(R.string.gm_hd_textures_removed_cd4f))
                                        .setMessage(getString(R.string.gm_restart_kartpad_to_return_to_d751))
                                        .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }
                                        .setNegativeButton(getString(R.string.gm_later_56e2), null)
                                        .show()
                                }
                                .onFailure {
                                    showParityBoundary(getString(R.string.gm_hd_textures_not_removed_4e8c), it.message ?: getString(R.string.gm_the_texture_files_could_not_0c31))
                                }
                        }
                        .setNegativeButton(getString(R.string.gm_cancel_77df), null)
                        .show()
                }
            })
        }
        dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_hd_textures_b80f))
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton(getString(R.string.gm_done_e9b4)) { _, _ ->
                if (toggled) {
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.gm_restart_to_apply_hd_textures_7ea0))
                        .setMessage(getString(R.string.gm_hd_texture_replacement_changes_apply_47fc))
                        .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }
                        .setNegativeButton(getString(R.string.gm_later_56e2), null)
                        .show()
                }
            }
            .show()
    }

    private fun importTextureFolder(tree: Uri) {
        val status = TextView(this).apply {
            text = getString(R.string.gm_scanning_selected_texture_folder_343a)
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        val progress = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_importing_hd_textures_0c00))
            .setView(status)
            .setCancelable(false)
            .show()
        Thread {
            val result = runCatching {
                KartPadTextureReplacements.importTree(contentResolver, tree, filesDir) { message ->
                    runOnUiThread { status.text = message }
                }
            }
            runOnUiThread {
                progress.dismiss()
                result.onSuccess { showTextureImportSuccess(it.addedTextures, it.addedMips, it.skipped, null) }
                    .onFailure { showTextureImportFailure(it) }
            }
        }.start()
    }

    private fun importTextureFiles(uris: List<Uri>) {
        val status = TextView(this).apply {
            text = "Checking ${uris.size} ${if (uris.size == 1) "file" else "files"}…"
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        val progress = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_importing_hd_textures_0c00))
            .setView(status)
            .setCancelable(false)
            .show()
        Thread {
            var addedTextures = 0
            var addedMips = 0
            var skipped = 0
            var failure: Throwable? = null
            for (uri in uris) {
                val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment.orEmpty()
                runCatching {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        KartPadTextureReplacements.importFileStream(filesDir, name, stream) { message ->
                            runOnUiThread { status.text = message }
                        }
                    } ?: error(getString(R.string.gm_could_not_be_opened_8880, name))
                }.onSuccess {
                    addedTextures += it.addedTextures
                    addedMips += it.addedMips
                    skipped += it.skipped
                }.onFailure {
                    if (failure == null) failure = it
                }
            }
            runOnUiThread {
                progress.dismiss()
                if (addedTextures == 0 && addedMips == 0) {
                    showTextureImportFailure(failure ?: IllegalArgumentException(getString(R.string.gm_no_valid_hd_texture_replacements_9813)))
                } else {
                    showTextureImportSuccess(addedTextures, addedMips, skipped, failure?.let { safeStorageError(it, getString(R.string.gm_some_files_could_not_be_600e)) })
                }
            }
        }.start()
    }

    private fun showTextureImportSuccess(addedTextures: Int, addedMips: Int, skipped: Int, partialFailure: String?) {
        val enabled = KartPadTextureReplacements.isEnabled(filesDir)
        val mipNote = if (addedMips > 0) getString(R.string.gm_and_mipmaps_2e94, addedMips) else ""
        val skippedNote = if (skipped > 0) " Skipped $skipped other ${if (skipped == 1) "file" else "files"}." else ""
        val partialNote = partialFailure?.let { getString(R.string.gm_not_added_1b7d, it) } ?: ""
        val toggleNote = if (enabled) {
            getString(R.string.gm_restart_kartpad_to_load_the_0d22)
        } else {
            getString(R.string.gm_turn_on_use_hd_texture_6684)
        }
        val message = "Added $addedTextures replacement ${if (addedTextures == 1) "texture" else "textures"}$mipNote.$skippedNote$partialNote$toggleNote"
        val builder = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_hd_textures_imported_c762))
            .setMessage(message)
            .setNegativeButton(getString(R.string.gm_later_56e2), null)
        if (enabled) {
            builder.setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }
        } else {
            builder.setPositiveButton(getString(R.string.gm_enable_restart_5cbc)) { _, _ ->
                runCatching { KartPadTextureReplacements.setEnabled(filesDir, true) }
                    .onSuccess { restartToGameSelector() }
                    .onFailure { showParityBoundary(getString(R.string.gm_could_not_enable_hd_textures_8bc7), it.message ?: getString(R.string.gm_the_hd_texture_setting_could_b204)) }
            }
        }
        builder.show()
    }

    private fun showTextureImportFailure(error: Throwable) {
        showParityBoundary(
            getString(R.string.gm_no_hd_textures_added_7c54),
            safeStorageError(error, getString(R.string.gm_the_selected_texture_files_could_1a9a)),
        )
    }

    private fun safeStorageError(error: Throwable, fallback: String): String {
        var cause: Throwable = error
        while (cause.cause != null && cause.cause !== cause) cause = cause.cause!!
        return when {
            cause is android.system.ErrnoException && cause.errno == android.system.OsConstants.ENOSPC ->
                getString(R.string.gm_not_enough_free_storage_to_23bb)
            cause is IllegalArgumentException && !cause.message.isNullOrBlank() -> cause.message!!
            !error.message.isNullOrBlank() -> error.message!!
            else -> fallback
        }
    }

    private fun importRetroMusic(uris: List<android.net.Uri>) {
        val progress = AlertDialog.Builder(this).setTitle(getString(R.string.gm_adding_music_d2c5))
            .setMessage("Copying ${uris.size} ${if (uris.size == 1) "file" else "files"}.").setCancelable(false).show()
        Thread {
            var added = 0
            var skipped = 0
            var failure: String? = null
            for (uri in uris) {
                val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment.orEmpty()
                runCatching {
                    contentResolver.openInputStream(uri)?.use { RetroRewindMusic.importFile(filesDir, name, it) }
                        ?: error(getString(R.string.gm_could_not_be_opened_8880, name))
                }.onSuccess { added += it.added; skipped += it.skipped }
                    .onFailure { if (failure == null) failure = it.message }
            }
            runOnUiThread {
                progress.dismiss()
                val skippedNote = if (skipped == 0) "" else
                    " Skipped $skipped ${if (skipped == 1) "file" else "files"} that aren't .brstm music with a simple name."
                if (added == 0) {
                    showParityBoundary(getString(R.string.gm_no_music_added_30a7), (failure ?: getString(R.string.gm_none_of_the_files_were_338d)) + skippedNote)
                } else {
                    AlertDialog.Builder(this).setTitle(getString(R.string.gm_music_added_4de5))
                        .setMessage("Added $added ${if (added == 1) "track" else "tracks"}.$skippedNote" +
                            (failure?.let { getString(R.string.gm_not_added_1b7d, it) } ?: "") + getString(R.string.gm_restart_kartpad_to_hear_the_a624))
                        .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }
                        .setNegativeButton(getString(R.string.gm_later_56e2), null).show()
                }
            }
        }.start()
    }

    private fun showRetroMods() {
        val state = KartPadRetroRewindMods.loadState(filesDir)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        content.addView(settingsLabel(
            if (state.mods.isEmpty()) getString(R.string.gm_no_retro_rewind_asset_mods_4433)
            else "${state.enabledCount} of ${state.mods.size} installed ${if (state.mods.size == 1) "mod" else "mods"} active.",
        ))
        content.addView(settingsLabel(
            getString(R.string.gm_supports_retro_rewind_asset_overrides_a8b2),
        ))
        var changed = false
        val masterSwitch = Switch(this).apply {
            text = getString(R.string.gm_enable_retro_rewind_mods_8c26)
            isChecked = state.enabled
            setOnCheckedChangeListener { button, checked ->
                runCatching { KartPadRetroRewindMods.setMasterEnabled(filesDir, checked) }
                    .onSuccess { changed = true }
                    .onFailure {
                        button.isChecked = !checked
                        showParityBoundary(getString(R.string.gm_could_not_save_setting_a60a), it.message ?: getString(R.string.gm_the_mod_setting_could_not_99bb))
                    }
            }
        }
        content.addView(masterSwitch)
        lateinit var dialog: AlertDialog
        for (mod in state.mods) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val toggle = Switch(this).apply {
                text = "${mod.name} (${mod.files} ${if (mod.files == 1) "file" else "files"}, ${KartPadRetroRewindMods.formatBytes(mod.bytes)})"
                isChecked = mod.enabled
                setOnCheckedChangeListener { button, checked ->
                    runCatching { KartPadRetroRewindMods.setModEnabled(filesDir, mod.id, checked) }
                        .onSuccess { changed = true }
                        .onFailure {
                            button.isChecked = !checked
                            showParityBoundary(getString(R.string.gm_could_not_update_mod_b99e), it.message ?: getString(R.string.gm_the_mod_could_not_be_35bf))
                        }
                }
            }
            row.addView(toggle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Button(this).apply {
                text = getString(R.string.gm_remove_e963)
                setOnClickListener {
                    dialog.dismiss()
                    AlertDialog.Builder(this@KartPadActivity)
                        .setTitle(getString(R.string.gm_remove_436e, mod.name))
                        .setMessage(getString(R.string.gm_this_mod_will_be_removed_0436))
                        .setPositiveButton(getString(R.string.gm_remove_e963)) { _, _ ->
                            runCatching { KartPadRetroRewindMods.removeMod(filesDir, mod.id) }
                                .onSuccess { showRetroMods() }
                                .onFailure { showParityBoundary(getString(R.string.gm_mod_not_removed_3abe), it.message ?: getString(R.string.gm_the_mod_could_not_be_8f4e)) }
                        }
                        .setNegativeButton(getString(R.string.gm_cancel_77df)) { _, _ -> showRetroMods() }
                        .show()
                }
            })
            content.addView(row)
        }
        content.addView(Button(this).apply {
            text = getString(R.string.gm_add_mod_folder_af7a)
            setOnClickListener {
                dialog.dismiss()
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    REQUEST_IMPORT_RETRO_MOD_TREE,
                )
            }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.gm_add_mod_zip_or_asset_8db6)
            setOnClickListener {
                dialog.dismiss()
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    },
                    REQUEST_IMPORT_RETRO_MOD_FILES,
                )
            }
        })
        if (state.mods.isNotEmpty()) {
            content.addView(Button(this).apply {
                text = getString(R.string.gm_remove_all_mods_a7b8)
                setOnClickListener {
                    dialog.dismiss()
                    AlertDialog.Builder(this@KartPadActivity)
                        .setTitle(getString(R.string.gm_remove_all_retro_rewind_mods_60d7))
                        .setMessage(getString(R.string.gm_all_imported_mod_files_will_4672))
                        .setPositiveButton(getString(R.string.gm_remove_e963)) { _, _ ->
                            runCatching { KartPadRetroRewindMods.removeAll(filesDir) }
                                .onSuccess {
                                    AlertDialog.Builder(this@KartPadActivity)
                                        .setTitle(getString(R.string.gm_retro_rewind_mods_removed_f795))
                                        .setMessage(getString(R.string.gm_restart_kartpad_to_return_to_a3ce))
                                        .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }
                                        .setNegativeButton(getString(R.string.gm_later_56e2), null)
                                        .show()
                                }
                                .onFailure { showParityBoundary(getString(R.string.gm_mods_not_removed_6bf9), it.message ?: getString(R.string.gm_the_mods_could_not_be_5c6d)) }
                        }
                        .setNegativeButton(getString(R.string.gm_cancel_77df), null)
                        .show()
                }
            })
        }
        dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_retro_rewind_mods_1faa))
            .setView(ScrollView(this).apply { addView(content) })
            .setPositiveButton(getString(R.string.gm_done_e9b4)) { _, _ ->
                if (changed) {
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.gm_restart_to_apply_mods_e81d))
                        .setMessage(getString(R.string.gm_retro_rewind_mod_changes_take_fb1c))
                        .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }
                        .setNegativeButton(getString(R.string.gm_later_56e2), null)
                        .show()
                }
            }
            .show()
    }

    private fun importRetroModFolder(tree: Uri) {
        val status = TextView(this).apply {
            text = getString(R.string.gm_scanning_selected_mod_folder_b77e)
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        val progress = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_adding_retro_rewind_mod_393f))
            .setView(status)
            .setCancelable(false)
            .show()
        Thread {
            val result = runCatching {
                KartPadRetroRewindMods.importTree(contentResolver, tree, filesDir) { message ->
                    runOnUiThread { status.text = message }
                }
            }
            runOnUiThread {
                progress.dismiss()
                result.onSuccess { imported ->
                    val skippedNote = if (imported.skipped > 0) {
                        " Skipped ${imported.skipped} non-asset ${if (imported.skipped == 1) "file" else "files"}."
                    } else ""
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.gm_mod_added_cd49))
                        .setMessage("Added ${imported.mod.name} (${imported.mod.files} asset ${if (imported.mod.files == 1) "file" else "files"}).$skippedNote Restart Retro Rewind to load it.")
                        .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }
                        .setNegativeButton(getString(R.string.gm_later_56e2), null)
                        .show()
                }.onFailure { error ->
                    showParityBoundary(getString(R.string.gm_mod_not_added_d43c), safeRetroModError(error))
                }
            }
        }.start()
    }

    private fun importRetroModFiles(uris: List<Uri>) {
        val status = TextView(this).apply {
            text = "Checking ${uris.size} ${if (uris.size == 1) "file" else "files"}…"
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        val progress = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_adding_retro_rewind_mod_393f))
            .setView(status)
            .setCancelable(false)
            .show()
        Thread {
            var addedMods = 0
            var addedFiles = 0
            var skipped = 0
            var failure: Throwable? = null
            for (uri in uris) {
                val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment.orEmpty()
                runCatching {
                    contentResolver.openInputStream(uri)?.use { stream ->
                        KartPadRetroRewindMods.importFileStream(filesDir, name, stream) { message ->
                            runOnUiThread { status.text = message }
                        }
                    } ?: error(getString(R.string.gm_could_not_be_opened_8880, name))
                }.onSuccess { imported ->
                    addedMods += 1
                    addedFiles += imported.mod.files
                    skipped += imported.skipped
                }.onFailure {
                    if (failure == null) failure = it
                }
            }
            runOnUiThread {
                progress.dismiss()
                if (addedMods == 0) {
                    showParityBoundary(getString(R.string.gm_mod_not_added_d43c), safeRetroModError(failure ?: IllegalArgumentException(getString(R.string.gm_no_supported_retro_rewind_asset_d85f))))
                } else {
                    val skippedNote = if (skipped > 0) " Skipped $skipped non-asset ${if (skipped == 1) "file" else "files"}." else ""
                    val partialNote = failure?.let { getString(R.string.gm_not_added_1b7d, safeRetroModError(it)) } ?: ""
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.gm_mod_added_cd49))
                        .setMessage("Added $addedMods ${if (addedMods == 1) "mod" else "mods"} ($addedFiles asset ${if (addedFiles == 1) "file" else "files"}).$skippedNote$partialNote Restart Retro Rewind to load changes.")
                        .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }
                        .setNegativeButton(getString(R.string.gm_later_56e2), null)
                        .show()
                }
            }
        }.start()
    }

    private fun safeRetroModError(error: Throwable): String {
        var cause: Throwable = error
        while (cause.cause != null && cause.cause !== cause) cause = cause.cause!!
        return when {
            cause is android.system.ErrnoException && cause.errno == android.system.OsConstants.ENOSPC ->
                getString(R.string.gm_not_enough_free_storage_to_0248)
            cause is IllegalArgumentException && !cause.message.isNullOrBlank() -> cause.message!!
            !error.message.isNullOrBlank() -> error.message!!
            else -> getString(R.string.gm_the_selected_mod_could_not_31d6)
        }
    }

    private fun showSaveManager() {
        kartPadOverlay.clearTouchInput()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_choose_save_profile_8a3f))
            .setItems(KartPadSaveStorage.profiles.map { KartPadSaveStorage.title(it) }.toTypedArray()) { _, index ->
                showSaveManager(KartPadSaveStorage.profiles[index])
            }
            .setNegativeButton(getString(R.string.gm_cancel_77df), null)
            .show()
    }

    private fun showSaveManager(profile: String) {
        val title = KartPadSaveStorage.title(profile)
        val validSave = runCatching { KartPadSaveStorage.readActive(filesDir, profile) }.isSuccess
        val pending = KartPadSaveStorage.hasPending(filesDir, profile)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        lateinit var dialog: AlertDialog
        content.addView(settingsLabel(when {
            KartPadRatingStorage.hasPending(filesDir) -> getString(R.string.gm_a_rating_restore_is_staged_faf8)
            pending -> getString(R.string.gm_a_validated_restore_is_staged_8b77, title)
            validSave -> getString(R.string.gm_a_validated_save_is_available_d1bc, title)
            else -> getString(R.string.gm_no_valid_save_is_available_97ed, title)
        }))
        content.addView(settingsLabel(getString(R.string.gm_raw_save_actions_only_affect_8bdd, title)))
        if (profile == "original" && KartPadSaveStorage.hasPendingGhost(filesDir)) content.addView(Button(this).apply {
            text = getString(R.string.gm_cancel_pending_ghost_import_66f2)
            setOnClickListener {
                runCatching { KartPadSaveStorage.cancelPendingGhost(filesDir) }
                    .onSuccess { dialog.dismiss(); showSaveManager(profile) }
                    .onFailure { showParityBoundary(getString(R.string.gm_cancel_failed_bf6c), getString(R.string.gm_the_pending_ghost_could_not_2aa6)) }
            }
        })
        if (profile == "original") content.addView(Button(this).apply {
            text = getString(R.string.gm_time_trial_ghosts_rkg_97ac)
            isEnabled = validSave && !pending
            setOnClickListener { dialog.dismiss(); showGhostManager() }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.gm_export_save_backup_7542)
            contentDescription = getString(R.string.gm_export_save_backup_bacd, title)
            isEnabled = validSave
            setOnClickListener {
                saveDocumentProfile = profile
                dialog.dismiss()
                startActivityForResult(
                    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/octet-stream"
                        putExtra(Intent.EXTRA_TITLE, "KartPad-$profile-rksys.dat")
                    },
                    REQUEST_EXPORT_SAVE,
                )
            }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.gm_restore_save_backup_d3d4)
            contentDescription = getString(R.string.gm_restore_save_backup_2d94, title)
            isEnabled = !pending && !KartPadRatingStorage.hasPending(filesDir)
            setOnClickListener {
                AlertDialog.Builder(this@KartPadActivity)
                    .setTitle(getString(R.string.gm_restore_f9ef, title))
                    .setMessage(getString(R.string.gm_select_a_compatible_raw_rksys_7f96, title))
                    .setNegativeButton(getString(R.string.gm_cancel_77df), null)
                    .setPositiveButton(getString(R.string.gm_choose_backup_1528)) { _, _ ->
                        saveDocumentProfile = profile
                        dialog.dismiss()
                        startActivityForResult(
                            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "application/octet-stream"
                            },
                            REQUEST_IMPORT_SAVE,
                        )
                    }
                    .show()
            }
        })
        if (profile != "original") content.addView(Button(this).apply {
            text = getString(R.string.gm_restore_retro_ratings_cbe8)
            isEnabled = validSave && !KartPadSaveStorage.hasPending(filesDir)
            setOnClickListener {
                AlertDialog.Builder(this@KartPadActivity)
                    .setTitle(getString(R.string.gm_restore_ratings_for_b9fb, title))
                    .setMessage(getString(R.string.gm_restore_your_raw_save_and_0703))
                    .setNegativeButton(getString(R.string.gm_cancel_77df), null)
                    .setPositiveButton(getString(R.string.gm_choose_ratings_972a)) { _, _ ->
                        saveDocumentProfile = profile
                        dialog.dismiss()
                        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "application/octet-stream"
                        }, REQUEST_IMPORT_RATINGS)
                    }.show()
            }
        })
        content.addView(Button(this).apply {
            text = getString(R.string.gm_done_e9b4)
            setOnClickListener { dialog.dismiss() }
        })
        dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_manage_saves_96c1, title))
            .setView(ScrollView(this).apply { addView(content) })
            .create()
        dialog.show()
    }

    private fun showMiiRemoval(records: List<MiiRecord>) {
        if (records.isEmpty()) return
        val labels = records.map { record ->
            if (record.creator == getString(R.string.gm_unknown_bc78)) record.name
            else getString(R.string.gm_creator_be19, record.name, record.creator)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_remove_a_mii_1f9f))
            .setItems(labels) { _, which -> confirmMiiRemoval(records[which]) }
            .setNegativeButton(getString(R.string.gm_cancel_77df), null)
            .show()
    }

    private fun confirmMiiRemoval(record: MiiRecord) {
        val unlinked = runCatching {
            val mii = KartPadIdentityStorage.records(filesDir, true).first { it.slot == record.slot }
            KartPadIdentityStorage.records(filesDir, false).none { it.createId == mii.createId }
        }.getOrDefault(false)
        if (!unlinked) {
            showParityBoundary(getString(R.string.gm_mii_is_linked_to_a_463b),
                getString(R.string.gm_use_player_identity_rename_or_37b9))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_remove_436e, record.name))
            .setMessage(
                getString(R.string.gm_only_this_unused_appearance_is_8d20),
            )
            .setNegativeButton(getString(R.string.gm_cancel_77df), null)
            .setPositiveButton(getString(R.string.gm_remove_e963)) { _, _ ->
                runCatching {
                    val working = KartPadMiiStorage.readWorking(filesDir)
                    KartPadMiiStorage.writePending(
                        filesDir, nativeRemoveMii(working, record.slot),
                    )
                }.onSuccess {
                    showMiiChangeReady(getString(R.string.gm_will_be_removed_0a9c, record.name))
                }.onFailure { error ->
                    showParityBoundary(
                        getString(R.string.gm_mii_could_not_be_removed_1a30),
                        safeMiiError(error, getString(R.string.gm_the_mii_removal_could_not_886b)),
                    )
                }
            }
            .show()
    }

    private fun showProfileTransfer() {
        val hasPending = KartPadProfileTransfer.hasPending(filesDir)
        val actions = mutableListOf(
            getString(R.string.gm_export_full_profile_zip_8f4c),
            getString(R.string.gm_import_full_profile_zip_3b06),
        )
        if (hasPending) actions += getString(R.string.gm_cancel_pending_profile_import_8a18)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_transfer_full_profile_a7b8))
            .setItems(actions.toTypedArray()) { _, which ->
                when (which) {
                    0 -> AlertDialog.Builder(this)
                        .setTitle(getString(R.string.gm_export_full_profile_aa3f))
                        .setMessage(getString(R.string.gm_exports_your_console_identity_serial_d5e7))
                        .setNegativeButton(getString(R.string.gm_cancel_77df), null)
                        .setPositiveButton(getString(R.string.gm_export_0a11)) { _, _ ->
                            val stamp = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
                            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "application/zip"
                                putExtra(Intent.EXTRA_TITLE, "KartPad-profile-$stamp.zip")
                            }, REQUEST_EXPORT_PROFILE)
                        }.show()
                    1 -> AlertDialog.Builder(this)
                        .setTitle(getString(R.string.gm_import_full_profile_eafd))
                        .setMessage(getString(R.string.gm_choose_a_kartpad_profile_zip_3726))
                        .setNegativeButton(getString(R.string.gm_cancel_77df), null)
                        .setPositiveButton(getString(R.string.gm_choose_zip_d68d)) { _, _ ->
                            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                            }, REQUEST_IMPORT_PROFILE)
                        }.show()
                    else -> runCatching { KartPadProfileTransfer.cancelPending(filesDir) }
                        .onSuccess {
                            showParityBoundary(getString(R.string.gm_profile_import_cancelled_9c89), getString(R.string.gm_the_staged_profile_import_was_47a5))
                        }
                        .onFailure { error ->
                            showParityBoundary(getString(R.string.gm_cancel_failed_bf6c), error.message ?: getString(R.string.gm_the_staged_profile_import_could_2020))
                        }
                }
            }
            .setNegativeButton(getString(R.string.gm_done_e9b4), null)
            .show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_EXPORT_PROFILE || requestCode == REQUEST_IMPORT_PROFILE) {
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return
            val exporting = requestCode == REQUEST_EXPORT_PROFILE
            val progress = AlertDialog.Builder(this)
                .setTitle(if (exporting) getString(R.string.gm_exporting_profile_4bdf) else getString(R.string.gm_validating_profile_23d7))
                .setMessage(if (exporting) getString(R.string.gm_packaging_saves_miis_and_console_0009) else getString(R.string.gm_checking_checksums_and_staging_profile_a6af))
                .setCancelable(false)
                .show()
            Thread {
                val result = runCatching {
                    if (exporting) {
                        val country = KartPadCountrySetting.savedCode(this) ?: KartPadCountrySetting.current(this)
                        contentResolver.openOutputStream(uri)?.use { out ->
                            KartPadProfileTransfer.exportToStream(filesDir, out, countryCode = country)
                        } ?: error(getString(R.string.gm_the_destination_file_could_not_ebe2))
                    } else {
                        val conflicting = KartPadSaveStorage.hasPending(filesDir) ||
                            KartPadIdentityStorage.hasPending(filesDir) ||
                            KartPadMiiStorage.hasPending(filesDir)
                        contentResolver.openInputStream(uri)?.use { input ->
                            KartPadProfileTransfer.stageImportFromStream(filesDir, input, hasConflictingPending = conflicting)
                        } ?: error(getString(R.string.gm_the_selected_profile_backup_could_ee5d))
                    }
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    progress.dismiss()
                    result.onSuccess { summary ->
                        if (summary is KartPadProfileTransfer.ExportSummary) {
                            val included = summary.components.mapNotNull { KartPadProfileTransfer.COMPONENT_LABELS[it] }.joinToString("\n• ", prefix = "• ")
                            showParityBoundary(
                                getString(R.string.gm_profile_exported_46d9),
                                getString(R.string.gm_saved_your_kartpad_profile_backup_654c, summary.components.size, included),
                            )
                        } else if (summary is KartPadProfileTransfer.StagedSummary) {
                            val included = summary.components.mapNotNull { KartPadProfileTransfer.COMPONENT_LABELS[it] }.joinToString("\n• ", prefix = "• ")
                            AlertDialog.Builder(this)
                                .setTitle(getString(R.string.gm_profile_ready_to_apply_ef3a))
                                .setMessage(getString(R.string.gm_validated_and_staged_fully_close_474a, included))
                                .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }
                                .setNegativeButton(getString(R.string.gm_later_56e2), null)
                                .show()
                        }
                    }.onFailure { error ->
                        showParityBoundary(
                            if (exporting) getString(R.string.gm_profile_export_failed_c80a) else getString(R.string.gm_profile_import_failed_d207),
                            error.message ?: getString(R.string.gm_no_files_were_changed_ecbc),
                        )
                    }
                }
            }.start()
            return
        }
        if (requestCode == REQUEST_IMPORT_RETRO_GHOST || requestCode == REQUEST_EXPORT_RETRO_GHOST) {
            val selected = retroGhostSelection
            retroGhostSelection = null
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return
            val result = runCatching {
                val selection = org.json.JSONObject(selected ?: error(getString(R.string.gm_choose_the_retro_destination_again_894d)))
                val importing = requestCode == REQUEST_IMPORT_RETRO_GHOST
                if (importing) require(!KartPadSaveStorage.hasPending(filesDir) && !KartPadIdentityStorage.hasPending(filesDir) && !KartPadMiiStorage.hasPending(filesDir)) { getString(R.string.gm_apply_or_cancel_the_pending_4296) }
                val ghost = if (importing) contentResolver.openInputStream(uri)?.use { it.readBytesBounded(0x2800) }
                    ?: error(getString(R.string.gm_the_ghost_could_not_be_58f7)) else null
                val bytes = nativeRetroGhostTransfer(retroGhostRoot(), selection.getInt("track"), selection.getInt("variant"), selection.getInt("mode"), selection.getString("identity"), selection.optString("filename").takeIf { !importing }, ghost)
                    ?: error(getString(R.string.gm_the_ghost_transfer_could_not_9bab))
                if (!importing) contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
                    ?: error(getString(R.string.gm_the_destination_could_not_be_9149))
            }
            result.onFailure { showParityBoundary(getString(R.string.gm_retro_ghost_transfer_failed_88a8), it.message ?: getString(R.string.gm_no_existing_ghosts_or_saves_6055)) }
                .onSuccess {
                    if (requestCode == REQUEST_IMPORT_RETRO_GHOST) AlertDialog.Builder(this)
                        .setTitle(getString(R.string.gm_retro_ghost_import_scheduled_1cce)).setMessage(getString(R.string.gm_restart_to_add_this_comparison_f6b5))
                        .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }.setNegativeButton(getString(R.string.gm_later_56e2), null).show()
                    else showParityBoundary(getString(R.string.gm_ghost_exported_f196), getString(R.string.gm_the_rkg_file_was_saved_a7f5))
                }
            return
        }
        if (requestCode == KartPadGpuDriverSettings.REQUEST_PICK_ZIP) {
            if (resultCode == RESULT_OK) KartPadGpuDriverSettings.onZipPicked(this, data?.data, ::onGpuDriverChanged)
            return
        }
        if (requestCode == REQUEST_IMPORT_MUSIC) {
            if (resultCode != RESULT_OK || data == null) return
            val clip = data.clipData
            val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri } else listOfNotNull(data.data)
            if (uris.isNotEmpty()) importRetroMusic(uris)
            return
        }
        if (requestCode == REQUEST_IMPORT_TEXTURES_TREE) {
            if (resultCode != RESULT_OK) return
            val tree = data?.data ?: return
            importTextureFolder(tree)
            return
        }
        if (requestCode == REQUEST_IMPORT_TEXTURES_FILES) {
            if (resultCode != RESULT_OK || data == null) return
            val clip = data.clipData
            val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri } else listOfNotNull(data.data)
            if (uris.isNotEmpty()) importTextureFiles(uris)
            return
        }
        if (requestCode == REQUEST_IMPORT_RETRO_MOD_TREE) {
            if (resultCode != RESULT_OK) return
            val tree = data?.data ?: return
            importRetroModFolder(tree)
            return
        }
        if (requestCode == REQUEST_IMPORT_RETRO_MOD_FILES) {
            if (resultCode != RESULT_OK || data == null) return
            val clip = data.clipData
            val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri } else listOfNotNull(data.data)
            if (uris.isNotEmpty()) importRetroModFiles(uris)
            return
        }
        if (requestCode == REQUEST_MANAGE_GAME_DATA && resultCode == RESULT_OK) {
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.gm_game_data_changed_427e))
                .setMessage(getString(R.string.gm_restart_kartpad_to_apply_the_145c))
                .setPositiveButton(getString(R.string.gm_restart_to_selector_7cf5)) { _, _ -> restartToGameSelector() }
                .setNegativeButton(getString(R.string.gm_later_56e2), null)
                .show()
            return
        }
        if (requestCode == REQUEST_IMPORT_GHOST || requestCode == REQUEST_EXPORT_GHOST) {
            if (resultCode != RESULT_OK) return
            val uri = data?.data ?: return
            if (ghostLicense !in 0..3) { showParityBoundary(getString(R.string.gm_choose_license_again_ee2e), getString(R.string.gm_the_ghost_selection_could_not_7c93)); return }
            val result = runCatching {
                val save = KartPadSaveStorage.readActive(filesDir)
                if (requestCode == REQUEST_IMPORT_GHOST) {
                    val ghost = contentResolver.openInputStream(uri)?.use { it.readBytesBounded(0x2800) }
                        ?: error(getString(R.string.gm_the_ghost_could_not_be_58f7))
                    val updated = nativeGhostTransfer(save, ghost, ghostLicense, 0, false)
                        ?: error(getString(R.string.gm_the_ghost_failed_format_course_5fae))
                    val course = (java.nio.ByteBuffer.wrap(ghost).getInt(4) ushr 2) and 63
                    val slot = GHOST_COURSE_IDS.indexOf(course)
                    KartPadSaveStorage.writePendingGhost(filesDir, save, updated, ghostLicense, slot)
                } else {
                    val ghost = nativeGhostTransfer(save, null, ghostLicense, ghostSlot, ghostDownloaded)
                        ?: error(getString(R.string.gm_the_selected_ghost_is_unavailable_0439))
                    contentResolver.openOutputStream(uri, "wt")?.use { it.write(ghost) }
                        ?: error(getString(R.string.gm_the_destination_could_not_be_9149))
                }
            }
            ghostLicense = -1; ghostSlot = -1
            result.onFailure { showParityBoundary(getString(R.string.gm_ghost_transfer_failed_e53f), it.message ?: getString(R.string.gm_the_transfer_failed_f4d0)) }
                .onSuccess {
                    if (requestCode == REQUEST_IMPORT_GHOST) AlertDialog.Builder(this)
                        .setTitle(getString(R.string.gm_ghost_import_scheduled_f294)).setMessage(getString(R.string.gm_restart_now_to_apply_the_6bfd))
                        .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }.setNegativeButton(getString(R.string.gm_later_56e2), null).show()
                    else showParityBoundary(getString(R.string.gm_ghost_exported_f196), getString(R.string.gm_the_rkg_file_was_saved_a7f5))
                }
            return
        }
        val saveProfile = if (requestCode == REQUEST_EXPORT_SAVE || requestCode == REQUEST_IMPORT_SAVE || requestCode == REQUEST_IMPORT_RATINGS) {
            val selected = saveDocumentProfile
            saveDocumentProfile = null
            if (resultCode != RESULT_OK) return
            if (selected !in KartPadSaveStorage.profiles) {
                showParityBoundary(getString(R.string.gm_choose_save_profile_again_8950), getString(R.string.gm_the_save_selection_could_not_b131))
                return
            }
            selected
        } else null
        if (requestCode == REQUEST_IMPORT_RATINGS && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            runCatching {
                val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                    val buffer = ByteArray(KartPadRatingCompanion.FILE_BYTES + 1)
                    var count = 0
                    while (count < buffer.size) {
                        val read = stream.read(buffer, count, buffer.size - count)
                        if (read < 0) break
                        check(read > 0) { getString(R.string.gm_the_rating_file_could_not_b6cd) }
                        count += read
                    }
                    require(count == KartPadRatingCompanion.FILE_BYTES) { getString(R.string.gm_unsupported_rating_file_length_fcc1) }
                    buffer.copyOf(count)
                } ?: error(getString(R.string.gm_the_rating_file_could_not_0170))
                KartPadRatingStorage.stage(filesDir, requireNotNull(saveProfile), bytes)
            }.onSuccess {
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.gm_rating_restore_scheduled_cd1a))
                    .setMessage(getString(R.string.gm_matched_ratings_for_will_be_3fed, KartPadSaveStorage.title(requireNotNull(saveProfile))))
                    .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }
                    .setNegativeButton(getString(R.string.gm_later_56e2), null).show()
            }.onFailure { error ->
                showParityBoundary(getString(R.string.gm_rating_restore_failed_c8d6), if (error is IllegalArgumentException)
                    error.message ?: getString(R.string.gm_the_rating_file_could_not_16a2)
                    else getString(R.string.gm_the_rating_restore_could_not_52a4))
            }
            return
        }
        if (requestCode == REQUEST_EXPORT_SAVE && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            runCatching {
                val save = KartPadSaveStorage.readActive(filesDir, requireNotNull(saveProfile))
                contentResolver.openOutputStream(uri, "wt")
                    ?.use { it.write(save) } ?: error(getString(R.string.gm_the_selected_destination_could_not_4152))
            }.onSuccess {
                showParityBoundary(getString(R.string.gm_save_backup_exported_22ae), getString(R.string.gm_the_validated_save_backup_was_bedc, KartPadSaveStorage.title(requireNotNull(saveProfile))))
            }.onFailure {
                showParityBoundary(getString(R.string.gm_save_export_failed_ce54), getString(R.string.gm_the_save_backup_could_not_a97e))
            }
            return
        }
        if (requestCode == REQUEST_IMPORT_SAVE && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            runCatching {
                val input = contentResolver.openInputStream(uri)
                    ?: error(getString(R.string.gm_the_selected_save_could_not_030c))
                val save = input.use { stream ->
                    val buffer = ByteArray(KartPadSaveStorage.SAVE_BYTES + 1)
                    var count = 0
                    while (count < buffer.size) {
                        val read = stream.read(buffer, count, buffer.size - count)
                        if (read < 0) break
                        count += read
                    }
                    require(count == KartPadSaveStorage.SAVE_BYTES) {
                        getString(R.string.gm_a_mario_kart_wii_save_a106, KartPadSaveStorage.SAVE_BYTES)
                    }
                    buffer.copyOf(count)
                }
                KartPadSaveStorage.writePending(filesDir, save, requireNotNull(saveProfile))
            }.onSuccess {
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.gm_save_restore_scheduled_a6d6))
                    .setMessage(getString(R.string.gm_the_validated_save_will_replace_05ca, KartPadSaveStorage.title(requireNotNull(saveProfile))))
                    .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }
                    .setNegativeButton(getString(R.string.gm_later_56e2), null)
                    .show()
            }.onFailure { error ->
                showParityBoundary(
                    getString(R.string.gm_save_restore_failed_10ef),
                    if (error is IllegalArgumentException && !error.message.isNullOrBlank()) {
                        error.message!!
                    } else {
                        getString(R.string.gm_the_selected_save_could_not_3c6b)
                    },
                )
            }
            return
        }
        if (requestCode != REQUEST_IMPORT_MII || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        runCatching {
            val mii = readMiiDocument(uri)
            val working = KartPadMiiStorage.readWorking(filesDir)
            KartPadMiiStorage.writePending(
                filesDir, nativeImportMii(working, mii),
            )
        }.onSuccess {
            showMiiChangeReady(getString(R.string.gm_the_selected_mii_will_be_1801))
        }.onFailure { error ->
            showParityBoundary(
                getString(R.string.gm_mii_import_failed_7e7b),
                safeMiiError(error, getString(R.string.gm_the_selected_mii_could_not_596c)),
            )
        }
    }

    private fun readMiiDocument(uri: Uri): ByteArray {
        val input = contentResolver.openInputStream(uri)
            ?: error(getString(R.string.gm_the_selected_mii_file_could_e571))
        input.use { stream ->
            val buffer = ByteArray(MII_FILE_BYTES + 1)
            var count = 0
            while (count < buffer.size) {
                val read = stream.read(buffer, count, buffer.size - count)
                if (read < 0) break
                count += read
            }
            require(count == MII_FILE_BYTES) {
                getString(R.string.gm_a_mii_file_must_contain_6a07, MII_FILE_BYTES)
            }
            return buffer.copyOf(MII_FILE_BYTES)
        }
    }

    private fun showMiiChangeReady(message: String) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_mii_change_scheduled_15f6))
            .setMessage(getString(R.string.gm_the_current_database_will_be_c4d5, message))
            .setPositiveButton(getString(R.string.gm_restart_now_84c0)) { _, _ -> restartToGameSelector() }
            .setNegativeButton(getString(R.string.gm_later_56e2), null)
            .show()
    }

    private fun parseMiiRecords(values: Array<String>): List<MiiRecord> {
        require(values.size % 3 == 0) { getString(R.string.gm_the_native_mii_list_is_ccd6) }
        return values.asList().chunked(3).map { valuesForRecord ->
            MiiRecord(
                slot = valuesForRecord[0].toInt(),
                name = valuesForRecord[1],
                creator = valuesForRecord[2],
            )
        }
    }

    private fun safeMiiError(error: Throwable, fallback: String): String =
        if (error is IllegalArgumentException && !error.message.isNullOrBlank()) {
            error.message!!
        } else {
            fallback
        }

    private fun showReportProblem() {
        val aspect = when (KartPadTouchSettings.aspectMode(this)) {
            0 -> getString(R.string.gm_original_3638)
            1 -> getString(R.string.gm_experimental_e251)
            2 -> getString(R.string.gm_fill_screen_experimental_4c41)
            else -> getString(R.string.gm_unknown_bc78)
        }
        val performance = buildString {
            appendLine("Configured render resolution: ${KartPadTouchSettings.resolutionScale(this@KartPadActivity)}x")
            appendLine("Configured aspect: $aspect")
            appendLine("Active character graphics test: ${KartPadCharacterGraphicsTest.active.label}")
            append("Active renderer validation: ${if (KartPadRendererDiagnostics.active) "On" else "Off"}")
        }
        val context = KartPadReportContext.snapshot(this, runtimeProfile, KartPadRendererDiagnostics.active)
        val provenance = context.optJSONObject("build_provenance")
        val technical = buildString {
            appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Runtime profile: $runtimeProfile")
            appendLine("Retro Rewind release: ${RetroRewindRelease.VERSION}")
            appendLine(performance)
            appendLine("Installed Retro version: ${context.opt("retro_installed_version")}")
            appendLine("Retro version state: ${context.opt("retro_version_state")}")
            appendLine("KartPad source revision: ${provenance?.optString("source_revision") ?: "unknown"}")
            appendLine("Source dirty: ${provenance?.opt("source_dirty") ?: "unknown"}")
            appendLine(KartPadControllerLog.summary())
            append("Source revision does not identify upstream dependencies or prove binary identity.")
        }
        startActivity(Intent(this, KartPadProblemReportActivity::class.java).apply {
            putExtra(KartPadProblemReportActivity.TECHNICAL_CONTEXT, technical)
            putExtra(KartPadProblemReportActivity.PERFORMANCE, performance)
            putExtra(KartPadProblemReportActivity.PROFILE, runtimeProfile)
        })
    }

    private fun showParityBoundary(title: String, message: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton(getString(R.string.gm_back_b52b), null)
            .show()
    }

    @Suppress("SetTextI18n")
    private fun showTouchControlSettings(
        debugEditorFlow: Boolean = false,
        debugSettingsFlow: String? = null,
    ) {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(18), dp(4), dp(18), dp(4))
        }
        val opacityLabel = settingsLabel("")
        val opacity = SeekBar(this).apply {
            max = 75
            progress = (KartPadTouchSettings.opacity(this@KartPadActivity) * 100f)
                .roundToInt() - 25
            contentDescription = getString(R.string.gm_control_opacity_bc36)
        }
        fun refreshOpacityLabel() {
            opacityLabel.text = getString(R.string.gm_opacity_78e6, opacity.progress + 25)
        }
        refreshOpacityLabel()
        opacity.setOnSeekBarChangeListener(simpleSeekListener {
            KartPadTouchSettings.setOpacity(this, (opacity.progress + 25) / 100f)
            kartPadOverlay.reloadPresentationSettings()
            refreshOpacityLabel()
        })

        val sizeLabel = settingsLabel("")
        val size = SeekBar(this).apply {
            max = 65
            progress = (KartPadTouchSettings.size(this@KartPadActivity) * 100f)
                .roundToInt() - 70
            contentDescription = getString(R.string.gm_all_control_sizes_dda6)
        }
        fun refreshSizeLabel() {
            sizeLabel.text = getString(R.string.gm_all_sizes_762d, size.progress + 70)
        }
        refreshSizeLabel()
        size.setOnSeekBarChangeListener(simpleSeekListener {
            KartPadTouchSettings.setSize(this, (size.progress + 70) / 100f)
            kartPadOverlay.reloadPresentationSettings()
            refreshSizeLabel()
        })

        val hide = Switch(this).apply {
            text = getString(R.string.gm_hide_on_controller_67fd)
            setTextColor(Color.WHITE)
            isChecked = KartPadTouchSettings.hideOnController(this@KartPadActivity)
            contentDescription = getString(R.string.gm_hide_touch_controls_when_controller_a47f)
            setOnCheckedChangeListener { _, checked ->
                KartPadTouchSettings.setHideOnController(this@KartPadActivity, checked)
                refreshControllerHandoff()
            }
        }
        val autoAccelerate = Switch(this).apply {
            text = getString(R.string.gm_touch_auto_accelerate_0525)
            setTextColor(Color.WHITE)
            isChecked = KartPadTouchSettings.autoAccelerate(this@KartPadActivity)
            contentDescription = getString(R.string.gm_touch_auto_accelerate_hold_touch_368e)
            setOnCheckedChangeListener { _, checked ->
                KartPadTouchSettings.setAutoAccelerate(this@KartPadActivity, checked)
                kartPadOverlay.reloadPresentationSettings()
            }
        }
        val itemHold = Switch(this).apply {
            text = getString(R.string.gm_touch_item_hold_49b1)
            setTextColor(Color.WHITE)
            isChecked = KartPadTouchSettings.itemHold(this@KartPadActivity)
            contentDescription = getString(R.string.gm_touch_item_hold_hold_touch_0332)
            setOnCheckedChangeListener { _, checked ->
                KartPadTouchSettings.setItemHold(this@KartPadActivity, checked)
                kartPadOverlay.reloadPresentationSettings()
            }
        }
        val modernCStick = Switch(this).apply {
            text = getString(R.string.gm_modern_c_stick_l_r_9214)
            setTextColor(Color.WHITE)
            isChecked = KartPadTouchSettings.modernCStickHorizontal(this@KartPadActivity)
            contentDescription = getString(R.string.gm_reverse_c_stick_horizontal_direction_56ad)
            setOnCheckedChangeListener { _, checked ->
                KartPadTouchSettings.setModernCStickHorizontal(
                    this@KartPadActivity, checked,
                )
                kartPadOverlay.reloadPresentationSettings()
            }
        }
        val moveControls = Button(this).apply {
            text = getString(R.string.gm_move_controls_740f)
            contentDescription = getString(R.string.gm_edit_touch_control_layout_cdac)
        }
        resetTouchLayoutButton = Button(this).apply {
            text = getString(R.string.gm_reset_this_device_layout_7c8d)
            contentDescription = getString(R.string.gm_reset_touch_control_layout_ee14)
            setOnClickListener {
                val confirm = AlertDialog.Builder(this@KartPadActivity)
                    .setTitle(getString(R.string.gm_reset_touch_control_layout_b60e))
                    .setMessage(
                        getString(R.string.gm_all_control_positions_and_sizes_4cc3),
                    )
                    .setNegativeButton(getString(R.string.gm_cancel_77df), null)
                    .setPositiveButton(getString(R.string.gm_reset_44c5)) { _, _ ->
                        opacity.progress = 57
                        size.progress = 30
                        kartPadOverlay.resetLayoutSettings()
                        refreshControllerHandoff()
                    }
                    .create()
                confirm.setOnDismissListener { resetTouchLayoutDialog = null }
                confirm.show()
                resetTouchLayoutDialog = confirm
            }
        }
        val leftColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(12), 0)
            addView(opacityLabel)
            addView(opacity)
            addView(sizeLabel)
            addView(size)
        }
        val rightColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), 0, 0)
            addView(hide)
            addView(autoAccelerate)
            addView(itemHold)
            addView(modernCStick)
            addView(moveControls)
            addView(resetTouchLayoutButton)
        }
        content.addView(leftColumn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
        ))
        content.addView(rightColumn, LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
        ))
        val scroll = ScrollView(this).apply { addView(content) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.gm_touch_control_settings_93e5))
            .setView(scroll)
            .setNegativeButton(getString(R.string.gm_done_e9b4), null)
            .setOnDismissListener {
                touchSettingsDialog = null
                kartPadOverlay.clearTouchInput()
            }
            .create()
        moveControls.setOnClickListener {
            dialog.dismiss()
            beginLayoutEditing()
        }
        dialog.show()
        touchSettingsDialog = dialog
        if (debugSettingsFlow != null) {
            content.post {
                runCatching {
                    when (debugSettingsFlow) {
                        "seed" -> {
                            fun setProgress(control: SeekBar, value: Float) {
                                val arguments = Bundle().apply {
                                    putFloat(
                                        AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,
                                        value,
                                    )
                                }
                                check(control.performAccessibilityAction(
                                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                                    arguments,
                                )) { "${control.contentDescription} rejected accessibility progress" }
                            }
                            setProgress(opacity, 39f)
                            setProgress(size, 50f)
                            hide.performClick()
                            modernCStick.performClick()
                            check(!hide.isChecked && modernCStick.isChecked) {
                                "touch settings switches did not toggle"
                            }
                            val savedRender = KartPadTouchSettings.resolutionScale(this)
                            val savedOpacity = KartPadTouchSettings.opacity(this)
                            val savedSize = KartPadTouchSettings.size(this)
                            val savedHide = KartPadTouchSettings.hideOnController(this)
                            val savedModern = KartPadTouchSettings.modernCStickHorizontal(this)
                            check(savedRender == 1f && kotlin.math.abs(savedOpacity - 0.64f) < 0.001f &&
                                kotlin.math.abs(savedSize - 1.20f) < 0.001f && !savedHide && savedModern
                            ) {
                                "touch settings seeded render=$savedRender opacity=$savedOpacity " +
                                    "size=$savedSize hide=$savedHide modern=$savedModern"
                            }
                            check(nativeDebugDisplaySettings() ==
                                "fps=true size=0 aspect=0 scale=1.0"
                            ) { "touch settings changed the display resolution" }
                            Log.i(
                                TAG,
                                "A4 touch settings flow seeded render=1x opacity=64 size=120 " +
                                    "hide=false modern=true",
                            )
                        }
                        "verify" -> {
                            check(KartPadTouchSettings.resolutionScale(this) == 1f &&
                                opacity.progress == 39 && size.progress == 50 &&
                                opacityLabel.text == "Opacity: 64%" &&
                                sizeLabel.text == "All sizes: 120%" &&
                                !hide.isChecked && modernCStick.isChecked
                            ) { "touch settings widgets did not reload persisted values" }
                            KartPadTouchSettings.resetTouchControls(this)
                            KartPadTouchSettings.setHideOnController(this, true)
                            KartPadTouchSettings.setModernCStickHorizontal(this, false)
                            Log.i(
                                TAG,
                                "A4 touch settings flow passed render=1x opacity=64 size=120 " +
                                    "hide=false modern=true",
                            )
                        }
                        else -> error("unknown touch settings flow $debugSettingsFlow")
                    }
                }.onFailure { Log.e(TAG, "A4 touch settings flow failed", it) }
            }
        } else if (debugEditorFlow) {
            moveControls.post {
                runCatching {
                    check(moveControls.performClick()) { "Move Controls did not accept click" }
                    val selected = kartPadOverlay.runDebugSelectAForEditorFixture()
                    check(editorLabel.text == "A size" && editorSize.isEnabled &&
                        editorVisibility.isEnabled && editorVisibility.text == getString(R.string.gm_hide_34d8)
                    ) { "editor did not expose selected A controls" }
                    check(editorBack.isShown && editorVisibility.isShown &&
                        editorBack.left >= 0 && editorVisibility.right <= editorBar.width
                    ) { "editor actions were clipped outside ${editorBar.width}px" }
                    check(editorVisibility.performClick()) { "Hide did not accept click" }
                    check(KartPadTouchSettings.isHidden(this, "A") &&
                        editorVisibility.text == getString(R.string.gm_show_d97d)
                    ) { "selected A did not enter hidden state" }
                    check(editorVisibility.performClick()) { "Show did not accept click" }
                    check(!KartPadTouchSettings.isHidden(this, "A") &&
                        editorVisibility.text == getString(R.string.gm_hide_34d8)
                    ) { "selected A did not return to shown state" }
                    val dragged = kartPadOverlay.runDebugDragSelectedAForEditorFixture()
                    kartPadOverlay.setSelectedControlSize(1.25f)
                    check(editorSize.progress == 65) { "selected A size did not refresh" }
                    check(editorBack.performClick()) { "Back did not accept click" }
                    check(editorBar.visibility == View.GONE && menuButton.visibility == View.VISIBLE &&
                        touchSettingsDialog?.isShowing == true
                    ) { "Back did not return to Touch Control Settings" }
                    check(resetTouchLayoutButton.performClick()) {
                        "Reset This Device Layout did not accept click"
                    }
                    val resetDialog = checkNotNull(resetTouchLayoutDialog) {
                        "reset confirmation did not open"
                    }
                    check(resetDialog.isShowing) { "reset confirmation is not showing" }
                    check(resetDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()) {
                        "reset confirmation did not accept click"
                    }
                    resetTouchLayoutButton.post {
                        runCatching {
                            val resetOrigin = KartPadTouchSettings.origin(this, "A")
                            val resetSize = KartPadTouchSettings.controlSize(this, "A")
                            val resetHidden = KartPadTouchSettings.isHidden(this, "A")
                            check(resetOrigin == null &&
                                kotlin.math.abs(resetSize - 1f) < 0.001f && !resetHidden
                            ) {
                                "confirmed reset left origin=$resetOrigin size=$resetSize " +
                                    "hidden=$resetHidden"
                            }
                            Log.i(
                                TAG,
                                "A4 touch editor fixture passed $selected $dragged hide=shown " +
                                    "size=1.25 back=settings reset=defaults",
                            )
                        }.onFailure { Log.e(TAG, "A4 touch editor fixture failed", it) }
                    }
                }.onFailure { Log.e(TAG, "A4 touch editor fixture failed", it) }
            }
        }
    }

    private fun addLayoutEditorBar() {
        editorLabel = settingsLabel(getString(R.string.gm_tap_or_drag_a_control_a84d))
        editorSize = SeekBar(this).apply {
            max = 115
            progress = 40
            isEnabled = false
            contentDescription = getString(R.string.gm_selected_control_size_6b86)
            setOnSeekBarChangeListener(simpleSeekListener {
                if (!updatingEditorControls) {
                    kartPadOverlay.setSelectedControlSize((progress + 60) / 100f)
                }
            })
        }
        editorVisibility = Button(this).apply {
            text = getString(R.string.gm_hide_34d8)
            isEnabled = false
            contentDescription = getString(R.string.gm_hide_selected_control_5621)
            setOnClickListener { kartPadOverlay.toggleSelectedControlVisibility() }
        }
        editorBack = Button(this).apply {
            text = getString(R.string.gm_back_b52b)
            contentDescription = getString(R.string.gm_back_to_touch_control_settings_2163)
            setOnClickListener { finishLayoutEditing(returnToSettings = true) }
        }
        editorBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.argb(245, 14, 14, 14))
                setStroke(dp(2), Color.rgb(255, 199, 51))
            }
            visibility = View.GONE
            addView(editorBack, LinearLayout.LayoutParams(dp(88), dp(52)))
            addView(editorLabel, LinearLayout.LayoutParams(0, dp(52), 0.8f))
            addView(editorSize, LinearLayout.LayoutParams(0, dp(52), 1.2f))
            addView(editorVisibility, LinearLayout.LayoutParams(dp(88), dp(52)))
        }
        val params = RelativeLayout.LayoutParams(
            RelativeLayout.LayoutParams.MATCH_PARENT,
            RelativeLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            addRule(RelativeLayout.ALIGN_PARENT_BOTTOM)
            addRule(RelativeLayout.CENTER_HORIZONTAL)
            setMargins(0, 0, 0, dp(12))
        }
        mLayout.addView(editorBar, params)
        kartPadOverlay.onEditSelectionChanged = { identifier, scale, hidden ->
            updatingEditorControls = true
            val selected = identifier != null
            editorLabel.text = identifier?.let { getString(R.string.gm_size_eeb0, it) } ?: getString(R.string.gm_tap_or_drag_a_control_a84d)
            editorSize.isEnabled = selected
            editorSize.progress = (scale * 100f).roundToInt() - 60
            editorVisibility.isEnabled = selected
            editorVisibility.text = if (hidden) getString(R.string.gm_show_d97d) else getString(R.string.gm_hide_34d8)
            editorVisibility.contentDescription = if (hidden) {
                getString(R.string.gm_show_selected_control_8eb9)
            } else {
                getString(R.string.gm_hide_selected_control_5621)
            }
            updatingEditorControls = false
        }
    }

    private fun beginLayoutEditing() {
        menuButton.visibility = View.GONE
        editorBar.visibility = View.VISIBLE
        mLayout.bringChildToFront(kartPadOverlay)
        mLayout.bringChildToFront(editorBar)
        kartPadOverlay.beginLayoutEditing()
    }

    private fun finishLayoutEditing(returnToSettings: Boolean) {
        kartPadOverlay.endLayoutEditing()
        editorBar.visibility = View.GONE
        menuButton.visibility = View.VISIBLE
        mLayout.bringChildToFront(menuButton)
        refreshControllerHandoff()
        if (returnToSettings) showTouchControlSettings()
    }

    private fun settingsLabel(value: String) = TextView(this).apply {
        text = value
        textSize = 16f
        setTextColor(Color.WHITE)
        setPadding(0, dp(10), 0, 0)
    }

    private fun simpleSeekListener(onChanged: () -> Unit) =
        object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) onChanged()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun sp(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        value,
        resources.displayMetrics,
    )

    private fun isGameController(device: InputDevice): Boolean {
        val sources = device.sources
        return sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
            sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK
    }

    private fun requestedRuntimeProfile(): String {
        val debugRequested = if (BuildConfig.DEBUG) {
            intent.getStringExtra(DEBUG_EXTRA_RUNTIME_PROFILE)
        } else {
            null
        }
        return debugRequested ?: intent.getStringExtra(EXTRA_RUNTIME_PROFILE) ?: "base"
    }

    private fun configureRuntimeProfile() {
        val requested = requestedRuntimeProfile()
        runtimeProfile = requested

        when (requested) {
            "base" -> {
                Os.setenv("KARTPAD_RUNTIME_PROFILE", requested, true)
                Log.i(TAG, "A3 runtime profile requested=base")
            }
            "retro_rewind" -> {
                val installed = RetroRewindInstallValidator.validate(
                    RetroRewindInstallStorage.installedRoot(filesDir)
                        .resolve(RetroRewindRelease.ROOT),
                    RetroRewindInstallValidator.productionContract(),
                )
                check(installed.isValid) {
                    "Retro Rewind launch requires a validated installed pack"
                }
                Os.setenv("KARTPAD_RUNTIME_PROFILE", requested, true)
                Log.i(TAG, "A3 runtime profile requested=retro_rewind installed=valid")
            }
            else -> error("Unsupported runtime profile")
        }
    }

    private fun configureDebugLocalWfcRoute() {
        Os.unsetenv("KARTPAD_WFC_TEST_HOST")
        Os.unsetenv("KARTPAD_WFC_TEST_HTTP_PORT")
        if (!BuildConfig.DEBUG ||
            !intent.getBooleanExtra(DEBUG_EXTRA_LOCAL_WFC_ROUTE, false)
        ) {
            return
        }

        check(runtimeProfile == "retro_rewind") {
            "Local WFC routing requires the Retro Rewind profile"
        }
        check(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish") {
            "Local WFC routing is restricted to an Android emulator"
        }
        Os.setenv("KARTPAD_WFC_TEST_HOST", "10.0.2.2", true)
        Os.setenv("KARTPAD_WFC_TEST_HTTP_PORT", "29980", true)
        Log.i(
            TAG,
            "A5 local WFC route host=10.0.2.2 http_port=29980 profile=retro_rewind",
        )
    }

    private fun configureDebugRkgInput() {
        if (!BuildConfig.DEBUG) return

        val fixture = File(filesDir, DEBUG_RKG_RELATIVE_PATH)
        val header = ByteArray(RKG_MAGIC.size)
        val valid = fixture.isFile &&
            fixture.length() in MIN_RKG_BYTES..MAX_RKG_BYTES &&
            runCatching {
                fixture.inputStream().use { input ->
                    input.read(header) == header.size && header.contentEquals(RKG_MAGIC)
                }
            }.getOrDefault(false)

        if (valid) {
            val keyboardSteer = File(filesDir, DEBUG_RKG_KEYBOARD_STEER_RELATIVE_PATH).isFile
            Os.setenv("KARTPAD_RKG_INPUT_V2", fixture.absolutePath, true)
            Os.setenv("KARTPAD_RKG_AUTOSTART_V2", "1", true)
            Os.setenv("KARTPAD_RKG_FORCE_METADATA_V2", "1", true)
            Os.setenv("KARTPAD_PRECISE_MENU_PULSE_V2", "1", true)
            if (keyboardSteer) {
                Os.setenv("KARTPAD_RKG_KEYBOARD_STEER_V2", "1", true)
                Os.setenv("KARTPAD_FULL_SYNTHETIC_STICK_V2", "1", true)
            } else {
                Os.unsetenv("KARTPAD_RKG_KEYBOARD_STEER_V2")
                Os.unsetenv("KARTPAD_FULL_SYNTHETIC_STICK_V2")
            }
            // Cup harness (#131): finish every race after N frames so a whole Grand Prix,
            // including the trophy ceremony, runs unattended on an emulator.
            // File contents: a frame count, optionally followed by "first" to finish in 1st.
            val finishSpec = File(filesDir, DEBUG_RKG_FORCE_FINISH_RELATIVE_PATH)
                .takeIf { it.isFile }?.readText()?.trim()?.split(Regex("\\s+")).orEmpty()
            val finishFrames = finishSpec.firstOrNull()?.toIntOrNull()
            if (finishFrames != null && finishFrames > 0) {
                Os.setenv("KARTPAD_RKG_FORCE_FINISH_V2", "1", true)
                Os.setenv("KARTPAD_RKG_FORCE_FINISH_FRAME_V2", finishFrames.toString(), true)
                Os.setenv("KARTPAD_RKG_FORCE_FINISH_EACH_RACE_V2", "1", true)
                Os.setenv("KARTPAD_RKG_FORCE_FINISH_FIRST_V2", if ("first" in finishSpec) "1" else "0", true)
                Os.unsetenv("KARTPAD_RKG_FORCE_METADATA_V2")
            } else {
                Os.unsetenv("KARTPAD_RKG_FORCE_FINISH_V2")
                Os.unsetenv("KARTPAD_RKG_FORCE_FINISH_FRAME_V2")
                Os.unsetenv("KARTPAD_RKG_FORCE_FINISH_EACH_RACE_V2")
                Os.unsetenv("KARTPAD_RKG_FORCE_FINISH_FIRST_V2")
            }
            Log.i(TAG, "Debug app-private RKG input enabled; keyboard steer=$keyboardSteer")
        } else {
            Os.unsetenv("KARTPAD_RKG_INPUT_V2")
            Os.unsetenv("KARTPAD_RKG_AUTOSTART_V2")
            Os.unsetenv("KARTPAD_RKG_FORCE_METADATA_V2")
            Os.unsetenv("KARTPAD_PRECISE_MENU_PULSE_V2")
            Os.unsetenv("KARTPAD_RKG_KEYBOARD_STEER_V2")
            Os.unsetenv("KARTPAD_FULL_SYNTHETIC_STICK_V2")
        }
    }

    private fun configureDebugStateTrace() {
        if (!BuildConfig.DEBUG) return

        // Private hardware benchmark only; never enabled by release builds or UI settings.
        if (File(filesDir, "KartPad/Diagnostics/FullRaceCpu.enable").isFile) {
            Os.setenv("KARTPAD_FULL_RACE_CPU", "1", true)
        } else {
            Os.unsetenv("KARTPAD_FULL_RACE_CPU")
        }

        val marker = File(filesDir, DEBUG_STATE_TRACE_MARKER_RELATIVE_PATH)
        if (marker.isFile) {
            val output = File(filesDir, DEBUG_STATE_TRACE_RELATIVE_PATH)
            output.parentFile?.mkdirs()
            Os.setenv("KARTPAD_STATE_TRACE", output.absolutePath, true)
            Log.i(TAG, "Debug app-private state trace enabled")
        } else {
            Os.unsetenv("KARTPAD_STATE_TRACE")
        }
    }

    private fun runDebugRetroRewindExtractionFixture() {
        if (!BuildConfig.DEBUG || BuildConfig.GAME_RUNTIME ||
            !intent.getBooleanExtra(DEBUG_EXTRA_RETRO_REWIND_EXTRACTION, false)
        ) {
            return
        }
        val temporary = File(cacheDir, "RetroRewindExtractionFixture-${System.nanoTime()}")
        try {
            val staging = File(temporary, "stage")
            check(staging.mkdirs())
            val archive = File(temporary, "fixture.zip")
            ZipOutputStream(FileOutputStream(archive)).use { zip ->
                zip.putNextEntry(ZipEntry("${RetroRewindRelease.ROOT}/"))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("${RetroRewindRelease.ROOT}/version.txt"))
                zip.write("${RetroRewindRelease.PACK_VERSION}\n".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            val result = RetroRewindArchiveExtractor.extract(
                archive.toPath(),
                staging.toPath(),
                { false },
                { _, _ -> },
            )
            val extracted = File(staging, "${RetroRewindRelease.ROOT}/version.txt")
                .readText(Charsets.UTF_8)
            check(result.isComplete() && result.selectedEntries == 2L &&
                result.selectedBytes == extracted.toByteArray(Charsets.UTF_8).size.toLong() &&
                result.extractedBytes == result.selectedBytes &&
                extracted == "${RetroRewindRelease.PACK_VERSION}\n")
            Log.i(TAG, "A3 JNI archive extraction passed entries=2 bytes=${result.extractedBytes}")
        } catch (error: Exception) {
            Log.e(TAG, "A3 JNI archive extraction failed", error)
        } finally {
            temporary.deleteRecursively()
        }
    }

    private fun runDebugRetroRewindWorkerFixture() {
        if (!BuildConfig.DEBUG || BuildConfig.GAME_RUNTIME) {
            return
        }
        when {
            intent.getBooleanExtra(DEBUG_EXTRA_RETRO_REWIND_WORKER, false) -> {
                runDebugRetroRewindResumeFixture()
                RetroRewindInstallWork.enqueueDebugFixture(this)
                RetroRewindInstallWork.enqueueDebugFixture(this)
                Log.i(TAG, "A3 durable worker fixture enqueued twice with KEEP")
            }
        }
    }

    private fun runDebugRetroRewindResumeFixture() {
        val content = "resume-fixture-content".toByteArray(Charsets.UTF_8)
        val resumeOffset = 7
        val partial = Files.createTempFile(cacheDir.toPath(), "resume-fixture-", ".part")
        try {
            Files.write(partial, content.copyOf(resumeOffset))
            val result = RetroRewindArchiveDownload.transferResuming(
                ByteArrayInputStream(content, resumeOffset, content.size - resumeOffset),
                partial,
                content.size.toLong(),
                DEBUG_RESUME_FIXTURE_SHA256,
                resumeOffset.toLong(),
                { false },
                { _, _ -> },
            )
            check(result == RetroRewindArchiveDownload.Error.NONE)
            check(Files.readAllBytes(partial).contentEquals(content))
            Log.i(
                TAG,
                "A3 resumable transfer passed prefix=$resumeOffset total=${content.size}",
            )
        } catch (error: Exception) {
            Log.e(TAG, "A3 resumable transfer failed", error)
        } finally {
            Files.deleteIfExists(partial)
        }
    }

    private fun startShaderPrecompileOverlay(plan: KartPadShaderPrecompile.LaunchPlan) {
        val controller = KartPadShaderPrecompileController(plan, android.os.SystemClock.elapsedRealtime())
        shaderPrecompileController = controller
        val scrim = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(228, 12, 12, 16))
            setPadding(dp(28), dp(24), dp(28), dp(24))
            isClickable = true
            isFocusable = true
        }
        val title = TextView(this).apply {
            text = if (plan.runtimeProfile == "retro_rewind") {
                getString(R.string.gm_precompiling_shaders_retro_rewind_391f)
            } else {
                getString(R.string.gm_precompiling_shaders_c9da)
            }
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = if (plan.budget.lowMemoryCapped) {
                getString(R.string.gm_building_cached_shaders_before_gameplay_542c, plan.budget.maxShaders)
            } else {
                getString(R.string.gm_building_cached_shaders_before_gameplay_1947)
            }
            textSize = 13f
            setTextColor(Color.rgb(200, 200, 210))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(16))
        }
        val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = maxOf(plan.expectedTotal, 1)
            progress = 0
            isIndeterminate = false
        }
        val status = TextView(this).apply {
            text = getString(R.string.gm_preparing_shader_cache_c0c4)
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(16))
        }
        val skip = Button(this).apply {
            text = getString(R.string.gm_skip_3da4)
            setOnClickListener {
                val result = controller.skip()
                applyShaderPrecompileStep(result)
            }
        }
        scrim.addView(title)
        scrim.addView(subtitle)
        scrim.addView(bar, LinearLayout.LayoutParams(dp(280), ViewGroup.LayoutParams.WRAP_CONTENT))
        scrim.addView(status)
        scrim.addView(skip)
        mLayout.addView(
            scrim,
            RelativeLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        mLayout.bringChildToFront(scrim)
        shaderPrecompileOverlay = scrim
        shaderPrecompileProgress = bar
        shaderPrecompileStatus = status
        syncGameState()
        window.decorView.postDelayed(shaderPrecompilePoll, KartPadShaderPrecompile.POLL_INTERVAL_MS)
    }

    private fun applyShaderPrecompileStep(step: KartPadShaderPrecompileController.StepResult) {
        when (val action = step.action) {
            is KartPadShaderPrecompileController.Action.TriggerScene ->
                runCatching { nativeTriggerShaderPrecompileScene(action.sceneId) }
            KartPadShaderPrecompileController.Action.ClearScene ->
                runCatching { nativeTriggerShaderPrecompileScene(0L) }
            KartPadShaderPrecompileController.Action.None -> Unit
        }
        shaderPrecompileProgress?.let { bar ->
            bar.max = maxOf(step.total, 1)
            bar.progress = step.completed.coerceIn(0, bar.max)
        }
        shaderPrecompileStatus?.text = when (step.phase) {
            KartPadShaderPrecompileController.Phase.WAITING_FOR_RUNTIME -> getString(R.string.gm_starting_graphics_engine_633f)
            KartPadShaderPrecompileController.Phase.BOOT_PREWARM ->
                getString(R.string.gm_of_shaders_compiled_0fd9, step.completed, step.total)
            KartPadShaderPrecompileController.Phase.BATCH_REPLAY ->
                getString(R.string.gm_of_shaders_compiled_pass_9401, step.completed, step.total, step.activeBatchIndex + 1, step.totalBatches)
            KartPadShaderPrecompileController.Phase.DONE -> getString(R.string.gm_shaders_ready_1ff8)
        }
        if (step.phase == KartPadShaderPrecompileController.Phase.DONE) {
            window.decorView.removeCallbacks(shaderPrecompilePoll)
            shaderPrecompileOverlay?.let { overlay ->
                overlay.visibility = View.GONE
                mLayout.removeView(overlay)
            }
            shaderPrecompileOverlay = null
            shaderPrecompileProgress = null
            shaderPrecompileStatus = null
            syncGameState()
        }
    }

    private fun syncGameState() {
        if (!BuildConfig.GAME_RUNTIME) return
        val precompiling = shaderPrecompileOverlay?.visibility == View.VISIBLE &&
            shaderPrecompileController?.phase != KartPadShaderPrecompileController.Phase.DONE
        val menuOpen = kartPadMenu != null
        val editingLayout = ::editorBar.isInitialized && editorBar.visibility == View.VISIBLE
        val phase = KartPadGameState.phaseFor(
            resumed = activityResumed,
            hasFocus = activityHasFocus,
            precompilingShaders = precompiling,
            menuOpen = menuOpen,
            editingLayout = editingLayout,
        )
        KartPadGameState.update(this, phase)
        if (phase.uninterruptible) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private external fun nativeApplyDisplaySettings(
        showFps: Boolean, fpsSize: Int, aspectMode: Int, resolutionScale: Float,
    )

    private external fun nativeApplySoundLevels(music: Float, sounds: Float)
    private external fun nativeIsBloomDisabled(): Boolean
    private external fun nativeApplyFrameInterpolation(fps: Int)
    private external fun nativeApplySkipUnreadyPipelines(enabled: Boolean)
    private external fun nativeApplyDisableCopyFilter(disabled: Boolean)
    private external fun nativeSetBloomDisabled(disabled: Boolean): Boolean
    private external fun nativeApplyThirtyFpsRaces(enabled: Boolean)
    private external fun nativeApplySimplerComputerKarts(enabled: Boolean)
    private external fun nativeRaceFramesPerSecond(): Float
    private external fun nativeGetShaderPrecompileProgress(): IntArray?
    private external fun nativeTriggerShaderPrecompileScene(scene: Long)

    private external fun nativeTestDiagnosticCrash()
    private external fun nativeEnableActivityRecreation()

    private external fun nativeDebugDisplaySettings(): String

    private external fun nativeGhostTransfer(save: ByteArray, ghost: ByteArray?, license: Int, slot: Int, downloaded: Boolean): ByteArray?
    private external fun nativeRetroGhostCatalog(root: String): String
    private external fun nativeReloadRuntimeConfig()
    private external fun nativeRetroGhostFiles(root: String, track: Int, variant: Int, mode: Int, identity: String): Array<String>
    private external fun nativeRetroGhostTransfer(root: String, track: Int, variant: Int, mode: Int, identity: String, filename: String?, ghost: ByteArray?): ByteArray?
    private external fun nativeRetroGhostPending(root: String, apply: Boolean)
    private external fun nativeApplyControllerMapping(mapping: IntArray)
    private external fun nativeApplyControllerAutoAccelerate(enabled: Boolean)
    private external fun nativeApplyControllerRumble(enabled: Boolean, strengthPercent: Int)
    private external fun nativeControllerDevices(): Array<String>
    private external fun nativeAssignControllerPlayer(instance: Long, player: Int): Boolean
    private external fun nativeClearControllerPlayer(player: Int): Boolean

    private external fun nativeListMiis(database: ByteArray): Array<String>
    private external fun nativeImportMii(database: ByteArray, mii: ByteArray): ByteArray
    private external fun nativeRemoveMii(database: ByteArray, slot: Int): ByteArray

    companion object {
        private var identityStartupChecked = false
        private const val SELECTOR_RESTART_DELAY_MS = 250L
        private const val PHONE_ADVICE_DELAY_MS = 8_000L
        private const val REQUEST_IMPORT_MII = 4_301
        private const val REQUEST_MANAGE_GAME_DATA = 4_302
        private const val REQUEST_EXPORT_GHOST = 4_320
        private const val REQUEST_IMPORT_GHOST = 4_321
        private const val REQUEST_IMPORT_MUSIC = 4_322
        private const val REQUEST_IMPORT_TEXTURES_TREE = 4_323
        private const val REQUEST_IMPORT_TEXTURES_FILES = 4_324
        private const val REQUEST_IMPORT_RETRO_MOD_TREE = 4_325
        private const val REQUEST_IMPORT_RETRO_MOD_FILES = 4_326
        private const val REQUEST_EXPORT_RETRO_GHOST = 4_327
        private const val REQUEST_IMPORT_RETRO_GHOST = 4_328
        private const val REQUEST_EXPORT_PROFILE = 4_329
        private const val REQUEST_IMPORT_PROFILE = 4_330
        private val RESOLUTION_SCALES = floatArrayOf(0.5f, 0.75f, 1f, 1.5f, 2f, 3f, 4f)
        private val GHOST_COURSE_IDS = intArrayOf(8,1,2,4,0,5,6,7,9,15,3,11,10,14,12,13,31,25,24,30,27,26,29,28,16,17,18,19,20,21,22,23)
        private val GHOST_COURSES = arrayOf("Luigi Circuit", "Moo Moo Meadows", "Mushroom Gorge", "Toad's Factory", "Mario Circuit", "Coconut Mall", "DK Summit", "Wario's Gold Mine", "Daisy Circuit", "Koopa Cape", "Grumble Volcano", "Maple Treeway", "Moonview Highway", "Dry Dry Ruins", "Bowser's Castle", "Rainbow Road", "GBA Shy Guy Beach", "SNES Ghost Valley 2", "SNES Mario Circuit 3", "GBA Bowser Castle 3", "N64 Sherbet Land", "N64 Mario Raceway", "N64 DK's Jungle Parkway", "N64 Bowser's Castle", "GCN Peach Beach", "GCN Mario Circuit", "GCN Waluigi Stadium", "GCN DK Mountain", "DS Yoshi Falls", "DS Desert Hills", "DS Peach Gardens", "DS Delfino Square")
        private const val REQUEST_EXPORT_SAVE = 4_303
        private const val REQUEST_IMPORT_SAVE = 4_304
        private const val REQUEST_IMPORT_RATINGS = 4_305
        private const val MII_FILE_BYTES = 74
        const val EXTRA_RUNTIME_PROFILE = "dev.kartpad.android.RUNTIME_PROFILE"
        private const val TAG = "KartPadFixture"
        private const val DEBUG_RKG_RELATIVE_PATH = "KartPad/Diagnostics/TestInput.rkg"
        private const val DEBUG_RKG_KEYBOARD_STEER_RELATIVE_PATH =
            "KartPad/Diagnostics/TestInput.keyboard-steer"
        private const val DEBUG_RKG_FORCE_FINISH_RELATIVE_PATH =
            "KartPad/Diagnostics/TestInput.finish-frames"
        private const val DEBUG_STATE_TRACE_MARKER_RELATIVE_PATH =
            "KartPad/Diagnostics/StateTrace.enable"
        private const val DEBUG_STATE_TRACE_RELATIVE_PATH =
            "KartPad/Diagnostics/StateTrace.csv"
        private const val DEBUG_EXTRA_RETRO_REWIND_EXTRACTION =
            "dev.kartpad.android.TEST_RETRO_REWIND_EXTRACTION"
        private const val DEBUG_EXTRA_RETRO_REWIND_WORKER =
            "dev.kartpad.android.TEST_RETRO_REWIND_WORKER"
        private const val DEBUG_EXTRA_RUNTIME_PROFILE =
            "dev.kartpad.android.TEST_RUNTIME_PROFILE"
        private const val DEBUG_EXTRA_LOCAL_WFC_ROUTE =
            "dev.kartpad.android.TEST_LOCAL_WFC_ROUTE"
        private const val DEBUG_EXTRA_TOUCH_OVERLAY =
            "dev.kartpad.android.TEST_TOUCH_OVERLAY"
        private const val DEBUG_EXTRA_MULTI_POINTER =
            "dev.kartpad.android.TEST_TOUCH_MULTI_POINTER"
        private const val DEBUG_EXTRA_HIT_MAP =
            "dev.kartpad.android.TEST_TOUCH_HIT_MAP"
        private const val DEBUG_EXTRA_ACCESSIBILITY_ACTIONS =
            "dev.kartpad.android.TEST_TOUCH_ACCESSIBILITY_ACTIONS"
        private const val DEBUG_EXTRA_MOTION_SENSOR =
            "dev.kartpad.android.TEST_MOTION_SENSOR"
        private const val DEBUG_EXTRA_CONTROLLER_SETUP =
            "dev.kartpad.android.TEST_CONTROLLER_SETUP"
        private const val DEBUG_EXTRA_MENU = "dev.kartpad.android.TEST_MENU"
        private const val DEBUG_EXTRA_MODAL_CLEAR =
            "dev.kartpad.android.TEST_TOUCH_MODAL_CLEAR"
        private const val DEBUG_EXTRA_LIFECYCLE_CLEAR =
            "dev.kartpad.android.TEST_TOUCH_LIFECYCLE_CLEAR"
        private const val DEBUG_EXTRA_ACTIVITY_RECREATE =
            "dev.kartpad.android.TEST_TOUCH_ACTIVITY_RECREATE"
        private const val DEBUG_STATE_ACTIVITY_RECREATE =
            "dev.kartpad.android.STATE_TOUCH_ACTIVITY_RECREATE"
        private const val DEBUG_EXTRA_TOUCH_PERSISTENCE =
            "dev.kartpad.android.TEST_TOUCH_PERSISTENCE"
        private const val DEBUG_EXTRA_TOUCH_SETTINGS =
            "dev.kartpad.android.TEST_TOUCH_SETTINGS"
        private const val DEBUG_EXTRA_TOUCH_SETTINGS_FLOW =
            "dev.kartpad.android.TEST_TOUCH_SETTINGS_FLOW"
        private const val DEBUG_EXTRA_TOUCH_EDITOR =
            "dev.kartpad.android.TEST_TOUCH_EDITOR_FLOW"
        private const val DEBUG_EXTRA_GAS_LOCK =
            "dev.kartpad.android.TEST_TOUCH_GAS_LOCK"
        private const val DEBUG_RESUME_FIXTURE_SHA256 =
            "cb9d5fc3b83611af65032f73119285de4e97d4b2b9f7b2e9567443635358483a"
        private const val MIN_RKG_BYTES = 0x90L
        private const val MAX_RKG_BYTES = 1024L * 1024L
        private val RKG_MAGIC = byteArrayOf('R'.code.toByte(), 'K'.code.toByte(), 'G'.code.toByte(), 'D'.code.toByte())
    }

    private data class MiiRecord(val slot: Int, val name: String, val creator: String)
    private data class NativeController(val instance: Long, val player: Int, val name: String)
    /**
     * One row of the ⋯ menu. [switchOn] makes it an on/off setting: the row shows a switch and
     * tapping it flips the setting in place. [detail] is a second line: the current choice for a
     * submenu, or what a switch does.
     */
    private data class MenuRow(
        val title: String,
        val icon: Int,
        val switchOn: Boolean? = null,
        val submenu: Boolean = false,
        val detail: String? = null,
        val action: () -> Unit,
    )
}
