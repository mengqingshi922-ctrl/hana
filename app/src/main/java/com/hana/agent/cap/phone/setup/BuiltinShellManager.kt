package com.hana.agent.cap.phone.setup

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import com.hana.agent.core.adb.AdbConnectPort
import com.hana.agent.core.adb.AdbConnection
import com.hana.agent.core.adb.ConnectCandidates
import com.hana.agent.core.adb.AdbPairing
import com.hana.agent.core.adb.AdbServiceTypes
import com.hana.agent.core.adb.AdbTls
import com.hana.agent.core.adb.LocalPortScan
import com.hana.agent.core.adb.NioPortScanner
import com.hana.agent.core.adb.PortCache
import com.hana.agent.core.shell.BuiltinShellEngine
import com.hana.agent.core.shell.BuiltinShellPlatform
import com.hana.agent.core.shell.HelperHandoff
import com.hana.agent.core.shell.PermissionCommands
import com.hana.agent.core.shell.RecoveryCapability
import com.hana.agent.core.shell.RecoveryConsent
import com.hana.agent.core.shell.WirelessDebuggingAutoOn
import com.hana.agent.core.shell.ShellCommandRunner
import com.hana.agent.cap.phone.shell.HelperHub
import com.hana.agent.cap.phone.shell.adb.AndroidAdb
import com.hana.agent.cap.phone.shell.adb.NsdAdbServiceFinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicReference

/**
 * 轻量级 Shizuku 就绪状态探测结果（通过标准包安装状态、ContentProvider 与 Binder 约定无侵入探测，不引入外部库依赖）。
 */
data class ShizukuProbeStatus(
    val installed: Boolean = false,
    val serviceRunning: Boolean = false,
    val binderReady: Boolean = false,
    val guidanceMarked: Boolean = false,
    val detail: String = "",
) {
    /** 是否检测到 Shizuku 服务与 Binder 处于活跃就绪态，可用于免配对提示与引导。 */
    val ready: Boolean get() = installed && serviceRunning && binderReady
}

/**
 * 内置助手的真实现:配对、经本机 adbd 起助手、看门狗。由 [com.hana.agent.cap.phone.PhoneServices] 建一份,
 * App 启动时由 [start] 开始看着助手;[hub] 是助手交来 Binder 的落点;[consent] 是用户对那几项能力的选择(「自动打开无线调试」看它)。
 */
