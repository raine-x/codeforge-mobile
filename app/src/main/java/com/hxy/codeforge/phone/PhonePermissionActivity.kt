package com.hxy.codeforge.phone

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 手机操控透明授权桥接 Activity：
 * - 屏幕捕获 `MediaProjection` 系统弹窗授权；
 * - 运行时危险权限申请（麦克风、日历、联系人、短信等）；
 * - 系统文件选择器 `ACTION_OPEN_DOCUMENT`。
 */
internal object PhonePermissionBridge {

    data class ProjectionConsent(val resultCode: Int, val data: Intent)

    private val lock = Any()
    private var projectionWaiter: CompletableDeferred<ProjectionConsent?>? = null
    private var permWaiter: CompletableDeferred<Map<String, Boolean>>? = null
    private var pickerWaiter: CompletableDeferred<Uri?>? = null
    private var vpnWaiter: CompletableDeferred<Boolean>? = null
    private var batteryWaiter: CompletableDeferred<Boolean>? = null

    fun isBatteryOptimizationIgnored(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(PowerManager::class.java)
        pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)

    /**
     * 请求系统官方「忽略电池优化 / 允许后台无限制运行」弹窗，防止 MIUI/HyperOS/ColorOS 切后台后冻结 VPN 抓包线程。
     */
    suspend fun requestBatteryOptimizationExemption(context: Context, timeoutMs: Long = 30_000L): Boolean {
        if (isBatteryOptimizationIgnored(context)) return true
        val waiter = CompletableDeferred<Boolean>()
        synchronized(lock) {
            batteryWaiter?.complete(false)
            batteryWaiter = waiter
        }
        val intent = Intent(context, PhonePermissionActivity::class.java)
            .putExtra(PhonePermissionActivity.EXTRA_MODE, PhonePermissionActivity.MODE_BATTERY_EXEMPT)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching { launchHostIntent(context, intent); true }.getOrDefault(false)
        if (!launched) {
            deliverBatteryExemption(false)
            return false
        }
        return withTimeoutOrNull(timeoutMs) { waiter.await() } == true || isBatteryOptimizationIgnored(context)
    }

    /**
     * 申请系统 VPN 授权（调用官方 `VpnService.prepare` 弹窗）：
     * - 若系统已授过权则立即返回 `true`（不弹窗）；
     * - 否则通过透明桥接 Activity 弹出系统官方 VPN 确认框，等待用户同意或取消。
     */
    suspend fun requestVpnConsent(context: Context, timeoutMs: Long = 45_000L): Boolean {
        val prep = runCatching { VpnService.prepare(context) }.getOrNull()
        if (prep == null) return true

        val waiter = CompletableDeferred<Boolean>()
        synchronized(lock) {
            vpnWaiter?.complete(false)
            vpnWaiter = waiter
        }
        val intent = Intent(context, PhonePermissionActivity::class.java)
            .putExtra(PhonePermissionActivity.EXTRA_MODE, PhonePermissionActivity.MODE_VPN_CONSENT)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching { launchHostIntent(context, intent); true }.getOrDefault(false)
        if (!launched) {
            deliverVpnConsent(false)
            return false
        }
        return withTimeoutOrNull(timeoutMs) { waiter.await() } == true
    }

    suspend fun requestScreenCapture(context: Context, timeoutMs: Long = 45_000L): ProjectionConsent? {
        val waiter = CompletableDeferred<ProjectionConsent?>()
        synchronized(lock) {
            projectionWaiter?.complete(null)
            projectionWaiter = waiter
        }
        val intent = Intent(context, PhonePermissionActivity::class.java)
            .putExtra(PhonePermissionActivity.EXTRA_MODE, PhonePermissionActivity.MODE_PROJECTION)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launchHostIntent(context, intent)
        return withTimeoutOrNull(timeoutMs) { waiter.await() }
    }

    suspend fun requestPermissions(
        context: Context,
        permissions: Array<String>,
        timeoutMs: Long = 35_000L,
    ): Map<String, Boolean> {
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            return permissions.associateWith { true }
        }
        val waiter = CompletableDeferred<Map<String, Boolean>>()
        synchronized(lock) {
            permWaiter?.complete(emptyMap())
            permWaiter = waiter
        }
        val intent = Intent(context, PhonePermissionActivity::class.java)
            .putExtra(PhonePermissionActivity.EXTRA_MODE, PhonePermissionActivity.MODE_PERMISSIONS)
            .putExtra(PhonePermissionActivity.EXTRA_PERMS, missing.toTypedArray())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launchHostIntent(context, intent)
        val granted = withTimeoutOrNull(timeoutMs) { waiter.await() }.orEmpty()
        return permissions.associateWith { perm ->
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED ||
                (granted[perm] == true)
        }
    }

    suspend fun requestPickDocument(
        context: Context,
        mimeType: String = "*/*",
        timeoutMs: Long = 60_000L,
    ): Uri? {
        val waiter = CompletableDeferred<Uri?>()
        synchronized(lock) {
            pickerWaiter?.complete(null)
            pickerWaiter = waiter
        }
        val intent = Intent(context, PhonePermissionActivity::class.java)
            .putExtra(PhonePermissionActivity.EXTRA_MODE, PhonePermissionActivity.MODE_PICK_FILE)
            .putExtra(PhonePermissionActivity.EXTRA_MIME, mimeType)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        launchHostIntent(context, intent)
        return withTimeoutOrNull(timeoutMs) { waiter.await() }
    }

    private fun launchHostIntent(context: Context, intent: Intent) {
        // 若无障碍服务在线，优先通过当前前景授权服务上下文统一拉起授权或系统选择器界面
        val starter: Context = PhoneObservationService.active ?: context
        starter.startActivity(intent)
    }

    internal fun deliverProjection(result: ProjectionConsent?) {
        synchronized(lock) {
            projectionWaiter?.complete(result)
            projectionWaiter = null
        }
    }

    internal fun deliverPermissions(map: Map<String, Boolean>) {
        synchronized(lock) {
            permWaiter?.complete(map)
            permWaiter = null
        }
    }

    internal fun deliverPickedUri(uri: Uri?) {
        synchronized(lock) {
            pickerWaiter?.complete(uri)
            pickerWaiter = null
        }
    }

    internal fun deliverVpnConsent(granted: Boolean) {
        synchronized(lock) {
            vpnWaiter?.complete(granted)
            vpnWaiter = null
        }
    }

    internal fun deliverBatteryExemption(granted: Boolean) {
        synchronized(lock) {
            batteryWaiter?.complete(granted)
            batteryWaiter = null
        }
    }
}

