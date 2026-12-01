// MicMask — GPL-3.0-or-later
//
// 「进程内供音」共享通道（/dev/micmask）：注入服务（写入端，shell / root / priv-app）与
// Zygisk 后端（读取端，在目标应用进程里 hook 录音读取）共用的内存布局。
//
//   /dev/micmask/pcm          MmPcm：48 kHz 单声道 s16 环形缓冲（约 2 s）+ 心跳 / generation / writeFrame
//   /dev/micmask/stat         MmStat：读取端（目标应用进程）的消费者槽，写入端只读来记日志
//   /dev/micmask/targets.txt  白名单（包名，空白分隔），Zygisk loader 在 preAppSpecialize 读
//   /dev/micmask/status       模块状态（文本，post-fs-data 写）
//
// 布局思路参考 GlassMic（lm060719/glassmic-module，GPL-3.0）的 SharedAudio / ClientStats，
// 改为 s16 单声道、写入端在注入服务、读取端直接 mmap /dev 文件（没有 companion / daemon）。
// 改动布局必须同时改 MM_PCM_VERSION / MM_STAT_VERSION 与 post-fs-data.sh 里的文件大小。
#pragma once
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <time.h>

namespace mm {

constexpr uint32_t MM_PCM_MAGIC = 0x314D4D50;   // "PMM1"
constexpr uint32_t MM_PCM_VERSION = 1;
constexpr uint32_t MM_STAT_MAGIC = 0x314D4D53;  // "SMM1"
// 2（2.1.1-alpha.23 起）：MmStat 头写入模块构建号 build；槽布局 = 第 6 轮（alpha.18）起的 smoothed + pkg[48]。
// 1：头里没有 build。alpha.18–22 的模块（smoothed + pkg[48]）与 alpha.17 及更早的模块（pkg[56]、没有 smoothed）都写 1，
//    读取方按槽内容区分（见 App 侧 jni_shm.cpp 的 legacy 解析）。
constexpr uint32_t MM_STAT_VERSION = 2;
// 模块构建号 = module.prop 的 versionCode = loader 设的 MICMASK_ZYGISK；App 侧 MicInjector.MODULE_BUILD 要与它一致
constexpr uint32_t MM_MODULE_BUILD = 3;
constexpr uint32_t MM_RATE = 48000;
constexpr uint32_t MM_CAPACITY = 96000;          // 2 s
constexpr uint32_t MM_SLOTS = 32;
constexpr uint32_t MM_DEFAULT_TARGET_MS = 40;    // 读取端目标延迟（写入端可改）
constexpr uint32_t MM_LATE_EXTRA_MS = 60;        // 落后超过 目标 + 60 ms 就前跳
constexpr uint64_t MM_STALE_NS = 500000000ULL;   // 心跳超过 500 ms → 放行真麦

constexpr const char* MM_DIR = "/dev/micmask";
constexpr const char* MM_PCM = "/dev/micmask/pcm";
constexpr const char* MM_STAT = "/dev/micmask/stat";
constexpr const char* MM_TARGETS = "/dev/micmask/targets.txt";

static_assert(std::atomic<uint64_t>::is_always_lock_free, "u64 atomics");
static_assert(std::atomic<uint32_t>::is_always_lock_free, "u32 atomics");
static_assert(std::atomic<int16_t>::is_always_lock_free, "s16 atomics");
static_assert(sizeof(std::atomic<int16_t>) == 2, "s16 atomic size");

struct alignas(64) MmPcm {
    // 文件新建时全 0；写入端第一次打开时填 magic 等字段（magic 最后写）
    std::atomic<uint32_t> magic;
    uint32_t version, rate, capacity;
    std::atomic<uint32_t> state;          // 0 = 关（读取端放行真麦） 1 = 供音中
    std::atomic<uint32_t> generation;     // 写入端每次打开 +1，读取端据此重新对齐
    std::atomic<uint32_t> targetMs;
    std::atomic<int32_t> writerPid;
    std::atomic<uint64_t> heartbeatNs;    // CLOCK_MONOTONIC
    std::atomic<uint64_t> writeFrame;     // 已写入的总帧数（单调递增）
    uint8_t reserved[128 - 48];
    std::atomic<int16_t> samples[MM_CAPACITY];
};
static_assert(offsetof(MmPcm, samples) == 128, "pcm header");
static_assert(sizeof(MmPcm) == 128 + MM_CAPACITY * 2, "pcm size");  // 192128，post-fs-data.sh 用

// 阶段（stage）
enum : uint32_t { MM_STAGE_NONE = 0, MM_STAGE_BOUND = 1, MM_STAGE_INSTALLING = 2, MM_STAGE_HOOKED = 3, MM_STAGE_FAILED = 4 };
// hookMask 位
enum : uint32_t { MM_HOOK_RECORD_META = 1, MM_HOOK_RECORD_READ = 2, MM_HOOK_AAUDIO_READ = 4, MM_HOOK_AAUDIO_CB = 8, MM_HOOK_OPENSL = 16,
                  // 第 6 轮：应用请求了 AAudio 独占（EXCLUSIVE）/ 低延迟（可能走 MMAP）；以及因 AAudio 挂钩不全而把它降级成共享 / 普通（兜底）
                  MM_HOOK_AAUDIO_EXCL_SEEN = 32, MM_HOOK_AAUDIO_FORCED_SHARED = 64 };

struct alignas(64) MmSlot {
    std::atomic<int32_t> pid;             // 0 = 空闲
    std::atomic<uint32_t> uid;
    std::atomic<uint32_t> hookMask;
    std::atomic<uint32_t> stage;
    std::atomic<uint32_t> error;
    std::atomic<uint32_t> rate;           // 最近一次读取的采样率 | 声道数 << 24
    std::atomic<uint64_t> lastReadNs;     // 最近一次进入录音读取
    std::atomic<uint64_t> reads;          // 用共享音频替换的次数
    std::atomic<uint64_t> frames;
    std::atomic<uint64_t> underrun;       // 欠载（补舒适噪声）的帧数（48 kHz 计）
    std::atomic<uint64_t> skipped;        // 前跳丢掉的帧数（48 kHz 计）
    std::atomic<uint64_t> passthru;       // 放行真麦的次数（心跳过期 / 关）
    std::atomic<uint64_t> smoothed;       // 第 6 轮（alpha.18）：平滑拼接次数（切换 / 前跳交叉淡化）。占的是原 pkg[56] 的**前** 8 字节
                                          // （pkg 随之后移并缩成 48 字节），槽大小不变但新旧布局不能直接互读：
                                          // 旧模块配新 App 时这 8 字节是包名开头（如 "com.andr"），App 按 MmStat 头的 version/build 与内容判断后按旧偏移解析
    char pkg[48];
};
static_assert(sizeof(MmSlot) == 128, "slot size");

struct alignas(64) MmStat {
    std::atomic<uint32_t> magic;
    uint32_t version, slots, slotSize;
    uint32_t build;                       // version ≥ 2：模块构建号（MM_MODULE_BUILD）；旧模块这里是 0
    uint8_t reserved[64 - 20];
    MmSlot slot[MM_SLOTS];
};
static_assert(sizeof(MmStat) == 64 + MM_SLOTS * 128, "stat size");     // 4160，post-fs-data.sh 用

inline uint64_t mmNowNs() {
    timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return uint64_t(ts.tv_sec) * 1000000000ULL + uint64_t(ts.tv_nsec);
}

}  // namespace mm
