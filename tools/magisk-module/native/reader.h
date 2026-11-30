// MicMask — GPL-3.0-or-later
// 读取端：把共享环形缓冲（48 kHz 单声道 s16）按目标流的采样率 / 声道 / 格式填进录音缓冲。
// 重采样滤波与按流分配读取器的做法改写自 GlassMic（lm060719/glassmic-module，GPL-3.0）native/reader.h。
// 规则：心跳 > 500 ms 或状态为关 → 不动缓冲（放行真麦）；落后超过 目标 + 60 ms → 前跳到 目标延迟；
//       欠载 → 补 ±3 LSB 舒适噪声（不写纯 0：微信会把全零当成麦克风异常）。
// 在音频回调里调用：不分配内存、不加锁等待、不用 thread_local。
#pragma once
#include "micmask_shm.h"
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstring>

namespace mm {

class Reader {
    uint32_t generation_ = 0;
    int rate_ = 0;
    double cursor_ = 0;
    uint64_t lastRead_ = 0;
    uint32_t noise_ = 0x12345678u;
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
            return false;
        }
        const uint64_t write = s->writeFrame.load(std::memory_order_acquire);
        const uint32_t gen = s->generation.load(std::memory_order_acquire);
        const uint32_t tms = std::clamp<uint32_t>(s->targetMs.load(std::memory_order_relaxed), 10u, 500u);
        const uint64_t target = uint64_t(tms) * MM_RATE / 1000;
        const uint64_t late = target + uint64_t(MM_LATE_EXTRA_MS) * MM_RATE / 1000;
        const uint64_t oldest = write > (MM_CAPACITY - 4800) ? write - (MM_CAPACITY - 4800) : 0;
        auto resync = [&] { cursor_ = double(std::max(oldest, write > target ? write - target : 0)); };
        if (gen != generation_ || !lastRead_ || now - lastRead_ > 250000000ULL || rate_ != rate) {
            generation_ = gen;
            resync();
            if (rate_ != rate) configure(rate);
        }
        lastRead_ = now;
        if (cursor_ < double(oldest) || (write > cursor_ && write - uint64_t(cursor_) > late)) {
            uint64_t before = uint64_t(cursor_);
            resync();
            if (slot && uint64_t(cursor_) > before) slot->skipped.fetch_add(uint64_t(cursor_) - before, std::memory_order_relaxed);
        }
        const double step = double(MM_RATE) / rate;
        const bool down = rate < int(MM_RATE);
        uint64_t missing = 0;
        for (int f = 0; f < frames; ++f) {
            float value;
            const uint64_t index = uint64_t(cursor_);
            const uint64_t need = down ? 8 : 1;
            if (index + need < write) {
                const double frac = cursor_ - double(index);
                if (down) {
                    const auto& flt = filter_[std::min(63, int(frac * 64))];
                    value = 0;
                    for (int tap = 0; tap < 17; ++tap) {
                        int64_t pos = std::max<int64_t>(int64_t(oldest), int64_t(index) + tap - 8);
                        value += at(s, uint64_t(pos)) * flt[tap];
                    }
                } else {
                    float a = at(s, index), b = at(s, index + 1);
                    value = a + float(frac) * (b - a);
                }
                cursor_ += step;
                value = std::clamp(value, -1.0f, 1.0f);
                int16_t iv = int16_t(std::lrintf(value * 32767.0f));
                if (iv == 0) iv = int16_t(nextNoise());
                for (int c = 0; c < channels; ++c) {
                    if (floating) static_cast<float*>(out)[f * channels + c] = float(iv) * (1.0f / 32768.0f);
                    else static_cast<int16_t*>(out)[f * channels + c] = iv;
                }
            } else {
                ++missing;
                const int n = nextNoise();
                for (int c = 0; c < channels; ++c) {
                    if (floating) static_cast<float*>(out)[f * channels + c] = float(n) * (1.0f / 32768.0f);
                    else static_cast<int16_t*>(out)[f * channels + c] = int16_t(n);
                }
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
