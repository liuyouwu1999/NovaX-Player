package com.novax.app.data.diag

/**
 * 诊断导出的数据模型（2026-12-24「导出诊断日志」）。
 * 全部为普通 Kotlin 类型、零 Android 依赖：[NvDiagReport] 纯函数吃 [NvDiagSnapshot] 出文本，
 * JVM 单测直接喂假数据；Android 侧采集（DataStore / Room / 缓存目录 / 崩溃文件）在
 * [NvDiagCollector]。隐私红线：快照里就**不该出现**地址/路径/昵称/密钥——采集端只放计数、
 * 开关值、档位名进来；文本层再用白名单兜一道（两层防线，谁漏了另一层都还在）。
 */

/** 单条设置项的值（类型化；来自 DataStore 快照，采集端按实际类型装盒） */
sealed interface NvDiagPrefValue {
    /** 开关 */
    data class Bool(val v: Boolean) : NvDiagPrefValue

    /** 整数（int/long 统一；时间戳、档位、步长等，数值本身无隐私） */
    data class Num(val v: Long) : NvDiagPrefValue

    /** 浮点（倍速、步进等） */
    data class Dec(val v: Float) : NvDiagPrefValue

    /** 字符串：只有命中该键的已知档位集合才原样输出，否则 <other>（见 [NvDiagReport]） */
    data class Str(val v: String) : NvDiagPrefValue

    /** 字符串集合：内容可能带源相关标识，只导出条数 */
    data class StrSet(val count: Int) : NvDiagPrefValue
}

/** 单条设置项（key = DataStore 原始键名字符串；是否放行由 [NvDiagReport] 白名单裁决） */
data class NvDiagPref(val key: String, val value: NvDiagPrefValue)

/** 最近一次崩溃（2026-12-24 红线：只要类名 + 时间，message/堆栈可能带 URL/路径，绝不进快照） */
data class NvDiagLastCrash(
    /** 异常类名，如 java.lang.IllegalStateException */
    val exceptionClass: String,
    /** 崩溃时间（崩溃日志文件里 time= 行原值；缺失时采集端回退文件 mtime，格式 yyyy-MM-dd HH:mm:ss） */
    val time: String?,
)

/** 诊断快照：文本的全部原料，字段一一对应导出文本的段落 */
data class NvDiagSnapshot(
    val generatedAtMs: Long,
    // [app]
    val versionName: String,
    val versionCode: Long,
    val applicationId: String,
    val debugBuild: Boolean,
    // [device]
    val deviceModel: String,
    val androidRelease: String,
    val sdkInt: Int,
    // [settings]：采集端给**全部**键，白名单外的由报告层丢弃（含键名带 URL/源 id 的动态键）
    val settings: List<NvDiagPref>,
    // [stats]
    val sourceCounts: Map<com.novax.app.data.db.SourceType, Int>,
    val mediaItemCount: Int,
    val historyCount: Int,
    val favoriteCount: Int,
    val thumbCacheFiles: Int,
    val cacheBytes: Long,
    // [last_crash]：无崩溃记录 = null，该段整体不出现
    val lastCrash: NvDiagLastCrash?,
)

/**
 * 崩溃日志解析（纯函数，JVM 可测）：NvCrashLog 落盘格式 = 头部 `key=value`（source/time/
 * thread/app）+ 空行 + 堆栈。只提取 time= 与堆栈首行异常类名——堆栈 message 可能带 URL/
 * 文件路径（落盘前虽过通用掩码，导出层仍只取类名，双保险）。
 */
object NvDiagCrashParse {

    /** 头部键值行：限 NvCrashLog 的四个已知键名，防堆栈里偶发的 `x=y` 形态误判 */
    private val header = Regex("^(source|time|thread|app)=")

    /** 解不出类名时的占位（fail-closed，与 NvDiagReport 的掩码口径一致） */
    const val UNPARSED = "<unparsed>"

    /** 类名字形白名单：字母/数字/下划线/点/$——不像类名的一律 <unparsed>（fail-closed） */
    private val classNameShape = Regex("^[A-Za-z_\$][A-Za-z0-9_\$.]*\$")

    fun parse(crashText: String): NvDiagLastCrash? {
        var time: String? = null
        for (raw in crashText.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (header.containsMatchIn(line)) {
                if (line.startsWith("time=")) time = line.removePrefix("time=").trim().ifEmpty { null }
                continue
            }
            // 帧行 / 省略号（正常文件首条非头部行就是异常行；防异常行缺失时把帧类名当异常）
            if (line.startsWith("at ") || line.startsWith("...")) continue
            // 第一条既非头部又非帧行 = 堆栈首行（主异常）。正常形态 `java.lang.XxxException: message`，
            // message 可能被落盘掩码改写过——类名取冒号/空白前的首段，再做字形校验兜底
            var s = line
            if (s.startsWith("Caused by: ")) s = s.removePrefix("Caused by: ")
            val token = s.substringBefore(':').substringBefore(' ').trim()
            val cls = if (classNameShape.matches(token)) token else UNPARSED
            return NvDiagLastCrash(exceptionClass = cls, time = time)
        }
        return null // 只有头部没有堆栈（理论不可达）：宁缺勿错
    }
}
