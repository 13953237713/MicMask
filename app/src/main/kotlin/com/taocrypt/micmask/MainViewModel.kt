package com.taocrypt.micmask

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import micmask.core.RvcConfig
import micmask.core.Wav
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

data class UiState(
    val modelDir: String = "",
    val modelItems: List<ModelStore.Item> = emptyList(),
    val modelsReady: Boolean = false,

    // ---- 首次启动从 APK 内解包模型（全量包才有事做） ----
    val importing: Boolean = false,
    val importDone: Int = 0,
    val importTotal: Int = 0,
    val importName: String = "",
    val engineLoaded: Boolean = false,

    val loadingEngine: Boolean = false,
    val engineLog: String = "",

    val srcName: String? = null,
    val srcInfo: String? = null,

    val busy: Boolean = false,
    val stage: String = "",
    val progress: Float = 0f,

    val resultFile: File? = null,
    /** 文件变声：点开始变声后为 true（转换中+完成后保持，用于 file_result 推荐位）；换输入/失败时清掉 */
    val fileVcStarted: Boolean = false,
    val resultDisplay: String? = null,
    val resultSeconds: Float = 0f,
    val elapsedMs: Long = 0L,

    val error: String? = null,
    val toast: String? = null,

    // ---------------------------------------------------------------- 录音
    val recording: Boolean = false,
    val recElapsedMs: Long = 0L,
    /** 0..1 实时电平 */
    val recLevel: Float = 0f,
    /** 0..1 本次录音峰值电平，贴 1 说明可能削波 */
    val recPeakLevel: Float = 0f,
    val recSampleRate: Int = 0,
    /** 最近一次录音落盘的 wav（原始采样率） */
    val recFile: File? = null,
    val recSeconds: Float = 0f,
    val recCount: Int = 0,

    // ---------------------------------------------------------------- 合成（GPT-SoVITS）
    val ttsDir: String = "",
    val ttsModelItems: List<TtsAssetStore.Item> = emptyList(),
    val ttsReady: Boolean = false,
    val ttsMissing: List<String> = emptyList(),
    /** 已就绪的情绪参考特征（joy/sad/angry/calm 的子集） */
    val ttsRefsReady: List<String> = emptyList(),
    /** 当前选中的情绪 */
    val ttsEmotion: String = "calm",

    val ttsText: String = "",
    val ttsRefText: String = "",
    val ttsLang: String = "zh",
    val ttsSpeed: Float = 1.0f,
    val ttsTemperature: Float = 1.0f,
    val ttsTopK: Int = 15,
    val ttsTopP: Float = 1.0f,
    val ttsRepetition: Float = 1.35f,
    /** 选用的参考音频（未指定时用录音目录里最新的一条） */
    val ttsRefFile: File? = null,
    val ttsRefName: String? = null,

    val ttsBusy: Boolean = false,
    val ttsStage: String = "",
    val ttsProgress: Float = 0f,
    val ttsResultFile: File? = null,
    val ttsResultSeconds: Float = 0f,
    val ttsElapsedMs: Long = 0L,
    val ttsLog: String = "",

    /** 合成指标（对齐 PC 管线，便于 A/B） */
    val ttsArSteps: Int = 0,
    val ttsMsPerStep: Double = 0.0,
    val ttsRms: Float = 0f,

    /** 常用语音收藏（最多 10 条，LFU 淘汰）。合成耗时长，留一份便于复用。 */
    val library: List<TtsLibrary.Entry> = emptyList(),

    // 参数
    val pitchShift: Float = 0f,
    val indexRate: Float = 0.3f,
    val protect: Float = 0.33f,
    val sid: Int = 0,
    val overlap: Int = 64,
    val useIndex: Boolean = true,
    /** 0 = 跟随 ORT 默认线程数（与 PC 基准一致；显式设值会改变 INT8 图的数值，见 VcEngine.load 注释） */
    val threads: Int = 0,

    // ---------------- QQ 语音代发 ----------------
    /** 总开关：允许在 QQ 录音时自动外放语音 */
    val qqAutoSend: Boolean = false,
    /** 无障碍服务是否已在系统设置里开启（开启只能在设置里手动做） */
    val qqWatchEnabled: Boolean = false,
    /** 当前待发送的语音文件名（null = 还没有） */
    val qqPendingName: String? = null,
    /** 是否正在外放 */
    val qqPlaying: Boolean = false,
    /** 音频路由：耳机（已证伪）还是手机外放（默认，唯一可行） */
    val qqHeadsetMode: Boolean = false,
    /** 悬浮小窗是否已开启（服务在跑） */
    val qqFloating: Boolean = false,
    /** 当前是否插着/连着耳机 */
    val qqHeadsetOn: Boolean = false,
    /** 当前耳机名 */
    val qqHeadsetName: String = "",
    /** 实际输出设备名（排查用） */
    val qqLastOutput: String = "",
    /** 上次播放是否因为连着耳机而没真正外放（QQ 会录成静音） */
    val qqBlockedByHeadset: Boolean = false,
    /** 测试版：Shizuku 注入模式（不外放，直接接管目标 App 麦克风） */
    val qqInjectMode: Boolean = false,
    val qqSelfTesting: Boolean = false,
    val liveOn: Boolean = false,
    val liveSemis: Float = 0f,
    val liveAi: Boolean = true,
    /** true=通话模式（系统回声消除+降噪，外放不串音）；false=原始麦克风（音质优先，建议戴耳机） */
    val liveAec: Boolean = true,
    /** 本机性能测试结果（空=还没测） */
    val liveBench: String = "",
    /** 文件变声页：正在读取/解码选中的音频（显示在输入卡片里），值为文件名 */
    val srcLoading: String? = null,
    /** 热切换音色时 shell 引擎当前阶段（显示在音色列表项上），空=没在切换 */
    val voiceStage: String = "",
    /** 变声中热切换音色：新音色还没真正生效前记在这里，状态行仍显示旧音色 */
    val voicePending: String = "",
    val liveVoices: List<String> = emptyList(),
    /** 置顶的本地音色 */
    val voicePins: Set<String> = emptySet(),
    /** 关闭的音效包（不在悬浮窗显示） */
    val packsOff: Set<String> = emptySet(),
    val liveVoice: String = "",
    val liveBenching: Boolean = false,
    /** 性能测试结束弹窗内容（null = 不弹） */
    val benchDialog: String? = null,
    /** 缺基础模型（HuBERT/RMVPE）提示弹窗：只导入了自己的音色、没从仓库下过任何音色时出现（alpha.7） */
    val baseMissDialog: Boolean = false,
    val logMsg: String = "",
    val liveMsg: String = "",
    /** 状态行性能摘要与展开明细（实时 AI 变声中） */
    val livePerf: String = "",
    val livePerfDetail: String = "",
    val qqSelfTest: String = "",
    /** 注入目标包名 */
    val qqInjectTarget: String = com.taocrypt.micmask.inject.MicInjector.DEFAULT_TARGET,
    /** Shizuku 状态文字 */
    val qqShizuku: String = "",
    /** 注入最近状态 */
    val qqInjectMsg: String = "",

    // ---------------- v2：在线模型仓库 ----------------
    val repoUrl: String = "",
    /** 多个模型仓库（按顺序合并，同名音色/文件以靠前的仓库为准），含备注名与开关 */
    val repos: List<RepoEntry> = emptyList(),
    val repoModels: List<com.taocrypt.micmask.repo.ModelRepo.RModel> = emptyList(),
    val repoLoading: Boolean = false,
    val repoMsg: String = "",
    /** 最近一次获取模型仓库成功（含部分仓库失败、仓库为空）；加载中/全部失败/未配置为 false（alpha92 repo_list 推荐位用） */
    val repoOk: Boolean = false,
    /** AI 页模型仓库分类 tab：female / male / other */
    val repoTab: String = "female",
    /** AI 页模型仓库：搜索词、只看某个仓库（地址，空 = 全部） */
    val repoQuery: String = "",
    val repoFilter: String = "",
    /** 正在下载的音色 id（null=空闲） */
    val dlId: String? = null,
    val dlProgress: Float = 0f,
    val dlName: String = "",
    /** 外放模式：没有 Shizuku 授权时，变声与语音包改为扬声器外放，声卡禁用 */
    val speakerMode: Boolean = false,
    /** 用户选了普通模式（不走 Shizuku） */
    val forceNormal: Boolean = false,
    /** 运行模式选了 ROOT（不经 Shizuku，su 执行） */
    val rootMode: Boolean = false,
    /** 系统权限模式生效中（App 已是 priv-app 且用户选了它） */
    val privMode: Boolean = false,
    /** App 自身已被授予 MODIFY_AUDIO_ROUTING（装了系统权限模块）；为 false 时界面不显示系统权限模式 */
    val privAvail: Boolean = false,
    /** 进程内供音（模块 Zygisk 部分）可用：MICMASK_ZYGISK 环境变量 + /dev/micmask 共享通道 */
    val zygAvail: Boolean = false,
    /** 用户开启了进程内供音 */
    val zygMode: Boolean = false,
    /** 进程内供音的目标应用白名单 */
    val zygTargets: Set<String> = emptySet(),
    /** round10：分享进来的普通音频，等用户选「文件变声 / 加入音效包」 */
    val shareAudioAsk: List<Uri> = emptyList(),
    /** round10：白名单里正在运行、加入白名单前就已启动的应用（需重启才生效） */
    val zygRestart: List<String> = emptyList(),
    /** 录播（外放模式）：转换中 / 进度 / 结果 */
    val clipBusy: Boolean = false,
    val clipStage: String = "",
    val clipProgress: Float = 0f,
    val clipFile: File? = null,
    val clipSeconds: Float = 0f,
    /** 仓库里 TTS 文件总大小（0=仓库没有 TTS） */
    val repoTtsSize: Long = 0L,
    /** 合成参数页面的高级参数展开 */
    val ttsAdvanced: Boolean = false,
    /** 耳返 / 实时试听 */
    val liveMonitor: Boolean = false,
    /** 效果链参数（FxChain.P_*）与当前预设名 */
    val fx: List<Float> = com.taocrypt.micmask.inject.FxChain.neutral().toList(),
    val fxPreset: String = "原声",
    /** 0=AI 1=音调 2=声卡：三种模式各自独立（音调、效果参数互不影响） */
    val liveMode: Int = 0,
    val pitchSemis: Float = 0f,
    val aiSemis: Float = 0f,
    /** 输出音量增益 dB（实时变声），AI / 普通各一份 */
    val aiGain: Float = 0f,
    val pitchGain: Float = 0f,
    /** AI 实时高级：档位 0 自动/1 标准/2 省电、静音门限 dB、特征/合成线程 */
    val aiTier: Int = 0,
    val aiGate: Float = LiveRvc.GATE_DB,
    val aiFeatTh: Int = 3,
    val aiSynTh: Int = 4,
    val liveFloat: Boolean = false,
    val fxCard: List<Float> = com.taocrypt.micmask.inject.FxChain.neutral().toList(),
    val fxCardPreset: String = "原声",
    /** 用户自存预设：mode(1/2) → 列表 */
    val userPresets: Map<Int, List<UserPreset>> = emptyMap(),
    /** 录制预览倒计时（秒，0=空闲） */
    val previewLeft: Int = 0,
    /** 录制预览阶段：0 空闲 1 录制中 2 转换中（等变声尾巴） 3 播放中；previewLeft 在 3 时是剩余秒数 */
    val previewPhase: Int = 0,
    /** 变声页当前显示 0=AI 1=音调 */
    val voiceTab: Int = 0,
    // ---------------- 语音包 ----------------
    val sounds: List<SoundBoard.Sound> = emptyList(),
    val repoSounds: List<com.taocrypt.micmask.repo.ModelRepo.RSound> = emptyList(),
    /** 正在播放的素材 id */
    val sfxPlaying: String? = null,
    val sfxGain: Float = 0.8f,
    val sfxLoop: Boolean = false,
    /** 送音时同时外放（本机扬声器 / 当前输出）：音效包、本地音频各一个开关，默认关 */
    val sfxMonFx: Boolean = false,
    val sfxMonLocal: Boolean = false,
    /** 导入/下载中提示（空=空闲） */
    val sfxBusy: String = "",
    /** 语音页分类 0=效果包 1=本地音频 */
    val sfxTab: Int = 0,
    /** 音效多选：null = 未在多选 */
    val sfxSel: Set<String>? = null,
    /** 多选条点「重命名」→ 对应分组的卡片弹编辑框 */
    val sfxRename: String? = null,
    /** 页面内试听中的素材 id（走扬声器） */
    val sfxPreview: String? = null,
    /** 预设/效果包 卡片网格（true）或列表 */
    val gridLayout: Boolean = true,
)

private typealias FxChain = com.taocrypt.micmask.inject.FxChain
const val GAIN_MIN = -24f
const val GAIN_MAX = 24f

class MainViewModel(app: Application) : AndroidViewModel(app) {

    companion object {
        /** phone15：音色导出包里的说明文件名 */
        const val VOICE_MANIFEST = "micmask-voice.json"
        /** 文件变声最长时长（秒）：整段推理内存随时长涨，超了解码前就拦 */
        const val MAX_FILE_SEC = 600
        /** round10 分享分流：模型文件（与原模型导入识别的一致）/ 普通音频 / 其它已知非音频后缀 */
        val SHARE_MODEL_EXT = setOf("onnx", "zip", "index", "bin", "pth")
        val SHARE_AUDIO_EXT = setOf("mp3", "wav", "m4a", "ogg", "oga", "opus", "flac", "aac", "amr", "wma", "3gp", "3ga", "mp4", "webm", "mka", "aif", "aiff", "caf", "slk", "silk")
        val SHARE_KNOWN_OTHER = setOf("txt", "json", "pdf", "apk", "jpg", "jpeg", "png", "gif", "webp", "doc", "docx", "7z", "rar")
        /** 结果历史保留条数（App 内副本，LRU） */
        const val MAX_RESULTS = 30
        @Volatile var current: MainViewModel? = null
        /** 不内置任何模型仓库：用户在设置里填自己有权使用的仓库 */
        const val DEFAULT_REPO = ""
        /** 仓库列表：新键 repos（JSON），没有就沿用 alpha41 的 repoUrls 或更早的单个 repoUrl */
        fun loadRepos(ctx: android.content.Context): List<RepoEntry> {
            val sp = Prefs.main(ctx)
            sp.getString("repos", null)?.let { js -> runCatching {
                val a = org.json.JSONArray(js)
                return (0 until a.length()).map { a.getJSONObject(it) }
                    .map { RepoEntry(it.optString("url"), it.optString("name"), it.optBoolean("on", true)) }.filter { it.url.isNotBlank() }
            } }
            val l = sp.getString("repoUrls", null)?.split('\n') ?: listOf(sp.getString("repoUrl", null).orEmpty())
            return l.map { it.trim() }.filter { it.isNotEmpty() }.distinct().map { RepoEntry(it) }
        }
        /**
         * 无障碍**自动**触发时的外放时长（秒）。
         *
         * 手动操作一律「点一次播一次」（[playPendingNow]），不用这个值。
         * 只有无障碍自动触发时才需要它：那时用户可能还没切到 QQ，
         * 得让声音多留一会儿才来得及按住说话。
         */
        const val QQ_LOOP_SEC = 12
    }

    private val ctx: Context get() = getApplication()

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var engine: VcEngine? = null
    private var ttsEngine: TtsEngine? = null
    private var pendingSrc: Uri? = null
    private var pending16k: FloatArray? = null
        set(v) { field = v; _srcWave.value = v?.let { AudioIo.waveOf(it) } }
    /** 文件变声输入的波形缩略图 */
    private val _srcWave = MutableStateFlow<FloatArray?>(null)
    val srcWave: StateFlow<FloatArray?> = _srcWave.asStateFlow()

    private val recorder = Recorder(app)

    private val prefs = Prefs.main(ctx)

    init {
        // 传音：接收端注入沿用实时变声的目标应用与录音源
        com.taocrypt.micmask.link.LinkHub.init(ctx)
        com.taocrypt.micmask.link.LinkHub.vcEngineFactory = { linkVcEngine() }
        // 第 6 轮：节点「降噪跟随本机」；请求方把本机声纹门限交给节点
        com.taocrypt.micmask.link.LinkHub.localDenoise = { aiDnIn() }
        com.taocrypt.micmask.link.LinkHub.vcVoiceprint = {
            val d = if (vpOn()) Voiceprint.load(ctx) else null
            d?.let { com.taocrypt.micmask.link.MmVcVp(true, vpThr(), it.emb) }
        }
        com.taocrypt.micmask.link.LinkHub.targetProvider = {
            liveTarget() to (if (_state.value.liveAec) android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION else android.media.MediaRecorder.AudioSource.MIC)
        }
        // 开始实时变声时引擎会测速/读缓存，把结果记到当前音色上（自动降档的临时结果不记）
        com.taocrypt.micmask.inject.MicInjector.onBench = { r ->
            val v = _state.value.liveVoice
            // 「声码器准备中」是热切换音色后的临时摘要（ORT 整图先出声），等 NEON/NPU 换上后的最终摘要再记
            if (v.isNotEmpty() && !r.contains("自动") && !r.contains("准备中") && _state.value.voicePending.isEmpty()) {
                ctx.getSharedPreferences("live", 0).edit().putString("bench_$v", r).apply()
                _state.value = _state.value.copy(liveBench = r)
            }
        }
        // round7 R1：注入进程报推理加载卡住 → 重启注入进程并重新开始 AI 变声（只自动重来一次，连续卡住就停下提示）
        com.taocrypt.micmask.inject.MicInjector.onEngineStuck = {
            if (_state.value.liveOn && _state.value.liveAi) {
                val again = System.currentTimeMillis() - lastStuckMs < 120_000L
                lastStuckMs = System.currentTimeMillis()
                L.w("UI 推理加载卡住：重启注入进程${if (again) "（2 分钟内第二次，不再自动重开变声）" else "并重新开始变声"}")
                _state.value = _state.value.copy(liveOn = false, liveMsg = tr("推理卡住，正在重启注入服务…"))
                Thread {
                    com.taocrypt.micmask.inject.MicInjector.recycleStuck(ctx, "推理加载卡住，App 自动重启注入进程")
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        LiveService.stop(ctx)
                        if (!again && !_state.value.liveOn) toggleLive()
                        else _state.value = _state.value.copy(liveMsg = tr("推理多次卡住，已停止：请在设置里「停止注入」后重试，并导出日志反馈"))
                    }
                }.start()
            }
        }
        // round7 N14：模型文件损坏（ORT 解析失败）→ 本机这份改名 .bad，基础模型弹「缺基础模型」引导重新下载
        com.taocrypt.micmask.inject.MicInjector.onModelCorrupt = { name ->
            val f = ModelStore.locate(ctx, name)
            val ok = f?.let { runCatching { it.renameTo(File(it.path + ".bad")) }.getOrDefault(false) } ?: false
            L.w("UI 模型文件损坏：$name ${if (f == null) "（本机找不到这个文件）" else if (ok) "已改名 ${f.name}.bad" else "改名失败"}")
            val base = name == ModelStore.HUBERT || name == ModelStore.RMVPE
            _state.value = _state.value.copy(toast = tr("模型文件损坏：{0}，请从模型仓库重新下载", name), baseMissDialog = base || _state.value.baseMissDialog)
            runCatching { refreshModels() }
        }
        com.taocrypt.micmask.inject.MicInjector.forceNormal = prefs.getBoolean("force_normal", false)
        com.taocrypt.micmask.inject.MicInjector.rootMode = prefs.getBoolean("root_mode", false)
        val privAvail = com.taocrypt.micmask.inject.MicInjector.privGranted(ctx)
        if (privAvail) {
            // 第一次检测到系统权限（刚刷模块）且没选普通模式：自动切到系统权限模式；之后以用户选择为准
            if (!prefs.contains("priv_mode") && !com.taocrypt.micmask.inject.MicInjector.forceNormal) {
                prefs.edit().putBoolean("priv_mode", true).apply()
                L.i("检测到系统权限（MODIFY_AUDIO_ROUTING 已授予），自动启用系统权限模式")
            }
            com.taocrypt.micmask.inject.MicInjector.privMode = prefs.getBoolean("priv_mode", false) && !com.taocrypt.micmask.inject.MicInjector.forceNormal
        }
        if (com.taocrypt.micmask.inject.MicInjector.rootMode && !com.taocrypt.micmask.inject.MicInjector.forceNormal && !com.taocrypt.micmask.inject.MicInjector.privMode)
            Thread { com.taocrypt.micmask.inject.MicInjector.checkRoot(); android.os.Handler(android.os.Looper.getMainLooper()).post { refreshInjectState() } }.start()
        // 进程内供音（模块 Zygisk 部分）：第一次检测到可用自动开启（白名单默认空，选了目标应用才真正生效）；之后以用户选择为准
        val zygAvail = com.taocrypt.micmask.inject.MicInjector.zygAvailable()
        if (zygAvail && !prefs.contains("zyg_mode")) {
            prefs.edit().putBoolean("zyg_mode", true).apply()
            L.i("检测到 MicMask 模块的进程内供音（Zygisk ${com.taocrypt.micmask.inject.MicInjector.zygiskVersion()}），自动开启；选择目标应用后生效")
        }
        com.taocrypt.micmask.inject.MicInjector.zygMode = prefs.getBoolean("zyg_mode", false)
        com.taocrypt.micmask.inject.MicInjector.zygTargets = prefs.getStringSet("zyg_targets", emptySet())?.toSet() ?: emptySet()
        com.taocrypt.micmask.inject.MicInjector.zygModuleMismatch?.let { L.w("MicMask 模块：$it（status: ${com.taocrypt.micmask.inject.ShmSink.status().replace('\n', ' ')}）") }
        if (com.taocrypt.micmask.inject.MicInjector.zygMode && !zygAvail) L.w("进程内供音已开启但不可用：${com.taocrypt.micmask.inject.MicInjector.zygUnavailableWhy()}，变声时回退 AudioPolicy 注入")
        if (zygAvail) Thread { com.taocrypt.micmask.inject.MicInjector.pushZygTargets()?.let { L.w("进程内供音：同步白名单失败：$it") } }.start()
        // round11：旧版选的白名单没有「加入时刻」→ 记为 0（时刻未知，按已生效处理，不提示重启；只有之后新加入且未接入的目标才提示）
        run { val m = zygAddedAt(); val miss = com.taocrypt.micmask.inject.MicInjector.zygTargets - m.keys; if (miss.isNotEmpty()) { miss.forEach { m[it] = 0L }; saveZygAddedAt(m) } }
        _state.value = _state.value.copy(zygAvail = zygAvail, zygMode = com.taocrypt.micmask.inject.MicInjector.zygMode, zygTargets = com.taocrypt.micmask.inject.MicInjector.zygTargets)
        // round11：开着进程内供音、模块却与 App 不一致 → 启动时提示一次
        if (com.taocrypt.micmask.inject.MicInjector.zygMode) com.taocrypt.micmask.inject.MicInjector.zygModuleMismatch?.let { _state.value = _state.value.copy(toast = it) }
        com.taocrypt.micmask.inject.MicInjector.recCompat = prefs.getBoolean("rec_compat", false)
        com.taocrypt.micmask.inject.MicInjector.loadScope(prefs)
        // exitstuck：上一个 App 进程（被一键清理 / 强停）留下的注入进程是孤儿，启动时检查并清理
        com.taocrypt.micmask.inject.MicInjector.startupSweep(ctx)
        _state.value = _state.value.copy(forceNormal = com.taocrypt.micmask.inject.MicInjector.forceNormal, rootMode = com.taocrypt.micmask.inject.MicInjector.rootMode,
            privMode = com.taocrypt.micmask.inject.MicInjector.privMode, privAvail = privAvail)
        // Toast 由 ViewModel 直接用系统 Toast 弹出：App 在后台（悬浮窗操作）时也能看到
        viewModelScope.launch {
            _state.collect { st -> st.toast?.let { msg ->
                android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
                _state.value = _state.value.copy(toast = null)
            } }
        }
        _state.value = _state.value.copy(liveAec = ctx.getSharedPreferences("live", 0).getBoolean("aec", true), liveBench = "",
            repos = loadRepos(ctx), repoUrl = loadRepos(ctx).firstOrNull { it.on }?.url ?: DEFAULT_REPO)
        refreshVoices()
        migrateRoutingOnce()
        runCatching { restoreLiveFloat() }
        // 旧的独立悬浮球（FloatingPlayService）已并入变声悬浮窗：升级后若还开着就关掉
        runCatching { if (FloatingPlayService.running) FloatingPlayService.toggle(ctx, false) }

