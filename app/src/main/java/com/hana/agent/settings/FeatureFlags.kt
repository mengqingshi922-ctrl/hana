package com.hana.agent.settings

import android.content.Context
import android.content.SharedPreferences
import com.hana.agent.capsule.CapsuleDock
import com.hana.agent.capsule.CardDocking
import com.hana.agent.capsule.CapsuleMode
import com.hana.agent.capsule.DockSide
import com.hana.agent.core.agent.SpeedFlags
import com.hana.agent.core.cap.phone.OperatingPace
import com.hana.agent.task.ParallelCapability
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/** 功能开关。提速开关存成 [SpeedFlags.describe] 的格式,评测跑器可用参数覆盖。 */
class FeatureFlags(private val prefs: SharedPreferences) {
    /** 还没做过的默认值升级(见 [SPEED_UPGRADES])各做一次;升级之后用户手动关掉就保持关闭。 */
    fun speedFlags(): SpeedFlags {
        val flags = prefs.getString(SPEED_FLAGS, null)?.let { runCatching { SpeedFlags.parse(it) }.getOrNull() } ?: SpeedFlags.OFF
        val pending = SPEED_UPGRADES.filter { (key, _) -> !prefs.getBoolean(key, false) }
        if (pending.isEmpty()) return flags
        val upgraded = pending.fold(flags) { f, (_, upgrade) -> upgrade(f) }
        setSpeed(upgraded)
        return upgraded
    }

    fun setSpeed(flags: SpeedFlags) {
        val edit = prefs.edit().putString(SPEED_FLAGS, flags.describe())
        SPEED_UPGRADES.forEach { (key, _) -> edit.putBoolean(key, true) }
        edit.commit()
    }

    /** 并行任务时最多同时跑几个(用户设定,1–3);真正的上限还要看设备,见 ParallelCapability。 */
    fun parallelMax(): Int = prefs.getInt(PARALLEL_MAX, ParallelCapability.DEFAULT_MAX)

    fun setParallelMax(max: Int) {
        prefs.edit().putInt(PARALLEL_MAX, max).commit()
    }

    /** 干活时屏幕保持常亮;默认开,用户可以关。 */
    fun keepScreenOn(): Boolean = prefs.getBoolean(KEEP_SCREEN_ON, true)

    fun setKeepScreenOn(on: Boolean) {
        prefs.edit().putBoolean(KEEP_SCREEN_ON, on).commit()
    }

    /** 熄屏时允许后台继续执行任务;默认开(任务进行中熄屏不暂停,任务结束后极速休眠省电)。 */
    fun runInBackground(): Boolean = prefs.getBoolean(RUN_IN_BACKGROUND, true)

    fun setRunInBackground(on: Boolean) {
        prefs.edit().putBoolean(RUN_IN_BACKGROUND, on).commit()
    }

    /** 干活时把被操作的 App 静音;默认开,用户可以关。 */
    fun muteTarget(): Boolean = prefs.getBoolean(MUTE_TARGET, true)

    fun setMuteTarget(on: Boolean) {
        prefs.edit().putBoolean(MUTE_TARGET, on).commit()
    }

    /** 允许在悬浮小窗中直接用手指操作虚拟屏；默认关闭。 */
    fun pipTouchEnabled(): Boolean = prefs.getBoolean(PIP_TOUCH_ENABLED, false)

    fun setPipTouchEnabled(on: Boolean) {
        prefs.edit().putBoolean(PIP_TOUCH_ENABLED, on).commit()
    }