class BuiltinShellManager(
    context: Context,
    private val hub: HelperHub,
    private val rootLauncher: ((command: String, stdinLine: ByteArray) -> Result<Unit>)? = null,
    private val consent: () -> RecoveryConsent,
) {
    private val app = context.applicationContext
    private var started = false
    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _scanningPorts = MutableStateFlow(false)
    /** 正在扫本机找无线调试端口(引导页显示「正在本机查找…」)。 */
    val scanningPorts: StateFlow<Boolean> = _scanningPorts.asStateFlow()

    private val _shizukuStatus = MutableStateFlow(ShizukuProbeStatus())
    /** 原生无侵入 Shizuku 就绪状态探测流。 */
    val shizukuStatus: StateFlow<ShizukuProbeStatus> = _shizukuStatus.asStateFlow()

    private val platform: AndroidPlatform by lazy {
        AndroidPlatform(app, hub, { lastConnectCandidates = it }, { _scanningPorts.value = it }, rootLauncher, backgroundScope)
    }

    /** 最近一次找连接端口时各来源给了几个候选(诊断信息用);这次进程里还没连过为 null。 */
    @Volatile var lastConnectCandidates: ConnectCandidates? = null
        private set

    /** 要起助手时替用户打开无线调试:只由 App 自己写系统设置(要起助手时没有别的连接可用)。 */
    val wirelessAutoOn: WirelessDebuggingAutoOn by lazy {
        WirelessDebuggingAutoOn(
            wants = { consent().wants(RecoveryCapability.AutoWirelessDebugging) },
            canWrite = { app.checkSelfPermission(PermissionCommands.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED },
            read = platform::wirelessDebugging,
            write = { DeveloperSettings.turnOnWirelessDebugging(app.contentResolver) },
        )
    }

    /** 配对客户端 + 看门狗。 */
    val engine: BuiltinShellEngine by lazy {
        BuiltinShellEngine(
            platform, hub.shell, CoroutineScope(SupervisorJob() + Dispatchers.Default), Dispatchers.IO, autoOn = wirelessAutoOn,
        )
    }

    /**
     * 恢复和授权开关用:助手在就经它跑(电脑经 USB 起的助手没有配对的连接也能用);
     * 不在才每条命令单独连一次已配对的 adbd,跑完就断。
     */
    val commandRunner = ShellCommandRunner { command ->
        withContext(Dispatchers.IO) {
            hub.shell.value?.let { it.runCommand(command)?.getString("output").orEmpty() }
                ?: platform.connect().use { it.exec(command).readText() }
        }
    }

    /** 「用电脑启动」的脚本:跟着助手在不在重写。 */
    val usbScript = UsbStartScript(app, hub)

    /** 有人要用助手却没有:看门狗起一个(配对过才行),脚本也备好给电脑用。 */
    fun need() {
        engine.need()
        usbScript.refresh()
    }

    /** 用户在引导页填了无线调试的端口:下一次连接带上它(只用这一次,连上了就记作缓存),然后重试。 */
    suspend fun connectWithPort(port: Int) {
        platform.manualPort.set(port)
        engine.retry()
    }

    /**
     * 轻量级 Shizuku 就绪状态探测（无侵入，不依赖外部 Shizuku SDK）：
     * 1. 检查 `moe.shizuku.privileged.api` 包与 ContentProvider 注册；
     * 2. 通过标准 `ContentProvider.call("getBinder")` 与系统 `ServiceManager` 约定探测活跃 Binder；
     * 3. 更新引导标记与可观测状态流。
     */
    fun probeShizukuStatus(): ShizukuProbeStatus {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pkgInstalled = runCatching {
            app.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0) != null
        }.getOrDefault(false)
        val providerDeclared = runCatching {
            app.packageManager.resolveContentProvider(SHIZUKU_PROVIDER_AUTHORITY, 0) != null
        }.getOrDefault(false)
        val installed = pkgInstalled || providerDeclared

        var binder: IBinder? = null
        var detail = if (installed) "installed" else "not_installed"

        // 优先通过 Shizuku 标准 ContentProvider 约定获取服务端 Binder
        runCatching {
            val uri = Uri.parse(SHIZUKU_PROVIDER_URI)
            val reply = app.contentResolver.call(uri, SHIZUKU_METHOD_GET_BINDER, null, Bundle())
                ?: app.contentResolver.call(uri, SHIZUKU_METHOD_SEND_BINDER, null, Bundle())
            binder = reply?.getBinder(SHIZUKU_EXTRA_BINDER)
            if (reply != null && binder == null) {
                detail = "provider_responded_without_binder"
            }
        }.onFailure { err ->
            if (installed) detail = "provider_probe_failed:${err.javaClass.simpleName}"
        }

        // 兜底检查系统服务注册约定（部分精简定制 ROM 或测试环境可能直接注册在 ServiceManager）
        if (binder == null) {
            binder = probeSystemServiceBinder(SHIZUKU_SYSTEM_SERVICE)
        }

        val binderAlive = binder?.let { b ->
            runCatching { b.isBinderAlive && b.pingBinder() }.getOrDefault(false)
        } ?: false

        val serviceRunning = binderAlive
        val guidanceMarked = (installed && serviceRunning) || prefs.getBoolean(KEY_SHIZUKU_GUIDANCE_MARKED, false)
        if (installed && serviceRunning) {
            prefs.edit().putBoolean(KEY_SHIZUKU_GUIDANCE_MARKED, true).apply()
            detail = "binder_ready"
        }

        val status = ShizukuProbeStatus(
            installed = installed || serviceRunning,
            serviceRunning = serviceRunning,
            binderReady = binderAlive,
            guidanceMarked = guidanceMarked,
            detail = detail,
        )
        _shizukuStatus.value = status
        return status
    }

    /** 是否已存在 Shizuku 就绪引导标记（用于引导页提示用户免重复配对）。 */
    fun hasShizukuGuidanceReady(): Boolean = _shizukuStatus.value.ready ||
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SHIZUKU_GUIDANCE_MARKED, false)

    /** 是否已尝试下发过本地 5555 回环保活策略。 */
    fun isTcpipKeepaliveAttempted(): Boolean =
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_TCPIP_KEEPALIVE_ATTEMPTED, false)

    @SuppressLint("PrivateApi")
    private fun probeSystemServiceBinder(serviceName: String): IBinder? = runCatching {
        val smClass = Class.forName("android.os.ServiceManager")
        val checkMethod = smClass.getMethod("checkService", String::class.java)
        checkMethod.invoke(null, serviceName) as? IBinder
    }.getOrNull()

    @Synchronized
    fun start() {
        if (started || Build.VERSION.SDK_INT < MIN_SDK) return
        started = true
        usbScript.start()
        backgroundScope.launch { runCatching { probeShizukuStatus() } }
        val e = engine
        // 无线调试一打开就试着连回去;关掉时状态马上变成「无线调试已关」
        app.contentResolver.registerContentObserver(
            DeveloperSettings.wirelessDebuggingUri, false,
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = e.wirelessDebuggingChanged()
            },
        )
        // 卡在「没有 Wi-Fi」或无线调试关着时,一连上任意 Wi-Fi(不用能上网)就再试
        runCatching {
            app.getSystemService(ConnectivityManager::class.java).registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = e.wifiAvailable()
                },
            )
        }
        e.start()
        // Shizuku 的 binder 由 ShizukuProvider 异步送达、授权也是异步回调:就绪后立刻让引擎重试自助拉起
        runCatching {
            rikka.shizuku.Shizuku.addBinderReceivedListenerSticky {
                backgroundScope.launch { runCatching { e.need() }; runCatching { probeShizukuStatus() } }
            }
            rikka.shizuku.Shizuku.addRequestPermissionResultListener { _, _ ->
                backgroundScope.launch { runCatching { e.need() }; runCatching { probeShizukuStatus() } }
            }
        }
    }

    private class AndroidPlatform(
        private val app: Context,
        private val hub: HelperHub,
        private val candidates: (ConnectCandidates) -> Unit,
        private val scanning: (Boolean) -> Unit,
        private val rootLauncher: ((command: String, stdinLine: ByteArray) -> Result<Unit>)? = null,
        private val backgroundScope: CoroutineScope,
    ) : BuiltinShellPlatform {
        /** 用户填的端口,下一次连接取走。 */
        val manualPort = AtomicReference<Int?>(null)
        private val scan = LocalPortScan(NioPortScanner(), ::localHosts, { LocalPortScan.parseRange(portRangeText()) })
        private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        private val finder = NsdAdbServiceFinder(app)
        private val portCache = object : PortCache {
            override fun load() = prefs.getInt("port", 0).takeIf { it > 0 }
            override fun save(port: Int) { prefs.edit().putInt("port", port).apply() }
        }

        override fun paired() = Build.VERSION.SDK_INT >= MIN_SDK && prefs.getBoolean("paired", false)

        override fun setPaired(paired: Boolean) {
            prefs.edit().putBoolean("paired", paired).apply()
        }

        /** 有 Shizuku(已授权、shell 身份)或分级 Root 可用时,无需无线调试配对也能自助拉起助手。 */
        override fun canSelfLaunch(): Boolean =
            com.hana.agent.cap.root.ShizukuHelperStarter.isReady() ||
                (com.hana.agent.settings.FeatureFlags.get(app).rootHelperEnabled() &&
                    com.hana.agent.cap.root.RootHelperStarter.isDeviceRooted())

        override fun usbStarted() = prefs.getBoolean("usbStarted", false)

        override fun setUsbStarted(on: Boolean) {
            prefs.edit().putBoolean("usbStarted", on).apply()
        }

        // 这一项没写过时读出 null:看不清就不拦着
        override fun wirelessDebugging(): Boolean? =
            Settings.Global.getString(app.contentResolver, DeveloperSettings.ADB_WIFI_ENABLED)?.let { it == "1" }

        override fun wifiConnected(): Boolean = runCatching {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            @Suppress("DEPRECATION")
            cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        }.getOrDefault(true)

        override suspend fun findPairingPort(timeoutMs: Long): Int? = finder.findPorts(AdbServiceTypes.PAIRING, timeoutMs).firstOrNull()

        override fun pair(port: Int, code: String) {
            AdbPairing(AndroidAdb.tls(AndroidAdb.pairingIdentity(app))).pair(LOCALHOST, port, code)
        }

        override suspend fun launchHelper() {
            val before = hub.shell.value
            // 助手每次交接前都核对 Hana 的签名
            val command = HelperHandoff.command(app.applicationInfo.sourceDir, app.packageName, Process.myUid(), ownCertPin(app))

            // 分级 Root 模式优先快速拉起：经装配层注入的 Root 回调在显式开启且探测到 su 时尝试
            val launchViaRoot = rootLauncher
            if (launchViaRoot != null) {
                val nonce = hub.issueLaunchNonce()
                val stdinData = HelperHandoff.stdinLine(nonce)
                val rootStarted = launchViaRoot(command, stdinData)
                if (rootStarted.isSuccess) {
                    val handoff = withTimeoutOrNull(HANDOFF_WAIT_MS) { hub.shell.first { s -> s != null && s !== before } }
                    if (handoff != null) {
                        return
                    }
                }
            }

            // 无 Root、开关关闭或 Root 启动未交接成功时，无缝回退到原有 ADB TLS 启动通道
            val tls = AndroidAdb.tls(AndroidAdb.identity(app))
            val connection = connect(tls)
            // 流开着 sh 就一直等;交接到了(或超时)再关,交接结果仍由引擎从 HelperHub 判断
            val handoff = connection.use {
                val stream = it.exec(command)
                stream.write(HelperHandoff.stdinLine(hub.issueLaunchNonce()))
                withTimeoutOrNull(HANDOFF_WAIT_MS) { hub.shell.first { s -> s != null && s !== before } }
            }
            // 无线调试首次配对连接成功后，异步尝试下发 adb tcpip 5555 本地回环保活策略（安全容错，失败不影响原有链路）
            if (handoff != null && paired() && !prefs.getBoolean(KEY_TCPIP_KEEPALIVE_ATTEMPTED, false)) {
                scheduleTcpipKeepalive(tls)
            }
        }

        private fun scheduleTcpipKeepalive(tls: AdbTls) {
            prefs.edit().putBoolean(KEY_TCPIP_KEEPALIVE_ATTEMPTED, true).apply()
            backgroundScope.launch {
                runCatching {
                    withTimeoutOrNull(TCPIP_KEEPALIVE_TIMEOUT_MS) {
                        connect(tls).use { conn ->
                            conn.open("tcpip:$TCPIP_KEEPALIVE_PORT").use { stream ->
                                val reply = stream.readText()
                                val ok = reply.contains(TCPIP_KEEPALIVE_PORT.toString()) ||
                                    reply.contains("restarting", ignoreCase = true)
                                prefs.edit().putBoolean(KEY_TCPIP_KEEPALIVE_ENABLED, ok).apply()
                            }
                        }
                    }
                }
            }
        }

        suspend fun connect(tls: AdbTls = AndroidAdb.tls(AndroidAdb.identity(app))): AdbConnection =
            AdbConnectPort(
                ::tlsPort, finder, portCache, report = candidates, scan = scan, manual = { manualPort.getAndSet(null) }, scanning = scanning,
            ).connect { host, port -> AdbConnection.open(host, port, tls) }

        /** 扫端口时只扫本机自己:127.0.0.1 和 Wi-Fi 上的 IPv4 地址。 */
        private fun localHosts(): List<String> = listOf(LOCALHOST) + runCatching {
            val cm = app.getSystemService(ConnectivityManager::class.java)
            @Suppress("DEPRECATION")
            cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
                .flatMap { cm.getLinkProperties(it)?.linkAddresses.orEmpty() }
                .mapNotNull { (it.address as? Inet4Address)?.hostAddress }
        }.getOrDefault(emptyList())

        /** 系统分配临时端口的范围;有的系统不让 App 读,读不到就扫默认的一段。 */
        private fun portRangeText(): String? = runCatching { File(PORT_RANGE_FILE).readText() }.getOrNull()

        override fun stopHelper() {
            // destroy 会让助手进程当场退出,这一调用多半以 DeadObjectException 结束
            runCatching { hub.shell.value?.destroy() }
        }

        override fun forget() {
            hub.forget()
            AndroidAdb.forget(app)
            prefs.edit()
                .remove("port")
                .remove(KEY_TCPIP_KEEPALIVE_ATTEMPTED)
                .remove(KEY_TCPIP_KEEPALIVE_ENABLED)
                .apply()
        }

        @SuppressLint("PrivateApi")
        private fun tlsPort(): Int? = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
                .invoke(null, TLS_PORT_PROPERTY) as String?
        }.getOrNull()?.trim()?.toIntOrNull()
    }

    companion object {
        /** 内置助手从安卓 12 起启用;旧系统使用不带较新屏幕标志的兼容路径。 */
        const val MIN_SDK = Build.VERSION_CODES.S
        private const val PREFS = "builtin_shell"
        /** 安卓原版 adbd 把无线调试的连接端口写在这个系统属性里;读不到时靠缓存、mDNS、扫本机端口和用户填的端口。 */
        private const val TLS_PORT_PROPERTY = "service.adb.tls.port"
        private const val LOCALHOST = AdbConnectPort.LOCALHOST
        private const val PORT_RANGE_FILE = "/proc/sys/net/ipv4/ip_local_port_range"
        private const val HANDOFF_WAIT_MS = 15_000L
        private const val TCPIP_KEEPALIVE_PORT = 5555
        private const val TCPIP_KEEPALIVE_TIMEOUT_MS = 3_000L
        private const val KEY_TCPIP_KEEPALIVE_ATTEMPTED = "tcpip5555Attempted"
        private const val KEY_TCPIP_KEEPALIVE_ENABLED = "tcpip5555Enabled"
        private const val KEY_SHIZUKU_GUIDANCE_MARKED = "shizukuGuidanceMarked"
        private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val SHIZUKU_PROVIDER_AUTHORITY = "moe.shizuku.privileged.api.shizuku"
        private const val SHIZUKU_PROVIDER_URI = "content://moe.shizuku.privileged.api.shizuku"
        private const val SHIZUKU_METHOD_GET_BINDER = "getBinder"
        private const val SHIZUKU_METHOD_SEND_BINDER = "sendBinder"
        private const val SHIZUKU_EXTRA_BINDER = "moe.shizuku.privileged.api.intent.extra.BINDER"
        private const val SHIZUKU_SYSTEM_SERVICE = "shizuku"
    }
}