        val s = _state.value
        _state.value = s.copy(
            pitchShift = readPitchPref(),
            indexRate = prefs.getFloat("indexRate", 0.3f),
            protect = prefs.getFloat("protect", 0.33f),
            sid = prefs.getInt("sid", 0),
            overlap = prefs.getInt("overlap", 64),
            useIndex = prefs.getBoolean("useIndex", true),
            threads = prefs.getInt("threads", 0),
            ttsLang = prefs.getString("ttsLang", "zh") ?: "zh",
            ttsSpeed = prefs.getFloat("ttsSpeed", 1.0f),
            ttsTemperature = prefs.getFloat("ttsTemperature", 1.0f),
            ttsTopK = prefs.getInt("ttsTopK", 15),
            ttsTopP = prefs.getFloat("ttsTopP", 1.0f),
            ttsRepetition = prefs.getFloat("ttsRepetition", 1.35f),
            qqAutoSend = prefs.getBoolean("qqAutoSend", false),
            // 默认外放：耳机通路已实测证伪（耳机麦收不到喇叭声）
            qqHeadsetMode = prefs.getBoolean("qqHeadsetMode", false),
        )
        // bind() 会先从 qq_pending.txt 恢复「上次待发送的语音」，
        // 再用 prefs 里的开关覆盖 armed（prefs 是开关的唯一真源）。
        VoiceSender.bind(ctx)
        VoiceSender.setArmedState(_state.value.qqAutoSend)
        // bind() 可能从磁盘恢复了上次合成的待发语音 → 同步进 UI，
        // 否则界面会显示「还没有待发送语音」但内部其实有（按钮点了没反应）。
        _state.value = _state.value.copy(qqPendingName = VoiceSender.pendingFile?.name)
        // ⚠️ 必须订阅播放状态：循环播放是 Handler 定时自动停的，
        // 不回调的话 UI 会一直停在「正在外放中」，「开始代发」按钮也就一直点不动。
        VoiceSender.injectTarget = prefs.getString("qqInjectTarget", null)
            ?: com.taocrypt.micmask.inject.MicInjector.DEFAULT_TARGET
        VoiceSender.applyRoute(
            if (prefs.getBoolean("qqInjectMode", false)) VoiceSender.Route.INJECT
            else if (prefs.getBoolean("qqHeadsetMode", false)) VoiceSender.Route.HEADSET
            else VoiceSender.Route.SPEAKER
        )
        _state.value = _state.value.copy(
            qqInjectMode = prefs.getBoolean("qqInjectMode", false),
            qqInjectTarget = VoiceSender.injectTarget,
        )
        refreshInjectState()
        _state.value = _state.value.copy(qqFloating = FloatingPlayService.running)
        refreshHeadsetState()
        VoiceSender.onState = { st ->
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
                _state.value = _state.value.copy(
                    qqPlaying = st == VoiceSender.State.PLAYING,
                    qqPendingName = VoiceSender.pendingFile?.name,
                    // 播放开始/结束时再读一次设备名：getRoutedDevice() 是异步解析的，
                    // 同步读会拿到「未知」。
                    qqLastOutput = VoiceSender.lastOutputName,
                    qqBlockedByHeadset = VoiceSender.lastBlockedByHeadset,
                    qqHeadsetOn = VoiceSender.hasHeadset(ctx),
                    qqHeadsetName = VoiceSender.headsetName(ctx),
                    qqInjectMsg = VoiceSender.injectMessage,
                )
            }
        }
        refreshModels()
        refreshTtsModels()
        refreshLibrary()
        // 全量包：首次启动把 APK 里的模型解包到工作目录，用户装完即用。
        // 轻量包 assets 里没有 models/，这里会立刻返回。
        startAutoImport()
        restoreLastRecording()
        autoRunIfRequested()
        loopTestIfRequested()
        ttsAutoRunIfRequested()
        viewModelScope.launch {
            recorder.state.collect { r ->
                _state.value = _state.value.copy(
                    recording = r.recording,
                    recElapsedMs = r.elapsedMs,
                    recLevel = r.level,
                    recPeakLevel = r.peakLevel,
                    recSampleRate = r.sampleRate,
                )
            }
        }
    }

    /**
     * 一次性路由迁移（版本 2）。
     *
     * 背景：v1 的默认路由是 `qqHeadsetMode = true`（"耳机当虚拟麦"），
     * 但那条路后来被实测**证伪**（耳机麦收不到喇叭声 → QQ 录成静音）。
     * 而 `getBoolean(key, false)` 遇到已存在的 key 会直接读旧值 `true`，
     * 于是**老用户升级后仍然停在已废弃的耳机模式上**，表现为"QQ 里什么声音都没有"。
     *
     * 这里做一次硬迁移：只在首次跑到 v2 时把路由重置为外放。
     * 之后用户手动改回耳机也尊重（但会在 UI 上看到"此模式 QQ 会录成静音"的警告）。
     */
    private fun migrateRoutingOnce() {
        val v = prefs.getInt("routeMigrated", 0)
        if (v >= 2) return
        prefs.edit()
            .putBoolean("qqHeadsetMode", false)
            .putInt("routeMigrated", 2)
            .apply()
        L.i("路由迁移 v1->v2：qqHeadsetMode 强制置为 false（外放），原值=$v")
    }

    // ------------------------------------------------ 首次启动自动导入模型

    /**
     * 把 APK 里打包的模型解包到外部私有目录。
     *
     * 放在后台 IO 线程 —— 910 MB 的拷贝，UI 线程会直接 ANR。
     * 已存在且大小一致的文件会跳过，所以第二次启动是一瞬间的事。
     */
    private fun startAutoImport() {
        if (!ModelStore.hasBundledModels(ctx) && !TtsAssetStore.hasBundledModels(ctx)) return
        if (_state.value.importing) return

        viewModelScope.launch {
            _state.value = _state.value.copy(importing = true, importDone = 0,
                importTotal = 0, importName = tr("正在准备…"))
            val copied = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val n1 = ModelStore.ensureExtractedFromAssets(ctx) { d, t, n ->
                        _state.value = _state.value.copy(
                            importDone = d, importTotal = t, importName = n)
                    }
                    val n2 = TtsAssetStore.ensureExtractedFromAssets(ctx) { d, t, n ->
                        _state.value = _state.value.copy(
                            importDone = d, importTotal = t, importName = n)
                    }
                    n1 + n2
                }.getOrElse { t ->
                    L.w("自动导入模型失败：${t.message}")
                    -1
                }
            }
            L.i("自动导入完成：copied=$copied")
            _state.value = _state.value.copy(importing = false, importName = "")
            refreshModels()
            refreshTtsModels()
            if (copied > 0) {
                _state.value = _state.value.copy(toast = tr("模型已自动导入完成（{0} 个文件）", copied))
            } else if (copied < 0) {
                _state.value = _state.value.copy(error = tr("模型自动导入失败，请检查存储空间后重试"))
            }
        }
    }

    /**
     * 从手机里选模型导入：可以选模型 zip 包，也可以直接多选那几个 .onnx/.bin。
     * 只认 ModelStore 里的四个文件名，写到内部私有目录（先写 .part 再改名）。
     */
    private var compat = 0
    private val importAliases = java.util.concurrent.ConcurrentHashMap<String, String>()
    private var compatErr: String? = null
    private var pthOk = 0
    private var idxOk = 0
    fun importModelFiles(uris: List<Uri>) {
        if (uris.isEmpty() || _state.value.importing) return
        val known0 = (ModelStore.required + ModelStore.optional).toSet()
        // phone15：音色的检索索引（<音色>_stream_index.bin）也认，导出包里带着它（以前只能经 .index 转换得到）
        val known = object : AbstractSet<String>() { override val size get() = known0.size; override fun iterator() = known0.iterator(); override fun contains(element: String) = element in known0 || ModelStore.VOICE_RE.matches(element) || ModelStore.INDEX_RE.matches(element) }
        // 浏览器/网盘重复下载会把文件改名成「hubert_dyn8 (1).onnx」「rmvpe_q8-1.onnx」等，按基础文件名认回来
        val dupSuffix = Regex("""(?:\s*[（(]\d{1,3}[)）]|[-_ ]\d{1,3}|\s+copy)$""", RegexOption.IGNORE_CASE)
        fun canon(name: String): String {
            if (name in known) return name
            val ext = name.substringAfterLast('.', "")
            val stem = name.substringBeforeLast('.')
            val cand = (stem.replace(dupSuffix, "") + if (ext.isEmpty()) "" else ".$ext").trim()
            return known0.firstOrNull { it.equals(cand, ignoreCase = true) || it.equals(name, ignoreCase = true) }
                ?.also { if (it != name) L.i("导入：$name 按 $it 识别") } ?: name
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(importing = true, importDone = 0,
                importTotal = known.size, importName = tr("正在读取…"))
            val result = kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching {
                    val dir = ModelStore.internalDir(ctx).also { it.mkdirs() }
                    var n = 0
                    compat = 0; compatErr = null; pthOk = 0; idxOk = 0; importAliases.clear()
                    val pthVids = ArrayList<String>(); val indexUris = ArrayList<Pair<Uri, String>>(); var pthTried = 0
                    fun save(name: String, input: java.io.InputStream) {
                        _state.value = _state.value.copy(importName = name)
                        val tmp = File(dir, "$name.part")
                        tmp.outputStream().use { input.copyTo(it, 1 shl 20) }
                        // round7 N14：手动导入以前只按文件名认、不校验（一加 PLK110 导入了半截的 hubert_dyn8.onnx，之后每次 INVALID_PROTOBUF）
                        if (name.endsWith(".onnx", true)) ModelCheck.onnxProblem(tmp)?.let { why ->
                            val len = tmp.length(); tmp.delete()
                            L.w("导入：$name 文件不完整或已损坏（$why，$len 字节），已丢弃")
                            throw java.io.IOException(tr("{0} 文件不完整或已损坏，请从模型仓库重新下载", name))
                        }
                        val dst = File(dir, name)
                        dst.delete()
                        if (!tmp.renameTo(dst)) throw java.io.IOException(tr("改名失败：{0}", name))
                        ModelStore.externalDir(ctx).let { File(it, name).delete() }
                        n++
                        _state.value = _state.value.copy(importDone = n)
                    }
                    for (u in uris) {
                        val disp = queryName(u) ?: u.lastPathSegment.orEmpty()
                        val base = canon(disp.substringAfterLast('/'))
                        if (base.lowercase().endsWith(".zip")) {
                            ctx.contentResolver.openInputStream(u)!!.use { raw ->
                                java.util.zip.ZipInputStream(raw.buffered(1 shl 20)).use { z ->
                                    while (true) {
                                        val e = z.nextEntry ?: break
                                        val en = canon(e.name.substringAfterLast('/'))
                                        if (!e.isDirectory && en == VOICE_MANIFEST) {
                                            // phone15：音色导出包的说明文件 → 记下显示名，导入完套上（本机已起过名的不覆盖）
                                            runCatching {
                                                val j = org.json.JSONObject(String(z.readBytes().let { b -> if (b.size > 65536) b.copyOf(65536) else b }, Charsets.UTF_8))
                                                val vid = j.optString("voice"); val nm = j.optString("name")
                                                if (vid.isNotBlank() && nm.isNotBlank()) importAliases[vid] = nm
                                            }
                                        } else if (!e.isDirectory && en in known) save(en, z)
                                    }
                                }
                            }
                        } else if (base in known) {
                            ctx.contentResolver.openInputStream(u)!!.use { save(base, it) }
                        } else if (base.lowercase().endsWith(".onnx")) {
                            // 兼容模式：w-okada voice-changer 导出的 RVC ONNX，先落盘检查再改名成 <音色>_stream_compat.onnx
                            val tmp = File(dir, "compat_import.part")
                            _state.value = _state.value.copy(importName = base)
                            ctx.contentResolver.openInputStream(u)!!.use { i -> tmp.outputStream().use { i.copyTo(it, 1 shl 20) } }
                            val why = ModelStore.checkCompatOnnx(tmp)
                            if (why != null) { tmp.delete(); L.w("兼容导入 $base 失败：$why"); compatErr = "$base：$why"; continue }
                            val vid = base.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}-]+"), "_").replace("_stream", "").trim('_').ifEmpty { "compat" }
                            val dst = File(dir, "${vid}_stream_compat.onnx")
                            dst.delete()
                            if (!tmp.renameTo(dst)) throw java.io.IOException(tr("改名失败：{0}", dst.name))
                            L.i("兼容模式导入 $base → ${dst.name}")
                            n++; compat++
                            _state.value = _state.value.copy(importDone = n)
                        } else if (base.lowercase().endsWith(".pth")) {
                            // 手机直接导入 RVC .pth：模板 + 权重配方 + 校准量化（PthConvert），生成标准档/省电档两个流式模型
                            pthTried++
                            val why = runCatching { PthConvert.run(ctx, u, base) { s -> _state.value = _state.value.copy(importName = "$base · $s") } }
                                .fold({ n += 2; pthOk++; pthVids += it; _state.value = _state.value.copy(importDone = n); null }, { L.e("pth 导入 $base 失败", it); it.message ?: it.toString() })
                            if (why != null) compatErr = "$base：$why"
                        } else if (base.lowercase().endsWith(".index")) {
                            indexUris += u to base   // 等 .pth 都转完再配对音色
                        } else {
                            L.w("跳过不认识的文件：$base")
                        }
                    }
                    for ((u, base) in indexUris) {
                        if (pthTried > 0 && pthVids.isEmpty()) continue   // 同批的 .pth 失败了，索引不要挂到别的音色上；错误已由 .pth 报出
                        val v = IndexConvert.pickVoice(ctx, base, pthVids)
                        if (v == null) { compatErr = listOfNotNull(compatErr, tr("{0}：不知道属于哪个音色，请和 .pth 一起导入，或把文件名改成含音色名", base)).joinToString("；"); continue }
                        _state.value = _state.value.copy(importName = tr("{0} · 转换检索索引", base))
                        runCatching { IndexConvert.run(ctx, u, v) }
                            .onSuccess { n++; idxOk++; _state.value = _state.value.copy(importDone = n) }
                            .onFailure { L.e("index 导入 $base 失败", it); compatErr = listOfNotNull(compatErr, "$base：${it.message}").joinToString("；") }
                    }
                    n
                }
            }
            _state.value = _state.value.copy(importing = false, importName = "")
            for ((vid, nm) in importAliases) if (vid in ModelStore.voices(ctx) && ctx.getSharedPreferences("live", 0).getString("alias_$vid", null).isNullOrBlank()) {
                ModelStore.setVoiceAlias(ctx, vid, nm); L.i("导入：音色 $vid 显示名 → $nm（来自导出包）")
            }

            refreshModels()
            if (result.isSuccess && baseMissing()) { L.w("导入后仍缺基础模型（HuBERT/RMVPE），提示添加官方仓库"); _state.value = _state.value.copy(baseMissDialog = true) }
            _state.value = _state.value.copy(
                toast = result.fold(
                    { when {
                        idxOk > 0 && pthOk == 0 -> tr("已导入 {0} 个检索索引，在 AI 页「高级」可调检索比例", idxOk) + (compatErr?.let { "；" + tr("无法导入：{0}", it) } ?: "")
                        pthOk > 0 -> (if (idxOk > 0) tr("已从 .pth 生成 {0} 个音色（含检索索引）", pthOk) else tr("已从 .pth 生成 {0} 个音色（标准档+省电档）；没带 .index，检索功能不可用", pthOk)) + (compatErr?.let { "；" + tr("无法导入：{0}", it) } ?: "")
                        compat > 0 -> tr("已按兼容模式导入 {0} 个音色：录音变声可用，实时较慢只建议高性能机；用 convert_rvc.py 转成流式版会快很多", compat)
                        it > 0 -> tr("已导入 {0} 个模型文件", it)
                        compatErr != null -> tr("无法导入：{0}", compatErr)
                        else -> tr("没找到模型文件（要选模型 zip 或那几个 .onnx/.bin）")
                    } },
                    { L.e("模型导入失败", it); tr("模型导入失败：{0}", it.message) },
                )
            )
        }
    }

    private fun queryName(u: Uri): String? = runCatching {
        ctx.contentResolver.query(u, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    /** 设置页「重新导入模型」入口：清掉半截文件后再跑一次 */
    fun reimportModels() {
        if (_state.value.importing) return
        viewModelScope.launch {
            _state.value = _state.value.copy(importing = true, importDone = 0,
                importTotal = 0, importName = tr("正在准备…"))
            val copied = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    ModelStore.ensureExtractedFromAssets(ctx) { d, t, n ->
                        _state.value = _state.value.copy(
                            importDone = d, importTotal = t, importName = n)
                    } + TtsAssetStore.ensureExtractedFromAssets(ctx) { d, t, n ->
                        _state.value = _state.value.copy(
                            importDone = d, importTotal = t, importName = n)
                    }
                }.getOrElse { -1 }
            }
            _state.value = _state.value.copy(importing = false, importName = "")
            refreshModels()
            refreshTtsModels()
            _state.value = _state.value.copy(
                toast = if (copied > 0) tr("已导入 {0} 个模型文件", copied) else tr("模型已是最新")
            )
        }
    }

    fun refreshModels() {
        val dir = ModelStore.modelDir(ctx)
        runCatching { refreshVoices() }
        val st = ModelStore.status(ctx)
        L.i("models dir=${dir.absolutePath} ready=${st.ready} " +
            st.items.joinToString(", ") { "${it.name}=${if (it.present) "${it.sizeBytes / 1048576}MB" else "缺"}" })
        _state.value = _state.value.copy(
            modelDir = dir.absolutePath,
            modelItems = st.items,
            modelsReady = st.ready,
        )
    }

    fun setPitch(v: Float) {
        val x = (Math.round(v.coerceIn(-24f, 24f) * 10f) / 10f)
        prefs.edit().putFloat("pitch", x).apply(); _state.value = _state.value.copy(pitchShift = x)
    }
    /** 文件变调 pref：旧版存 Int，新版存 Float；读到旧整数值时原样迁移为浮点 */
    private fun readPitchPref(): Float {
        val raw = prefs.all["pitch"]
        return when (raw) {
            is Float -> raw
            is Int -> raw.toFloat().also { prefs.edit().remove("pitch").putFloat("pitch", it).apply() }
            is Long -> raw.toFloat().also { prefs.edit().remove("pitch").putFloat("pitch", it).apply() }
            else -> 0f
        }.coerceIn(-24f, 24f)
    }
    fun setIndexRate(v: Float) { prefs.edit().putFloat("indexRate", v).apply(); _state.value = _state.value.copy(indexRate = v) }
    fun setProtect(v: Float) { prefs.edit().putFloat("protect", v).apply(); _state.value = _state.value.copy(protect = v) }
    fun setSid(v: Int) { prefs.edit().putInt("sid", v).apply(); _state.value = _state.value.copy(sid = v) }
    fun setOverlap(v: Int) { prefs.edit().putInt("overlap", v).apply(); _state.value = _state.value.copy(overlap = v) }
    fun setUseIndex(v: Boolean) { prefs.edit().putBoolean("useIndex", v).apply(); _state.value = _state.value.copy(useIndex = v) }
    /** 文件变声参数恢复默认（变调/检索/保护/说话人/重叠/线程） */
    fun resetFileParams() {
        prefs.edit().remove("pitch").remove("indexRate").remove("protect").remove("sid").remove("overlap").remove("useIndex").remove("threads").apply()
        _state.value = _state.value.copy(pitchShift = 0f, indexRate = 0.3f, protect = 0.33f, sid = 0, overlap = 64, useIndex = true, threads = 0)
    }
    fun setThreads(v: Int) { prefs.edit().putInt("threads", v).apply(); _state.value = _state.value.copy(threads = v) }

    // ------------------------------------------------ QQ 语音代发

    /** 开关「QQ 录音时自动外放」。无障碍服务必须另外在系统设置里手动开启。 */
    fun setQqAutoSend(v: Boolean) {
        prefs.edit().putBoolean("qqAutoSend", v).apply()
        VoiceSender.setArmedState(v)
        _state.value = _state.value.copy(qqAutoSend = v)
        L.i("QQ 语音代发 = $v（无障碍服务 running=${QqWatchService.running}）")
    }

    /**
     * 刷新无障碍服务开启状态（从设置页返回时调用）。
     *
     * 用 Settings.Secure 查系统设置，而不是只看 QqWatchService.running：
     * 后者是进程内静态标志，App 进程被系统回收后重新打开时会是 false，
     * 于是界面明明开着无障碍却显示「未开启」。
     */
    fun refreshQqWatchState() {
        val on = isQqWatchEnabled() || QqWatchService.running
        if (on && _state.value.qqAutoSend) VoiceSender.armed = true
        _state.value = _state.value.copy(
            qqWatchEnabled = on,
            qqPendingName = VoiceSender.pendingFile?.name,
            qqPlaying = VoiceSender.isPlaying,
        )
    }

    /** 系统「无障碍」列表里是否启用了本服务的 QQ 监听 */
    private fun isQqWatchEnabled(): Boolean {
        val want = ctx.packageName + "http://x/" + QqWatchService::class.java.name
        val want2 = ctx.packageName + "/" + QqWatchService::class.java.name
        val flat = runCatching {
            android.provider.Settings.Secure.getString(
                ctx.contentResolver,
                android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.getOrNull()
        if (flat.isNullOrBlank()) return false
        val hit = flat.split(":").any { it.equals(want2, ignoreCase = true) || it.equals(want, ignoreCase = true) }
        L.i("无障碍列表：$flat -> hit=$hit")
        return hit
    }

    /** 把刚合成好的音频设为「待发送」 */
    fun armQqPending(file: File) {
        VoiceSender.arm(file)
        _state.value = _state.value.copy(qqPendingName = file.name)
    }

    /** 刷新耳机检测结果（插拔耳机 / 连断蓝牙后调用） */
    fun refreshHeadsetState() {
        _state.value = _state.value.copy(
            qqHeadsetOn = VoiceSender.hasHeadset(ctx),
            qqHeadsetName = VoiceSender.headsetName(ctx),
        )
    }

    // ---------------- 测试版：Shizuku 麦克风注入 ----------------

    fun refreshInjectState() {
        val inj = com.taocrypt.micmask.inject.MicInjector
        val txt = when {
            inj.privMode -> tr("系统权限模式（App 自带音频路由权限）") + (if (inj.binder != null) tr("，注入服务：") + inj.ping() else "")
            inj.rootMode -> if (inj.rootOk) tr("Root 已授权") + (if (inj.binder != null) tr("，注入服务：") + inj.ping() else "") else tr("Root 未授权（在 Magisk / KernelSU / APatch 里允许 MicMask）")
            !inj.shizukuRunning() -> tr("Shizuku 未运行（先装 Shizuku 并用无线调试启动）")
            !inj.shizukuPermitted() -> tr("Shizuku 已运行，未授权本 App")
            else -> tr("Shizuku 已授权") + (if (inj.binder != null) tr("，注入服务：") + inj.ping() else "")
        }
        val uids = _state.value.qqInjectTarget.split(',', ' ', ';').filter { it.isNotBlank() }
            .joinToString { p -> val u = inj.uidOf(ctx, p.trim()); if (u < 0) tr("{0} 未安装", p.trim()) else "uid=$u" }
        _state.value = _state.value.copy(
            speakerMode = !inj.shizukuGranted(),
            qqShizuku = txt + tr("\n目标：{0}", uids) + "\nAndroid ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT}) ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}",
            qqInjectMsg = VoiceSender.injectMessage,
        )
    }

    fun toast(msg: String) { _state.value = _state.value.copy(toast = msg) }

    /** 无条件停止（悬浮窗/通知用）：不看状态，一律下发 DISARM */
    fun stopAll() {
        statLiveEnd()
        stopSoundLocal(); stopPreview()
        // 用户停止：顺带清掉其他（孤儿）注入进程；没连上注入服务时（如 App 被清理后重开）结束所有注入进程
        com.taocrypt.micmask.inject.MicInjector.stopLive(ctx)
        LiveService.stop(ctx)
        SpeakerSfx.stopSfx()
        _state.value = _state.value.copy(liveOn = false, liveMsg = tr("已停止"), sfxPlaying = null)
        L.i("UI 停止（悬浮窗）")
    }

    /** 当前是否走外放模式（无 Shizuku 授权） */
    fun speakerMode(): Boolean = !com.taocrypt.micmask.inject.MicInjector.shizukuGranted().also { g ->
        if (_state.value.speakerMode == g) _state.value = _state.value.copy(speakerMode = !g)
    }

    // ---------------- 传音「为对方变声」（第 5 轮推理节点）----------------
    /**
     * App 进程里按当前音色与 AI 设置跑一份流式 RVC（同录播的 clipEngine 做法），输入是对方发来的原声，输出交给 LinkHub 匀速回传。
     * 没有音色时返回 null。每次请求新建一个引擎，结束时释放（不常驻内存）。
     */
    private fun linkVcEngine(): com.taocrypt.micmask.link.LinkHub.VcEngine? {
        val voice = ModelStore.currentVoice(ctx) ?: return null
        val tu = _state.value
        val e = LiveRvc { canon -> ModelStore.locate(ctx, if (canon.startsWith(ModelStore.DEFAULT_VOICE + "_stream")) ModelStore.voiceFile(voice, canon) else canon) }
        e.pickCache = File(ctx.filesDir, "pick_node_$voice.txt")
        e.tune(tu.aiTier, tu.aiGate, tu.aiFeatTh, tu.aiSynTh); e.setVocoder(aiTuneVoc())
        e.indexRate = aiIndex(); e.rmsFollow = aiRms(); e.formant = aiFormant(); e.phaseLock = aiPhaseLock()
        e.semis = prefs.getFloat("ai_semis", 0f)
        return object : com.taocrypt.micmask.link.LinkHub.VcEngine {
            private val inq = java.util.ArrayDeque<ShortArray>()
            /** 每个排队块结束处的请求方位置（与 inq 一一对应） */
            private val inqPos = java.util.ArrayDeque<Int>()
            private var inN = 0
            /** 已拉取样本计数 → 请求方位置（每次拉取一条：[拉取计数终点, 请求方位置终点]），打点对齐用 */
            private val pullMap = java.util.ArrayDeque<LongArray>()
            private var pulled = 0L
            @Volatile private var pushed = 0L
            @Volatile private var lastPushStart = 0L
            override var onBlock: ((Long, Long, Long, Long, Boolean, Long) -> Unit)? = null
            private fun reqOf(x: Long): Long? = synchronized(inq) {
                for (e in pullMap) if (e[0] >= x) return e[1] - (e[0] - x)
                null
            }
            @Volatile private var blk = 300
            @Volatile private var started = false
            override val voice: String = voice
            override val lagMs: Int get() = e.lagMs.toInt()
            override val blockMs: Int get() = blk
            override fun start(onStage: (String) -> Unit, out: (ShortArray) -> Unit) {
                e.onConfig = { b -> blk = b }
                e.io = object : LiveRvc.Io {
                    override fun pull(max: Int): ShortArray = synchronized(inq) {
                        if (inN == 0) return ShortArray(0)
                        val n = minOf(max, inN); val o = ShortArray(n); var k = 0
                        var endPos = 0L
                        while (k < n) { val h = inq.peekFirst() ?: break
                            val hp = inqPos.peekFirst() ?: 0
                            val m = minOf(h.size, n - k); System.arraycopy(h, 0, o, k, m); k += m
                            endPos = (hp.toLong() and 0xffffffffL) - (h.size - m)
                            if (m == h.size) { inq.removeFirst(); inqPos.removeFirst() } else { inq.removeFirst(); inq.addFirst(h.copyOfRange(m, h.size)) } }
                        inN -= k; pulled += k
                        pullMap.addLast(longArrayOf(pulled, endPos)); while (pullMap.size > 400) pullMap.removeFirst()
                        if (k == n) o else o.copyOf(k)
                    }
                    override fun push(pcm: ShortArray) { lastPushStart = pushed; pushed += pcm.size; out(pcm) }
                }
                e.blockTrace = { inEnd, len, _, t0, t1, gated ->
                    val a = reqOf(inEnd - len); val b = reqOf(inEnd)
                    if (a != null && b != null) {
                        val nowMs = System.currentTimeMillis(); val nowNs = System.nanoTime()
                        onBlock?.invoke(a, b, nowMs - (nowNs - t0) / 1_000_000, nowMs - (nowNs - t1) / 1_000_000, gated, lastPushStart)
                    }
                }
                e.load({ m -> onStage(m) })
                blk = e.BLOCK * 10
                synchronized(inq) { inq.clear(); inqPos.clear(); inN = 0; pullMap.clear(); pulled = 0 }   // 加载期间攒的原声丢掉，从现在开始实时处理
                started = true
                e.start()
                L.i("传音：为对方变声 引擎开始：音色 $voice 档位 ${tu.aiTier} 块 ${blk}ms ${e.benchSummary}")
            }
            override fun feed(pcm: ShortArray, endPos: Int) { if (!started) return; synchronized(inq) { inq.addLast(pcm.copyOf()); inqPos.addLast(endPos); inN += pcm.size; while (inN > LiveRvc.SR) { inN -= inq.removeFirst().size; inqPos.removeFirst() } } }
            override fun stop() { started = false; e.blockTrace = null; runCatching { e.stop() }; runCatching { e.release() } }
            override fun configure(denoise: Boolean, gateOn: Boolean, vp: com.taocrypt.micmask.link.MmVcVp?): String {
                e.denoiseIn = denoise
                e.gateDb = if (gateOn) tu.aiGate.coerceIn(-80f, LiveRvc.GATE_MAX) else -80f
                val vpOk = vp != null && vp.emb.size == SpeakerEmbedder.DIM && Voiceprint.modelReady(ctx)
                e.voiceprint(vpOk, vp?.thr ?: SpeakerGate.DEFAULT_THR, if (vpOk) vp!!.emb else null)
                return "降噪 ${if (denoise) "开" else "关"} · 静音门限 ${if (gateOn) "${"%.0f".format(e.gateDb)} dB（静音块不推理，直接回静音）" else "关（每块都推理）"} · " +
                    when { vp == null -> "声纹门限 关（对方没开或本机关了「用对方的声纹」）"; !Voiceprint.modelReady(ctx) -> "声纹门限 跳过（本机没下载声纹模型）"
                        vp.emb.size != SpeakerEmbedder.DIM -> "声纹门限 跳过（声纹维度 ${vp.emb.size} 不符）"; else -> "声纹门限 用对方声纹，阈值 ${"%.2f".format(vp.thr)}" }
            }
        }
    }

    // ---------------- 录播（外放模式）：按住录一句 → 松手转换 → 设为悬浮球待发送 ----------------
    private var clipEngine: LiveRvc? = null
    private var clipEngineVoice: String? = null

    fun clipStart() {
        if (_state.value.clipBusy || _state.value.recording) return
        startRecording()
    }

    fun clipCancel() = cancelRecording()

    /** mode 0=AI 音色，1=音调（变调 + 音调页效果） */
    /** @param autoPlay 主页松手直接外放；悬浮窗传 false，改为手动点播放 */
    fun clipStop(mode: Int, autoPlay: Boolean = true) {
        if (!_state.value.recording) return
        val r = recorder.stop()
        _state.value = _state.value.copy(recording = false, recElapsedMs = 0L, recLevel = 0f)
        if (r == null) { _state.value = _state.value.copy(toast = tr("太短了，按住多说一会儿")); return }
        clipRaw = r.file.absolutePath; clipSigDone = null
        clipConvert(mode, autoPlay, again = false)
    }

    // 录播原声：保留最近一次录音，切换音色/预设后可直接重新转换，不用重录
    private var clipRaw: String? = null
    private var clipSigDone: String? = null

    /** 当前转换参数的签名：AI=音色+音高+档位，普通=音调+效果 */
    private fun clipSig(mode: Int): String {
        val st = _state.value
        return if (mode == 0) "0|${ModelStore.currentVoice(ctx)}|${prefs.getFloat("ai_semis", 0f)}|${st.aiTier}|${st.aiGate}|${st.aiFeatTh}|${st.aiSynTh}|${aiIndex()}"
        else "1|${st.pitchSemis}|${st.fx.joinToString(",")}"
    }

    private fun clipStale(mode: Int): Boolean =
        clipRaw?.let { File(it).exists() } == true && clipSig(mode) != clipSigDone

    /** 悬浮窗切换音色/预设后调用：有原声且参数变了就重新转换（不自动外放） */
    fun clipReconvertIfStale(mode: Int) {
        val st = _state.value
        if (st.clipBusy || st.recording || st.qqPlaying || !clipStale(mode)) return
        clipConvert(mode, autoPlay = false, again = true)
    }

    /** 悬浮窗 ▶：参数变了先按当前音色/预设重新转换再播，否则直接播 */
    fun clipPlay(mode: Int) {
        val st = _state.value
        if (st.clipBusy || st.recording) return
        if (clipStale(mode)) clipConvert(mode, autoPlay = true, again = true) else playPendingNow()
    }

    private fun clipConvert(mode: Int, autoPlay: Boolean, again: Boolean) {
        val raw = clipRaw ?: return
        val sig = clipSig(mode)
        val st0 = _state.value
        _state.value = st0.copy(clipBusy = true, clipStage = tr("读取录音"), clipProgress = 0f)
        viewModelScope.launch {
            val res = kotlinx.coroutines.withContext(Dispatchers.Default) {
                runCatching {
                    val x = SoundBoard.decode(null, raw)
                    val y: ShortArray = if (mode == 0) {
                        val voice = ModelStore.currentVoice(ctx) ?: throw IllegalStateException(tr("还没有音色，先在变声页下载"))
                        val tu = _state.value
                        // 档位/线程变了要换新引擎（release 后执行器不可复用）
                        clipEngine?.let { if (clipEngineVoice == voice && (it.tune(tu.aiTier, tu.aiGate, tu.aiFeatTh, tu.aiSynTh) or it.setVocoder(aiTuneVoc()))) { it.release(); clipEngine = null } }
                        val e = clipEngine?.takeIf { clipEngineVoice == voice } ?: run {
                            clipEngine?.release()
                            LiveRvc { canon -> ModelStore.locate(ctx, if (canon.startsWith(ModelStore.DEFAULT_VOICE + "_stream")) ModelStore.voiceFile(voice, canon) else canon) }
                                .also { it.pickCache = File(ctx.filesDir, "pick_clip_$voice.txt"); it.tune(tu.aiTier, tu.aiGate, tu.aiFeatTh, tu.aiSynTh); it.setVocoder(aiTuneVoc()); clipEngine = it; clipEngineVoice = voice }
                        }
                        e.indexRate = aiIndex()
                        e.rmsFollow = aiRms(); e.formant = aiFormant()
                        if (e.phaseLock != aiPhaseLock()) { e.phaseLock = aiPhaseLock(); e.release() }
                        e.semis = prefs.getFloat("ai_semis", 0f)
                        _state.value = _state.value.copy(clipStage = tr("加载模型"))
                        e.load({ m -> _state.value = _state.value.copy(clipStage = m) })
                        _state.value = _state.value.copy(clipStage = tr("AI 变声"))
                        e.offline(x) { p -> _state.value = _state.value.copy(clipProgress = p) }
                    } else {
                        _state.value = _state.value.copy(clipStage = tr("变调"))
                        val sh = com.taocrypt.micmask.inject.PitchShifter(SoundBoard.SR)
                        val ratio = Math.pow(2.0, st0.pitchSemis / 12.0).toFloat()
                        val fx = com.taocrypt.micmask.inject.FxChain(SoundBoard.SR).also { it.set(st0.fx.toFloatArray()) }
                        val out = ShortArray(x.size); val hop = SoundBoard.SR / 100; val buf = FloatArray(hop)
                        var i = 0
                        while (i < x.size) {
                            val n = minOf(hop, x.size - i)
                            for (k in 0 until n) { val v = x[i + k] / 32768f; buf[k] = if (ratio == 1f) v else sh.process(v, ratio) }
                            for (k in n until hop) buf[k] = 0f
                            fx.process(buf, hop)
                            for (k in 0 until n) out[i + k] = (buf[k].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                            i += n; if (i % (hop * 50) == 0) _state.value = _state.value.copy(clipProgress = i.toFloat() / x.size)
                        }
                        out
                    }
                    val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "clips").also { it.mkdirs() }
                    dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(9)?.forEach { it.delete() }
                    val f = File(dir, "clip_${System.currentTimeMillis()}.wav")
                    var pk = 1e-6f; for (v in y) pk = maxOf(pk, kotlin.math.abs(v / 32768f))
                    micmask.core.Wav.write(f, FloatArray(y.size) { y[it] / 32768f }, SoundBoard.SR, peak = minOf(0.95f, pk))
                    f to y.size / SoundBoard.SR.toFloat()
                }
            }
            res.onSuccess { (f, sec) ->
                clipSigDone = sig
                BeaconHub.event("normal_record", mapOf("ai" to (mode == 0), "sec" to sec.toInt()))
                if (mode == 0) BeaconHub.event("ai_start", mapOf("tier" to _state.value.aiTier, "mode" to "normal"))
                armQqPending(f)
                L.i("录播 ${if (mode == 0) "AI" else "普通"} → ${f.name} %.1fs".format(sec))
                // 松手转换完直接外放（不再需要单独的悬浮球/外放按钮）
                if (autoPlay) runCatching { playPendingNow() }
                _state.value = _state.value.copy(clipBusy = false, clipStage = "", clipFile = f, clipSeconds = sec,
                    toast = when {
                        autoPlay -> tr("转换完成，正在外放")
                        again -> tr("已按当前音色重新转换，点 ▶ 播放")
                        else -> tr("转换完成，点 ▶ 播放")
                    })
            }.onFailure {
                L.e("录播转换失败", it)
                _state.value = _state.value.copy(clipBusy = false, clipStage = "", toast = tr("转换失败：{0}", it.message))
            }
        }
    }

    // ---------------- 匿名统计（Beacon，未同意时空操作） ----------------
    private var liveStatAt = 0L
    private var liveStatSeq = 0

    /** ai_start：等 shell 报出录音路径（最多 15 秒）再发，取不到就不带 recPath */
    private fun statLiveStart() {
        liveStatAt = System.currentTimeMillis()
        val seq = ++liveStatSeq
        val tier = _state.value.aiTier
        val inj = com.taocrypt.micmask.inject.MicInjector
        inj.recPathNow = ""
        viewModelScope.launch {
            var n = 0
            while (n < 60 && inj.recPathNow.isEmpty() && seq == liveStatSeq) { kotlinx.coroutines.delay(250); n++ }
            BeaconHub.event("ai_start", buildMap {
                put("tier", tier); put("mode", "shizuku")
                putAll(socProps())
                inj.recPathNow.takeIf { it.isNotEmpty() }?.let { put("recPath", it) }
            })
        }
    }

    /** SoC 信息（统计用，定默认档位）：Android 12+ 有 SOC_MANUFACTURER/SOC_MODEL，否则只有 Build.HARDWARE；另带 CPU 核数 */
    private fun socProps(): Map<String, Any> = buildMap {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            android.os.Build.SOC_MODEL.takeIf { it.isNotBlank() && it != android.os.Build.UNKNOWN }?.let { put("soc", it) }
            android.os.Build.SOC_MANUFACTURER.takeIf { it.isNotBlank() && it != android.os.Build.UNKNOWN }?.let { put("socVendor", it) }
        }
        put("hw", android.os.Build.HARDWARE)
        put("cores", Runtime.getRuntime().availableProcessors())
    }

    /**
     * 推理耗时（统计用）：从 shell 引擎的测速摘要（bench=）和最近一次运行状态（eng=）里抽数字。
     * bench 形如「[兼容模式·]标准档：每步 300ms · 特征 68ms · 合成 115ms · 负载 61%」或「省电档(自动)：每步 500ms」；
     * eng 形如「特征 70ms / 合成 120ms（预算 300ms）· 丢块 2」。取不到的字段不带。
     */
    private fun benchProps(bench: String, eng: String): Map<String, Any> = buildMap {
        fun num(src: String, re: String) = Regex(re).find(src)?.groupValues?.get(1)?.toIntOrNull()
        num(bench, "每步 (\\d+)ms")?.let { put("stepMs", it) }
        num(bench, "特征 (\\d+)ms")?.let { put("featMs", it) }
        num(bench, "合成 (\\d+)ms")?.let { put("synMs", it) }
        num(bench, "负载 (\\d+)%")?.let { put("loadPct", it) }
        if ("自动" in bench) put("autoDown", 1)
        if ("兼容模式" in bench) put("compat", 1)
        num(eng, "特征 (\\d+)ms")?.let { put("featLastMs", it) }
        num(eng, "合成 (\\d+)ms")?.let { put("synLastMs", it) }
        num(eng, "丢块 (\\d+)")?.let { put("dropped", it) }
    }

    /** ai_stop：时长（秒）、断流次数（shell 状态 under=，取不到不带）；同一次只发一回 */
    private fun statLiveEnd() {
        val t0 = liveStatAt
        if (t0 == 0L) return
        liveStatAt = 0L; liveStatSeq++
        val inj = com.taocrypt.micmask.inject.MicInjector
        val under = inj.underNow
        val bench = inj.benchNow; val eng = inj.engState
        BeaconHub.event("ai_stop", buildMap {
            put("sec", ((System.currentTimeMillis() - t0) / 1000L).coerceAtLeast(0L))
            if (under >= 0) put("underruns", under)
            putAll(socProps())
            putAll(benchProps(bench, eng))
        })
    }

    @Volatile private var lastStuckMs = 0L
    fun toggleLive() {
        val inj = com.taocrypt.micmask.inject.MicInjector
        // 传音接收正在注入时麦克风被它占用（MicInjector.liveOn 也是 true），不能当成「停止变声」处理
        if (com.taocrypt.micmask.link.LinkHub.rxInjecting && !_state.value.liveOn) {
            L.w("UI 开始变声被拒：传音接收正在注入")
            _state.value = _state.value.copy(toast = tr("传音接收正在注入，请先在「传音」页关闭接收"))
            return
        }
        if (!inj.liveOn && !_state.value.liveOn && speakerMode()) {
            L.w("UI 开始变声被拒：未授权 Shizuku / 外放录播模式")
            _state.value = _state.value.copy(toast = if (_state.value.liveMode == 2) tr("外放模式下声卡不可用（需要 Shizuku）") else tr("未授权 Shizuku：当前为录播模式，在变声页按住按钮录一句"))
            return
        }
        if (inj.liveOn || _state.value.liveOn) {
            statLiveEnd()
            stopSoundLocal()
            inj.stopLive(ctx)
            // 推理在 shell 进程，随 DISARM 停止
            LiveService.stop(ctx)
            _state.value = _state.value.copy(liveOn = false, liveMsg = tr("已停止"))
            return
        }
        // Beacon 阻断公告（停服维护等）生效期间不允许开始新的变声；已在变声中的不打断，停止后再弹阻断弹窗
        com.taocrypt.micmask.BeaconHub.blockingNotice()?.let { n ->
            L.i("阻断公告 #${n.id} 生效中，不开始变声")
            _state.value = _state.value.copy(toast = tr("暂停使用：{0}", n.title.ifBlank { tr("公告") }))
            return
        }
        val src = if (_state.value.liveAec) android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION else android.media.MediaRecorder.AudioSource.MIC
        // 传音发送中用的是 App 自己录的麦：先放掉，变声起来后改从 shell 取点
        com.taocrypt.micmask.link.LinkHub.onLiveStarting()
        if (!scopeAuto() && whitelist().isEmpty()) L.i("UI 白名单为空：只做本机试听（目标=自身）")
        Thread { runCatching { com.taocrypt.micmask.inject.MicInjector.auditPlayAudio() } }.start()
        com.taocrypt.micmask.inject.MicInjector.modeLabel = listOf(tr("AI 变声"), tr("普通变声"), tr("虚拟声卡")).getOrNull(_state.value.liveMode)
        L.i("UI 开始实时变声：模式=${com.taocrypt.micmask.inject.MicInjector.modeLabel} 录音=${if (_state.value.liveAec) "通话(回声消除)" else "原始麦克风"} 半音=${_state.value.liveSemis} 目标=${if (scopeAuto()) "自动识别" else _state.value.qqInjectTarget}")
        _state.value = _state.value.copy(liveOn = true, liveMsg = tr("启动中…"))
        val cb: (String) -> Unit = { msg ->
            val ended = msg.startsWith("已停止") || msg.contains("失败") || msg.startsWith("缺") || msg.startsWith("没找到") || msg.contains("Shizuku") ||
                msg.startsWith("Stopped") || msg.contains("fail", true) || msg.startsWith("Missing") || msg.startsWith("Not found") || msg.startsWith("Couldn't find")
            _state.value = _state.value.copy(liveOn = inj.liveOn || !ended, liveMsg = msg,
                livePerf = if (ended) "" else inj.perfLine, livePerfDetail = if (ended) "" else inj.perfDetail)
            if (ended && !inj.liveOn) statLiveEnd()
            if (ended && !inj.liveOn && !_state.value.liveAi) LiveService.stop(ctx)
        }
        if (_state.value.liveAi) {
            if (!LiveRvc.modelPresent(ctx)) {
                L.w("开始 AI 变声：缺流式合成器模型（没有可用音色），不启动")   // round7 N14：拒绝启动也落日志
                _state.value = _state.value.copy(liveOn = false, liveMsg = tr("缺流式合成器模型，请先在模型页下载或导入实时模型包"))
                return
            }
            if (baseMissing()) {
                L.w("开始 AI 变声：缺基础模型（HuBERT/RMVPE）")
                _state.value = _state.value.copy(liveOn = false, liveMsg = tr("缺基础模型：请先添加官方模型仓库并下载任意一个音色"), baseMissDialog = true)
                return
            }
            LiveService.onStop = { stopAll() }
            LiveService.start(ctx, liveTarget(), _state.value.liveSemis, src, cb)
            statLiveStart()
        } else {
            LiveService.onStop = { stopAll() }
            // round7 N12：等注入真正进入 LIVE 再挂前台通知。以前先 notifyOnly，注入几毫秒内失败（目标选了系统电话等）→
            // 服务还没 startForeground 就被 stop，Android 12+ 抛 ForegroundServiceDidNotStartInTimeException 闪退
            var fgDone = false
            // round7 N13：普通变声半音 0 且没开音效 = 原声（用户以为「没效果」），开始时提示一次并落日志
            val fxNow = activeFx()
            if (_state.value.liveMode == 1 && _state.value.liveSemis == 0f && fxNow.contentEquals(FxChain.neutral().also { it[FxChain.P_OUT] = fxNow[FxChain.P_OUT] })) {
                L.i("UI 普通变声：半音 0 且没开音效，输出就是原声")
                _state.value = _state.value.copy(toast = tr("半音为 0 且没开音效：声音不会变化"))
            }
            inj.startLive(ctx, liveTarget(), _state.value.liveSemis,
                src, external = false) { msg ->
                if (!fgDone && inj.liveOn) { fgDone = true; android.os.Handler(android.os.Looper.getMainLooper()).post { LiveService.notifyOnly(ctx) } }
                cb(msg)
            }
        }
        viewModelScope.launch {
            repeat(60) { if (inj.liveOn) { kotlinx.coroutines.delay(600); inj.setFx(activeFx()); return@launch }; kotlinx.coroutines.delay(250) }
        }
        if (_state.value.liveMonitor) viewModelScope.launch {
            repeat(60) { if (inj.liveOn) { kotlinx.coroutines.delay(800); inj.setMonitor(true); return@launch }; kotlinx.coroutines.delay(250) }
        }
    }

    /** 白名单为空时用自身包名占位，变声只用于本机试听/耳返 */
    private fun liveTarget(): String = _state.value.qqInjectTarget.ifBlank { ctx.packageName }


    // ---------------- 自定义预设：存 prefs JSON；分享为文本分享码 ----------------
    private fun loadUserPresets(mode: Int): List<UserPreset> = runCatching {
        val a = org.json.JSONArray(prefs.getString("user_presets_$mode", "[]"))
        (0 until a.length()).map { UserPreset.fromJson(a.getJSONObject(it)) }
    }.getOrDefault(emptyList())
    private fun saveUserPresets(mode: Int, l: List<UserPreset>) {
        prefs.edit().putString("user_presets_$mode", org.json.JSONArray(l.map { it.toJson() }).toString()).apply()
        _state.value = _state.value.copy(userPresets = _state.value.userPresets + (mode to l))
    }
    /** 同名时自动追加版本号：名字 → 名字 (2) → 名字 (3)…，不覆盖已有预设 */
    private fun uniquePresetName(mode: Int, want: String, except: String? = null): String {
        val taken = _state.value.userPresets[mode].orEmpty().map { it.name }.filter { it != except }.toSet()
        if (want !in taken) return want
        val base = Regex("^(.*?) \\((\\d+)\\)$").matchEntire(want)?.groupValues?.get(1) ?: want
        var n = 2
        while ("$base ($n)" in taken) n++
        return "$base ($n)"
    }
    fun saveCurrentPreset(mode: Int, name: String) {
        val st = _state.value
        val p = UserPreset(uniquePresetName(mode, name.trim().ifEmpty { tr("我的预设") }), mode, if (mode == 1) st.pitchSemis else 0f, if (mode == 2) st.fxCard else st.fx)
        saveUserPresets(mode, st.userPresets[mode].orEmpty() + p)
        if (mode == 2) _state.value = _state.value.copy(fxCardPreset = p.name) else _state.value = _state.value.copy(fxPreset = p.name)
        _state.value = _state.value.copy(toast = tr("已保存「{0}」", p.name))
    }
    fun deleteUserPreset(mode: Int, name: String) = saveUserPresets(mode, _state.value.userPresets[mode].orEmpty().filter { it.name != name })
    fun renameUserPreset(mode: Int, old: String, new: String) {
        if (new.isBlank()) return
        val nm = uniquePresetName(mode, new.trim(), except = old)
        saveUserPresets(mode, _state.value.userPresets[mode].orEmpty().map { if (it.name == old) it.copy(name = nm) else it })
    }
    fun applyUserPreset(p: UserPreset) {
        if (p.mode == 1) setPitchSemis(p.semis)
        applyFxPreset(p.mode, p.name, p.fx.toFloatArray())
    }
    fun sharePreset(p: UserPreset) {
        val code = p.toShareCode()
        val i = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
            .putExtra(android.content.Intent.EXTRA_TEXT, tr("【{0}预设·{1}】复制整段后在 App 里点「导入」\n{2}", if (p.mode == 2) tr("声卡场景") else tr("声线"), p.name, code))
        ctx.startActivity(android.content.Intent.createChooser(i, tr("分享预设")).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    /** 从剪贴板导入；返回导入到的模式（失败 -1） */
    fun importPresetFromClipboard(): Int {
        val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
        val p0 = UserPreset.fromShareCode(text)
        if (p0 == null) { _state.value = _state.value.copy(toast = tr("剪贴板里没有预设分享码")); return -1 }
        val p = p0.copy(name = uniquePresetName(p0.mode, p0.name))
        saveUserPresets(p.mode, _state.value.userPresets[p.mode].orEmpty() + p)
        applyUserPreset(p)
        _state.value = _state.value.copy(toast = tr("已导入「{0}」到{1}", p.name, if (p.mode == 2) tr("声卡") else tr("普通变声")))
        return p.mode
    }


    private fun loadFx(key: String): List<Float> {
        val raw = prefs.getString(key, null) ?: return com.taocrypt.micmask.inject.FxChain.neutral().toList()
        val a = raw.split(',').mapNotNull { it.toFloatOrNull() }
        return if (a.size == com.taocrypt.micmask.inject.FxChain.N) a else com.taocrypt.micmask.inject.FxChain.neutral().toList()
    }
    /** 当前模式该用的效果参数：AI 不加效果，音调用音色参数，声卡用机架参数 */
    fun activeFx(st: UiState = _state.value): FloatArray = when (st.liveMode) {
        1 -> st.fx.toFloatArray().also { it[FxChain.P_OUT] += st.pitchGain }
        2 -> st.fxCard.toFloatArray()
        else -> FxChain.neutral().also { it[FxChain.P_OUT] = st.aiGain }
    }
    /** mode 0=AI 1=普通；dB */
    fun setGain(mode: Int, db: Float) {
        val v = db.coerceIn(GAIN_MIN, GAIN_MAX)
        _state.value = if (mode == 0) _state.value.copy(aiGain = v) else _state.value.copy(pitchGain = v)
        prefs.edit().putFloat(if (mode == 0) "ai_gain" else "pitch_gain", v).apply()
        pushIfActive(mode)
    }
    private fun pushIfActive(mode: Int) {
        val st = _state.value
        if (st.liveOn && st.liveMode == mode) com.taocrypt.micmask.inject.MicInjector.setFx(activeFx(st))
    }
    /** mode: 1=音调 2=声卡 */
    fun setFx(mode: Int, i: Int, v: Float) {
        if (mode == 2) { val l = _state.value.fxCard.toMutableList(); l[i] = v
            _state.value = _state.value.copy(fxCard = l, fxCardPreset = "自定义"); prefs.edit().putString("fx_card", l.joinToString(",")).putString("fx_card_preset", "自定义").apply()
        } else { val l = _state.value.fx.toMutableList(); l[i] = v
            _state.value = _state.value.copy(fx = l, fxPreset = "自定义"); prefs.edit().putString("fx", l.joinToString(",")).putString("fx_preset", "自定义").apply() }
        pushIfActive(mode)
    }
    fun applyFxPreset(mode: Int, name: String, values: FloatArray) {
        val l = values.toList()
        if (mode == 2) { _state.value = _state.value.copy(fxCard = l, fxCardPreset = name); prefs.edit().putString("fx_card", l.joinToString(",")).putString("fx_card_preset", name).apply() }
        else { _state.value = _state.value.copy(fx = l, fxPreset = name); prefs.edit().putString("fx", l.joinToString(",")).putString("fx_preset", name).apply() }
        L.i("UI 效果预设[$mode] → $name"); pushIfActive(mode)
        BeaconHub.event("preset_apply", mapOf("mode" to mode, "user" to (_state.value.userPresets[mode].orEmpty().any { it.name == name })))
    }
    fun setPitchSemis(v: Float) {
        _state.value = _state.value.copy(pitchSemis = v); prefs.edit().putFloat("pitch_semis", v).apply()
        if (_state.value.liveOn && _state.value.liveMode == 1) setLiveSemis(v)
    }
    fun initFx() {
        current = this
        _state.value = _state.value.copy(voiceTab = prefs.getInt("voice_tab", 0), sounds = SoundBoard.list(ctx), sfxTab = prefs.getInt("sfx_tab", 0), gridLayout = prefs.getBoolean("grid_layout", true),
            sfxGain = prefs.getFloat("sfx_gain", 0.8f), sfxLoop = prefs.getBoolean("sfx_loop", false),
            sfxMonFx = prefs.getBoolean("sfx_mon_fx", false), sfxMonLocal = prefs.getBoolean("sfx_mon_local", false), fx = loadFx("fx"), fxPreset = prefs.getString("fx_preset", "原声") ?: "原声",
            fxCard = loadFx("fx_card"), fxCardPreset = prefs.getString("fx_card_preset", "原声") ?: "原声",
            userPresets = mapOf(1 to loadUserPresets(1), 2 to loadUserPresets(2)),
            pitchSemis = prefs.getFloat("pitch_semis", 0f), aiSemis = prefs.getFloat("ai_semis", 0f),
            aiGain = prefs.getFloat("ai_gain", 0f), pitchGain = prefs.getFloat("pitch_gain", 0f), liveMonitor = prefs.getBoolean("monitor", false), liveMode = prefs.getInt("live_mode", 0),
            aiTier = prefs.getInt("ai_tier", 0), aiGate = migrateGate(),
            aiFeatTh = prefs.getInt("ai_feat_th", 3), aiSynTh = prefs.getInt("ai_syn_th", 4))
        syncTune()
    }
    /** alpha.6：默认门限 -50 → -60，上限 -40。旧默认 -50 跟着改；高于 -40 的压到 -40（只迁移一次） */
    private fun migrateGate(): Float {
        var g = prefs.getFloat("ai_gate", LiveRvc.GATE_DB)
        if (!prefs.getBoolean("ai_gate_v2", false)) {
            val old = g
            if (g == -50f) g = LiveRvc.GATE_DB
            g = g.coerceIn(-80f, LiveRvc.GATE_MAX)
            prefs.edit().putFloat("ai_gate", g).putBoolean("ai_gate_v2", true).apply()
            if (old != g) L.i("静音门限迁移：${old}dB → ${g}dB")
        }
        return g.coerceIn(-80f, LiveRvc.GATE_MAX)
    }
    private fun syncTune() {
        val st = _state.value; val inj = com.taocrypt.micmask.inject.MicInjector
        inj.tuneTier = st.aiTier; inj.tuneGate = st.aiGate; inj.tuneFeat = st.aiFeatTh; inj.tuneSyn = st.aiSynTh
        inj.tunePin = prefs.getBoolean("ai_pin", true)
        inj.tuneIdx = aiIndex()
        inj.tuneVoc = aiTuneVoc()
        inj.tuneRms = aiRms(); inj.tuneFormant = aiFormant(); inj.tunePl = aiPhaseLock(); inj.tuneDnIn = aiDnIn(); inj.tuneDnOut = aiDnOut()
        inj.tuneMic = aiMic()
        inj.tuneAec = aecMode()
        inj.tuneCallRecycle = callRecycle()
        syncVp()
    }
    // ---- 声纹门限（设置页「声纹门限」卡片）：可选，默认关；叠加在静音门限之后，只放行像本人的声音
    /** 录入/下载进度文字（null = 空闲），界面显示在卡片里 */
    val vpProgress = MutableStateFlow<String?>(null)
    @Volatile private var vpJob: kotlinx.coroutines.Job? = null
    @Volatile private var vpCancel = false
    /** 声纹模式 0=关 1=声纹门限（CAM++）2=声纹聚焦（Alkove）；默认关。旧版只有 vp_on 开关：开 → 门限 */
    fun vpMode(): Int = if (prefs.contains("vp_mode")) prefs.getInt("vp_mode", 0).coerceIn(0, 2) else if (prefs.getBoolean("vp_on", false)) 1 else 0
    private fun saveVpMode(m: Int) { prefs.edit().putInt("vp_mode", m).putBoolean("vp_on", m == 1).apply() }
    fun vpOn(): Boolean = vpMode() == 1
    fun vpThr(): Float = prefs.getFloat("vp_thr", SpeakerGate.DEFAULT_THR)
    fun vpData(): Voiceprint.Data? = Voiceprint.load(ctx)
    fun vpModelReady(): Boolean = Voiceprint.modelReady(ctx)
    fun vpBusy(): Boolean = vpJob?.isActive == true
    /** 开关、阈值、声纹嵌入同步给注入进程的 tune 参数（模型或声纹缺失时传「关」） */
    private fun syncVp() {
        val inj = com.taocrypt.micmask.inject.MicInjector
        val d = if (vpOn()) Voiceprint.load(ctx) else null
        inj.tuneVpOn = vpOn() && d != null && Voiceprint.modelReady(ctx)
        inj.tuneVpThr = vpThr()
        inj.tuneVpEmb = d?.emb
        // 声纹聚焦：与门限互斥（模式只能选一个）；声纹 JSON 不管模式都带上，shell 据此持久化
        inj.tuneFocus = if (vpMode() == 2 && AlkoveStore.modelsReady(ctx)) 1 else 0
        inj.tuneFocusPrint = AlkoveStore.loadPrint(ctx)
    }
    /** 没下载模型就先下载（前台服务保活 + 进度）；返回是否可用 */
    private suspend fun vpEnsureModel(): Boolean {
        if (Voiceprint.modelReady(ctx)) return true
        com.taocrypt.micmask.repo.DownloadService.start(ctx, tr("声纹模型"))
        return try {
            vpProgress.value = tr("下载声纹模型…")
            Voiceprint.download(ctx) { p ->
                vpProgress.value = tr("下载声纹模型 {0}%", (p * 100).toInt()); com.taocrypt.micmask.repo.DownloadService.progress(ctx, p, SpeakerEmbedder.MODEL)
            }
            L.i("声纹模型已下载")
            true
        } catch (t: Throwable) {
            L.e("声纹模型下载失败", t)
            withContext(Dispatchers.Main) { toast(tr("声纹模型下载失败，声纹门限不可用：{0}", t.message ?: t.javaClass.simpleName)) }
            false
        } finally { com.taocrypt.micmask.repo.DownloadService.stop(ctx); vpProgress.value = null }
    }
    /** 声纹聚焦模型（三个 .alk，约 4.5 MB）没下载就先下载（前台服务保活 + 进度）；返回是否可用 */
    private suspend fun focusEnsureModels(): Boolean {
        if (AlkoveStore.modelsReady(ctx)) return true
        com.taocrypt.micmask.repo.DownloadService.start(ctx, tr("声纹聚焦模型"))
        return try {
            vpProgress.value = tr("下载声纹聚焦模型…")
            AlkoveStore.download(ctx) { p ->
                vpProgress.value = tr("下载声纹聚焦模型 {0}%", (p * 100).toInt()); com.taocrypt.micmask.repo.DownloadService.progress(ctx, p, "alkove")
            }
            L.i("声纹聚焦模型已下载")
            true
        } catch (t: Throwable) {
            L.e("声纹聚焦模型下载失败", t)
            withContext(Dispatchers.Main) { toast(tr("声纹聚焦模型下载失败：{0}", t.message ?: t.javaClass.simpleName)) }
            false
        } finally { com.taocrypt.micmask.repo.DownloadService.stop(ctx); vpProgress.value = null }
    }
    /**
     * 切换声纹模式（设置页下拉）：0 关 / 1 声纹门限 / 2 声纹聚焦，二者互斥。选门限缺模型先下载，选聚焦缺模型先下载；
     * 门限没录入声纹时照样选上，但录入前不生效（提示先录入）；聚焦没注册声纹时按就近人声运行。[done] 回调最终模式
     */
    fun setVpMode(m: Int, done: (Int) -> Unit) {
        val want = m.coerceIn(0, 2)
        if (want == 0) {
            saveVpMode(0); syncVp(); commitAiTune()
            L.i("UI 声纹模式 → 关"); done(0); return
        }
        if (vpBusy()) { done(vpMode()); return }
        vpJob = viewModelScope.launch(Dispatchers.IO) {
            val had = if (want == 1) Voiceprint.modelReady(ctx) else AlkoveStore.modelsReady(ctx)
            val ok = if (want == 1) vpEnsureModel() else focusEnsureModels()
            if (ok) {
                saveVpMode(want); syncVp(); commitAiTune()
                L.i("UI 声纹模式 → " + if (want == 1) "声纹门限 阈值=${vpThr()} 已录入=${Voiceprint.load(ctx) != null}" else "声纹聚焦（Alkove）已注册=${AlkoveStore.printTime(ctx) != null}")
            }
            withContext(Dispatchers.Main) {
                if (ok && want == 1 && Voiceprint.load(ctx) == null) toast(tr("请先录入声纹，录入后声纹门限才生效"))
                else if (ok && !had && _state.value.liveOn) toast(tr("模型已下载，下次开始变声时生效"))
                done(if (ok) want else vpMode())
            }
        }
    }
    /** 放行阈值（拦截阈值 = 放行 - 0.07，shell 侧换算）：拖动时只记下，松手 commitAiTune 推给运行中的引擎 */
    fun setVpThr(v: Float) {
        prefs.edit().putFloat("vp_thr", v.coerceIn(0.1f, 0.7f)).apply()
        com.taocrypt.micmask.inject.MicInjector.tuneVpThr = vpThr()
    }
    /**
     * 录入声纹：录 [Voiceprint.ENROLL_S] 秒本人说话 → 算嵌入均值存私有目录。
     * 2.1.1-alpha.6：变声中走实时链路录入（[vpEnrollLive]，与打分同一录音源/设备/系统处理，推荐）；未变声时仍用 App 内机身麦录入
     */
    fun vpEnroll(done: (Boolean) -> Unit) {
        if (vpBusy()) return
        if (_state.value.liveOn) { vpEnrollLive(done); return }
        if (!hasMicPermission()) { toast(tr("需要麦克风权限才能录音")); done(false); return }
        vpCancel = false
        vpJob = viewModelScope.launch(Dispatchers.IO) {
            val r = runCatching {
                if (!vpEnsureModel()) throw IllegalStateException(tr("声纹模型还没下载"))
                vpProgress.value = tr("准备录音…")
                val x = Voiceprint.record({ vpCancel }) { sec, db ->
                    vpProgress.value = tr("录音中 {0}/{1} 秒 · 电平 {2} dB：请用平常的音量连续说话", sec, Voiceprint.ENROLL_S, db.toInt())
                }
                vpProgress.value = tr("计算声纹…")
                Voiceprint.enroll(ctx, x)
            }
            vpProgress.value = null
            r.onSuccess { d -> syncVp(); commitAiTune(); L.i("UI 声纹已录入 有效窗=${d.windows} 自洽度=${"%.2f".format(d.consistency)}") }
                .onFailure { L.w("UI 声纹录入失败：${it.message}") }
            withContext(Dispatchers.Main) {
                r.onSuccess { d -> toast(if (d.consistency < 0.6f) tr("声纹已录入，但录音里杂音或别人的声音偏多，建议安静环境重录") else tr("声纹已录入")) }
                    .onFailure { toast(tr("录入失败：{0}", it.message ?: it.javaClass.simpleName)) }
                done(r.isSuccess)
            }
        }
    }
    fun vpCancelEnroll() { vpCancel = true }

    /** 变声中录入：让 shell 从实时链路取声音、在 shell 里算嵌入，取回后保存（旧版注入服务不支持时提示重新开始变声） */
    private fun vpEnrollLive(done: (Boolean) -> Unit) {
        val inj = com.taocrypt.micmask.inject.MicInjector
        vpCancel = false
        vpJob = viewModelScope.launch(Dispatchers.IO) {
            val r = runCatching {
                if (!vpEnsureModel()) throw IllegalStateException(tr("声纹模型还没下载"))
                var st = inj.vpEnroll(1, Voiceprint.ENROLL_S) ?: throw IllegalStateException(tr("注入服务版本较旧，不支持变声中录入：请停止变声后重新开始再试"))
                if (st.state == 4 && st.err == 2) throw IllegalStateException(tr("声纹模型还没送到变声进程：请停止变声后重新开始再试"))
                L.i("UI 声纹录入（变声中）开始")
                while (true) {
                    if (vpCancel) { inj.vpEnroll(0); throw IllegalStateException(tr("已取消")) }
                    when (st.state) {
                        1 -> vpProgress.value = tr("录音中 {0}/{1} 秒 · 电平 {2} dB：请用平常的音量连续说话（变声中，走实时链路）", st.sec, Voiceprint.ENROLL_S, st.levelDb.toInt())
                        2 -> vpProgress.value = tr("计算声纹…")
                        3 -> break
                        4 -> throw IllegalStateException(when (st.err) {
                            1 -> tr("变声已停止，录入中断")
                            2 -> tr("声纹模型还没送到变声进程：请停止变声后重新开始再试")
                            3 -> tr("有效语音太少：请离麦克风近一些，用平常的音量连续说话后重录")
                            5 -> tr("已取消")
                            else -> tr("录入失败：{0}", st.detail)
                        })
                        else -> throw IllegalStateException(tr("录入失败：{0}", "state=${st.state}"))
                    }
                    kotlinx.coroutines.delay(300)
                    st = inj.vpEnroll(2) ?: throw IllegalStateException(tr("变声已停止，录入中断"))
                }
                val e = st.emb ?: throw IllegalStateException(tr("声纹维度不对，请重新录入"))
                Voiceprint.saveComputed(ctx, e, st.consistency, st.windows)
            }
            vpProgress.value = null
            r.onSuccess { d -> syncVp(); commitAiTune(); L.i("UI 声纹已录入（变声中）有效窗=${d.windows} 自洽度=${"%.2f".format(d.consistency)}") }
                .onFailure { L.w("UI 声纹录入（变声中）失败：${it.message}") }
            withContext(Dispatchers.Main) {
                r.onSuccess { d -> toast(if (d.consistency < 0.6f) tr("声纹已录入，但录音里杂音或别人的声音偏多，建议安静环境重录") else tr("声纹已录入")) }
                    .onFailure { toast(tr("录入失败：{0}", it.message ?: it.javaClass.simpleName)) }
                done(r.isSuccess)
            }
        }
    }
    /** 删除录入的声纹（并关闭声纹门限） */
    fun vpDelete() {
        Voiceprint.delete(ctx)
        if (vpMode() == 1) saveVpMode(0)
        syncVp(); commitAiTune()
        L.i("UI 已删除声纹")
    }
    // ---- 声纹聚焦（Alkove）：Timbre 学习声纹（约 8 秒），JSON 存私有目录并经 tune 交给 shell
    fun focusModelsReady(): Boolean = AlkoveStore.modelsReady(ctx)
    fun focusPrintTime(): Long? = AlkoveStore.printTime(ctx)
    /** 注册聚焦声纹。变声中不能录（麦克风被注入链路占用） */
    fun focusEnroll(done: (Boolean) -> Unit) {
        if (vpBusy()) return
        if (_state.value.liveOn) { toast(tr("变声中不能录入，先关闭变声")); done(false); return }
        if (!hasMicPermission()) { toast(tr("需要麦克风权限才能录音")); done(false); return }
        vpCancel = false
        vpJob = viewModelScope.launch(Dispatchers.IO) {
            val r = runCatching {
                if (!focusEnsureModels()) throw IllegalStateException(tr("声纹聚焦模型还没下载"))
                vpProgress.value = tr("准备录音…")
                AlkoveStore.enroll(ctx, { vpCancel }) { sec, p, db ->
                    vpProgress.value = tr("录音中 {0} 秒 · 已学习 {1}% · 电平 {2} dB：请用平常的音量连续说话", sec, (p * 100).toInt(), db.toInt())
                }
            }
            vpProgress.value = null
            r.onSuccess { syncVp(); commitAiTune(); L.i("UI 聚焦声纹已注册 接受=${it.accepted} 拒绝=${it.rejected} 录音=${it.seconds}s") }
                .onFailure { L.w("UI 聚焦声纹注册失败：${it.message}") }
            withContext(Dispatchers.Main) {
                r.onSuccess { toast(if (it.rejected > it.accepted) tr("声纹已注册，但录音里杂音或别人的声音偏多，建议安静环境重录") else tr("声纹已注册")) }
                    .onFailure { toast(tr("注册失败：{0}", it.message ?: it.javaClass.simpleName)) }
                done(r.isSuccess)
            }
        }
    }
    /** 删除聚焦声纹（模式不变，之后按就近人声运行） */
    fun focusDelete() {
        AlkoveStore.deletePrint(ctx)
        syncVp(); commitAiTune()
        L.i("UI 已删除聚焦声纹（按就近人声运行）")
    }
    fun aiRms(): Float = prefs.getFloat("ai_rms", 0f)
    fun aiFormant(): Float = prefs.getFloat("ai_formant", 0f)
    fun aiPhaseLock(): Boolean = prefs.getBoolean("ai_phase_lock", false)
    /** 输入/输出降噪（谱门限）：即时生效，不重载 */
    fun aiDnIn(): Boolean = prefs.getBoolean("ai_dn_in", false)
    fun aiDnOut(): Boolean = prefs.getBoolean("ai_dn_out", false)
    fun setAiDnIn(v: Boolean) { prefs.edit().putBoolean("ai_dn_in", v).apply(); com.taocrypt.micmask.inject.MicInjector.tuneDnIn = v; commitAiTune() }
    fun setAiDnOut(v: Boolean) { prefs.edit().putBoolean("ai_dn_out", v).apply(); com.taocrypt.micmask.inject.MicInjector.tuneDnOut = v; commitAiTune() }
    /** 响度跟随 / 共振峰：不重载，松手后 commitAiTune 推给运行中的引擎；相位锁定会重载合成器 */
    fun setAiRms(v: Float) { prefs.edit().putFloat("ai_rms", v).apply(); com.taocrypt.micmask.inject.MicInjector.tuneRms = v; clipEngine?.rmsFollow = v }
    fun setAiFormant(v: Float) { prefs.edit().putFloat("ai_formant", v).apply(); com.taocrypt.micmask.inject.MicInjector.tuneFormant = v; clipEngine?.formant = v }
    fun setAiPhaseLock(v: Boolean) { prefs.edit().putBoolean("ai_phase_lock", v).apply(); com.taocrypt.micmask.inject.MicInjector.tunePl = v; commitAiTune() }
    /** 声码器（pref ai_vocoder = auto / ort / neon16 / npu）→ 0 自动 1 ORT 整图 2 NEON fp16 3 骁龙 NPU */
    fun aiVocoder(): Int = when (prefs.getString("ai_vocoder", "auto")) { "ort" -> 1; "neon16" -> 2; "npu" -> 3; else -> 0 }
    /** HuBERT（内容特征）也交给骁龙 NPU；默认关 */
    fun aiHubNpu(): Boolean = prefs.getBoolean("ai_hubert_npu", false)
    fun setAiHubNpu(on: Boolean) {
        if (on == aiHubNpu()) return
        prefs.edit().putBoolean("ai_hubert_npu", on).apply()
        com.taocrypt.micmask.inject.MicInjector.tuneVoc = aiTuneVoc()
        L.i("AI HuBERT NPU → $on")
    }
    /** 发给推理引擎的值：声码器 0..3，HuBERT 上 NPU 再加 4 */
    fun aiTuneVoc(): Int = aiVocoder() or (if (aiHubNpu()) 4 else 0)
    /** 改声码器：运行中推给注入进程（会重新加载合成器，停顿 1~3 秒；首次用 NEON 还要拆分模型） */
    fun setAiVocoder(v: Int) {
        val k = when (v) { 1 -> "ort"; 2 -> "neon16"; 3 -> "npu"; else -> "auto" }
        if (k == prefs.getString("ai_vocoder", "auto")) return
        prefs.edit().putString("ai_vocoder", k).apply()
        com.taocrypt.micmask.inject.MicInjector.tuneVoc = aiTuneVoc()
        L.i("AI 声码器 → $k")
    }
    // ---- 骁龙 NPU 组件（QNN，按需从官方 Maven 仓库下载）
    /** null = 本机不是已知骁龙；否则 HTP 架构 */
    fun npuArch(): String? = QnnPack.deviceArch()
    fun npuInstalled(): Boolean = npuArch()?.let { QnnPack.installed(QnnPack.appDir(ctx, it), it) } ?: false
    val npuProgress = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    @Volatile private var npuJob: kotlinx.coroutines.Job? = null
    fun npuDownload(onDone: (Boolean) -> Unit) {
        val arch = npuArch() ?: return onDone(false)
        if (npuJob?.isActive == true) return
        npuJob = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val ok = runCatching {
                QnnPack.download(QnnPack.appDir(ctx, arch), arch) { p ->
                    npuProgress.value = tr("下载中 {0}%（{1} / {2} MB，{3}）", (p.done * 100 / maxOf(1, p.total)).toInt(), p.done shr 20, p.total shr 20, p.mirror)
                }
            }.onFailure { L.e("NPU 组件下载失败", it); npuProgress.value = tr("下载失败：{0}", it.message ?: it.javaClass.simpleName) }.isSuccess
            if (ok) { npuProgress.value = null; L.i("NPU 组件已下载（$arch）") }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { onDone(ok) }
        }
    }
    fun npuCancel() { QnnPack.cancel = true }
    fun npuDelete() { npuArch()?.let { QnnPack.delete(QnnPack.appDir(ctx, it)) }; npuProgress.value = null }

    /** 本机 CPU 是否支持 NEON fp16 声码器（ARMv8.2 asimdhp） */
    fun neonVocoderSupported(): Boolean = NeonVocoder.fp16Supported()
    fun aiIndex(): Float = prefs.getFloat("ai_index", 0.3f)
    /** 检索比例：不重载模型，松手后推给运行中的引擎 */
    fun setAiIndex(v: Float) {
        prefs.edit().putFloat("ai_index", v).apply()
        com.taocrypt.micmask.inject.MicInjector.tuneIdx = v
        clipEngine?.indexRate = v
    }
    fun voiceHasIndex(): Boolean = ModelStore.currentVoice(ctx)?.let { ModelStore.hasIndex(ctx, it) } == true
    /** AI 实时高级参数；运行中会推给注入进程（档位/线程变了会重载模型，约停顿 1~3 秒） */
    fun setAiTune(tier: Int = _state.value.aiTier, gate: Float = _state.value.aiGate, feat: Int = _state.value.aiFeatTh, syn: Int = _state.value.aiSynTh) {
        val st = _state.value
        if (tier == st.aiTier && gate == st.aiGate && feat == st.aiFeatTh && syn == st.aiSynTh) return
        _state.value = st.copy(aiTier = tier, aiGate = gate, aiFeatTh = feat, aiSynTh = syn)
        prefs.edit().putInt("ai_tier", tier).putFloat("ai_gate", gate).putInt("ai_feat_th", feat).putInt("ai_syn_th", syn).apply()
        syncTune()
        L.i("AI 高级参数：档位=$tier 门限=${gate}dB 线程=$feat/$syn")
    }
    /** 滑杆松手 / 选项点下后推给运行中的引擎 */
    /** round7 R1：800 ms 防抖。连点档位 / 连拖线程滑杆只推最后一次，避免注入进程 1–2 s 内连续重载模型 */
    @Volatile private var tuneJob: kotlinx.coroutines.Job? = null
    fun commitAiTune() {
        if (!(_state.value.liveOn && _state.value.liveMode == 0)) return
        tuneJob?.cancel()
        tuneJob = viewModelScope.launch {
            kotlinx.coroutines.delay(800)
            if (_state.value.liveOn && _state.value.liveMode == 0) Thread { com.taocrypt.micmask.inject.MicInjector.pushTune() }.start()
        }
    }
    /** 软件回声消除（WebRTC AEC3）0=关 1=开；默认关。变声中改了即推给 shell（AI / 普通变声都生效） */
    /** 通话时自动重新接管（默认开）：进入通话后迟迟看不到目标应用录音时，撤掉注入让它先开麦再接管 */
    fun callRecycle(): Boolean = prefs.getBoolean("call_recycle", true)
    fun setCallRecycle(on: Boolean) {
        prefs.edit().putBoolean("call_recycle", on).apply()
        com.taocrypt.micmask.inject.MicInjector.tuneCallRecycle = on
        L.i("UI 通话接管 → ${if (on) "开" else "关"}")
        if (_state.value.liveOn) Thread { com.taocrypt.micmask.inject.MicInjector.pushTune() }.start()
    }
    fun aecMode(): Int = prefs.getInt("aec_mode", 0)
    fun setAecMode(v: Int) {
        val n = v.coerceIn(0, 1)
        prefs.edit().putInt("aec_mode", n).apply()
        com.taocrypt.micmask.inject.MicInjector.tuneAec = n
        L.i("UI 软件回声消除 → ${if (n != 0) "开" else "关"}")
        if (_state.value.liveOn && _state.value.liveMode == 0) commitAiTune()
        else if (_state.value.liveOn) Thread { com.taocrypt.micmask.inject.MicInjector.pushTune() }.start()
    }
    /** 输入麦克风 0=自动 1=机身麦 2=耳机麦 3=蓝牙耳机（phone15）；变声中改了即推给 shell（每 1 s 重选时生效） */
    fun aiMic(): Int = prefs.getInt("ai_mic", 0).coerceIn(0, 3)
    fun setAiMic(v: Int) {
        val n = v.coerceIn(0, 3)
        prefs.edit().putInt("ai_mic", n).apply()
        com.taocrypt.micmask.inject.MicInjector.tuneMic = n
        L.i("输入麦克风 → ${listOf("自动", "机身麦", "耳机麦", "蓝牙耳机")[n]}" + if (n == 3) "（已连接的蓝牙耳机麦：${btInputNames().ifEmpty { "无" }}）" else "")
        // round7 N9：注入进程只为传音（接收注入 / 发送取点）在跑时也下发；App 自己录音的传音发送下次开麦生效
        if (_state.value.liveOn) Thread { com.taocrypt.micmask.inject.MicInjector.pushTune() }.start()
        else Thread { com.taocrypt.micmask.inject.MicInjector.pushTuneIfAlive() }.start()
    }
    /** 当前能看到的蓝牙耳机输入（SCO / LE Audio），给设置页提示用 */
    fun btInputNames(): String = runCatching {
        val am = ctx.getSystemService(android.media.AudioManager::class.java)
        am.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS).filter { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == 26 }
            .joinToString("、") { it.productName.toString().ifBlank { if (it.type == 26) "LE Audio" else "SCO" } }
    }.getOrDefault("")
    fun btConnectGranted(): Boolean = android.os.Build.VERSION.SDK_INT < 31 ||
        ctx.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
    fun aiPin(): Boolean = prefs.getBoolean("ai_pin", true)
    fun setAiPin(on: Boolean) {
        prefs.edit().putBoolean("ai_pin", on).apply()
        com.taocrypt.micmask.inject.MicInjector.tunePin = on
        L.i("AI 推理绑大核 → $on")
    }
    /** 高级页「恢复默认」后自增，界面据此刷新本地开关状态 */
    val aiResetGen = androidx.compose.runtime.mutableIntStateOf(0)
    fun resetAiTune() {
        setAiTune(0, LiveRvc.GATE_DB, 3, 4); setAiIndex(0.3f); setAiVocoder(0); setAiHubNpu(false)
        setAiRms(0f); setAiFormant(0f); setAiPin(true); setAiMic(0)
        prefs.edit().putBoolean("ai_phase_lock", false).putBoolean("ai_dn_in", false).putBoolean("ai_dn_out", false).apply()
        com.taocrypt.micmask.inject.MicInjector.tunePl = false; com.taocrypt.micmask.inject.MicInjector.tuneDnIn = false; com.taocrypt.micmask.inject.MicInjector.tuneDnOut = false
        commitAiTune(); aiResetGen.intValue++
    }
    /** 按模式开始/停止；运行中切到别的模式会先停再按新模式重启 */
    fun startMode(mode: Int) {
        if (com.taocrypt.micmask.link.LinkHub.rxInjecting && !_state.value.liveOn) { _state.value = _state.value.copy(toast = tr("传音接收正在注入，请先在「传音」页关闭接收")); return }
        if (mode == 2 && !com.taocrypt.micmask.inject.MicInjector.liveOn && speakerMode()) { _state.value = _state.value.copy(toast = tr("外放模式下声卡不可用（需要 Shizuku）")); return }
        val st = _state.value
        if (st.liveOn) {
            if (st.liveMode == mode) { toggleLive(); return }
            val needRestart = (mode == 0) != (st.liveMode == 0)
            selectMode(mode)
            if (needRestart) { toggleLive(); viewModelScope.launch { kotlinx.coroutines.delay(900); toggleLive() } }
            else { com.taocrypt.micmask.inject.MicInjector.setLiveSemis(_state.value.liveSemis); com.taocrypt.micmask.inject.MicInjector.setFx(activeFx())
                com.taocrypt.micmask.inject.MicInjector.modeLabel = listOf(tr("AI 变声"), tr("普通变声"), tr("虚拟声卡")).getOrNull(_state.value.liveMode); LiveService.refresh(ctx) }
            return
        }
        selectMode(mode); toggleLive()
    }
    /** 悬浮窗（普通模式）只切换录播用的模式，不启动 */
    fun pickMode(mode: Int) { if (!_state.value.liveOn) selectMode(mode.coerceIn(0, 1)) }
    private fun selectMode(mode: Int) {
        val semis = when (mode) { 0 -> prefs.getFloat("ai_semis", 0f); 1 -> _state.value.pitchSemis; else -> 0f }
        _state.value = _state.value.copy(liveMode = mode, liveAi = mode == 0, liveSemis = semis)
        prefs.edit().putInt("live_mode", mode).apply()
        com.taocrypt.micmask.inject.MicInjector.modeLabel = listOf(tr("AI 变声"), tr("普通变声"), tr("虚拟声卡")).getOrNull(mode)
        L.i("UI 模式 → ${listOf("AI", "普通", "声卡")[mode]} 半音=$semis")
    }

    fun setVoiceTab(t: Int) { _state.value = _state.value.copy(voiceTab = t); prefs.edit().putInt("voice_tab", t).apply() }

    // ------------------------------------------------ 语音包
    private var sfxJob: kotlinx.coroutines.Job? = null
    fun refreshSounds() {
        viewModelScope.launch {
            val l = kotlinx.coroutines.withContext(Dispatchers.IO) { SoundBoard.installBuiltins(ctx); SoundBoard.list(ctx) }
            _state.value = _state.value.copy(sounds = l)
        }
    }
    fun setSfxTab(t: Int) { _state.value = _state.value.copy(sfxTab = t, sfxSel = null); prefs.edit().putInt("sfx_tab", t).apply() }
    fun setGridLayout(v: Boolean) { _state.value = _state.value.copy(gridLayout = v); prefs.edit().putBoolean("grid_layout", v).apply() }
    /** fx=true 导入效果包（只认 .mim3）；false 导入本地音频 */
    fun importSounds(uris: List<Uri>, fx: Boolean = false) {
        if (uris.isEmpty() || _state.value.sfxBusy.isNotEmpty()) return
        val ok0 = if (fx) uris.filter { SoundBoard.isMim3(ctx, it) } else uris
        val skipped = uris.size - ok0.size
        if (ok0.isEmpty()) { _state.value = _state.value.copy(toast = tr("音效包只支持 .mim3 文件")); return }
        viewModelScope.launch {
            var ok = 0; var fail = ""
            ok0.forEachIndexed { i, u ->
                _state.value = _state.value.copy(sfxBusy = tr("正在解码 {0}/{1}…", i + 1, ok0.size))
                kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { if (fx) SoundBoard.importMim3Uri(ctx, u).size else { SoundBoard.importUri(ctx, u, SoundBoard.PACK_LOCAL); 1 } } }
                    .onSuccess { ok += it }.onFailure { L.e("素材导入失败", it); fail = it.message ?: tr("未知错误") }
            }
            _state.value = _state.value.copy(sfxBusy = "", sounds = SoundBoard.list(ctx),
                toast = tr("已导入 {0} 个", ok) + (if (skipped > 0) tr("，跳过 {0} 个非 .mim3", skipped) else "") + if (fail.isNotEmpty()) tr("，失败：{0}", fail) else "")
        }
    }
    /** 页面内试听：走扬声器，不进麦克风；再点同一个停止 */
    fun previewSound(id: String) {
        if (_state.value.sfxPreview == id) { stopPreview(); return }
        val s = _state.value.sounds.firstOrNull { it.id == id } ?: return
        _state.value = _state.value.copy(sfxPreview = id)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { SoundPreview.play(s.file, _state.value.sfxGain) { if (_state.value.sfxPreview == id) _state.value = _state.value.copy(sfxPreview = null) } }
                .onFailure { L.e("试听失败", it); _state.value = _state.value.copy(sfxPreview = null, toast = tr("试听失败")) }
        }
    }
    fun stopPreview() { SoundPreview.stop(); if (_state.value.sfxPreview != null) _state.value = _state.value.copy(sfxPreview = null) }
    fun downloadRepoSound(r: com.taocrypt.micmask.repo.ModelRepo.RSound) {
        if (_state.value.sfxBusy.isNotEmpty()) return
        _state.value = _state.value.copy(sfxBusy = tr("正在下载 {0}…", r.name))
        viewModelScope.launch {
            val res = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { com.taocrypt.micmask.repo.ModelRepo.downloadSound(ctx, r) } }
            _state.value = _state.value.copy(sfxBusy = "", sounds = SoundBoard.list(ctx),
                toast = res.fold({ tr("已加入音效包：{0}", r.name) }, { L.e("素材下载失败", it); tr("下载失败：{0}", it.message) }))
        }
    }
    /** 自定义分组：多个音频打包成 .mim3（原样不转码），可选同时导入本机 */
    fun buildMim3(group: String, author: String, desc: String, items: List<SoundBoard.PackItem>, alsoImport: Boolean) {
        if (_state.value.sfxBusy.isNotEmpty()) return
        if (group.isBlank()) { _state.value = _state.value.copy(toast = tr("先填分组名")); return }
        if (items.isEmpty()) { _state.value = _state.value.copy(toast = tr("先选音频")); return }
        _state.value = _state.value.copy(sfxBusy = tr("正在打包…"))
        viewModelScope.launch {
            val r = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching {
                val path = SoundBoard.buildMim3(ctx, group, author, desc, items)
                var n = 0
                if (alsoImport) {
                    val tmp = java.io.File(ctx.cacheDir, "self.mim3")
                    // 直接再读一遍生成的文件导入，保证和别人拿到的一致
                    val uri = ctx.contentResolver.query(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(android.provider.MediaStore.Downloads._ID),
                        android.provider.MediaStore.Downloads.DISPLAY_NAME + "=?", arrayOf(path.substringAfterLast('/')), android.provider.MediaStore.Downloads.DATE_ADDED + " DESC")
                        ?.use { c -> if (c.moveToFirst()) android.content.ContentUris.withAppendedId(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)) else null }
                    if (uri != null) { ctx.contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { i.copyTo(it) } }
                        n = SoundBoard.importMim3(ctx, tmp, group).size; tmp.delete() }
                }
                path to n
            } }
            _state.value = _state.value.copy(sfxBusy = "", sounds = SoundBoard.list(ctx), toast = r.fold(
                { (p, n) -> tr("已打包到 {0}", p) + if (n > 0) tr("，并导入 {0} 个", n) else "" }, { L.e("mim3 打包失败", it); tr("打包失败：{0}", it.message) }))
        }
    }
    fun packInfo(group: String) = SoundBoard.packInfo(ctx, group)
    fun fxGroups() = SoundBoard.fxGroups(ctx)
    /** 文件变声结果加进音效包分组 */
    fun addFileToGroup(f: File, group: String, name: String) {
        val g = SoundBoard.safe(group.ifBlank { tr("我的音效") })
        if (g == SoundBoard.PACK_LOCAL) { _state.value = _state.value.copy(toast = tr("分组名不能叫「本地」")); return }
        viewModelScope.launch {
            val r = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { SoundBoard.importFile(ctx, f, g, SoundBoard.safe(name.ifBlank { f.nameWithoutExtension }.take(40))) } }
            _state.value = _state.value.copy(sounds = SoundBoard.list(ctx),
                toast = r.fold({ tr("已加入「{0}」", if (g == SoundBoard.PACK_FX) tr("预设音效") else g) }, { L.e("加入音效包失败", it); tr("加入失败：{0}", it.message) }))
        }
    }
    /** 文件变声结果：有 Shizuku 送麦，没有就设为待发送（交给变声页的悬浮球外放） */
    fun sendOrArm(f: File) {
        if (speakerMode()) { armQqPending(f); runCatching { playPendingNow() }; _state.value = _state.value.copy(toast = tr("正在外放")) }
        else sendFileToMic(f, f.nameWithoutExtension)
    }

    /** 把单独的 mp3 等音频直接加进音效包的某个分组（新分组会自动创建） */
    fun importToGroup(uris: List<Uri>, group: String) {
        val g = SoundBoard.safe(group.ifBlank { tr("我的音效") })
        if (uris.isEmpty() || _state.value.sfxBusy.isNotEmpty()) return
        if (g == SoundBoard.PACK_LOCAL) { _state.value = _state.value.copy(toast = tr("分组名不能叫「本地」")); return }
        viewModelScope.launch {
            var ok = 0; var fail = ""
            uris.forEachIndexed { i, u ->
                _state.value = _state.value.copy(sfxBusy = tr("正在添加 {0}/{1}…", i + 1, uris.size))
                kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { SoundBoard.importUri(ctx, u, g) } }
                    .onSuccess { ok++ }.onFailure { fail = it.message ?: tr("解码失败"); L.e("添加音效失败", it) }
            }
            _state.value = _state.value.copy(sfxBusy = "", sounds = SoundBoard.list(ctx),
                toast = tr("已添加 {0} 个到「{1}」", ok, if (g == SoundBoard.PACK_FX) tr("预设音效") else g) + if (fail.isNotEmpty()) tr("，{0} 个失败：{1}", uris.size - ok, fail) else "")
        }
    }
    /** 把音效包里一个分组导出成 .mim3 */
    fun exportGroup(group: String) {
        if (_state.value.sfxBusy.isNotEmpty()) return
        _state.value = _state.value.copy(sfxBusy = tr("正在导出…"))
        viewModelScope.launch {
            val r = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { SoundBoard.exportGroup(ctx, group) } }
            _state.value = _state.value.copy(sfxBusy = "", toast = r.fold({ tr("已导出到 {0}", it) }, { L.e("mim3 导出失败", it); tr("导出失败：{0}", it.message) }))
        }
    }
    /** round11 P1-c：清除换源记录（换源全部无效 / 源 7 会被抢占的学习记录） */
    fun clearSwitchRecords() {
        viewModelScope.launch {
            val r = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { com.taocrypt.micmask.inject.MicInjector.clearSwitchRecords(ctx) } }
            _state.value = _state.value.copy(toast = r.getOrElse { L.e("清除换源记录失败", it); tr("操作失败：{0}", it.message) })
        }
    }
    /** 兜底：退出后仍在变声、停不下来时，结束所有注入进程（含卡死、孤儿的），真麦克风随之还原 */
    fun forceStopInjectors() {
        stopAll()
        _state.value = _state.value.copy(toast = tr("正在结束注入进程…"))
        viewModelScope.launch {
            val r = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { com.taocrypt.micmask.inject.MicInjector.forceKillAll(ctx) } }
            _state.value = _state.value.copy(toast = r.getOrElse { L.e("停止注入失败", it); tr("操作失败：{0}", it.message) })
        }
    }

    /** 一键还原：把被设成 ignore/deny 的 PLAY_AUDIO 改回 allow，并清掉残留注入进程 */
    fun repairAudio() {
        if (_state.value.sfxBusy.isNotEmpty()) return
        stopAll()
        _state.value = _state.value.copy(toast = tr("正在检查…"))
        viewModelScope.launch {
            val r = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { com.taocrypt.micmask.inject.MicInjector.repairAudio(ctx) } }
            _state.value = _state.value.copy(toast = r.getOrElse { L.e("音频还原失败", it); tr("还原失败：{0}", it.message) })
        }
    }
    fun soundInstalled(r: com.taocrypt.micmask.repo.ModelRepo.RSound) = _state.value.sounds.any { it.id == r.id }
    private fun presetId(id: String) = _state.value.sounds.firstOrNull { it.id == id }?.let { SoundBoard.isPreset(it) } == true
    fun sfxSelStart(id: String) {
        if (presetId(id)) { _state.value = _state.value.copy(toast = tr("预设音效不能删除或改名")); return }
        _state.value = _state.value.copy(sfxSel = (_state.value.sfxSel ?: emptySet()) + id)
    }
    fun sfxSelToggle(id: String) {
        if (presetId(id)) { _state.value = _state.value.copy(toast = tr("预设音效不能删除或改名")); return }
        val c = _state.value.sfxSel ?: emptySet(); _state.value = _state.value.copy(sfxSel = if (id in c) c - id else c + id)
    }
    fun sfxSelSet(ids: Set<String>) { _state.value = _state.value.copy(sfxSel = ids.filterNot { presetId(it) }.toSet()) }
    fun sfxRename(id: String) { _state.value = _state.value.copy(sfxRename = id, sfxSel = null) }
    fun sfxRenameDone() { _state.value = _state.value.copy(sfxRename = null) }
    fun sfxSelEnd() { _state.value = _state.value.copy(sfxSel = null) }
    /** 删除多选的素材 */
    fun deleteSelectedSounds() {
        val ids = _state.value.sfxSel ?: return
        val del = _state.value.sounds.filter { it.id in ids && !SoundBoard.isPreset(it) }
        if (del.any { it.id == _state.value.sfxPlaying }) stopSound()
        if (del.any { it.id == _state.value.sfxPreview }) stopPreview()
        del.forEach { SoundBoard.delete(it) }
        _state.value = _state.value.copy(sfxSel = null, toast = tr("已删除 {0} 个", del.size))
        L.i("多选删除素材 ${del.size} 个")
        refreshSounds()
    }
    /** 整组删除 */
    fun deleteGroup(pack: String) {
        val del = _state.value.sounds.filter { it.pack == pack && !SoundBoard.isPreset(it) }
        if (del.any { it.id == _state.value.sfxPlaying }) stopSound()
        if (del.any { it.id == _state.value.sfxPreview }) stopPreview()
        del.forEach { SoundBoard.delete(it) }
        if (pack != SoundBoard.PACK_FX) File(SoundBoard.dir(ctx), pack).takeIf { it.isDirectory }?.deleteRecursively()
        _state.value = _state.value.copy(sfxSel = null, toast = tr("已删除分组（{0} 个）", del.size))
        L.i("删除分组 $pack ${del.size} 个")
        refreshSounds()
    }
    fun deleteSound(s: SoundBoard.Sound) { if (_state.value.sfxPlaying == s.id) stopSound(); SoundBoard.delete(s); refreshSounds() }
    fun renameSound(s: SoundBoard.Sound, n: String) { if (!SoundBoard.rename(s, n)) _state.value = _state.value.copy(toast = tr("重名或无法改名")); refreshSounds() }
    fun setSfxGain(v: Float) { _state.value = _state.value.copy(sfxGain = v); prefs.edit().putFloat("sfx_gain", v).apply() }
    fun setSfxLoop(v: Boolean) { _state.value = _state.value.copy(sfxLoop = v); prefs.edit().putBoolean("sfx_loop", v).apply() }
    /** 送音时同时外放：[fx]=true 音效包页，false 本地音频页 */
    fun setSfxMonitor(fx: Boolean, v: Boolean) {
        _state.value = if (fx) _state.value.copy(sfxMonFx = v) else _state.value.copy(sfxMonLocal = v)
        prefs.edit().putBoolean(if (fx) "sfx_mon_fx" else "sfx_mon_local", v).apply()
        if (!v && _state.value.sfxPlaying != null && com.taocrypt.micmask.inject.MicInjector.liveOn) SpeakerSfx.stopSfx()
        L.i("UI 送音时同时外放（${if (fx) "音效包" else "本地音频"}）→ $v")
    }
    private fun stopSoundLocal() { sfxJob?.cancel(); sfxJob = null; if (_state.value.sfxPlaying != null) _state.value = _state.value.copy(sfxPlaying = null) }
    fun stopSound() { stopSoundLocal(); com.taocrypt.micmask.inject.MicInjector.stopSfx(); SpeakerSfx.stopSfx() }
    /** 点一下播放（再点同一个停止）。没在变声时自动以声卡模式打开麦克风通道。 */
    /** 悬浮窗长按音效：只从扬声器外放（不进麦克风）；再长按同一个停止 */
    fun playSoundSpeaker(id: String) {
        if (_state.value.sfxPlaying == id) { stopSound(); return }
        val s = _state.value.sounds.firstOrNull { it.id == id } ?: SoundBoard.find(ctx, id) ?: return
        sfxJob?.cancel()
        _state.value = _state.value.copy(sfxPlaying = id, toast = tr("外放：{0}", s.name))
        sfxJob = viewModelScope.launch {
            val n = kotlinx.coroutines.withContext(Dispatchers.IO) { SpeakerSfx.playSfx(s.file, _state.value.sfxGain, _state.value.sfxLoop) }
            if (n <= 0) { _state.value = _state.value.copy(sfxPlaying = null, toast = tr("播放失败")); return@launch }
            if (!_state.value.sfxLoop) { kotlinx.coroutines.delay(n * 1000L / SoundBoard.SR + 100); if (_state.value.sfxPlaying == id) _state.value = _state.value.copy(sfxPlaying = null) }
        }
    }

    fun playSound(id: String) {
        if (_state.value.sfxPlaying == id) { stopSound(); return }
        val s = _state.value.sounds.firstOrNull { it.id == id } ?: SoundBoard.find(ctx, id) ?: return
        sfxJob?.cancel()
        _state.value = _state.value.copy(sfxPlaying = id)
        sfxJob = viewModelScope.launch {
            val inj = com.taocrypt.micmask.inject.MicInjector
            if (!inj.liveOn && speakerMode()) {
                // 外放模式：直接从扬声器放
                val n = kotlinx.coroutines.withContext(Dispatchers.IO) { SpeakerSfx.playSfx(s.file, _state.value.sfxGain, _state.value.sfxLoop) }
                if (n <= 0) { _state.value = _state.value.copy(sfxPlaying = null, toast = tr("播放失败")); return@launch }
                if (!_state.value.sfxLoop) { kotlinx.coroutines.delay(n * 1000L / SoundBoard.SR + 100); if (_state.value.sfxPlaying == id) _state.value = _state.value.copy(sfxPlaying = null) }
                return@launch
            }
            if (!inj.liveOn) {
                if (!_state.value.liveOn) { _state.value = _state.value.copy(toast = tr("未在变声，已自动用声卡模式打开麦克风通道")); selectMode(2); toggleLive() }
                var w = 0
                while (!inj.liveOn && w < 150) { kotlinx.coroutines.delay(100); w++ }
                if (!inj.liveOn) { _state.value = _state.value.copy(sfxPlaying = null, toast = tr("麦克风通道没打开，播放失败")); return@launch }
                kotlinx.coroutines.delay(300)
            }
            val n = kotlinx.coroutines.withContext(Dispatchers.IO) { inj.playSfx(s.file, _state.value.sfxGain, _state.value.sfxLoop) }
            if (n <= 0) { _state.value = _state.value.copy(sfxPlaying = null, toast = tr("播放失败")); return@launch }
            // 送音时同时外放：同一份素材在 App 里用媒体流（USAGE_MEDIA，音量跟随媒体音量、走当前输出）再放一份给自己听。
            // 与注入路径无关（AudioPolicy 注入、进程内供音模块都一样）；耳返开着时耳返里已经有它，不重复放。
            val mon = if (SoundBoard.isFx(s)) _state.value.sfxMonFx else _state.value.sfxMonLocal
            if (mon && !(_state.value.liveMonitor && inj.liveOn))
                kotlinx.coroutines.withContext(Dispatchers.IO) { SpeakerSfx.playSfx(s.file, _state.value.sfxGain, _state.value.sfxLoop) }
            if (!_state.value.sfxLoop) {
                kotlinx.coroutines.delay(n * 1000L / SoundBoard.SR + 100)
                if (_state.value.sfxPlaying == id) _state.value = _state.value.copy(sfxPlaying = null)
            }
        }
    }

    fun setLiveFloat(on: Boolean) {
        if (on && !canFloat()) { _state.value = _state.value.copy(toast = tr("请先授予「显示在其他应用上层」权限")); requestFloatPermission(); return }
        prefs.edit().putBoolean("lf_on", on).apply()
        LiveFloatService.toggle(ctx, on)
        _state.value = _state.value.copy(liveFloat = on)
    }
    /** 启动时恢复上次的悬浮窗开关 */
    private fun restoreLiveFloat() {
        if (CrashGuard.safeMode) return   // 安全模式不恢复悬浮窗
        if (prefs.getBoolean("lf_on", false) && !LiveFloatService.running && canFloat()) {
            LiveFloatService.toggle(ctx, true); _state.value = _state.value.copy(liveFloat = true)
            L.i("UI 恢复悬浮窗")
        }
    }
    fun refreshLiveFloat() { _state.value = _state.value.copy(liveFloat = LiveFloatService.running) }

    fun setLiveMonitor(on: Boolean) {
        _state.value = _state.value.copy(liveMonitor = on)
        prefs.edit().putBoolean("monitor", on).apply()
        com.taocrypt.micmask.inject.MicInjector.setMonitor(on)
        L.i("UI 耳返 → $on")
    }

    /** 录制预览：录 [sec] 秒变声结果，录完自动在本机回放（需实时变声在运行） */
    private var recJob: kotlinx.coroutines.Job? = null
    /** 按住录制：down=true 开始；松手 down=false 回放；cancel=true 丢弃 */
    fun holdPreview(down: Boolean, cancel: Boolean = false) {
        val inj = com.taocrypt.micmask.inject.MicInjector
        if (down) {
            if (!inj.liveOn) { _state.value = _state.value.copy(toast = tr("先开始变声，再按住录制预览")); return }
            recJob?.cancel()
            inj.capturePreview(30)
            recJob = viewModelScope.launch {
                var t = 0
                while (t < 30) { _state.value = _state.value.copy(previewPhase = 1, previewLeft = t.coerceAtLeast(1)); kotlinx.coroutines.delay(1000); t++ }
                finishPreview()   // 录满 30 秒自动结束
            }
        } else {
            if (_state.value.previewPhase != 1) return
            recJob?.cancel()
            if (cancel) {
                inj.capturePreview(-1); _state.value = _state.value.copy(previewPhase = 0, previewLeft = 0)
                L.i("UI 预览 取消")
            } else recJob = viewModelScope.launch { finishPreview() }
        }
    }

    /** 松手：等变声尾巴（转换中）→ 回放（播放中，倒计时）→ 空闲 */
    private suspend fun finishPreview() {
        val r = withContext(Dispatchers.IO) { com.taocrypt.micmask.inject.MicInjector.capturePreview(0) }
        val tail = r[0]; val dur = r[1]
        L.i("UI 预览 松手回放 尾巴=${tail}ms 时长=${dur}ms")
        if (dur <= 0) { _state.value = _state.value.copy(previewPhase = 0, previewLeft = 0, toast = tr("太短了，按住多说一会儿")); return }
        _state.value = _state.value.copy(previewPhase = 2, previewLeft = 0)
        kotlinx.coroutines.delay(tail.toLong() + 150)
        var left = dur
        while (left > 0) {
            _state.value = _state.value.copy(previewPhase = 3, previewLeft = (left + 999) / 1000)
            val step = minOf(left, 1000); kotlinx.coroutines.delay(step.toLong()); left -= step
        }
        _state.value = _state.value.copy(previewPhase = 0, previewLeft = 0)
    }

    fun exportLogs() {
        _state.value = _state.value.copy(logMsg = tr("正在导出…"))
        Thread {
            val m = runCatching { tr("已导出到 ") + L.exportToDownloads(ctx) }.getOrElse { tr("导出失败：{0}", it.message) }
            _state.value = _state.value.copy(logMsg = m)
        }.start()
    }

    /** 性能测试：在本机实测各档合成器，选能稳定跑的最低延迟档，结果记住 */
    fun dismissBenchDialog() { _state.value = _state.value.copy(benchDialog = null) }
    fun baseMissing(): Boolean = ModelStore.locate(ctx, ModelStore.HUBERT) == null || ModelStore.locate(ctx, ModelStore.RMVPE) == null
    fun dismissBaseDialog() { _state.value = _state.value.copy(baseMissDialog = false) }
    fun runLiveBench() {
        if (com.taocrypt.micmask.inject.MicInjector.liveOn || _state.value.liveBenching) return
        if (!LiveRvc.modelPresent(ctx)) { _state.value = _state.value.copy(liveBench = tr("缺实时变声模型，先在模型页导入")); return }
        _state.value = _state.value.copy(liveBenching = true, liveMsg = tr("性能测试中，约 1–2 分钟…"))
        Thread {
            // 用「全自动」测：档位自动、声码器各方式都测，装了 NPU 组件就连 HuBERT 也试 NPU；测完把最快的配置存下来
            val inj = com.taocrypt.micmask.inject.MicInjector
            val oldTier = inj.tuneTier; val oldVoc = inj.tuneVoc
            inj.tuneTier = 0; inj.tuneVoc = if (npuInstalled()) 4 else 0
            val raw = try { inj.liveBench(ctx, ModelStore.liveNames(ctx)) } finally { inj.tuneTier = oldTier; inj.tuneVoc = oldVoc }
            val r = raw.substringBefore('§')
            L.i("UI 性能测试结果：$raw")
            var applied = ""
            raw.substringAfter('§', "").split(';').takeIf { it.size >= 2 && !r.startsWith("失败") }?.let { parts ->
                val kind = parts[0]; val hub = parts[1]
                // phone15：NPU/NEON 是「试跑出错」才落到 ORT 时，不把 ORT 钉成设置，留「自动」（每次开变声重新测速选最快，出错的那次不影响下次）
                val trialFailed = parts.getOrNull(2) == "fail" && kind == "ORT"
                val v = when (kind) { "NEON" -> 2; "NPU" -> 3; else -> if (trialFailed) 0 else 1 }
                if (trialFailed) L.w("UI 性能测试：拆分声码器试跑出错，声码器保持「自动」而不是钉成 ORT 整图")
                prefs.edit().putString("ai_vocoder", when (v) { 2 -> "neon16"; 3 -> "npu"; 0 -> "auto"; else -> "ort" }).putBoolean("ai_hubert_npu", hub == "1").apply()
                setAiTune(tier = 0)
                inj.tuneVoc = aiTuneVoc(); commitAiTune()
                // 线程寻优：在已选声码器下试几组「特征/合成」线程，取两段较慢者最小、其次总和最小的一组
                val cores = Runtime.getRuntime().availableProcessors()
                fun ms(x: String, k: String) = Regex("$k (\\d+)ms").find(x)?.groupValues?.get(1)?.toIntOrNull()
                // round10 P1（7 Gen 3）：特征 / 合成是分开单测的，实际两段并行跑。绑大核时两段合计线程不超过大核数（4 大核上 4/4 = 8 线程互相抢核，实测慢 1.7–2 倍）；
                // 不绑或大核不可区分时以核心数为上限。当前设置本身超限（旧版测出的手动 4/4）时不作为候选
                val nBig = if (aiPin()) CpuPin.bigCores().size else 0
                val thLim = if (nBig >= 2) nBig else cores
                val curF = _state.value.aiFeatTh; val curS = _state.value.aiSynTh
                val curDefault = curF == LiveRvc.FEAT_THREADS && curS == LiveRvc.SYN_THREADS   // 默认 3/4 由 LiveRvc.effThreads 自动串行 / 自适应，不算超限
                val curOk = curDefault || curF + curS <= thLim
                L.i("UI 性能测试：线程候选上限 两段合计 ≤ $thLim（${if (nBig >= 2) "绑大核，大核 $nBig 个" else "核心 $cores"}）；当前 $curF/$curS${if (curOk) "" else " 超限，不保留"}")
                var best = Triple(curF, curS, if (curOk) (ms(r, "特征") ?: 9999) to (ms(r, "合成") ?: 9999) else 99999 to 99999)
                for ((f, s) in listOf(1 to 2, 2 to 2, 1 to 3, 2 to 3, 3 to 3, 3 to 4, 4 to 4, 2 to 4, 4 to 3)) {
                    if (f + s > thLim || (f == best.first && s == best.second)) continue
                    _state.value = _state.value.copy(liveMsg = tr("性能测试：试线程 {0}/{1}…", f, s))
                    inj.tuneFeat = f; inj.tuneSyn = s
                    val x = runCatching { inj.liveBench(ctx, ModelStore.liveNames(ctx)) }.getOrDefault("失败").substringBefore('§')
                    val a = ms(x, "特征") ?: continue; val b = ms(x, "合成") ?: continue
                    L.i("UI 线程 $f/$s：特征 ${a}ms 合成 ${b}ms")
                    val (pa, pb) = best.third
                    if (maxOf(a, b) < maxOf(pa, pb) - 5 || (maxOf(a, b) <= maxOf(pa, pb) + 5 && a + b < pa + pb - 5)) best = Triple(f, s, a to b)
                }
                setAiTune(feat = best.first, syn = best.second)
                prefs.edit().putInt("ai_feat_th", best.first).putInt("ai_syn_th", best.second).apply()
                syncTune(); commitAiTune()
                applied = tr("已自动采用：档位自动 · 声码器 {0} · HuBERT {1} · 线程 {2}/{3}", if (trialFailed) tr("自动（NPU 试跑出错，未固定为 ORT）") else kind, if (hub == "1") "NPU" else "CPU", best.first, best.second)
                L.i("UI 性能测试：$applied")
            }
            if (!r.startsWith("失败")) ctx.getSharedPreferences("live", 0).edit().putString("bench_" + _state.value.liveVoice, r).apply()
            _state.value = _state.value.copy(liveBenching = false, liveBench = r, liveMsg = if (r.startsWith("失败")) r else applied.ifEmpty { tr("性能测试完成") },
                benchDialog = if (r.startsWith("失败")) r else listOf(applied.ifEmpty { tr("性能测试完成") }, r).joinToString("\n\n"))
        }.start()
    }

    // ---------------------------------------------------------------- v2 模型仓库 / 音色管理
    private var repoManifest: com.taocrypt.micmask.repo.ModelRepo.Manifest? = null

    // ---- 本地音色排序：置顶的在前（按置顶先后），其余按拖动后的顺序，新下载的排最后 ----
    private fun packsOff(): Set<String> = prefs.getString("packsOff", "")!!.split('\n').filter { it.isNotEmpty() }.toSet()
    fun togglePack(pack: String, on: Boolean) {
        val s = _state.value.packsOff.toMutableSet(); if (on) s.remove(pack) else s.add(pack)
        prefs.edit().putString("packsOff", s.joinToString("\n")).apply()
        _state.value = _state.value.copy(packsOff = s)
        L.i("UI 音效包 $pack ${if (on) "开启" else "关闭"}")
    }
    private fun voicePins(): Set<String> = prefs.getString("voicePins", "")!!.split('\n').filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
    private fun orderVoices(all: List<String>): List<String> {
        val ord = prefs.getString("voiceOrder", "")!!.split('\n').filter { it.isNotEmpty() }
        val pins = voicePins()
        val idx = { v: String -> ord.indexOf(v).let { if (it < 0) Int.MAX_VALUE else it } }
        return all.sortedWith(compareBy<String>({ if (it in pins) 0 else 1 }, { if (it in pins) pins.indexOf(it) else idx(it) }))
    }
    private fun saveVoiceOrder(l: List<String>, pins: Set<String>) {
        prefs.edit().putString("voiceOrder", l.joinToString("\n")).putString("voicePins", pins.joinToString("\n")).apply()
        _state.value = _state.value.copy(liveVoices = orderVoices(l), voicePins = pins)
    }
    fun togglePinVoice(v: String) {
        val p = LinkedHashSet(_state.value.voicePins); if (!p.remove(v)) p.add(v)
        saveVoiceOrder(_state.value.liveVoices, p)
    }
    /** 拖动排序：只在同一组内移动（置顶组 / 普通组），跨组以置顶状态为准 */
    fun moveVoice(from: Int, to: Int) {
        val l = _state.value.liveVoices.toMutableList()
        if (from !in l.indices || to !in l.indices || from == to) return
        val v = l.removeAt(from); l.add(to, v)
        val pins = _state.value.voicePins
        // 置顶组的顺序 = 拖完后它们在列表里的顺序
        saveVoiceOrder(l, l.filter { it in pins }.toCollection(LinkedHashSet()))
    }

    fun setRepoTab(t: String) { _state.value = _state.value.copy(repoTab = t) }
    fun setRepoQuery(q: String) { _state.value = _state.value.copy(repoQuery = q) }
    fun setRepoFilter(u: String) { _state.value = _state.value.copy(repoFilter = u) }
    fun setRepoUrl(v: String) = setRepos(listOf(RepoEntry(v.trim())))
    /** 保存仓库列表（去空、按地址去重）；旧键 repoUrl 同步为第一个启用的，降级到旧版本也能用 */
    fun setRepos(list: List<RepoEntry>, refresh: Boolean = false) {
        val l = list.map { it.copy(url = it.url.trim(), name = it.name.trim()) }.filter { it.url.isNotEmpty() }.distinctBy { it.url }
        val arr = org.json.JSONArray(); l.forEach { arr.put(org.json.JSONObject().put("url", it.url).put("name", it.name).put("on", it.on)) }
        val first = l.firstOrNull { it.on }?.url.orEmpty()
        prefs.edit().putString("repos", arr.toString()).putString("repoUrl", first).apply()
        _state.value = _state.value.copy(repos = l, repoUrl = first)
        if (refresh) refreshRepo()
    }
    /** 新增或修改（old 为原地址，null 表示新增） */
    fun saveRepo(old: String?, url: String, name: String) {
        val e = RepoEntry(url.trim(), name.trim(), true); val l = _state.value.repos
        setRepos(if (old == null) l + e else l.map { if (it.url == old) e.copy(on = it.on) else it }, refresh = true)
    }
    fun removeRepo(url: String) = setRepos(_state.value.repos.filter { it.url != url }, refresh = true)
    fun toggleRepo(url: String, on: Boolean) = setRepos(_state.value.repos.map { if (it.url == url) it.copy(on = on) else it }, refresh = true)
    /** 拖动排序结束时调用 */
    fun moveRepo(from: Int, to: Int) {
        val l = _state.value.repos.toMutableList()
        if (from !in l.indices || to !in l.indices || from == to) return
        l.add(to, l.removeAt(from)); setRepos(l, refresh = true)
    }

    fun refreshRepo() {
        if (_state.value.repoLoading) return
        val urls = _state.value.repos.filter { it.on }.map { it.url }
        if (urls.isEmpty()) {
            repoManifest = null
            _state.value = _state.value.copy(repoModels = emptyList(), repoSounds = emptyList(), repoTtsSize = 0L, repoOk = false, repoMsg = if (_state.value.repos.isEmpty()) tr("还没填模型仓库地址（设置页）") else tr("模型仓库都已关闭（设置页）")); return
        }
        _state.value = _state.value.copy(repoLoading = true, repoOk = false, repoMsg = tr("正在获取模型列表…"))
        viewModelScope.launch {
            val r = kotlinx.coroutines.withContext(Dispatchers.IO) { runCatching { com.taocrypt.micmask.repo.ModelRepo.fetchAll(urls) } }
            r.onSuccess { repoManifest = it; _state.value = _state.value.copy(repoSounds = it.sounds, repoTtsSize = it.ttsSize) }
            _state.value = _state.value.copy(repoLoading = false,
                repoOk = r.getOrNull()?.let { m -> !(m.errors.isNotEmpty() && m.models.isEmpty()) } ?: false,
                repoModels = r.getOrNull()?.models ?: _state.value.repoModels,
                // 多仓库时部分失败也照常显示能拿到的
                repoMsg = r.fold({ m -> when { m.errors.isNotEmpty() && m.models.isEmpty() -> tr("获取失败：") + m.errors.joinToString("；")
                    m.errors.isNotEmpty() -> tr("部分仓库获取失败：") + m.errors.joinToString("；"); m.models.isEmpty() -> tr("仓库里还没有模型"); else -> "" } },
                    { L.e("模型仓库获取失败", it); tr("获取失败：{0}", it.message) }))
        }
    }

    fun downloadRepoModel(m: com.taocrypt.micmask.repo.ModelRepo.RModel) {
        val man = repoManifest ?: return
        if (_state.value.dlId != null || com.taocrypt.micmask.inject.MicInjector.liveOn) return
        _state.value = _state.value.copy(dlId = m.id, dlProgress = 0f, dlName = "")
        com.taocrypt.micmask.repo.DownloadService.start(ctx, m.name.ifBlank { m.id })
        viewModelScope.launch {
            val r = try { kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching { com.taocrypt.micmask.repo.ModelRepo.download(ctx, man, m) { p, n -> _state.value = _state.value.copy(dlProgress = p, dlName = n); com.taocrypt.micmask.repo.DownloadService.progress(ctx, p, n) } }
            } } finally { com.taocrypt.micmask.repo.DownloadService.stop(ctx) }
            _state.value = _state.value.copy(dlId = null, dlName = "",
                toast = r.fold({ tr("已下载：{0}", m.name) }, { L.e("模型下载失败", it); tr("下载失败：{0}", it.message) }))
            if (r.isSuccess && m.name.isNotBlank()) ModelStore.voices(ctx).firstOrNull { it == m.id }?.let { ModelStore.setVoiceAlias(ctx, it, m.name) }
            refreshModels()
        }
    }

    /** 从模型仓库下载文件变声（句级）模型，只下缺的 */
    fun downloadFileModel() {
        if (_state.value.dlId != null) return
        val man = repoManifest
        if (man == null) { refreshRepo(); _state.value = _state.value.copy(toast = tr("正在获取仓库清单，稍后再点一次")); return }
        _state.value = _state.value.copy(dlId = "file", dlProgress = 0f, dlName = "")
        com.taocrypt.micmask.repo.DownloadService.start(ctx, tr("句级模型"))
        viewModelScope.launch {
            val r = try { kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching { com.taocrypt.micmask.repo.ModelRepo.downloadFileModel(ctx, man) { p, n -> _state.value = _state.value.copy(dlProgress = p, dlName = n); com.taocrypt.micmask.repo.DownloadService.progress(ctx, p, n) } }
            } } finally { com.taocrypt.micmask.repo.DownloadService.stop(ctx) }
            _state.value = _state.value.copy(dlId = null, dlName = "",
                toast = r.fold({ tr("句级模型已就绪") }, { L.e("句级模型下载失败", it); tr("下载失败：{0}", it.message) }))
            refreshModels()
        }
    }

    /** 从模型仓库下载 TTS 全套（模型 + 参考特征），只下缺的 */
    fun downloadTts() {
        if (_state.value.dlId != null) return
        val man = repoManifest
        if (man == null) { refreshRepo(); _state.value = _state.value.copy(toast = tr("正在获取仓库清单，稍后再点一次")); return }
        _state.value = _state.value.copy(dlId = "tts", dlProgress = 0f, dlName = "")
        com.taocrypt.micmask.repo.DownloadService.start(ctx, tr("TTS 模型"))
        viewModelScope.launch {
            val r = try { kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching { com.taocrypt.micmask.repo.ModelRepo.downloadTts(man, TtsAssetStore.dir(ctx)) { p, n -> _state.value = _state.value.copy(dlProgress = p, dlName = n); com.taocrypt.micmask.repo.DownloadService.progress(ctx, p, n) } }
            } } finally { com.taocrypt.micmask.repo.DownloadService.stop(ctx) }
            _state.value = _state.value.copy(dlId = null, dlName = "",
                toast = r.fold({ tr("TTS 模型已就绪") }, { L.e("TTS 下载失败", it); tr("TTS 下载失败：{0}", it.message) }))
            refreshTtsModels()
        }
    }

    /** 从手机导入 TTS 文件：zip（内含 tts/ 或平铺）或直接多选文件；refbin 放进 ref/ */
    fun importTtsFiles(uris: List<Uri>) {
        if (uris.isEmpty() || _state.value.importing) return
        val names = (TtsAssetStore.MODELS.keys + TtsAssetStore.SHARED_DATA + TtsAssetStore.ASSETS).toSet()
        fun target(n: String): String? = when {
            n in names -> n
            Regex("^ref_[\\w]+\\.(refbin|txt)$").matches(n) -> "ref/$n"
            else -> null
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(importing = true, importDone = 0, importTotal = names.size + 5, importName = tr("正在读取…"))
            val res = kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching {
                    val dir = TtsAssetStore.dir(ctx)
                    var n = 0
                    fun save(rel: String, input: java.io.InputStream) {
                        _state.value = _state.value.copy(importName = rel)
                        val dst = File(dir, rel).also { it.parentFile?.mkdirs() }
                        val tmp = File(dst.path + ".part")
                        tmp.outputStream().use { input.copyTo(it, 1 shl 20) }
                        dst.delete(); if (!tmp.renameTo(dst)) throw java.io.IOException(tr("改名失败：{0}", rel))
                        n++; _state.value = _state.value.copy(importDone = n)
                    }
                    for (u in uris) {
                        val base = (queryName(u) ?: u.lastPathSegment.orEmpty()).substringAfterLast('/')
                        if (base.lowercase().endsWith(".zip")) {
                            ctx.contentResolver.openInputStream(u)!!.use { raw ->
                                java.util.zip.ZipInputStream(raw.buffered(1 shl 20)).use { z ->
                                    while (true) { val e = z.nextEntry ?: break
                                        if (!e.isDirectory) target(e.name.substringAfterLast('/'))?.let { save(it, z) } }
                                }
                            }
                        } else target(base)?.let { rel -> ctx.contentResolver.openInputStream(u)!!.use { save(rel, it) } }
                            ?: L.w("TTS 导入跳过：$base")
                    }
                    n
                }
            }
            _state.value = _state.value.copy(importing = false, importName = "",
                toast = res.fold({ if (it > 0) tr("已导入 {0} 个 TTS 文件", it) else tr("没找到 TTS 文件") }, { L.e("TTS 导入失败", it); tr("TTS 导入失败：{0}", it.message) }))
            refreshTtsModels()
        }
    }

    fun setTtsAdvanced(v: Boolean) { _state.value = _state.value.copy(ttsAdvanced = v) }

    /** TTS 结果直接送麦：解码进本地语音包「合成」分组再播放（走实时通道） */
    fun sendFileToMic(f: File, name: String) {
        viewModelScope.launch {
            val r = kotlinx.coroutines.withContext(Dispatchers.IO) {
                runCatching {
                    val n = SoundBoard.safe("合成·" + name.take(16))
                    SoundBoard.find(ctx, SoundBoard.PACK_LOCAL + "/" + n)?.takeIf { it.file.lastModified() >= f.lastModified() }
                        ?: SoundBoard.find(ctx, SoundBoard.PACK_LOCAL + "/" + n)?.also { SoundBoard.delete(it) }.let { SoundBoard.importFile(ctx, f, SoundBoard.PACK_LOCAL, n) }
                }
            }
            r.onSuccess { s -> _state.value = _state.value.copy(sounds = SoundBoard.list(ctx)); playSound(s.id) }
                .onFailure { L.e("送麦失败", it); _state.value = _state.value.copy(toast = tr("送麦失败：{0}", it.message)) }
        }
    }

    fun repoInstalled(m: com.taocrypt.micmask.repo.ModelRepo.RModel): Boolean = com.taocrypt.micmask.repo.ModelRepo.installed(ctx, m)

    fun voiceLabel(v: String): String = ModelStore.voiceLabel(ctx, v)
    /** 只有兼容模式模型（w-okada 原版 ONNX，整段推理、比流式版慢很多） */
    fun isCompatVoice(v: String): Boolean = ModelStore.isCompatOnly(ctx, v)
    fun voiceSizeMb(v: String): Float = ModelStore.voiceSize(ctx, v) / 1048576f

    fun renameVoice(v: String, alias: String) {
        ModelStore.setVoiceAlias(ctx, v, alias)
        refreshVoices()
    }

    // ---------------------------------------------------------------- 音色导出（phone15）
    /**
     * 导出包 = 「导入模型」能直接吃的 zip：音色的流式合成器（<音色>_stream[_b50]_<qdq|fp32|d8|compat>.onnx）、
     * 检索索引（<音色>_stream_index.bin）、说明文件 micmask-voice.json（显示名、文件清单、导出版本）。
     * 可选带上基础模型（HuBERT / RMVPE，导入方没有时才需要）。
     * 本机生成的缓存（QNN 上下文 *.ctx.onnx、NEON 拆分前半图 *.pre.onnx、ORT 优化缓存 *.ort、测速结果）和 QNN 运行库一律不打包：
     * 文件名只按 VOICE_RE / INDEX_RE 精确匹配，另外再按关键字兜底排除。
     */
    fun voiceExportFiles(v: String, withBase: Boolean): List<File> {
        val bad = Regex("(?i)(qnn|htp|\\.ctx\\.|\\.pre\\.onnx$|\\.ort$|\\.so$|\\.part$|libQnn|cdsp)")
        val fs = ModelStore.voiceFiles(ctx, v).filter { it.length() > 1024 && !bad.containsMatchIn(it.name) }
            .distinctBy { it.name }.sortedBy { it.name }
        val base = if (withBase) listOf(ModelStore.HUBERT, ModelStore.RMVPE).mapNotNull { ModelStore.locate(ctx, it) } else emptyList()
        return fs + base
    }
    fun voiceExportBytes(v: String, withBase: Boolean): Long = voiceExportFiles(v, withBase).sumOf { it.length() }
    fun voiceExportName(v: String): String {
        val n = voiceLabel(v).replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().take(40).ifEmpty { v }
        return "MicMask-voice-$n.zip"
    }
    private fun writeVoiceZip(os: java.io.OutputStream, v: String, withBase: Boolean): Int {
        val files = voiceExportFiles(v, withBase)
        if (files.none { ModelStore.VOICE_RE.matches(it.name) }) throw IllegalStateException(tr("这个音色没有可导出的模型文件"))
        java.util.zip.ZipOutputStream(os.buffered(1 shl 20)).use { z ->
            z.setLevel(java.util.zip.Deflater.BEST_SPEED)
            val man = org.json.JSONObject()
                .put("format", 1).put("voice", v).put("name", voiceLabel(v))
                .put("app", BuildConfig.VERSION_NAME).put("exportedAt", System.currentTimeMillis())
                .put("files", org.json.JSONArray(files.map { org.json.JSONObject().put("name", it.name).put("size", it.length()) }))
                .put("note", "MicMask 音色导出包：在 MicMask「AI 变声 › 导入模型」选择本 zip 即可导入。请勿传播未经授权的角色/真人音色。")
            z.putNextEntry(java.util.zip.ZipEntry(VOICE_MANIFEST)); z.write(man.toString(2).toByteArray(Charsets.UTF_8)); z.closeEntry()
            for (f in files) {
                z.putNextEntry(java.util.zip.ZipEntry(f.name).apply { time = f.lastModified() })
                f.inputStream().use { it.copyTo(z, 1 shl 20) }
                z.closeEntry()
            }
        }
        return files.size
    }
    /** 导出到用户用系统文件选择器（SAF）选的位置 */
    fun exportVoiceTo(v: String, uri: Uri, withBase: Boolean) {
        _state.value = _state.value.copy(toast = tr("正在导出 {0}…", voiceLabel(v)))
        viewModelScope.launch(Dispatchers.IO) {
            val r = runCatching { ctx.contentResolver.openOutputStream(uri, "w")!!.use { writeVoiceZip(it, v, withBase) } }
            r.onSuccess { L.i("UI 导出音色 $v → $uri（$it 个文件，基础模型=${withBase}）") }.onFailure { L.e("导出音色 $v 失败", it) }
            _state.value = _state.value.copy(toast = r.fold({ tr("已导出 {0}（{1} 个文件）", voiceLabel(v), it) }, { tr("导出失败：{0}", it.message) }))
        }
    }
    /** 导出到 cache/voiceshare/ 后交给系统分享（FileProvider）；回调在主线程，失败为 null */
    fun exportVoiceForShare(v: String, withBase: Boolean, done: (File?) -> Unit) {
        _state.value = _state.value.copy(toast = tr("正在打包 {0}…", voiceLabel(v)))
        viewModelScope.launch(Dispatchers.IO) {
            val r = runCatching {
                val dir = File(ctx.cacheDir, "voiceshare").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val f = File(dir, voiceExportName(v))
                f.outputStream().use { writeVoiceZip(it, v, withBase) }
                L.i("UI 导出音色 $v 用于分享：${f.name} ${f.length() shr 20}MB（基础模型=${withBase}）")
                f
            }.onFailure { L.e("导出音色 $v 失败", it) }
            r.exceptionOrNull()?.let { e -> _state.value = _state.value.copy(toast = tr("导出失败：{0}", e.message)) }
            kotlinx.coroutines.withContext(Dispatchers.Main) { done(r.getOrNull()) }
        }
    }

    /** 删除文件变声模型（合成器 + 检索索引）；先释放内存里的引擎 */
    fun deleteFileModels() {
        val s = _state.value
        if (s.busy || s.loadingEngine || s.dlId == "file") { _state.value = s.copy(toast = tr("正在转换或下载，完成后再删")); return }
        val e = engine; engine = null
        _state.value = s.copy(engineLoaded = false, engineLog = "")
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { e?.close() }
            val b = ModelStore.deleteFileModels(ctx)
            L.i("UI 删除句级模型 ${b / 1048576}MB")
            withContext(Dispatchers.Main) {
                refreshModels()
                _state.value = _state.value.copy(toast = tr("已删除句级模型，释放 {0} MB", "%.0f".format(b / 1048576.0)))
            }
        }
    }

    /** 删除文字转语音模型；先释放引擎 */
    fun deleteTtsModels() {
        val s = _state.value
        if (s.ttsBusy || s.dlId == "tts" || s.importing) { _state.value = s.copy(toast = tr("正在合成或下载，完成后再删")); return }
        val e = ttsEngine; ttsEngine = null
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { e?.close() }
            val b = TtsAssetStore.deleteModels(ctx)
            L.i("UI 删除 TTS 模型 ${b / 1048576}MB")
            withContext(Dispatchers.Main) {
                refreshTtsModels()
                _state.value = _state.value.copy(toast = tr("已删除合成模型，释放 {0} MB", "%.0f".format(b / 1048576.0)))
            }
        }
    }

    fun fileModelBytes() = ModelStore.fileOnlyBytes(ctx)
    fun ttsModelBytes() = TtsAssetStore.modelBytes(ctx)

    fun deleteVoice(v: String) {
        if (com.taocrypt.micmask.inject.MicInjector.liveOn) { _state.value = _state.value.copy(toast = tr("先停止实时变声再删除")); return }
        val n = ModelStore.deleteVoice(ctx, v)
        L.i("UI 删除音色 $v（$n 个文件）")
        refreshModels()
        _state.value = _state.value.copy(toast = tr("已删除 {0}", ModelStore.voiceLabel(v)))
    }

    /** 白名单：已选包名集合（存成逗号分隔，沿用注入目标字段） */
    fun whitelist(): Set<String> = _state.value.qqInjectTarget.split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    fun setWhitelist(pkgs: Set<String>) = setQqInjectTarget(pkgs.sorted().joinToString(","))

    /** 进程内供音开关（设置「运行模式」）；变声中不能改 */
    fun setZygMode(on: Boolean) {
        val inj = com.taocrypt.micmask.inject.MicInjector
        if (inj.liveOn || _state.value.liveOn) { toast(tr("请先关闭变声，再切换模式")); return }
        if (on && !inj.zygAvailable()) { toast(inj.zygUnavailableWhy()); return }
        inj.zygMode = on
        prefs.edit().putBoolean("zyg_mode", on).apply()
        _state.value = _state.value.copy(zygMode = on, zygRestart = if (on) _state.value.zygRestart else emptyList())
        L.i("UI 进程内供音 → ${if (on) "开" else "关"}（目标 ${inj.zygTargets.size} 个）")
        if (on) checkZygRestart()
    }

    fun zygTargets(): Set<String> = com.taocrypt.micmask.inject.MicInjector.zygTargets

    /** 进程内供音的目标应用（白名单）：存 prefs 并立刻写到 /dev/micmask/targets.txt（已在运行的目标应用要重启才加载） */
    fun setZygTargets(pkgs: Set<String>) {
        val inj = com.taocrypt.micmask.inject.MicInjector
        // round10：记下每个应用加入白名单的时刻，用来判断「正在运行的主进程是不是加入之前启动的」（Zygisk 只在 fork 时读白名单）
        val m = zygAddedAt(); val now = System.currentTimeMillis()
        (pkgs - m.keys).forEach { m[it] = now }; m.keys.retainAll(pkgs); saveZygAddedAt(m)
        inj.zygTargets = pkgs.toSet()
        prefs.edit().putStringSet("zyg_targets", pkgs.toSet()).apply()
        _state.value = _state.value.copy(zygTargets = pkgs.toSet(), zygRestart = _state.value.zygRestart.filter { it in pkgs })
        Thread {
            val err = inj.pushZygTargets()
            if (err != null) L.w("进程内供音：写白名单失败：$err") else L.i("进程内供音白名单：${pkgs.sorted().joinToString().ifEmpty { "（空）" }}")
            checkZygRestart0()
        }.start()
    }

    private fun zygAddedAt(): MutableMap<String, Long> = (prefs.getString("zyg_added", "") ?: "").split('\n').mapNotNull { l ->
        val i = l.lastIndexOf('='); if (i <= 0) null else l.substring(0, i) to (l.substring(i + 1).toLongOrNull() ?: return@mapNotNull null)
    }.toMap(LinkedHashMap())
    private fun saveZygAddedAt(m: Map<String, Long>) { prefs.edit().putString("zyg_added", m.entries.joinToString("\n") { "${it.key}=${it.value}" }).apply() }

    /** round10：检查白名单里哪些目标正在运行且需重启（后台线程） */
    fun checkZygRestart() { if (_state.value.zygMode && _state.value.zygAvail) Thread { checkZygRestart0() }.start() }
    private fun checkZygRestart0() {
        val inj = com.taocrypt.micmask.inject.MicInjector
        val m = zygAddedAt(); m.keys.retainAll(inj.zygTargets)
        val list = runCatching { inj.zygStaleRunning(m) }.getOrDefault(emptyList())
        _state.value = _state.value.copy(zygRestart = list)
    }

    /** round10：一键重启需要重启的目标应用（root 执行 am force-stop，用户重新打开后由 Zygisk 加载） */
    fun restartZygTargets() {
        val pkgs = _state.value.zygRestart
        if (pkgs.isEmpty()) return
        if (_state.value.liveOn) { toast(tr("请先关闭变声，再重启目标应用")); return }
        Thread {
            val err = com.taocrypt.micmask.inject.MicInjector.forceStopPkgs(pkgs)
            if (err != null) { L.w("进程内供音：一键重启失败：$err"); toast(tr("重启失败：{0}", err)) }
            else toast(tr("已结束 {0} 个应用，重新打开它们后进程内供音即生效", pkgs.size))
            Thread.sleep(800); checkZygRestart0()
        }.start()
    }

    fun refreshVoices() {
        val v = ModelStore.currentVoice(ctx) ?: ""
        _state.value = _state.value.copy(liveVoices = orderVoices(ModelStore.voices(ctx)), voicePins = voicePins(), packsOff = packsOff(), liveVoice = v,
            liveBench = ctx.getSharedPreferences("live", 0).getString("bench_$v", "") ?: "")
    }

    @Volatile private var voiceSwitching = false
    fun setLiveVoice(v: String) {
        if (_state.value.liveBenching || voiceSwitching) return
        if (v == _state.value.liveVoice) return
        val inj = com.taocrypt.micmask.inject.MicInjector
        val hot = inj.liveOn && _state.value.liveAi
        val old = _state.value.liveVoice
        val lp = ctx.getSharedPreferences("live", 0)
        lp.edit().putString("voice", v).apply()
        L.i("UI 切换音色 → $v${if (hot) "（变声中热切换）" else ""}")
        BeaconHub.event("voice_switch", mapOf("hot" to hot, "builtin" to (v == ModelStore.DEFAULT_VOICE)))
        if (!hot) { refreshVoices(); return }
        // 变声中：把新音色的合成器送给 shell，只重载合成器（HuBERT/RMVPE 不动），麦克风通道不断。
        // 2.1.1-alpha.10 起 shell 热切换：旧音色一直出声到新合成器就绪，交叉淡化换上（不断流）；NPU/NEON 声码器之后在后台换上。
        // 状态行等引擎真正用新音色跑起来（引擎代数 gen 增加）后才换成新音色和它的测速
        voiceSwitching = true
        val label = ModelStore.voiceLabel(v)
        _state.value = _state.value.copy(voicePending = v, toast = tr("切换到 {0}…", label))
        viewModelScope.launch(Dispatchers.IO) {
            var msg: String? = null
            var loadStarted = false
            try {
                val gen0 = inj.engGenNow()
                val err = inj.sendLiveModels(ctx, ModelStore.liveNames(ctx))
                msg = when {
                    err != null -> tr("切换音色失败：{0}", err)
                    gen0 < 0 || !inj.reloadLive() -> tr("切换音色失败：注入服务没在 AI 变声，重开一次变声试试")
                    else -> null
                }
                if (msg == null) {
                    loadStarted = true
                    val t0 = System.currentTimeMillis()
                    _state.value = _state.value.copy(voiceStage = tr("准备中…"))
                    while (true) {
                        kotlinx.coroutines.delay(200)
                        if (inj.engGenNow() > gen0) break
                        val es = inj.engState
                        val stage = when {
                            es.contains("测速") -> tr("首次使用，测速中…")
                            es.contains("合成器") -> tr("加载合成器…")
                            es.contains("HuBERT") || es.contains("RMVPE") -> tr("加载特征模型…")
                            es.contains("加载模型") -> tr("加载模型…")
                            es.contains("就绪") -> tr("启动中…")
                            else -> null
                        }
                        if (stage != null && stage != _state.value.voiceStage) _state.value = _state.value.copy(voiceStage = stage)
                        msg = when {
                            es.startsWith("失败") -> tr("切换音色失败：{0}", es.removePrefix("失败：").removePrefix("失败"))
                            !inj.liveOn -> tr("切换音色失败：变声已停止")
                            System.currentTimeMillis() - t0 > 60_000 -> tr("切换音色超时，重开一次变声试试")
                            else -> null
                        }
                        if (msg != null) break
                    }
                }
                L.i("UI 热切换音色 $v 结果=${msg ?: "成功"}")
                if (msg == null) {
                    val b = inj.benchNow
                    if (b.isNotEmpty() && !b.contains("自动") && !b.contains("准备中")) lp.edit().putString("bench_$v", b).apply()
                    _state.value = _state.value.copy(voicePending = "", voiceStage = "")
                    refreshVoices()
                    if (b.isNotEmpty()) _state.value = _state.value.copy(liveBench = b)
                    _state.value = _state.value.copy(toast = tr("已切换到 {0}", label))
                } else {
                    // 没切成：音色设置退回旧的；还没开始重载时把旧模型送回去，保持 shell 与界面一致
                    lp.edit().putString("voice", old).apply()
                    if (!loadStarted) runCatching { inj.sendLiveModels(ctx, ModelStore.liveNames(ctx)) }
                    _state.value = _state.value.copy(voicePending = "", voiceStage = "")
                    refreshVoices()
                    _state.value = _state.value.copy(toast = msg)
                }
            } catch (t: Throwable) {
                L.e("UI 热切换音色异常", t)
                lp.edit().putString("voice", old).apply()
                _state.value = _state.value.copy(voicePending = "", voiceStage = "")
                refreshVoices()
                _state.value = _state.value.copy(toast = tr("切换音色失败：{0}", t.message ?: t.javaClass.simpleName))
            } finally { voiceSwitching = false }
        }
    }

    fun setLiveAec(on: Boolean) {
        if (com.taocrypt.micmask.inject.MicInjector.liveOn) return
        ctx.getSharedPreferences("live", 0).edit().putBoolean("aec", on).apply()
        _state.value = _state.value.copy(liveAec = on)
    }

    /** 悬浮窗「降噪」：未变声直接切；变声中切换录音源后重启一次（录音源只能在启动时设定） */
    fun toggleLiveAecAnywhere() {
        val on = !_state.value.liveAec
        ctx.getSharedPreferences("live", 0).edit().putBoolean("aec", on).apply()
        _state.value = _state.value.copy(liveAec = on)
        L.i("UI 降噪 → $on")
        if (com.taocrypt.micmask.inject.MicInjector.liveOn || _state.value.liveOn) {
            toggleLive()
            viewModelScope.launch { kotlinx.coroutines.delay(900); if (!_state.value.liveOn) toggleLive() }
        }
    }

    fun setLiveAi(on: Boolean) {
        if (com.taocrypt.micmask.inject.MicInjector.liveOn) return
        selectMode(if (on) 0 else 1)
    }

    /** AI 模式的音高偏移（男声转女声音色一般 +10~+12） */
    fun setAiSemis(v: Float) {
        prefs.edit().putFloat("ai_semis", v).apply()
        if (_state.value.liveMode == 0) setLiveSemis(v) else _state.value = _state.value.copy()
        _state.value = _state.value.copy(aiSemis = v)
    }

    fun setLiveSemis(v: Float) {
        _state.value = _state.value.copy(liveSemis = v)
        // semis 经 TX_LIVE_SET 同步到 shell 引擎
        com.taocrypt.micmask.inject.MicInjector.setLiveSemis(v)
    }

    fun injectSelfTest() {
        if (_state.value.qqSelfTesting) return
        _state.value = _state.value.copy(qqSelfTesting = true, qqSelfTest = tr("自检中，约 10 秒，别动手机…"))
        com.taocrypt.micmask.inject.MicInjector.selfTest(ctx) { r ->
            _state.value = _state.value.copy(qqSelfTesting = false, qqSelfTest = r)
            refreshInjectState()
        }
    }

    /** 是否已在系统电池优化白名单 */
    fun batteryWhitelisted(): Boolean = runCatching {
        (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
    }.getOrDefault(false)

    /** 设置页「电池白名单」：先用 Shizuku/root 以 shell 身份加入；失败则打开系统授权弹窗 */
    fun addBatteryWhitelist(done: (Boolean) -> Unit) {
        val pkg = ctx.packageName
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val out = runCatching {
                com.taocrypt.micmask.inject.MicInjector.shellCmd("dumpsys deviceidle whitelist +$pkg; cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow")
            }.getOrElse { "ERR ${it.message}" }
            val ok = batteryWhitelisted()
            L.i("UI 电池白名单：${if (ok) "已加入" else "未加入"} 输出=${out.replace('\n', ';').take(200)}")
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                if (!ok) runCatching {
                    ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        android.net.Uri.parse("package:$pkg")).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                }.onFailure { L.w("UI 电池白名单 系统弹窗打开失败：${it.message}") }
                val vivo = android.os.Build.MANUFACTURER.equals("vivo", true) || android.os.Build.MANUFACTURER.equals("iqoo", true)
                toast(if (ok && vivo) tr("已加入电池白名单。vivo 还需在 设置 → 电池 → 后台耗电管理 里允许 MicMask 后台高耗电")
                      else if (ok) tr("已加入电池白名单") else tr("请在系统弹窗中允许忽略电池优化"))
                done(ok)
            }
        }
    }

    /** 设置页「兼容录音」：下次开始变声时生效 */
    fun setRecCompat(on: Boolean) {
        prefs.edit().putBoolean("rec_compat", on).apply()
        com.taocrypt.micmask.inject.MicInjector.recCompat = on
        L.i("UI 兼容录音 → $on")
        if (com.taocrypt.micmask.inject.MicInjector.liveOn) toast(tr("重新开始变声后生效"))
    }

    fun recCompat(): Boolean = com.taocrypt.micmask.inject.MicInjector.recCompat

    /** 生效范围：自动识别 / 手动选择目标应用 */
    fun scopeAuto(): Boolean = com.taocrypt.micmask.inject.MicInjector.scopeAuto
    fun setScopeAuto(on: Boolean) {
        prefs.edit().putBoolean("scope_auto", on).apply()
        com.taocrypt.micmask.inject.MicInjector.scopeAuto = on
        L.i("UI 生效范围 → ${if (on) "自动识别" else "手动"}")
    }

    /** 设置页权限模式：true=普通模式（扬声器外放/录播），false=Shizuku 实时注入 */
    fun setNormalMode(normal: Boolean) = setPermMode(if (normal) 2 else 0)

    /** 运行模式：0=Shizuku，1=ROOT，2=普通。切换后丢掉已连的注入服务，下次开始按新模式拉起 */
    fun setPermMode(mode: Int) {
        val inj = com.taocrypt.micmask.inject.MicInjector
        if (inj.liveOn || _state.value.liveOn) { toast(tr("请先关闭变声，再切换模式")); return }
        // 从系统权限模式切回 Shizuku/ROOT/普通：先注销本进程里的注入服务（不在系统权限模式时不进这里）
        if (inj.privMode) {
            inj.resetBackend()
            inj.privMode = false
            prefs.edit().putBoolean("priv_mode", false).apply()
            _state.value = _state.value.copy(privMode = false)
            L.i("UI 关闭系统权限模式")
        }
        val normal = mode == 2; val root = mode == 1
        if (!normal && root != inj.rootMode) inj.resetBackend()
        prefs.edit().putBoolean("force_normal", normal).apply { if (!normal) putBoolean("root_mode", root) }.apply()
        inj.forceNormal = normal
        if (!normal) inj.rootMode = root
        _state.value = _state.value.copy(forceNormal = normal, rootMode = inj.rootMode)
        L.i("UI 权限模式 → ${listOf("Shizuku", "ROOT", "普通")[mode]}")
        if (!normal && !inj.shizukuPermitted()) requestShizuku() else refreshInjectState()
    }

    /** 系统权限模式开关（只有 App 被授予 MODIFY_AUDIO_ROUTING 时界面才显示）；关掉后回到之前的 Shizuku/ROOT 选择 */
    fun setPrivMode(on: Boolean) {
        val inj = com.taocrypt.micmask.inject.MicInjector
        if (inj.liveOn || _state.value.liveOn) { toast(tr("请先关闭变声，再切换模式")); return }
        if (on == inj.privMode) return
        if (on && !inj.privGranted(ctx)) { toast(tr("系统权限不可用：请确认已刷入 MicMask 系统权限模块并重启手机")); return }
        inj.resetBackend()
        inj.privMode = on
        if (on) inj.forceNormal = false
        prefs.edit().putBoolean("priv_mode", on).apply { if (on) putBoolean("force_normal", false) }.apply()
        _state.value = _state.value.copy(privMode = on, forceNormal = inj.forceNormal)
        L.i("UI 系统权限模式 → ${if (on) "开" else "关"}")
        if (!on && !inj.forceNormal && !inj.shizukuPermitted()) requestShizuku() else refreshInjectState()
    }

    fun requestShizuku() {
        if (com.taocrypt.micmask.inject.MicInjector.rootMode) {
            com.taocrypt.micmask.inject.MicInjector.requestShizuku { ok ->
                if (!ok) toast(tr("没有获取到 Root 权限，请在 Magisk / KernelSU / APatch 里允许 MicMask"))
                android.os.Handler(android.os.Looper.getMainLooper()).post { refreshInjectState() }
            }
            return
        }
        if (!com.taocrypt.micmask.inject.MicInjector.shizukuRunning()) { toast(tr("Shizuku 没有运行，请先打开 Shizuku 并启动服务")); refreshInjectState(); return }
        com.taocrypt.micmask.inject.MicInjector.requestShizuku { ok ->
            L.i("Shizuku 授权结果：$ok")
            if (!ok) toast(tr("Shizuku 授权被拒绝"))
            android.os.Handler(android.os.Looper.getMainLooper()).post { refreshInjectState() }
        }
        refreshInjectState()
    }

    fun setQqInjectMode(v: Boolean) {
        prefs.edit().putBoolean("qqInjectMode", v).apply()
        VoiceSender.applyRoute(
            if (v) VoiceSender.Route.INJECT
            else if (_state.value.qqHeadsetMode) VoiceSender.Route.HEADSET
            else VoiceSender.Route.SPEAKER
        )
        _state.value = _state.value.copy(qqInjectMode = v)
        if (v && !com.taocrypt.micmask.inject.MicInjector.shizukuGranted()) requestShizuku()
        refreshInjectState()
    }

    fun setQqInjectTarget(pkg: String) {
        val p = pkg.trim()
        prefs.edit().putString("qqInjectTarget", p).apply()
        VoiceSender.injectTarget = p
        _state.value = _state.value.copy(qqInjectTarget = p)
        refreshInjectState()
    }

    /** 切换「耳机当虚拟麦」/「手机外放」 */
    fun setQqHeadsetMode(v: Boolean) {
        if (!_state.value.qqInjectMode)
            VoiceSender.applyRoute(if (v) VoiceSender.Route.HEADSET else VoiceSender.Route.SPEAKER)
        prefs.edit().putBoolean("qqHeadsetMode", v).apply()
        _state.value = _state.value.copy(qqHeadsetMode = v)
        refreshHeadsetState()
        L.i("QQ 代发路由 = ${if (v) "耳机" else "外放"}，耳机=${VoiceSender.hasHeadset(ctx)}")
    }

    /**
     * **点一次播一次**（主入口，也是悬浮球的行为）。
     *
     * 不依赖无障碍服务。用户在 QQ 前台按住说话前点一下即可。
     */
    fun playPendingNow() {
        VoiceSender.playNow(ctx)
        _state.value = _state.value.copy(
            qqPlaying = VoiceSender.isPlaying,
            qqHeadsetOn = VoiceSender.hasHeadset(ctx),
            qqBlockedByHeadset = VoiceSender.lastBlockedByHeadset,
        )
        // 输出设备名由 VoiceSender 异步解析，800ms 后（通常已解析完）再同步一次
        getApplication<Application>().let { app ->
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                _state.value = _state.value.copy(qqLastOutput = VoiceSender.lastOutputName)
            }, 800)
        }
    }

    /**
     * 无障碍**自动**触发时用的循环外放（`QQ_LOOP_SEC` 秒后自动停）。
     *
     * ⚠️ 手动操作不要走这里，用 [playPendingNow]（点一次播一次）。
     * 保留它是因为自动触发时用户还没切到 QQ，需要多响一会儿。
     */
    fun startQqLoop() {
        VoiceSender.playLoop(ctx, QQ_LOOP_SEC)
        _state.value = _state.value.copy(
            qqPlaying = VoiceSender.isPlaying,
            qqLastOutput = VoiceSender.lastOutputName,
            qqHeadsetOn = VoiceSender.hasHeadset(ctx),
            qqHeadsetName = VoiceSender.headsetName(ctx),
        )
    }

    fun stopQqLoop() {
        VoiceSender.stop()
        _state.value = _state.value.copy(qqPlaying = false)
    }

    /** 悬浮窗权限是否已授予 */
    fun canFloat(): Boolean = FloatingPlayService.canDraw(ctx)

    /** 打开系统「显示在其他应用上层」授权页 */
    fun requestFloatPermission() {
        runCatching {
            ctx.startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + ctx.packageName),
                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { L.w("打开悬浮窗授权页失败：${it.message}") }
    }

    /**
     * 开关悬浮小窗。
     *
     * 没权限时不硬启动（系统会静默拒绝，用户看不到任何反馈），
     * 而是直接把授权页推出来。
     */
    fun setFloating(on: Boolean) {
        if (on && !canFloat()) {
            _state.value = _state.value.copy(toast = tr("请先授予「显示在其他应用上层」权限"))
            requestFloatPermission()
            return
        }
        FloatingPlayService.toggle(ctx, on)
        _state.value = _state.value.copy(qqFloating = on)
        L.i("悬浮小窗 = $on")
    }

    /** 从授权页返回时刷新（onResume 调用） */
    fun refreshFloatingState() {
        _state.value = _state.value.copy(
            qqFloating = FloatingPlayService.running,
            qqPendingName = VoiceSender.pendingFile?.name,
        )
    }
    // ------------------------------------------------ 常用语音（LFU 收藏）

    /** 重新读一次收藏列表（最多 10 条，按用得多的排前面） */
    fun refreshLibrary() {
        _state.value = _state.value.copy(library = TtsLibrary.list(ctx))
    }

    /**
     * 标记「用过一次」——试听、设为待发送时调用。
     *
     * 这是 LFU 的计数来源：淘汰时计数最小的先走，所以常用的不会被清掉。
     */
    fun touchLibrary(e: TtsLibrary.Entry) {
        TtsLibrary.touch(ctx, e)
        refreshLibrary()
    }

    /** 把收藏里的一条设为「待发送」，悬浮球/设置页播的就是它 */
    fun useLibraryAsPending(e: TtsLibrary.Entry) {
        touchLibrary(e)
        armQqPending(e.file)
        _state.value = _state.value.copy(toast = tr("已设为待发送：{0}", e.preview))
    }

    fun deleteLibrary(e: TtsLibrary.Entry) {
        TtsLibrary.remove(ctx, e)
        // 删掉的正好是待发送那条时，一起解绑，免得播一个已经不存在的文件
        if (VoiceSender.pendingFile?.absolutePath == e.file.absolutePath) {
            VoiceSender.clear()
            _state.value = _state.value.copy(qqPendingName = null)
        }
        refreshLibrary()
    }

    fun clearToast() { _state.value = _state.value.copy(toast = null) }
    fun clearError() { _state.value = _state.value.copy(error = null) }

    // ---------------------------------------------------------------- 录音

    /** RECORD_AUDIO 是否已授权（UI 层据此决定是先要权限还是直接开录） */
    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun startRecording() {
        val s = _state.value
        if (s.recording) return
        if (!hasMicPermission()) {
            _state.value = s.copy(error = tr("需要麦克风权限才能录音"))
            return
        }
        val err = recorder.start()
        if (err != null) _state.value = _state.value.copy(error = err)
    }

    /**
     * 停止录音。录到的内容会**同时**成为变声输入和合成参考音频的默认值 ——
     * 用户录一遍自己的声音，两个页都能直接用上。
     */
    fun stopRecording() {
        val s = _state.value
        if (!s.recording) return
        val r = recorder.stop()
        if (r == null) {
            _state.value = s.copy(toast = tr("录音太短（不足 0.3 秒），已丢弃"))
            return
        }
        pending16k = r.samples16k
        pendingSrc = null
        val desc = buildString {
            append(tr("录音 %.1f 秒 · %d Hz · 已重采样到 16 kHz").format(r.seconds, r.originRate))
            if (r.clipped) append(tr(" · 峰值偏大，可能削波"))
            if (r.tooQuiet) append(tr(" · 几乎没有声音"))
        }
        L.i("录音 → 变声输入：${r.file.absolutePath}")
        _state.value = s.copy(
            recording = false,
            recFile = r.file,
            recSeconds = r.seconds,
            recCount = s.recCount + 1,
            srcName = r.file.name,
            srcInfo = desc,
            resultFile = null, fileVcStarted = false,
            error = null,
            toast = when {
                r.tooQuiet -> tr("录到的几乎都是底噪，请检查麦克风后重录")
                r.clipped -> tr("录音完成，但音量偏大，建议离麦克风远一点")
                else -> tr("录音完成，已作为变声输入")
            },
            ttsRefFile = s.ttsRefFile ?: r.file,
            ttsRefName = s.ttsRefName ?: r.file.name,
        )
    }

    fun cancelRecording() {
        recorder.cancel()
        _state.value = _state.value.copy(recording = false, recElapsedMs = 0L, recLevel = 0f)
    }

    /** 把之前录的某一条回放素材设为变声输入（不进录音器，直接读 wav） */
    fun useRecordingAsInput(f: File) {
        _state.value = _state.value.copy(busy = true, stage = tr("读取录音"), progress = 0.05f, error = null)
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val raw = Wav.read(f)
                val mono16k = if (raw.sampleRate == AudioIo.TARGET_SR) raw.samples
                else micmask.core.Resampler.convert(raw.samples, raw.sampleRate, AudioIo.TARGET_SR)
                AudioIo.preprocess16k(mono16k)
                pending16k = mono16k
                pendingSrc = null
                _state.value = _state.value.copy(
                    busy = false,
                    srcName = f.name,
                    srcInfo = tr("录音文件 · %.1f 秒 · %d Hz").format(
                        raw.samples.size.toFloat() / raw.sampleRate, raw.sampleRate
                    ),
                    resultFile = null, fileVcStarted = false,
                )
            } catch (t: Throwable) {
                L.e("读取录音失败", t)
                _state.value = _state.value.copy(busy = false, error = tr("读取录音失败：{0}", t.message))
            }
        }
    }

    fun listRecordings(): List<File> = AudioIo.listWavs(ctx, "recordings")

    /** 通过文件选择器把音频导入历史录音（解码成 16k wav 存到 recordings/） */
    fun importRecordings(uris: List<Uri>) {
        if (uris.isEmpty()) return
        _state.value = _state.value.copy(busy = true, stage = tr("导入音频"), progress = 0.02f, error = null)
        viewModelScope.launch(Dispatchers.Default) {
            var ok = 0; val fail = mutableListOf<String>()
            uris.forEachIndexed { i, u ->
                val nm = runCatching { AudioIo.displayName(ctx, u) }.getOrDefault("")
                _state.value = _state.value.copy(srcLoading = tr("导入 {0}/{1} · {2}", i + 1, uris.size, nm), progress = i.toFloat() / uris.size)
                runCatching {
                    val d = AudioIo.decodeTo16k(ctx, u)
                    val base = d.sourceName.substringBeforeLast('.').replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").take(40).ifBlank { "audio" }
                    var name = "imp_$base"; var k = 1
                    while (File(AudioIo.recordingsDir(ctx), "$name.wav").exists()) name = "imp_${base}_${++k}"
                    AudioIo.saveLocalWav(ctx, d.samples, 16000, "recordings", name, normalize = false)
                    ok++
                }.onFailure { L.e("导入录音失败 $u", it); fail += AudioIo.displayName(ctx, u) }
                _state.value = _state.value.copy(progress = (i + 1f) / uris.size)
            }
            L.i("导入历史录音 $ok/${uris.size}")
            _state.value = _state.value.copy(busy = false, srcLoading = null, recCount = listRecordings().size,
                toast = tr("已导入 {0} 条到历史录音", ok) + if (fail.isNotEmpty()) tr("，{0} 条失败：{1}", fail.size, fail.joinToString("、")) else "")
        }
    }

    /** 删除历史录音（多选）；删到当前录音时回落到最新一条 */
    fun deleteRecordings(files: Collection<File>): Int {
        val n = files.count { it.delete() }
        val all = AudioIo.listWavs(ctx, "recordings")
        val s = _state.value
        _state.value = s.copy(recCount = all.size,
            recFile = s.recFile?.takeIf { it.exists() },
            ttsRefFile = s.ttsRefFile?.takeIf { it.exists() },
            ttsRefName = if (s.ttsRefFile?.exists() == false) null else s.ttsRefName,
            toast = tr("已删除 {0} 条录音", n))
        if (_state.value.recFile == null) restoreLastRecording()
        L.i("删除录音 $n 条，剩 ${all.size}")
        return n
    }

    private fun restoreLastRecording() {
        val all = AudioIo.listWavs(ctx, "recordings")
        val latest = all.firstOrNull() ?: return
        _state.value = _state.value.copy(
            recFile = latest,
            recCount = all.size,
            recSeconds = try {
                val d = Wav.read(latest)
                d.samples.size.toFloat() / d.sampleRate
            } catch (_: Throwable) {
                0f
            },
            ttsRefFile = _state.value.ttsRefFile ?: latest,
            ttsRefName = _state.value.ttsRefName ?: latest.name,
        )
    }

    // ---------------------------------------------------------------- 合成（GPT-SoVITS）

    fun refreshTtsModels() {
        // 首次调用时把打包进 APK 的文本前端（symbols/syl/charmap/poly/phrases/p2s/
        // bert_vocab）与 4 个参考特征 .refbin 解包到工作目录。缺表 → G2P 全 UNK；
        // 缺 refbin → 情绪列表为空、合成不可用。
        val unpacked = TtsAssetStore.unpackTextAssets(ctx)
        if (unpacked > 0) L.i("首次解包 TTS 文本资源 $unpacked 个文件")

        val st = TtsAssetStore.status(ctx)
        val refs = TtsAssetStore.refsReady(ctx)
        _state.value = _state.value.copy(
            ttsDir = TtsAssetStore.dir(ctx).absolutePath,
            ttsModelItems = st.items,
            ttsReady = st.ready && refs.isNotEmpty(),
            ttsMissing = st.missing,
            ttsRefsReady = refs,
            ttsEmotion = _state.value.ttsEmotion.let { e ->
                if (e in refs) e else (refs.firstOrNull() ?: "calm")
            },
        )
        val assetsOk = TtsAssetStore.assetsReady(ctx)
        L.i("refreshTtsModels ready=${st.ready} assets=$assetsOk refs=$refs " +
            "missing=${st.missing} 总模型 ${"%.1f".format(st.totalMb)} MB")
    }

    fun setTtsEmotion(emo: String) {
        if (emo !in RefFeatureStore.EMOTIONS) return
        L.i("TTS 情绪切换 -> $emo (${RefFeatureStore.LABELS[emo]})")
        _state.value = _state.value.copy(ttsEmotion = emo)
    }

    fun setTtsText(v: String) { _state.value = _state.value.copy(ttsText = v) }
    fun setTtsRefText(v: String) { _state.value = _state.value.copy(ttsRefText = v) }

    fun setTtsLang(v: String) {
        prefs.edit().putString("ttsLang", v).apply()
        _state.value = _state.value.copy(ttsLang = v)
    }

    fun setTtsSpeed(v: Float) {
        prefs.edit().putFloat("ttsSpeed", v).apply()
        _state.value = _state.value.copy(ttsSpeed = v)
    }

    fun setTtsTemperature(v: Float) {
        prefs.edit().putFloat("ttsTemperature", v).apply()
        _state.value = _state.value.copy(ttsTemperature = v)
    }

    fun setTtsTopK(v: Int) {
        prefs.edit().putInt("ttsTopK", v).apply()
        _state.value = _state.value.copy(ttsTopK = v)
    }

    fun setTtsTopP(v: Float) {
        prefs.edit().putFloat("ttsTopP", v).apply()
        _state.value = _state.value.copy(ttsTopP = v)
    }

    fun setTtsRepetition(v: Float) {
        prefs.edit().putFloat("ttsRepetition", v).apply()
        _state.value = _state.value.copy(ttsRepetition = v)
    }

    /** 文字转语音：语速和高级采样参数恢复默认（语气不动） */
    fun resetTtsParams() {
        prefs.edit().remove("ttsSpeed").remove("ttsTemperature").remove("ttsTopK").remove("ttsTopP").remove("ttsRepetition").apply()
        _state.value = _state.value.copy(ttsSpeed = 1.0f, ttsTemperature = 1.0f, ttsTopK = 15, ttsTopP = 1.0f, ttsRepetition = 1.35f)
    }

    /** 用录音目录里最新的一条当参考音频 */
    fun useLatestRecordingAsRef() {
        val f = listRecordings().firstOrNull()
        if (f == null) {
            _state.value = _state.value.copy(error = tr("还没有录过音，先去变声页录一段"))
            return
        }
        _state.value = _state.value.copy(ttsRefFile = f, ttsRefName = f.name, toast = tr("参考音频已设为 {0}", f.name))
    }

    /** 选一个文件当参考音频（拷进 tts_ref 目录，采样率统一到 16k） */
    fun importTtsRef(uri: Uri) {
        _state.value = _state.value.copy(ttsBusy = true, ttsStage = tr("准备参考音频"), ttsProgress = 0.1f, error = null)
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val d = AudioIo.decodeTo16k(ctx, uri)
                val name = "ref_" + SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date())
                val f = AudioIo.saveLocalWav(ctx, d.samples, AudioIo.TARGET_SR, "tts_ref", name, normalize = false)
                _state.value = _state.value.copy(
                    ttsBusy = false, ttsStage = "", ttsProgress = 0f,
                    ttsRefFile = f, ttsRefName = f.name,
                    toast = tr("参考音频已导入（%.1f 秒）").format(d.samples.size / 16000f),
                )
            } catch (t: Throwable) {
                L.e("导入参考音频失败", t)
                _state.value = _state.value.copy(ttsBusy = false, ttsStage = "", error = tr("导入参考音频失败：{0}", t.message))
            }
        }
    }

    /**
     * 合成语音：前置校验 → 后台跑 TtsEngine → 结果落盘 → 装载为「待发送」。
     *
     * 校验顺序刻意排在起协程之前，因为这三类是用户最容易撞上的：
     * ① 没输文本 ② 模型没就位 ③ 参考特征没放。
     * 直接弹提示比起协程后再抛异常好排查得多。
     *
     * ⚠️ AR 循环在真机上要跑几十秒到两分钟，**必须有进度回调**（见 runSynthesis 的
     * onStep）。早期版本没有回调，进度条一直卡在 30%，用户报的就是「卡死/闪退」。
     */
    fun synthesizeTts() {
        val s = _state.value
        if (s.ttsBusy) return

        if (s.ttsText.isBlank()) {
            _state.value = s.copy(error = tr("请先输入要合成的文本"))
            return
        }
        if (s.ttsMissing.isNotEmpty()) {
            _state.value = s.copy(
                error = tr("合成模型未就位，缺少：") + s.ttsMissing.joinToString("、") +
                    tr("\n放到 {0}", s.ttsDir)
            )
            return
        }
        if (s.ttsRefsReady.isEmpty()) {
            _state.value = s.copy(
                error = tr("还没有参考特征。把 ref_*.refbin 放到 {0}/ref/ 后重试", s.ttsDir)
            )
            return
        }

        val emo = s.ttsEmotion
        val text = s.ttsText.trim()
        _state.value = s.copy(
            ttsBusy = true, ttsLog = "", error = null, ttsResultFile = null,
            ttsStage = tr("加载引擎…"), ttsProgress = 0f,
            ttsArSteps = 0, ttsMsPerStep = 0.0, ttsRms = 0f,
        )

        viewModelScope.launch {
            try {
                val out = withContext(Dispatchers.Default) { runSynthesis(text, emo) }
                val (file, info) = out
                // 合成成功即装载为「待发送」，QQ 录音时会自动外放它
                armQqPending(file)
                // 同时收进「常用语音」收藏：合成一次要几十秒，不留下就得重跑
                TtsLibrary.add(ctx, file, text, emo)
                refreshLibrary()
                BeaconHub.event("tts", mapOf("sec" to info.seconds.toInt(), "chars" to text.length))
                _state.value = _state.value.copy(
                    ttsBusy = false, ttsResultFile = file, ttsResultSeconds = info.seconds,
                    ttsElapsedMs = info.totalMs, ttsStage = tr("完成"),
                    ttsProgress = 1f, ttsLog = info.log,
                    ttsArSteps = info.steps, ttsMsPerStep = info.msPerStep,
                    ttsRms = info.rms, toast = tr("合成完成（%s）").format(
                        RefFeatureStore.LABELS[emo]?.let { tr(it) } ?: emo),
                )
            } catch (t: Throwable) {
                L.e("合成失败", t)
                // 带上异常类名：G2P 空、ONNX 形状不匹配、OOM 从 message 上很难区分
                val kind = t.javaClass.simpleName
                _state.value = _state.value.copy(
                    ttsBusy = false, ttsStage = tr("失败"),
                    error = tr("合成失败（{0}）：{1}", kind, t.message ?: tr("无详细信息")),
                )
            }
        }
    }

    private class SynthInfo(
        val seconds: Float, val totalMs: Long, val steps: Int,
        val msPerStep: Double, val rms: Float, val log: String,
    )

    /** 真正的合成流程（后台线程）：G2P -> BERT -> encoder -> AR -> vits */
    private fun runSynthesis(text: String, emo: String): Pair<File, SynthInfo> {
        val t0 = System.currentTimeMillis()
        val sb = StringBuilder()

        // 引擎按需加载（615 MB 模型，不想拖慢启动）
        var e = ttsEngine
        if (e == null || !e.loaded) {
            runCatching { e?.close() }
            val ne = TtsEngine(TtsAssetStore.dir(ctx), TtsAssetStore.dir(ctx))
            val info = ne.load(threads = 4)
            sb.append(tr("引擎加载：")).append(info).append('\n')
            L.i("TtsEngine $info")
            if (!ne.loaded) {
                ne.close()
                error(tr("TTS 引擎加载失败：{0}", info))
            }
            ttsEngine = ne
            e = ne
        }
        _state.value = _state.value.copy(ttsStage = tr("读取参考特征…"), ttsProgress = 0.1f)

        val ref = RefFeatureStore.load(ctx, emo)
            ?: error(tr("读取参考特征失败：ref_{0}.refbin", emo))
        val refText = RefFeatureStore.REF_TEXTS[emo] ?: ""

        _state.value = _state.value.copy(
            ttsStage = tr("推理中（AR 循环）…"), ttsProgress = 0.3f)

        // ⚠️ onStep 必须传：AR 循环在真机上要跑几十秒到两分钟，
        // 不回调的话进度条会一直停在一个值上，用户看到的就是「点下去没反应」，
        // 很容易被当成「卡死 / 合成失败 / 闪退」。
        val tAr = System.currentTimeMillis()
        val (audio, tm) = e!!.synthesize(
            text = text,
            refText = refText,
            ref = ref.feat,
            temperature = _state.value.ttsTemperature,
            topK = _state.value.ttsTopK,
            topP = _state.value.ttsTopP,
            repetition = _state.value.ttsRepetition,
            minSteps = 45,
            onStep = { step ->
                // AR 长度未知，用「已跑步数」做渐进式进度（每步最多推进到 90%）
                val p = (0.3f + 0.6f * (1f - kotlin.math.exp(-step / 60f))).coerceAtMost(0.9f)
                // 每 10 步打一条日志：UI 看不到进度条时，靠 logcat 也能确认「活着在跑」
                if (step % 10 == 0) {
                    L.i("tts> AR 第 %d 步，已用 %.1f 秒".format(step, (System.currentTimeMillis() - tAr) / 1000f))
                }
                _state.value = _state.value.copy(
                    ttsStage = tr("推理中（AR 第 %d 步，%.0f 秒）…").format(
                        step, (System.currentTimeMillis() - tAr) / 1000f),
                    ttsProgress = p,
                    ttsArSteps = step,
                )
            },
        )

        sb.append("G2P %d ms\n".format(tm.g2pMs))
        sb.append("BERT %d ms\n".format(tm.bertMs))
        sb.append("encoder %d ms\n".format(tm.encoderMs))
        sb.append("prefill %d ms\n".format(tm.prefillMs))
        sb.append(tr("AR %d 步 %.1f ms/帧 共 %d ms\n").format(
            tm.arSteps, tm.msPerStep(), tm.arMs))
        sb.append("vits %d ms\n".format(tm.vitsMs))
        sb.append(tr("合计 %d ms\n").format(tm.totalMs))

        // 归一化防削波，再落盘
        var peak = 0f
        for (v in audio) if (abs(v) > peak) peak = abs(v)
        val gain = if (peak > 0.999f) 0.999f / peak else 1f
        var sq = 0.0
        for (i in audio.indices) {
            audio[i] *= gain
            sq += audio[i].toDouble() * audio[i]
        }
        val rms = Math.sqrt(sq / audio.size).toFloat()
        sb.append(tr("峰值 %.4f 增益 %.3f rms %.5f\n").format(peak, gain, rms))

        if (peak > 0.999f) {
            L.w("合成削波（峰值 %.4f），已按 %.3f 归一化".format(peak, gain))
        }

        val stamp = SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date())
        // saveLocalWav 内部还会再做一次归一化（preprocess16k），
        // 这里传 normalize=false 自己控制增益，否则二次缩放会掩盖真实 rms。
        val f = AudioIo.saveLocalWav(
            ctx, audio, TtsEngine.SAMPLE_RATE, "tts", "tts_${emo}_$stamp",
            normalize = false,
        )
        sb.append(tr("输出 ")).append(f.absolutePath).append('\n')

        val totalMs = System.currentTimeMillis() - t0
        sb.append(tr("墙钟 %d ms").format(totalMs))

        return f to SynthInfo(
            seconds = audio.size.toFloat() / TtsEngine.SAMPLE_RATE,
            totalMs = totalMs, steps = tm.arSteps, msPerStep = tm.msPerStep(),
            rms = rms, log = sb.toString(),
        )
    }

    /** 取消加载：关闭文件变声引擎释放内存（转换中不允许） */
    fun unloadEngine() {
        if (_state.value.busy || _state.value.loadingEngine) { _state.value = _state.value.copy(toast = tr("正在转换，完成后再释放")); return }
        val e = engine ?: run { _state.value = _state.value.copy(engineLoaded = false); return }
        engine = null
        _state.value = _state.value.copy(engineLoaded = false, engineLog = "", toast = tr("已释放模型内存"))
        viewModelScope.launch(Dispatchers.Default) { runCatching { e.close() }.onFailure { L.e("释放模型失败", it) }; System.gc() }
        L.i("文件变声模型已卸载")
    }

    fun loadEngine() {
        if (_state.value.loadingEngine) return
        _state.value = _state.value.copy(loadingEngine = true, engineLog = "", error = null)
        viewModelScope.launch(Dispatchers.Default) {
            try {
                ModelStore.ensureExtractedFromAssets(ctx)
                val e = engine ?: VcEngine(ModelStore.candidateDirs(ctx)).also { engine = it }
                e.load(
                    withIndex = _state.value.useIndex,
                    threads = _state.value.threads,
                    onLog = { line ->
                        _state.value = _state.value.copy(engineLog = _state.value.engineLog + line + "\n")
                    },
                )
                _state.value = _state.value.copy(
                    loadingEngine = false, engineLoaded = true,
                    engineLog = _state.value.engineLog + tr("模型加载完成\n"),
                )
            } catch (t: Throwable) {
                L.e("loadEngine 失败", t)
                _state.value = _state.value.copy(
                    loadingEngine = false,
                    error = tr("模型加载失败：{0}", t.message),
                )
            }
        }
    }

    // ---------------------------------------------------------------- 输入通路

    private val audioExts = setOf("wav", "mp3", "m4a", "aac", "flac", "ogg")

    /** 扫描 App 私有目录（外部优先）里的音频文件，按名字排序 */
    fun scanImportableAudio(): List<File> {
        val roots = listOfNotNull(ctx.getExternalFilesDir(null), ctx.filesDir)
        return roots.asSequence()
            .flatMap { d -> d.listFiles()?.asSequence() ?: emptySequence() }
            .filter { it.isFile && it.extension.lowercase() in audioExts }
            .sortedBy { it.name }
            .toList()
    }

    /**
     * 免文件选择器的导入：把 wav/mp3 丢进 App 私有目录，点一下就能载入。
     * 模拟器 / 真机自动化都用这条路。
     */
    fun importFromDir() {
        val found = scanImportableAudio()
        L.i("importFromDir 候选 ${found.size} 个：" + found.joinToString(", ") { it.name })
        val f = found.firstOrNull()
        if (f == null) {
            val hint = ctx.getExternalFilesDir(null)?.absolutePath ?: ctx.filesDir.absolutePath
            _state.value = _state.value.copy(error = tr("App 目录里没找到音频；把 wav/mp3 放到 {0}", hint))
            return
        }
        pickAudio(Uri.fromFile(f))
    }

    /**
     * 分享 / 打开方式进来的文件（round10：分享菜单合并为一个「导入到 MicMask」，App 内按后缀分流）：
     *  .mim3 → 导入音效包；模型文件（zip / pth / onnx / index / bin）→ 模型导入；
     *  普通音频（mp3 / wav / m4a / ogg / flac 等，或 MIME 以 audio/ 开头）→ 弹窗二选一「文件变声 / 加入音效包」；其余提示无法识别。
     * toSfx：旧版 .SfxImport 别名（已删除）的入口标记，保留兼容：为 true 时音频直接加入音效包不再询问。
     * 返回要打开的页面（"@sfx" = 音效页，"file" = 文件变声），null = 不跳转（含等待用户在弹窗里选择）
     */
    fun handleShared(uris: List<Uri>, toSfx: Boolean = false): String? {
        fun nameOf(u: Uri) = (runCatching { AudioIo.displayName(ctx, u) }.getOrNull() ?: u.lastPathSegment ?: "").lowercase()
        val names = uris.associateWith { nameOf(it) }
        fun ext(u: Uri) = names[u]!!.substringAfterLast('.', "").substringBefore('?')
        val mim3 = uris.filter { ext(it) == "mim3" || SoundBoard.isMim3(ctx, it) }
        val models = (uris - mim3.toSet()).filter { ext(it) in SHARE_MODEL_EXT }
        val audio = (uris - mim3.toSet() - models.toSet()).filter { u ->
            ext(u) in SHARE_AUDIO_EXT || (ext(u) !in SHARE_KNOWN_OTHER && runCatching { ctx.contentResolver.getType(u) }.getOrNull()?.startsWith("audio/") == true)
        }
        val unknown = uris - mim3.toSet() - models.toSet() - audio.toSet()
        L.i("分享导入：音效包 ${mim3.size} 个，模型 ${models.size} 个，音频 ${audio.size} 个，无法识别 ${unknown.size} 个（${names.values.joinToString().take(200)}）")
        if (unknown.isNotEmpty()) toast(tr("无法识别：{0}。支持 .mim3 音效包、模型文件（zip / pth / onnx / index）和常见音频（mp3 / wav / m4a / ogg / flac 等）",
            unknown.joinToString("、") { names[it]!!.ifEmpty { it.lastPathSegment ?: "?" } }.take(120)))
        var route: String? = null
        if (mim3.isNotEmpty()) { setSfxTab(0); importSounds(mim3, fx = true); route = "@sfx" }
        if (models.isNotEmpty()) importModelFiles(models)
        if (audio.isNotEmpty()) {
            if (toSfx) { setSfxTab(0); importToGroup(audio, tr("我的音效")); return "@sfx" }
            _state.value = _state.value.copy(shareAudioAsk = audio)
            return null
        }
        return route
    }

    /** round10：分享进来的普通音频，用户在弹窗里选了去向。toFile=true → 文件变声（只取第一个），false → 加入音效包「我的音效」；返回要打开的页面 */
    fun shareAudioChoose(toFile: Boolean?): String? {
        val audio = _state.value.shareAudioAsk
        _state.value = _state.value.copy(shareAudioAsk = emptyList())
        if (audio.isEmpty() || toFile == null) { if (audio.isNotEmpty()) L.i("分享音频：用户取消"); return null }
        L.i("分享音频 ${audio.size} 个 → ${if (toFile) "文件变声" else "加入音效包"}")
        if (!toFile) { setSfxTab(0); importToGroup(audio, tr("我的音效")); return "@sfx" }
        if (_state.value.busy) { _state.value = _state.value.copy(toast = tr("正在转换，完成后再分享音频过来")); return null }
        pickAudio(audio.first())
        if (audio.size > 1) _state.value = _state.value.copy(toast = tr("一次只能变声一段，已打开第一个"))
        return "file"
    }

    /** QQ / 微信语音是 SILK 编码（文件头 #!SILK_V3，微信前面多一个 0x02），系统解码器不认 */
    private fun isSilk(uri: Uri): Boolean = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { s ->
            val b = ByteArray(12); val n = s.read(b)
            n > 0 && String(b, 0, n, Charsets.ISO_8859_1).contains("#!SILK")
        } ?: false
    }.getOrDefault(false)

    fun pickAudio(uri: Uri) {
        val nm = runCatching { AudioIo.displayName(ctx, uri) }.getOrNull() ?: uri.lastPathSegment ?: ""
        if (isSilk(uri)) {
            L.w("选中的是 SILK 语音（QQ/微信），系统无法解码：$nm")
            _state.value = _state.value.copy(error = tr("这是 QQ/微信的 SILK 语音，手机系统解不开。请先用 SILK 转换工具转成 mp3/wav 再导入，或直接用录音/实时变声。"))
            return
        }
        _state.value = _state.value.copy(busy = true, stage = tr("解码音频"), progress = 0.02f, error = null, resultFile = null, fileVcStarted = false, srcLoading = nm)
        viewModelScope.launch(Dispatchers.Default) {
            try {
                // 解码前先看时长：整段转换内存随时长线性涨，超长直接拦下，不白等解码
                AudioIo.probeDurationSec(ctx, uri)?.let { sec ->
                    if (sec > MAX_FILE_SEC) {
                        L.w("文件太长 %.0f 秒（上限 %d 秒），未解码".format(sec, MAX_FILE_SEC))
                        _state.value = _state.value.copy(busy = false, srcLoading = null, error = tr("音频太长（{0} 秒），文件变声最长 {1} 秒，先剪短再来", sec.toInt(), MAX_FILE_SEC))
                        return@launch
                    }
                }
                val d = AudioIo.decodeTo16k(ctx, uri)
                pendingSrc = uri
                pending16k = d.samples
                val sec = d.samples.size / 16000f
                L.i("解码完成 ${d.sourceName} 原始 ${d.originRate}Hz -> 16k ${d.samples.size} 点 (%.2f 秒)".format(sec))
                _state.value = _state.value.copy(
                    busy = false, srcLoading = null,
                    srcName = d.sourceName,
                    srcInfo = tr("原始 {0} Hz · %.1f 秒 · 已重采样到 16 kHz", d.originRate).format(sec),
                )
            } catch (t: Throwable) {
                L.e("音频解码失败", t)
                _state.value = _state.value.copy(busy = false, srcLoading = null, error = tr("音频解码失败：{0}", t.message))
            }
        }
    }

    /** 用一段已经解好的 16k 音频（模拟器/测试注入用） */
    fun setPreparedAudio(name: String, samples16k: FloatArray) {
        pending16k = samples16k
        _state.value = _state.value.copy(
            srcName = name,
            srcInfo = tr("已注入 16 kHz 音频 · %.1f 秒").format(samples16k.size / 16000f),
            resultFile = null, fileVcStarted = false, error = null,
        )
    }

    fun convert() {
        val audio = pending16k
        if (audio == null) {
            _state.value = _state.value.copy(error = tr("先选一段音频"))
            return
        }
        if (!_state.value.engineLoaded) {
            _state.value = _state.value.copy(error = tr("模型还没加载，先到「模型」页加载"))
            return
        }
        val s = _state.value
        if (s.busy) return
        _state.value = s.copy(busy = true, stage = tr("准备"), progress = 0f, error = null, resultFile = null, fileVcStarted = true)
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val cfg = RvcConfig(
                    outSampleRate = 40000,
                    pitchShift = s.pitchShift,
                    indexRate = if (s.useIndex) s.indexRate else 0f,
                    protect = s.protect,
                    sid = s.sid,
                    overlapFrames = s.overlap,
                    topK = 8,
                    seed = System.nanoTime(),
                )
                val t0 = System.currentTimeMillis()
                fileCancel = false
                FileVcService.start(ctx, s.srcName ?: "", { fileCancel = true; FileVcService.update(ctx, tr("正在取消…"), -1f) })
                val out = try { convertSegmented(audio, cfg) } finally { FileVcService.stop(ctx) }
                val ms = System.currentTimeMillis() - t0
                val stamp = SimpleDateFormat("MMdd_HHmmss", Locale.US).format(Date())
                val base = (s.srcName ?: "audio").substringBeforeLast('.') + "_micmask_$stamp"
                val saved = AudioIo.saveWav(ctx, out, 40000, base)
                AudioIo.pruneOutputs(ctx, MAX_RESULTS).let { if (it > 0) L.i("结果历史超过 $MAX_RESULTS 条，删掉最旧的 $it 条（App 内副本）") }
                val srcSec = audio.size / 16000f
                BeaconHub.event("file_vc", mapOf("sec" to srcSec.toInt(), "ms" to ms))
                L.i("完成：输出 ${out.size} 点 @40k，文件 ${saved.file.absolutePath}，耗时 ${ms}ms，RTF=${"%.3f".format(ms / 1000.0 / srcSec)}")
                _state.value = _state.value.copy(
                    busy = false, stage = "", progress = 1f,
                    resultFile = saved.file,
                    resultDisplay = saved.displayPath,
                    resultSeconds = out.size / 40000f,
                    elapsedMs = ms,
                    toast = tr("转换完成（%.2f 秒音频用了 %.1f 秒，RTF=%.2f）").format(
                        srcSec, ms / 1000.0, ms / 1000.0 / srcSec
                    ),
                )
            } catch (t: FileVcCancelled) {
                L.i("文件变声已取消")
                _state.value = _state.value.copy(busy = false, stage = "", fileVcStarted = false, toast = tr("已取消转换"))
            } catch (t: Throwable) {
                L.e("转换失败", t)
                _state.value = _state.value.copy(
                    busy = false, stage = "", fileVcStarted = false,
                    error = tr("转换失败：{0}", t.message),
                )
            }
        }
    }

    private class FileVcCancelled : RuntimeException("cancelled")
    @Volatile private var fileCancel = false
    fun cancelFileVc() { if (_state.value.busy && _state.value.fileVcStarted) { fileCancel = true; _state.value = _state.value.copy(stage = tr("正在取消…")) } }

    /**
     * 长音频分段（借鉴 RVC WebUI / mobile-rvc）：约每 30 s 在前后 5 s 内找最安静的 10 ms 处下刀，
     * 每段两边各带 0.5 s 上下文推理，输出再按比例裁掉上下文后拼接。内存只随单段增长，进度可分段显示、可中途取消。
     */
    private fun convertSegmented(audio: FloatArray, cfg: RvcConfig): FloatArray {
        val sr = 16000
        val cuts = quietCuts(audio, sr)
        val bounds = listOf(0) + cuts + listOf(audio.size)
        val n = bounds.size - 1
        if (n > 1) L.i("文件变声分 $n 段，切点(s)=${cuts.joinToString { "%.1f".format(it / sr.toFloat()) }}")
        val pad = sr / 2
        val parts = ArrayList<FloatArray>(n)
        for (k in 0 until n) {
            if (fileCancel) throw FileVcCancelled()
            val a = bounds[k]; val b = bounds[k + 1]
            val a0 = maxOf(0, a - pad); val b1 = minOf(audio.size, b + pad)
            val seg = audio.copyOfRange(a0, b1)
            val label = if (n > 1) tr("第 {0}/{1} 段", k + 1, n) + " · " else ""
            val out = engine!!.convert(seg, cfg) { stage, pct ->
                if (fileCancel) throw FileVcCancelled()
                val p = (k + pct) / n
                _state.value = _state.value.copy(stage = label + stage, progress = p)
                FileVcService.update(ctx, label + stage, p)
            }
            val ratio = out.size.toDouble() / seg.size
            val s0 = ((a - a0) * ratio).toInt().coerceIn(0, out.size)
            val e0 = (out.size - ((b1 - b) * ratio).toInt()).coerceIn(s0, out.size)
            parts += out.copyOfRange(s0, e0)
        }
        if (parts.size == 1) return parts[0]
        val total = FloatArray(parts.sumOf { it.size }); var o = 0
        for (pt in parts) { System.arraycopy(pt, 0, total, o, pt.size); o += pt.size }
        return total
    }

    /** 在每个约 30 s 处的 ±5 s 内找 20 ms 窗口绝对值和最小的位置（10 ms 步进） */
    private fun quietCuts(a: FloatArray, sr: Int, segSec: Int = 30, querySec: Int = 5): List<Int> {
        val seg = segSec * sr; val q = querySec * sr
        if (a.size <= seg + q) return emptyList()
        val pre = DoubleArray(a.size + 1); for (i in a.indices) pre[i + 1] = pre[i] + kotlin.math.abs(a[i])
        val half = sr / 100; val step = sr / 100
        val cuts = ArrayList<Int>(); var last = 0; var pos = seg
        while (pos < a.size - q) {
            val lo = maxOf(pos - q, last + 5 * sr, half); val hi = minOf(pos + q, a.size - sr, a.size - half)
            if (lo >= hi) break
            var best = lo; var bv = Double.MAX_VALUE; var i = lo
            while (i <= hi) { val v = pre[i + half] - pre[i - half]; if (v < bv) { bv = v; best = i }; i += step }
            cuts += best; last = best; pos = best + seg
        }
        return cuts
    }

    // ---------------------------------------------------------------- 结果历史 / 导出

    fun listResults(): List<File> = AudioIo.listOutputs(ctx)

    /** 从历史里挑一条作为当前结果（可试听、送麦、导出） */
    fun useResult(f: File) {
        val sec = runCatching { Wav.read(f).let { it.samples.size.toFloat() / it.sampleRate } }.getOrDefault(0f)
        _state.value = _state.value.copy(resultFile = f, resultDisplay = f.name, resultSeconds = sec, elapsedMs = 0L)
    }

    fun deleteResults(fs: Set<File>) {
        fs.forEach { it.delete() }
        if (_state.value.resultFile in fs) _state.value = _state.value.copy(resultFile = null)
        _state.value = _state.value.copy(toast = tr("已删除 {0} 条", fs.size))
    }

    /** 导出：wav 原样，m4a 用系统 AAC 编码；都存进「音乐/MicMask」 */
    fun exportResult(f: File, m4a: Boolean) {
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val src = if (m4a) File(AudioIo.outputDir(ctx), f.nameWithoutExtension + ".m4a").also { dst ->
                    if (!dst.exists()) { val t = System.currentTimeMillis(); AudioIo.encodeM4a(f, dst); L.i("导出 m4a ${dst.length() shr 10}KB 用时 ${System.currentTimeMillis() - t}ms") }
                } else f
                val where = AudioIo.copyToMusic(ctx, src, if (m4a) "audio/mp4" else "audio/wav") ?: src.absolutePath
                _state.value = _state.value.copy(toast = tr("已导出到 {0}", where))
            } catch (t: Throwable) {
                L.e("导出失败", t)
                _state.value = _state.value.copy(error = tr("导出失败：{0}", t.message))
            }
        }
    }

    /** 系统分享（发给 QQ / 微信等） */
    fun shareResult(f: File) {
        runCatching {
            val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
            val i = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = if (f.extension == "m4a") "audio/mp4" else "audio/wav"
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(android.content.Intent.createChooser(i, tr("分享")).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { L.e("分享失败", it); _state.value = _state.value.copy(error = tr("分享失败：{0}", it.message)) }
    }

    // ---------------------------------------------------------------- 调试通路

    /**
     * DEBUG 专用：耳机回环自测。
     *
     * 外部私有目录放 `LOOPTEST` 文件即触发；待播放音频取 `qq_pending.txt` 第 2 行。
     * 结果写 `looptest_result.txt`（中文 log 在 PowerShell 里会乱码，所以落盘）。
     *
     * 目的：验证「耳机喇叭放的声音能不能被耳机麦收回去」——
     * 这是蓝牙耳机当虚拟麦克风方案的唯一成立条件。
     */
    private fun loopTestIfRequested() {
        if (!BuildConfig.DEBUG) return
        val ext = ctx.getExternalFilesDir(null) ?: return
        if (!File(ext, "LOOPTEST").exists()) return
        L.i("=== LOOPTEST 触发 ===")
        viewModelScope.launch(Dispatchers.Default) {
            val out = File(ext, "looptest_result.txt")
            try {
                // 找待播放音频：qq_pending.txt 第 2 行，或 output 目录里最新的 wav
                val wav = runCatching {
                    val pf = File(ext, "qq_pending.txt")
                    val lines = if (pf.exists()) pf.readText().split("\n") else emptyList()
                    val p = lines.getOrNull(1)?.trim().orEmpty()
                    if (p.isNotEmpty() && File(p).exists()) File(p) else null
                }.getOrNull() ?: File(ext, "output").listFiles()
                    ?.filter { it.extension == "wav" }
                    ?.maxByOrNull { it.lastModified() }

                if (wav == null) {
                    out.writeText("LOOPTEST 失败：找不到可播放的 wav（qq_pending.txt 第 2 行 / output 目录）")
                    L.w("=== LOOPTEST 无音频可播 ===")
                    return@launch
                }
                L.i("LOOPTEST 播放源 = ${wav.absolutePath}")

                val r = HeadsetLoopTest.run(ctx, wav)
                val txt = buildString {
                    appendLine("=== 耳机回环自测结果 ===")
                    appendLine("播放文件     : ${wav.name}")
                    appendLine()
                    appendLine("【第 1 组：A2DP 默认通路】")
                    appendLine("  静音基线   : ${"%.1f".format(r.silentDb)} dBFS")
                    appendLine("  回环时能量 : ${"%.1f".format(r.loopDb)} dBFS")
                    appendLine("  回环增益   : ${"%.1f".format(r.gainDb)} dB")
                    appendLine()
                    appendLine("【第 2 组：主动建立 SCO】")
                    appendLine("  startBluetoothSco 成功 : ${r.scoStarted}")
                    appendLine("  SCO 组增益             : ${r.scoGainDb?.let { "%.1f".format(it) } ?: "未测" } dB")
                    appendLine("  SCO 组输出设备         : ${r.scoOutputDevice.ifEmpty { "未测" }}")
                    appendLine()
                    appendLine("【第 3 组：外放 → 手机自带麦】（耳机路线证伪后的主力路线）")
                    appendLine("  静音基线   : ${"%.1f".format(r.speakerSilentDb)} dBFS")
                    appendLine("  播放时能量 : ${"%.1f".format(r.speakerLoopDb)} dBFS")
                    appendLine("  外放增益   : ${"%.1f".format(r.speakerGainDb)} dB")
                    appendLine("  外放输出设备: ${r.speakerOutputDevice.ifEmpty { "未测" }}")
                    appendLine("  外放结论   : ${r.speakerVerdict}")
                    appendLine()
                    appendLine("实际输出设备 : ${r.outputDevice}")
                    appendLine("实际输入设备 : ${r.inputDevice}")
                    appendLine("录音source   : ${r.audioSource}（3=VOICE_COMMUNICATION）")
                    appendLine("录音采样率   : ${r.sampleRate}")
                    appendLine()
                    appendLine("结论         : ${r.verdict}")
                    appendLine("可用         : ${if (r.ok) "是" else "否"}")
                    appendLine("（第 1/2 组是「蓝牙耳机回环」，已证伪，保留作对照）")
                }
                out.writeText(txt)
                L.i("=== LOOPTEST DONE ===")
                L.i("LOOPTEST 结论：${r.verdict}")
                L.i("LOOPTEST 输出=${r.outputDevice} 输入=${r.inputDevice} gain=${"%.1f".format(r.gainDb)}dB")
            } catch (t: Throwable) {
                out.writeText("LOOPTEST 异常：${t.message}\n${t.stackTraceToString()}")
                L.e("=== LOOPTEST FAILED ===", t)
            }
        }
    }

    /**
     * DEBUG 专用：App 外部私有目录里若存在 `AUTORUN` 文件，则跳过所有 UI 交互，
     * 直接「加载模型 → 导入第一段音频 → 转换 → 存盘」。
     *
     * 模拟器/真机无人值守验证用；release 包里这个文件不存在，自然不触发。
     */
    private fun autoRunIfRequested() {
        if (!BuildConfig.DEBUG) return
        val ext = ctx.getExternalFilesDir(null) ?: return
        if (!File(ext, "AUTORUN").exists()) return
        L.i("=== AUTORUN 触发 ===")
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val e = engine ?: VcEngine(ModelStore.candidateDirs(ctx)).also { engine = it }
                // 线程数可被 <外部目录>/threads.txt 覆盖（调试用）。
                // 背景：ORT 的 INT8 量化 MatMul 结果随 intra_op 线程数【分档变化】
                //   （实测桌面：4/8 -> 一档，12 -> 又一档，>=16 与默认 -> 与基准逐位相同）。
                // PC 基准是 32 线程跑出来的，所以只有 >=16 线程才能逐位复现；
                // 默认 threads=0 表示跟随 ORT 默认（手机上即核心数），数值上等价于「本机档位」。
                val thrFile = File(ext, "threads.txt")
                val threads = if (thrFile.exists()) {
                    thrFile.readText().trim().toIntOrNull()?.also { L.i("autorun> 线程数被 threads.txt 覆盖为 $it") } ?: 0
                } else 0
                // 执行提供器：<外部目录>/ep.txt 写 cpu | xnnpack | nnapi（默认 cpu）
                val epFile = File(ext, "ep.txt")
                val ep = if (epFile.exists()) epFile.readText().trim().lowercase() else "cpu"
                // 算子级 profiling：<外部目录>/profile.txt 存在即开启，结果写入 ort_profile/
                val profDir = if (File(ext, "profile.txt").exists()) File(ext, "ort_profile") else null
                e.load(
                    withIndex = _state.value.useIndex,
                    threads = threads,
                    ep = ep,
                    profileDir = profDir,
                ) { L.i("autorun> $it") }
                // net_g 分块并行度：<外部目录>/parallel.txt 写 1..8（默认 4）
                val parFile = File(ext, "parallel.txt")
                if (parFile.exists()) {
                    val n = parFile.readText().trim().toIntOrNull() ?: 4
                    e.setBlockParallelism(n)
                    L.i("autorun> net_g 块并行度被 parallel.txt 覆盖为 $n")
                }
                _state.value = _state.value.copy(engineLoaded = true, engineLog = "模型加载完成（autorun）\n")

                // 输入二选一：
                //  A) input16k.f32 存在 → 直接用（裸 f32 @16k），用于隔离「前端重采样」这一段，
                //     与 PC 基准 audio16k.f32 完全同源；
                //  B) 否则走正常前端：读 44.1k wav → 重采样 16k → 去直流 → 峰值归一化。
                val inF32 = File(ext, "input16k.f32")
                val samples: FloatArray
                val srcLabel: String
                if (inF32.exists() && inF32.length() > 4096) {
                    val n = (inF32.length() / 4).toInt()
                    samples = Wav.readF32(inF32, n)
                    srcLabel = "input16k.f32(裸,${n}点)"
                    L.i("autorun> 使用裸 16k 输入 ${n} 点")
                } else {
                    val f = scanImportableAudio().firstOrNull()
                        ?: throw IllegalStateException("App 目录里没有音频文件")
                    val d = AudioIo.decodeTo16k(ctx, Uri.fromFile(f))
                    samples = d.samples
                    srcLabel = "${f.name}(原始${d.originRate}Hz)"
                    L.i("autorun> 音频 ${f.name} 原始 ${d.originRate}Hz -> ${d.samples.size} 点")
                }

                // 把真正喂进管线的 16k 波形落盘，便于 PC 侧用同一输入复算（隔离前端差异）
                Wav.writeF32(File(ext, "audio16k_dump.f32"), samples)
                var pk = 1e-9f
                var msum = 0.0
                for (v in samples) { if (abs(v) > pk) pk = abs(v); msum += v }
                L.i("autorun> 管线输入 %d 点 peak=%.5f mean=%.6f".format(samples.size, pk, msum / samples.size))

                // 若提供了基准噪声块，则复用（用于「同输入+同噪声」的严格比对）
                val rndRef = File(ext, "blocks_rnd.f32")
                if (rndRef.exists() && rndRef.length() > 4096) {
                    try {
                        e.installRndFromReference(rndRef)
                    } catch (t: Throwable) {
                        L.e("装载基准噪声失败，改用自生成噪声", t)
                    }
                }

                val cfg = RvcConfig(
                    outSampleRate = 40000,
                    pitchShift = _state.value.pitchShift,
                    indexRate = if (_state.value.useIndex) _state.value.indexRate else 0f,
                    protect = _state.value.protect,
                    sid = _state.value.sid,
                    overlapFrames = _state.value.overlap,
                    topK = 8,
                    seed = 12345L,
                )
                val t0 = System.currentTimeMillis()
                val out = e.convertWithDebugDump(samples, cfg, File(ext, "dbg"))
                val ms = System.currentTimeMillis() - t0
                L.i("分阶段耗时(ms): " + e.timings().entries.joinToString(", ") { "${it.key}=${it.value}" })
                // 原始 f32 输出（未经 16bit 量化），与 out_40000.f32 直接比对
                Wav.writeF32(File(ext, "out_40000_dump.f32"), out)
                val saved = AudioIo.saveWav(ctx, out, 40000, "autorun_40000")
                val srcSec = samples.size / 16000f
                L.i("=== AUTORUN DONE === [$srcLabel] 输出 ${out.size} 点 @40k -> ${saved.file.absolutePath} 用时 ${ms}ms RTF=${"%.3f".format(ms / 1000.0 / srcSec)}")
                _state.value = _state.value.copy(
                    engineLoaded = true, busy = false,
                    srcName = srcLabel,
                    resultFile = saved.file,
                    resultDisplay = saved.displayPath,
                    resultSeconds = out.size / 40000f,
                    elapsedMs = ms,
                )
                if (profDir != null) {
                    // 释放 net_g 会话，强制 ONNX Runtime 把算子级 profile 落盘
                    e.flushProfileAndUnload()
                    L.i("profile flushed -> ${profDir.absolutePath}")
                }
            } catch (t: Throwable) {
                L.e("=== AUTORUN FAILED ===", t)
                _state.value = _state.value.copy(error = "autorun 失败：${t.message}")
            }
        }
    }

    /**
     * TTS 无人值守通路（调试用）。
     *
     * 真机上 `adb shell input text` 无法输入中文，所以合成验证走文件驱动：
     * ```
     * <外部目录>/TTSAUTORUN      存在即触发（内容忽略）
     * <外部目录>/tts_text.txt    要合成的文本（UTF-8）
     * <外部目录>/tts_emo.txt     可选，joy|sad|angry|calm
     * <外部目录>/tts_seed.txt    可选，采样种子（默认 11）
     * ```
     * 结果 wav 落在 `<外部目录>/output/`。
     */
    /**
     * TTS 无人值守通路（仅 debug 包）。
     *
     * 真机上 `adb shell input text` 无法输入中文，所以合成验证走文件驱动：
     * ```
     * <外部目录>/TTSAUTORUN      存在即触发（内容忽略）
     * <外部目录>/tts_text.txt    要合成的文本（UTF-8）
     * <外部目录>/tts_emo.txt     可选，joy|sad|angry|calm（默认 calm）
     * <外部目录>/tts_seed.txt    可选，采样种子（默认 11）
     * <外部目录>/tts_threads.txt 可选，ORT 线程数（默认 4）
     * ```
     * 结果 wav 落在 `<外部目录>/output/tts/`。
     */
    private fun ttsAutoRunIfRequested() {
        if (!BuildConfig.DEBUG) return
        val ext = ctx.getExternalFilesDir(null) ?: return
        if (!File(ext, "TTSAUTORUN").exists()) return
        val textFile = File(ext, "tts_text.txt")
        if (!textFile.exists()) { L.w("TTSAUTORUN 存在但缺 tts_text.txt"); return }
        L.i("=== TTSAUTORUN 触发 ===")
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val text = textFile.readText(Charsets.UTF_8).trim()
                val emo = File(ext, "tts_emo.txt").let {
                    if (it.exists()) it.readText().trim().lowercase() else "calm"
                }
                val seed = File(ext, "tts_seed.txt").let {
                    if (it.exists()) it.readText().trim().toLongOrNull() ?: 11L else 11L
                }
                val thr = File(ext, "tts_threads.txt").let {
                    if (it.exists()) it.readText().trim().toIntOrNull() ?: 4 else 4
                }
                L.i("tts-autorun> text=\"$text\" emo=$emo seed=$seed threads=$thr")

                // 诊断开关：写 tts_uipath.txt=1 就走**完整 UI 路径**（synthesizeTts），
                // 用来区分「引擎本身的问题」和「UI 编排层的问题」。
                // 用户报「合成失败/闪退」但 AUTORUN 直接调引擎是好的 —— 差异必在编排层。
                if (File(ext, "tts_uipath.txt").let { it.exists() && it.readText().trim() == "1" }) {
                    L.i("tts-autorun> 走 UI 路径（synthesizeTts）")
                    _state.value = _state.value.copy(
                        ttsText = text,
                        ttsEmotion = if (emo in RefFeatureStore.EMOTIONS) emo else "calm",
                    )
                    withContext(Dispatchers.Main) { synthesizeTts() }
                    return@launch
                }

                // 1) 加载引擎（assetsDir == modelDir：文本表与模型同目录）
                val dir = TtsAssetStore.dir(ctx)
                val e = TtsEngine(dir, dir)
                L.i("tts-autorun> " + e.load(thr))

                // 2) 参考特征
                val loaded = RefFeatureStore.load(ctx, emo)
                    ?: throw IllegalStateException("缺少 ref_$emo.refbin")
                val ref = loaded.feat
                L.i("tts-autorun> ref $emo sslLen=${ref.sslLen} prompt=${ref.prompt.size} refer=${ref.refer.size}")

                // 3) 合成
                val refText = RefFeatureStore.REF_TEXTS[emo] ?: ""
                val t0 = System.currentTimeMillis()
                val (audio, tm) = e.synthesize(
                    text = text,
                    refText = refText,
                    ref = ref,
                    temperature = _state.value.ttsTemperature,
                    topK = _state.value.ttsTopK,
                    topP = _state.value.ttsTopP,
                    repetition = _state.value.ttsRepetition,
                    minSteps = 45,
                    seed = seed,
                    noiseSeed = seed,
                )
                val ms = System.currentTimeMillis() - t0

                var peak = 0f
                var sum = 0.0
                for (v in audio) {
                    val a = kotlin.math.abs(v)
                    if (a > peak) peak = a
                    sum += v.toDouble() * v
                }
                val rms = kotlin.math.sqrt(sum / audio.size.coerceAtLeast(1)).toFloat()

                val savedFile = AudioIo.saveLocalWav(
                    ctx, audio, TtsEngine.SAMPLE_RATE, "tts", "tts_${emo}_aut$seed", normalize = false
                )
                L.i("tts-autorun> 耗时 g2p=${tm.g2pMs} bert=${tm.bertMs} encoder=${tm.encoderMs} " +
                    "prefill=${tm.prefillMs} ar=${tm.arMs}(${tm.arSteps} 步, ${"%.2f".format(tm.msPerStep())}ms/步) " +
                    "vits=${tm.vitsMs} 合计=${ms}ms")
                L.i("tts-autorun> 音频 ${audio.size} 点 @32k = ${"%.2f".format(audio.size / 32000f)}s " +
                    "peak=${"%.4f".format(peak)} rms=${"%.5f".format(rms)}")
                L.i("=== TTSAUTORUN DONE === ${savedFile.absolutePath}")

                // ttsEmotion 必须同步，否则结果卡会显示上一次（或默认）的情绪名，
                // 出现「文件是 sad 却显示平淡」这种对不上的情况。
                _state.value = _state.value.copy(
                    ttsBusy = false,
                    ttsEmotion = if (emo in RefFeatureStore.EMOTIONS) emo else "calm",
                    ttsArSteps = tm.arSteps,
                    ttsMsPerStep = tm.msPerStep(),
                    ttsRms = rms,
                    ttsResultFile = savedFile,
                    ttsResultSeconds = audio.size / 32000f,
                    ttsElapsedMs = ms,
                )
            } catch (t: Throwable) {
                L.e("=== TTSAUTORUN FAILED ===", t)
                _state.value = _state.value.copy(error = "tts autorun 失败：${t.message}")
            }
        }
    }

    override fun onCleared() {
        if (current === this) current = null
        super.onCleared()
        recorder.release()
        engine?.close()
        engine = null
    }

    @Suppress("unused")
    private suspend fun unusedWithContext() = withContext(Dispatchers.Default) { Unit }
}

/** 模型仓库：地址、备注名（空则显示地址）、是否启用 */
data class RepoEntry(val url: String, val name: String = "", val on: Boolean = true) {
    val label: String get() = name.ifBlank { url.substringAfter("://").removeSuffix("/") }
}