class PhonePermissionActivity : Activity() {

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_PERMS = "perms"
        const val EXTRA_MIME = "mime"
        const val MODE_PROJECTION = "projection"
        const val MODE_PERMISSIONS = "permissions"
        const val MODE_PICK_FILE = "pick_file"
        const val MODE_VPN_CONSENT = "vpn_consent"
        const val MODE_BATTERY_EXEMPT = "battery_exempt"

        private const val REQ_PROJECTION = 5001
        private const val REQ_PERMS = 5002
        private const val REQ_PICK = 5003
        private const val REQ_VPN = 5004
        private const val REQ_BATTERY = 5005
    }

    private var dispatchedMode: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleMode(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleMode(intent)
    }

    private fun handleMode(intent: Intent) {
        val mode = intent.getStringExtra(EXTRA_MODE).orEmpty()
        dispatchedMode = mode
        when (mode) {
            MODE_PROJECTION -> {
                val mgr = getSystemService(MediaProjectionManager::class.java)
                if (mgr == null) {
                    PhonePermissionBridge.deliverProjection(null)
                    finish()
                    return
                }
                @Suppress("DEPRECATION")
                startActivityForResult(mgr.createScreenCaptureIntent(), REQ_PROJECTION)
            }
            MODE_PERMISSIONS -> {
                val perms = intent.getStringArrayExtra(EXTRA_PERMS).orEmpty()
                if (perms.isEmpty()) {
                    PhonePermissionBridge.deliverPermissions(emptyMap())
                    finish()
                    return
                }
                ActivityCompat.requestPermissions(this, perms, REQ_PERMS)
            }
            MODE_PICK_FILE -> {
                val mime = intent.getStringExtra(EXTRA_MIME).orEmpty().ifBlank { "*/*" }
                val pick = Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType(mime)
                @Suppress("DEPRECATION")
                startActivityForResult(pick, REQ_PICK)
            }
            MODE_VPN_CONSENT -> {
                val prep = runCatching { VpnService.prepare(this) }.getOrNull()
                if (prep == null) {
                    PhonePermissionBridge.deliverVpnConsent(true)
                    finish()
                    return
                }
                runCatching {
                    @Suppress("DEPRECATION")
                    startActivityForResult(prep, REQ_VPN)
                }.onFailure {
                    PhonePermissionBridge.deliverVpnConsent(false)
                    finish()
                }
            }
            MODE_BATTERY_EXEMPT -> {
                if (PhonePermissionBridge.isBatteryOptimizationIgnored(this)) {
                    PhonePermissionBridge.deliverBatteryExemption(true)
                    finish()
                    return
                }
                val reqIntent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"),
                )
                runCatching {
                    @Suppress("DEPRECATION")
                    startActivityForResult(reqIntent, REQ_BATTERY)
                }.onFailure {
                    PhonePermissionBridge.deliverBatteryExemption(false)
                    finish()
                }
            }
            else -> finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_PROJECTION -> {
                if (resultCode == RESULT_OK && data != null) {
                    PhonePermissionBridge.deliverProjection(PhonePermissionBridge.ProjectionConsent(resultCode, data))
                } else {
                    PhonePermissionBridge.deliverProjection(null)
                }
                finish()
            }
            REQ_PICK -> {
                PhonePermissionBridge.deliverPickedUri(if (resultCode == RESULT_OK) data?.data else null)
                finish()
            }
            REQ_VPN -> {
                PhonePermissionBridge.deliverVpnConsent(resultCode == RESULT_OK)
                finish()
            }
            REQ_BATTERY -> {
                PhonePermissionBridge.deliverBatteryExemption(PhonePermissionBridge.isBatteryOptimizationIgnored(this))
                finish()
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            val map = permissions.indices.associate { idx ->
                permissions[idx] to (grantResults.getOrNull(idx) == PackageManager.PERMISSION_GRANTED)
            }
            PhonePermissionBridge.deliverPermissions(map)
            finish()
        }
    }

    override fun onDestroy() {
        if (isFinishing) {
            when (dispatchedMode) {
                MODE_PROJECTION -> PhonePermissionBridge.deliverProjection(null)
                MODE_PERMISSIONS -> PhonePermissionBridge.deliverPermissions(emptyMap())
                MODE_PICK_FILE -> PhonePermissionBridge.deliverPickedUri(null)
                MODE_VPN_CONSENT -> PhonePermissionBridge.deliverVpnConsent(false)
                MODE_BATTERY_EXEMPT -> PhonePermissionBridge.deliverBatteryExemption(PhonePermissionBridge.isBatteryOptimizationIgnored(this))
            }
        }
        super.onDestroy()
    }
}