    /** 小窗手势操作开关的当前值，之后每次改动再发一次。 */
    fun pipTouchEnabledChanges(): Flow<Boolean> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == PIP_TOUCH_ENABLED) trySend(pipTouchEnabled())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        send(pipTouchEnabled())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    /** 在 App 里操作的节奏:快、标准(默认)、像人(见 [OperatingPace])。 */
    fun operatingPace(): OperatingPace = OperatingPace.parse(prefs.getString(OPERATING_PACE, null)) ?: OperatingPace.DEFAULT

    fun setOperatingPace(pace: OperatingPace) {
        prefs.edit().putString(OPERATING_PACE, pace.name).commit()
    }

    /** 界面配色:跟随系统、一直浅色、一直深色(见 [ThemeMode])。界面跟着 [themeModeChanges] 当场换,不用重建。 */
    fun themeMode(): ThemeMode = ThemeMode.parse(prefs.getString(THEME_MODE, null))

    /** 外观的当前值,之后每次改动再发一次(设置页改的、任务里改的都一样)。 */
    fun themeModeChanges(): Flow<ThemeMode> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == THEME_MODE) trySend(themeMode())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        send(themeMode())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    fun setThemeMode(mode: ThemeMode) {
        prefs.edit().putString(THEME_MODE, mode.name).commit()
    }

    /** 动态取色 (Android 12+ Monet): 默认关闭，开启后强调色跟随系统壁纸色调。 */
    fun dynamicColor(): Boolean = prefs.getBoolean(DYNAMIC_COLOR, false)

    fun setDynamicColor(on: Boolean) {
        prefs.edit().putBoolean(DYNAMIC_COLOR, on).apply()
    }

    /** 动态取色开关的当前值，之后每次改动再发一次。 */
    fun dynamicColorChanges(): Flow<Boolean> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == DYNAMIC_COLOR) trySend(dynamicColor())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        send(dynamicColor())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    /**
     * 允许 Hana 改自己的设置(见 core 的 SelfConfig):模型与 Key、删数据不在允许之列。
     * 默认关;开着的时候任务里才有 settings_list、settings_set 这两件工具。
     */
    fun selfConfig(): Boolean = prefs.getBoolean(SELF_CONFIG, false)

    fun setSelfConfig(on: Boolean) {
        prefs.edit().putBoolean(SELF_CONFIG, on).commit()
    }

    /** 悬浮胶囊:关闭、有任务时显示(默认)、一直显示。 */
    fun capsuleMode(): CapsuleMode = CapsuleMode.parse(prefs.getString(CAPSULE_MODE, null))

    fun setCapsuleMode(mode: CapsuleMode) {
        prefs.edit().putString(CAPSULE_MODE, mode.name).commit()
    }

    /** 胶囊开关的当前值,之后每次改动再发一次。 */
    fun capsuleModeChanges(): Flow<CapsuleMode> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            // 清空全部设置时 key 为 null
            if (key == null || key == CAPSULE_MODE) trySend(capsuleMode())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        send(capsuleMode())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    /** 阿里 MNN-Pocket 端侧神经核 (0.3B) 开关：默认关（仅在有需要时启用），优先采用极速纯规则与云端主模型。 */
    fun edgePocketEnabled(): Boolean = prefs.getBoolean(EDGE_POCKET_ENABLED, false)

    fun setEdgePocketEnabled(on: Boolean) {
        prefs.edit().putBoolean(EDGE_POCKET_ENABLED, on).apply()
    }

    /** 允许外部广播创建任务（如 Tasker、Termux、ADB 脚本等）; 默认关，防止外部恶意脚本循环轰炸。 */
    fun externalBroadcastEnabled(): Boolean = prefs.getBoolean(EXTERNAL_BROADCAST_ENABLED, false)

    fun setExternalBroadcastEnabled(on: Boolean) {
        prefs.edit().putBoolean(EXTERNAL_BROADCAST_ENABLED, on).apply()
    }

    /** 胶囊停在哪:左边还是右边、高度占可摆范围的比例;没拖过时在右上角。 */
    fun capsuleDock(): CapsuleDock = CapsuleDock(
        if (prefs.getString(CAPSULE_SIDE, null) == DockSide.Left.name) DockSide.Left else DockSide.Right,
        prefs.getFloat(CAPSULE_HEIGHT, 0f).coerceIn(0f, 1f),
    )

    fun setCapsuleDock(dock: CapsuleDock) {
        prefs.edit().putString(CAPSULE_SIDE, dock.side.name).putFloat(CAPSULE_HEIGHT, dock.fraction).apply()
    }

    /**
     * 展开的卡片停在哪:上边在可摆范围里的比例(见 [com.hana.agent.capsule.CardDocking.release]);没记过时最高的卡片在正中。
     * 以前按固定高的卡片记的比例正好就是它的上边比例,照样读。
     */
    fun capsuleCardFraction(): Float = prefs.getFloat(CAPSULE_CARD_HEIGHT, CardDocking.DEFAULT_FRACTION).coerceIn(0f, 1f)

    fun setCapsuleCardFraction(fraction: Float) {
        prefs.edit().putFloat(CAPSULE_CARD_HEIGHT, fraction.coerceIn(0f, 1f)).apply()
    }

    /** 实验性主动能力总开关：默认关闭（纯规则+预算+摘要模型）。 */
    fun proactiveEnabled(): Boolean = prefs.getBoolean(PROACTIVE_ENABLED, false)

    fun setProactiveEnabled(on: Boolean) {
        prefs.edit().putBoolean(PROACTIVE_ENABLED, on).apply()
    }

    /** 分级 Root 模式 - 辅助进程通过 su 启动开关：默认关闭。 */
    fun rootHelperEnabled(): Boolean = prefs.getBoolean(ROOT_HELPER_ENABLED, false)

    fun setRootHelperEnabled(on: Boolean) {
        prefs.edit().putBoolean(ROOT_HELPER_ENABLED, on).apply()
    }

    /** 分级 Root 模式 - Root Shell 命令执行开关：默认关闭。 */
    fun rootCommandEnabled(): Boolean = prefs.getBoolean(ROOT_COMMAND_ENABLED, false)

    fun setRootCommandEnabled(on: Boolean) {
        prefs.edit().putBoolean(ROOT_COMMAND_ENABLED, on).apply()
    }

    /** 用 Shizuku 权限启动内置助手(替代无线调试配对)：默认开启，检测到已授权的 Shizuku 即用。 */
    fun shizukuHelperEnabled(): Boolean = prefs.getBoolean(SHIZUKU_HELPER_ENABLED, true)

    fun setShizukuHelperEnabled(on: Boolean) {
        prefs.edit().putBoolean(SHIZUKU_HELPER_ENABLED, on).apply()
    }

    /** 端侧图标与屏幕语义切分 (Icon SoM) 开关：默认开启。 */
    fun edgeIconSomEnabled(): Boolean = prefs.getBoolean(EDGE_ICON_SOM_ENABLED, true)

    fun setEdgeIconSomEnabled(on: Boolean) {
        prefs.edit().putBoolean(EDGE_ICON_SOM_ENABLED, on).apply()
    }

    /** 紧凑动作 DSL 序列化开关：默认开启。 */
    fun compactDslEnabled(): Boolean = prefs.getBoolean(COMPACT_DSL_ENABLED, true)

    fun setCompactDslEnabled(on: Boolean) {
        prefs.edit().putBoolean(COMPACT_DSL_ENABLED, on).apply()
    }

    companion object {
        const val PREFS = "feature_flags"
        private const val SPEED_FLAGS = "speed_flags"
        /**
         * 提速开关默认值的升级,按先后各做一次(键记下做过没有):v2 打开分级读屏、连续操作、按需看图;
         * v3 打开经验回放(学习改看结局判定之后路线才记得下来);
         * v4 打开结构化工作记忆(StepSummary 沉淀事实便签，保记忆防失忆且抑制长步数 Token 膨胀)。
         */
        private val SPEED_UPGRADES: List<Pair<String, (SpeedFlags) -> SpeedFlags>> = listOf(
            "speed_defaults_applied_v2" to { f -> f.copy(inlineScreen = true, batchSteps = true, adaptiveVision = true, deepLinks = true, parallelTasks = true) },
            "speed_defaults_applied_v3" to { f -> f.copy(replay = true) },
            "speed_defaults_applied_v4" to { f -> f.copy(structuredCompaction = true) },
            "speed_defaults_applied_v5" to { f -> f.copy(adaptiveVision = true, inlineScreen = true, structuredCompaction = true) },
            "speed_defaults_applied_v6" to { f -> f.copy(fastPath = true) },
            "speed_defaults_applied_v7" to { f -> f.copy(deepLinks = true, batchSteps = true) },
        )
        private const val PARALLEL_MAX = "parallel_max"
        private const val EDGE_POCKET_ENABLED = "edge_pocket_enabled"
        const val EXTERNAL_BROADCAST_ENABLED = "external_broadcast_enabled"
        private const val RUN_IN_BACKGROUND = "run_in_background"
        private const val KEEP_SCREEN_ON = "keep_screen_on"
        private const val MUTE_TARGET = "mute_target"
        private const val PIP_TOUCH_ENABLED = "pip_touch_enabled"
        private const val OPERATING_PACE = "operating_pace"
        private const val SELF_CONFIG = "self_config"
        private const val THEME_MODE = "theme_mode"
        const val DYNAMIC_COLOR = "dynamic_color"
        private const val CAPSULE_MODE = "capsule_mode"
        private const val CAPSULE_SIDE = "capsule_side"
        private const val CAPSULE_HEIGHT = "capsule_height"
        private const val CAPSULE_CARD_HEIGHT = "capsule_card_height"
        const val PROACTIVE_ENABLED = "proactive_enabled"
        const val ROOT_HELPER_ENABLED = "root_helper_enabled"
        const val ROOT_COMMAND_ENABLED = "root_command_enabled"
        const val SHIZUKU_HELPER_ENABLED = "shizuku_helper_enabled"
        const val EDGE_ICON_SOM_ENABLED = "edge_icon_som_enabled"
        const val COMPACT_DSL_ENABLED = "compact_dsl_enabled"

        fun get(context: Context) = FeatureFlags(context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE))
    }
}
