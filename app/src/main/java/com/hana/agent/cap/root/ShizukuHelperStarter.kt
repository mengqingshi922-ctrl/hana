package com.hana.agent.cap.root

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.lang.reflect.Method

/**
 * 用 Shizuku 权限启动内置助手的启动器（替代「无线调试配对」这条激活路径）。
 *
 * 原理：Shizuku 服务通常以 adb/shell(uid 2000) 身份运行。经 Shizuku 以 shell 身份执行
 * 与无线调试**完全相同**的助手启动命令（`CLASSPATH=<apk> app_process ... HelperMain ...`），
 * 助手便以 shell 身份起来，并把 [com.hana.agent.shell.IHanaShell] Binder 经
 * [com.hana.agent.cap.phone.shell.HelperHub] 交接回 Hana —— 交接校验、看门狗、虚拟屏、清理全部复用既有逻辑，
 * 唯一差别是「谁来把助手拉起来」：不再需要 Hana 自己配对无线调试，而借 Shizuku 已有的 shell 权限。
 *
 * 安全边界：
 * 1. 仅在 Shizuku 已安装、服务 binder 就绪、且 Hana 已获授权时启用；
 * 2. 仅当 Shizuku 服务以 shell(2000) 运行时才拉起助手（root 模式 uid=0 会被 HelperHub 的 shell 校验拒绝，
 *    此时交由「分级 Root 模式」通道处理，不在这里放宽核心校验）；
 * 3. 不改变 Hana 主进程的 uid，只借 Shizuku 起一个受限的 helper 子进程。
 */
object ShizukuHelperStarter {

    private const val TAG = "HanaShizukuHelper"

    /** 请求 Shizuku 授权用的 requestCode。 */
    const val REQUEST_CODE = 0x5A17

    /** 助手必须以 shell 身份运行：与 [com.hana.agent.core.shell.HelperHandoff.SHELL_UID] 保持一致。 */
    private const val SHELL_UID = 2000

    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

    /** 保持进程引用、延后关闭标准输入的时间：命令里的 setsid 需要这段时间把助手独立出去。 */
    private const val KEEP_ALIVE_MS = 20_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Shizuku 是否安装（含其它包名的 Sui 后端）。 */
    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0) != null
    }.getOrDefault(false) || isBinderReady()

    /** Shizuku 服务 binder 是否已就绪（App 启动后由 ShizukuProvider 异步送达）。 */
    fun isBinderReady(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /** 是否已获得 Shizuku 授权。 */
    fun hasPermission(): Boolean = runCatching {
        isBinderReady() && !Shizuku.isPreV11() &&
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Shizuku 服务当前 uid：无线调试(adb) 激活为 2000；root 激活为 0；未就绪为 -1。 */
    fun serviceUid(): Int = runCatching { if (isBinderReady()) Shizuku.getUid() else -1 }.getOrDefault(-1)

    /** 可以直接用 Shizuku 拉起助手：binder 就绪 + 已授权 + 服务为 shell 身份。 */
    fun isReady(): Boolean = hasPermission() && serviceUid() == SHELL_UID

    /** 供设置页展示的 Shizuku 就绪快照。 */
    data class Probe(
        val installed: Boolean,
        val binderReady: Boolean,
        val permissionGranted: Boolean,
        val serviceUid: Int,
    ) {
        val shellBacked: Boolean get() = serviceUid == SHELL_UID
        val ready: Boolean get() = installed && binderReady && permissionGranted && shellBacked
    }

    /** 探测一次 Shizuku 状态（只读，不触发授权弹窗）。 */
    fun probe(context: Context): Probe {
        val binder = isBinderReady()
        return Probe(
            installed = isInstalled(context),
            binderReady = binder,
            permissionGranted = hasPermission(),
            serviceUid = if (binder) serviceUid() else -1,
        )
    }

    /** 发起 Shizuku 授权请求。结果经 [Shizuku.addRequestPermissionResultListener] 异步回调，不经过运行时权限机制。 */
    fun requestPermission(): Boolean = runCatching {
        if (!isBinderReady() || Shizuku.isPreV11()) return false
        Shizuku.requestPermission(REQUEST_CODE)
        true
    }.getOrDefault(false)

    /**
     * 用 Shizuku 的 shell 权限起内置助手。
     *
     * @param helperCommand 与无线调试/root 通道相同的助手启动命令（见 HelperHandoff.command）。
     * @param stdinLine 一次性交接口令（[com.hana.agent.core.shell.HelperHandoff.stdinLine]），经标准输入交给助手。
     */
    fun startHelperViaShizuku(
        context: Context,
        helperCommand: String,
        stdinLine: ByteArray,
    ): Result<Unit> {
        if (helperCommand.isBlank()) {
            return Result.failure(IllegalArgumentException("辅助进程启动命令不能为空"))
        }
        if (!isBinderReady()) {
            return Result.failure(IllegalStateException("Shizuku 服务未运行"))
        }
        if (!hasPermission()) {
            return Result.failure(IllegalStateException("Hana 尚未获得 Shizuku 授权"))
        }
        val uid = serviceUid()
        if (uid != SHELL_UID) {
            return Result.failure(
                IllegalStateException(
                    "Shizuku 当前以 uid=$uid 运行，需以无线调试(shell,2000)方式启动才能拉起手机助手；" +
                        "root 身份可改用「分级 Root 模式」。"
                )
            )
        }
        return runCatching {
            // 与 adb `exec:` 服务一致：用 sh -c 解释这条命令
            val process = invokeNewProcess(arrayOf("sh", "-c", helperCommand))
            val os = process.outputStream
            // 只写入口令并 flush，暂不关闭：命令里的 `read _` 要等流关闭才退出，保证 setsid 已生效
            runCatching {
                val line = String(stdinLine, Charsets.UTF_8).ifBlank { "\n" }
                os.write((if (line.endsWith("\n")) line else "$line\n").toByteArray(Charsets.UTF_8))
                os.flush()
            }.onFailure { Log.w(TAG, "write nonce failed", it) }
            // 交接一般几秒内完成；之后关流让 sh 退出、回收进程（助手已 setsid 独立，不受影响）
            scope.launch {
                delay(KEEP_ALIVE_MS)
                runCatching { os.close() }
                runCatching { process.destroy() }
            }
            Log.i(TAG, "launched Hana helper via Shizuku (shell uid=$uid)")
            Unit
        }
    }

    /** 反射调用 Shizuku 的隐藏方法 newProcess(cmd, env, dir)：在 Shizuku 服务端以服务身份 fork/exec。 */
    private fun invokeNewProcess(cmd: Array<String>): Process {
        val method: Method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java,
        )
        method.isAccessible = true
        return method.invoke(null, cmd, null, null) as Process
    }
}
