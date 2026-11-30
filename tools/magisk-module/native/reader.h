// MicMask — GPL-3.0-or-later
// 读取端：把共享环形缓冲（48 kHz 单声道 s16）按目标流的采样率 / 声道 / 格式填进录音缓冲。
// 重采样滤波与按流分配读取器的做法改写自 GlassMic（lm060719/glassmic-module，GPL-3.0）native/reader.h。
// 规则：心跳 > 500 ms 或状态为关 → 不动缓冲（放行真麦）；落后超过 目标 + 60 ms → 前跳到 目标延迟；
//       欠载 → 补 ±3 LSB 舒适噪声（不写纯 0：微信会把全零当成麦克风异常）。
// 第 6 轮 平滑拼接（与 App 侧 MmDriftCtl / MmStretch 同一思路）：
//   - 真麦 → 共享音频（开始供音 / 心跳恢复）：缓冲里本来就是真麦，前 8 ms 交叉淡化到共享音频；
//   - 共享音频 → 真麦（停止 / 心跳过期）：本次读取不立刻放行，前 8 ms 从共享音频的延续交叉淡化回真麦；
//   - 落后前跳：在新位置 ±5 ms 里找与旧位置延续最相似（归一化互相关）的偏移，8 ms 交叉淡化拼过去（WSOLA 式）；
//   - 欠载：最后一个样本 5 ms 淡出到舒适噪声；数据恢复时 5 ms 淡入。
// 在音频回调里调用：不分配内存、不加锁等待、不用 thread_local。
#pragma once
#include "micmask_shm.h"
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstring>

namespace mm {

constexpr int MM_XFADE_MS = 8;      // 切换 / 前跳的交叉淡化
constexpr int MM_UFADE_MS = 5;      // 欠载淡出 / 恢复淡入
constexpr int MM_SEARCH = 240;      // 前跳找相似：±5 ms（48 kHz 样本）
constexpr int MM_CORR = 240;        // 相关窗 5 ms

class Reader {
    uint32_t generation_ = 0;
    int rate_ = 0;
    double cursor_ = 0;
    uint64_t lastRead_ = 0;
    uint32_t noise_ = 0x12345678u;
    // 平滑拼接状态（单位：本流的帧）
    bool shared_ = false;           // 上一次读取是否用了共享音频
    int xIn_ = 0;                   // 真麦 → 共享：剩余交叉淡化帧
    int jump_ = 0;                  // 前跳：剩余交叉淡化帧
    double jumpOld_ = 0;            // 前跳前的旧位置（继续推进）
    int fadeIn_ = 0;                // 欠载恢复：剩余淡入帧
    int under_ = 0;                 // 欠载已持续帧数
    float last_ = 0;                // 最近输出的共享样本（-1..1）
    std::array<std::array<float, 17>, 64> filter_{};

    void configure(int rate) {
        rate_ = rate;
        if (rate >= int(MM_RATE)) return;
        double cutoff = 0.45 * rate / MM_RATE;
        for (int phase = 0; phase < 64; ++phase) {
            double sum = 0;
            for (int t = 0; t < 17; ++t) {
                double x = t - 8 - double(phase) / 64;
                double sinc = std::fabs(x) < 1e-9 ? 2 * cutoff : std::sin(2 * M_PI * cutoff * x) / (M_PI * x);
                double window = 0.42 - 0.5 * std::cos(2 * M_PI * t / 16) + 0.08 * std::cos(4 * M_PI * t / 16);
                filter_[phase][t] = float(sinc * window);
                sum += filter_[phase][t];
            }
            for (auto& v : filter_[phase]) v = float(v / sum);
        }
    }
    int nextNoise() {  // -3..3
        noise_ = noise_ * 1664525u + 1013904223u;
        return int((noise_ >> 16) % 7u) - 3;
    }
    static float at(const MmPcm* s, uint64_t i) {
        return float(s->samples[i % MM_CAPACITY].load(std::memory_order_relaxed)) * (1.0f / 32768.0f);
    }
    /** 在 [cursor] 位置取一个样本（下采样用 17 抽头，否则线性插值）；调用方保证数据已写到 */
    float sample(const MmPcm* s, double cursor, uint64_t oldest, bool down) const {
        const uint64_t index = uint64_t(cursor);
        const double frac = cursor - double(index);
        if (down) {
            const auto& flt = filter_[std::min(63, int(frac * 64))];
            float v = 0;
            for (int tap = 0; tap < 17; ++tap) v += at(s, uint64_t(std::max<int64_t>(int64_t(oldest), int64_t(index) + tap - 8))) * flt[tap];
            return v;
        }
        float a = at(s, index), b = at(s, index + 1);
        return a + float(frac) * (b - a);
    }
    /** 前跳的落点微调：在 [to-MM_SEARCH, to+MM_SEARCH] 里找与 [from] 处延续最像的位置（步长 4，相关窗步长 2） */
    static uint64_t bestJoin(const MmPcm* s, uint64_t from, uint64_t to, uint64_t oldest, uint64_t write) {
        double best = -2; uint64_t pick = to;
        for (int d = -MM_SEARCH; d <= MM_SEARCH; d += 4) {
            int64_t c = int64_t(to) + d;
            if (c < int64_t(oldest) || uint64_t(c) + MM_CORR + 2 >= write) continue;
            double xy = 0, xx = 0, yy = 0;
            for (int k = 0; k < MM_CORR; k += 2) { double x = at(s, from + k), y = at(s, uint64_t(c) + k); xy += x * y; xx += x * x; yy += y * y; }
            double e = xx * yy;
            double v = e > 1e-12 ? xy / std::sqrt(e) : 0;
            if (v > best) { best = v; pick = uint64_t(c); }
        }
        return pick;
    }
    static float rdOut(const void* out, bool floating, int idx) {
        return floating ? static_cast<const float*>(out)[idx] : float(static_cast<const int16_t*>(out)[idx]) * (1.0f / 32768.0f);
    }
    static void wrOut(void* out, bool floating, int idx, float v) {
        v = std::clamp(v, -1.0f, 1.0f);
        if (floating) static_cast<float*>(out)[idx] = v; else static_cast<int16_t*>(out)[idx] = int16_t(std::lrintf(v * 32767.0f));
    }

public:
    /** 返回 true = 已用共享音频覆盖 out；false = 没动（放行真麦） */
    bool fill(const MmPcm* s, MmSlot* slot, void* out, bool floating, int channels, int rate, int frames) {
        if (!s || !out || channels < 1 || channels > 8 || rate < 8000 || rate > 192000 || frames <= 0 || frames > 65536) return false;
        const uint64_t now = mmNowNs();
        if (slot) {
            slot->lastReadNs.store(now, std::memory_order_relaxed);
            slot->rate.store(uint32_t(rate) | (uint32_t(channels) << 24), std::memory_order_relaxed);
        }
        const uint64_t hb = s->heartbeatNs.load(std::memory_order_acquire);
        if (s->magic.load(std::memory_order_acquire) != MM_PCM_MAGIC || s->state.load(std::memory_order_acquire) == 0 ||
            !hb || hb > now + 50000000ULL || now - std::min(now, hb) > MM_STALE_NS) {
            if (slot) slot->passthru.fetch_add(1, std::memory_order_relaxed);
            lastRead_ = 0;
            if (!shared_) return false;
            // 共享音频 → 真麦：缓冲里是真麦，前 8 ms 从上一个共享样本（衰减）交叉淡化过来，避免咔嗒
            shared_ = false; jump_ = 0; xIn_ = 0;
            const int n = std::min(frames, std::max(1, rate * MM_XFADE_MS / 1000));
            for (int f = 0; f < n; ++f) {
                const float w = float(f + 1) / float(n + 1);
                const float prev = last_ * (1.0f - w);
                for (int c = 0; c < channels; ++c) wrOut(out, floating, f * channels + c, rdOut(out, floating, f * channels + c) * w + prev);
            }
            if (slot) slot->smoothed.fetch_add(1, std::memory_order_relaxed);
            return true;
        }
        const uint64_t write = s->writeFrame.load(std::memory_order_acquire);
        const uint32_t gen = s->generation.load(std::memory_order_acquire);
        const uint32_t tms = std::clamp<uint32_t>(s->targetMs.load(std::memory_order_relaxed), 10u, 500u);
        const uint64_t target = uint64_t(tms) * MM_RATE / 1000;
        const uint64_t late = target + uint64_t(MM_LATE_EXTRA_MS) * MM_RATE / 1000;
        const uint64_t oldest = write > (MM_CAPACITY - 4800) ? write - (MM_CAPACITY - 4800) : 0;
        auto resync = [&] { cursor_ = double(std::max(oldest, write > target ? write - target : 0)); };
        const int xf = std::max(1, rate * MM_XFADE_MS / 1000), uf = std::max(1, rate * MM_UFADE_MS / 1000);
        if (gen != generation_ || !lastRead_ || now - lastRead_ > 250000000ULL || rate_ != rate) {
            generation_ = gen;
            resync();
            if (rate_ != rate) configure(rate);
            jump_ = 0; fadeIn_ = 0; under_ = 0;
        }
        // 真麦 → 共享音频：这次读取的前 8 ms 与缓冲里的真麦交叉淡化
        if (!shared_) { xIn_ = xf; shared_ = true; }
        lastRead_ = now;
        if (cursor_ < double(oldest) || (write > cursor_ && write - uint64_t(cursor_) > late)) {
            const uint64_t before = uint64_t(cursor_);
            const bool canJoin = cursor_ >= double(oldest) && before + MM_CORR + 2 < write;
            resync();
            if (canJoin && uint64_t(cursor_) > before) {
                // 有声段 WSOLA 式拼接：落点微调到最像的位置，旧位置继续推进并交叉淡化过去
                const uint64_t to = bestJoin(s, before, uint64_t(cursor_), oldest, write);
                cursor_ = double(to); jumpOld_ = double(before); jump_ = xf;
                if (slot) slot->smoothed.fetch_add(1, std::memory_order_relaxed);
            }
            if (slot && uint64_t(cursor_) > before) slot->skipped.fetch_add(uint64_t(cursor_) - before, std::memory_order_relaxed);
        }
        const double step = double(MM_RATE) / rate;
        const bool down = rate < int(MM_RATE);
        const uint64_t need = down ? 8 : 1;
        uint64_t missing = 0;
        for (int f = 0; f < frames; ++f) {
            const uint64_t index = uint64_t(cursor_);
            float value;
            bool real = false;
            if (index + need < write) {
                value = sample(s, cursor_, oldest, down);
                if (jump_ > 0) {
                    const float w = float(xf - jump_ + 1) / float(xf + 1);
                    const float old = uint64_t(jumpOld_) + need < write ? sample(s, jumpOld_, oldest, down) : value;
                    value = old * (1.0f - w) + value * w;
                    jumpOld_ += step; --jump_;
                }
                if (under_ > 0) { fadeIn_ = uf; under_ = 0; }
                if (fadeIn_ > 0) { value *= float(uf - fadeIn_ + 1) / float(uf + 1); --fadeIn_; }
                cursor_ += step;
                real = true;
            } else {
                // 欠载：最后一个样本 5 ms 淡出，之后舒适噪声；前跳中途断了就放弃拼接
                ++missing; jump_ = 0;
                const float tail = under_ < uf ? last_ * float(uf - under_) / float(uf + 1) : 0.0f;
                ++under_;
                value = tail + float(nextNoise()) * (1.0f / 32768.0f);
            }
            value = std::clamp(value, -1.0f, 1.0f);
            if (real) {
                last_ = value;
                int16_t iv = int16_t(std::lrintf(value * 32767.0f));
                if (iv == 0) value = float(nextNoise()) * (1.0f / 32768.0f);   // 不写纯 0（微信把全零当麦克风异常）
            } else last_ = value;
            if (xIn_ > 0) {
                const float w = float(xf - xIn_ + 1) / float(xf + 1);
                for (int c = 0; c < channels; ++c) wrOut(out, floating, f * channels + c, rdOut(out, floating, f * channels + c) * (1.0f - w) + value * w);
                --xIn_;
            } else {
                for (int c = 0; c < channels; ++c) wrOut(out, floating, f * channels + c, value);
            }
        }
        if (slot) {
            slot->reads.fetch_add(1, std::memory_order_relaxed);
            slot->frames.fetch_add(uint64_t(frames), std::memory_order_relaxed);
            if (missing) slot->underrun.fetch_add(uint64_t(double(missing) * step), std::memory_order_relaxed);
        }
        return true;
    }
};

// 按流（AudioRecord / AAudioStream / SL 缓冲队列）固定分配读取器；回调里只做 try-lock。
template <size_t N>
class ReaderPool {
    struct Slot {
        std::atomic<const void*> key{nullptr};
        std::atomic<uint64_t> touched{0};
        std::atomic_flag busy = ATOMIC_FLAG_INIT;
        Reader reader;
    };
    std::array<Slot, N> slots_{};
    static bool wanted(const Slot& s, int pass, const void* stream, uint64_t now) {
        const void* key = s.key.load(std::memory_order_relaxed);
        if (pass == 0) return key == stream;
        if (pass == 1) return key == nullptr;
        uint64_t touched = s.touched.load(std::memory_order_relaxed);
        return touched <= now && now - touched > 250000000ULL;
    }

public:
    bool fill(const void* stream, const MmPcm* s, MmSlot* stat, void* out, bool floating, int channels, int rate, int frames) {
        const uint64_t now = mmNowNs();
        Slot* found = nullptr;
        for (int pass = 0; pass < 3 && !found; ++pass)
            for (auto& slot : slots_) {
                if (!wanted(slot, pass, stream, now) || slot.busy.test_and_set(std::memory_order_acquire)) continue;
                if (wanted(slot, pass, stream, now)) { found = &slot; break; }
                slot.busy.clear(std::memory_order_release);
            }
        if (!found) return false;  // 流太多：放行真麦
        if (found->key.load(std::memory_order_relaxed) != stream) {
            found->reader = Reader{};
            found->key.store(stream, std::memory_order_relaxed);
        }
        found->touched.store(now, std::memory_order_relaxed);
        bool filled = found->reader.fill(s, stat, out, floating, channels, rate, frames);
        found->busy.clear(std::memory_order_release);
        return filled;
    }
};

}  // namespace mm
