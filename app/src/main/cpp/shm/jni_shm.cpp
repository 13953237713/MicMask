// SPDX-License-Identifier: GPL-3.0-or-later
// MicMask：「进程内供音」写入端（com.taocrypt.micmask.inject.ShmSink）。
// 注入服务（shell / root / priv-app 进程）把变声后的 48 kHz 单声道 s16 写进 /dev/micmask/pcm，
// 目标应用进程里的 Zygisk 后端从同一块共享内存读（布局见 tools/magisk-module/native/micmask_shm.h）。
// 单写者：只有注入服务的实时循环线程调用 nWrite；打开 / 关闭由 binder 线程调用，用互斥量串起来。
#include <jni.h>

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <atomic>
#include <mutex>
#include <string>

#include <fcntl.h>
#include <signal.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include "micmask_shm.h"

namespace {

std::mutex g_lock;
// 映射建好后在进程内一直保留（不 munmap），关闭只置 g_open=false + state=0：
// 实时循环线程在 disarm 的 join 超时后仍可能写最后一帧，不能让它碰到已解除的映射
mm::MmPcm* g_pcm = nullptr;
std::atomic<bool> g_open{false};
const mm::MmStat* g_stat = nullptr;

template <class T>
T* map_file(const char* path, bool rw, std::string& err) {
  int fd = open(path, (rw ? O_RDWR : O_RDONLY) | O_CLOEXEC);
  if (fd < 0) { err = std::string("open ") + path + ": " + strerror(errno); return nullptr; }
  struct stat st {};
  if (fstat(fd, &st) != 0 || size_t(st.st_size) != sizeof(T)) {
    char b[160];
    snprintf(b, sizeof(b), "%s 大小 %lld，应为 %zu（模块版本不符？）", path, (long long)st.st_size, sizeof(T));
    err = b; close(fd); return nullptr;
  }
  void* p = mmap(nullptr, sizeof(T), rw ? PROT_READ | PROT_WRITE : PROT_READ, MAP_SHARED, fd, 0);
  int e = errno;
  close(fd);
  if (p == MAP_FAILED) { err = std::string("mmap ") + path + ": " + strerror(e); return nullptr; }
  return static_cast<T*>(p);
}

void close_locked() {
  g_open.store(false, std::memory_order_release);
  if (g_pcm) g_pcm->state.store(0, std::memory_order_release);
}

}  // namespace

extern "C" {

// 打开写入端；成功返回 null，失败返回原因（文件不在 = 模块没装 / 没重启）
JNIEXPORT jstring JNICALL Java_com_taocrypt_micmask_inject_ShmSink_nOpen(JNIEnv* env, jclass, jint targetMs) {
  std::lock_guard<std::mutex> lk(g_lock);
  close_locked();
  std::string err;
  // 每次都检查文件还在（模块被移除 / 重启后 /dev 是新文件）；同一 inode 复用旧映射
  mm::MmPcm* p = map_file<mm::MmPcm>(mm::MM_PCM, true, err);
  if (!p) return env->NewStringUTF(err.c_str());
  if (g_pcm && g_pcm != p) {
    // 旧映射不解除（见上），只停用
    g_pcm->state.store(0, std::memory_order_release);
  }
  if (p->magic.load(std::memory_order_acquire) != mm::MM_PCM_MAGIC) {
    p->version = mm::MM_PCM_VERSION; p->rate = mm::MM_RATE; p->capacity = mm::MM_CAPACITY;
    p->magic.store(mm::MM_PCM_MAGIC, std::memory_order_release);
  } else if (p->version != mm::MM_PCM_VERSION || p->capacity != mm::MM_CAPACITY) {
    munmap(p, sizeof(mm::MmPcm));
    return env->NewStringUTF("共享通道版本不符（模块与 App 版本不一致，请更新模块）");
  }
  p->targetMs.store(uint32_t(targetMs > 0 ? targetMs : int(mm::MM_DEFAULT_TARGET_MS)), std::memory_order_relaxed);
  p->writerPid.store(int32_t(getpid()), std::memory_order_relaxed);
  p->generation.fetch_add(1, std::memory_order_acq_rel);
  p->heartbeatNs.store(mm::mmNowNs(), std::memory_order_release);
  p->state.store(1, std::memory_order_release);
  g_pcm = p;
  g_open.store(true, std::memory_order_release);
  if (!g_stat) { std::string e2; g_stat = map_file<mm::MmStat>(mm::MM_STAT, false, e2); }  // 只用来记日志，打不开不影响供音
  return nullptr;
}

JNIEXPORT void JNICALL Java_com_taocrypt_micmask_inject_ShmSink_nClose(JNIEnv*, jclass) {
  std::lock_guard<std::mutex> lk(g_lock);
  close_locked();
}

// 0 关 / 1 供音；关 = 读取端立即放行真麦
JNIEXPORT void JNICALL Java_com_taocrypt_micmask_inject_ShmSink_nSetState(JNIEnv*, jclass, jint on) {
  std::lock_guard<std::mutex> lk(g_lock);
  if (g_pcm && g_open.load()) g_pcm->state.store(on ? 1 : 0, std::memory_order_release);
}

JNIEXPORT void JNICALL Java_com_taocrypt_micmask_inject_ShmSink_nTarget(JNIEnv*, jclass, jint ms) {
  std::lock_guard<std::mutex> lk(g_lock);
  if (g_pcm && ms > 0) g_pcm->targetMs.store(uint32_t(ms), std::memory_order_relaxed);
}

// 写 n 帧（48 kHz 单声道 s16），推进 writeFrame 并刷新心跳。返回 false = 没打开
JNIEXPORT jboolean JNICALL Java_com_taocrypt_micmask_inject_ShmSink_nWrite(JNIEnv* env, jclass, jshortArray pcm, jint off, jint n) {
  mm::MmPcm* p = g_pcm;
  if (!p || !g_open.load(std::memory_order_acquire) || !pcm || n <= 0) return JNI_FALSE;
  jsize len = env->GetArrayLength(pcm);
  if (off < 0 || off + n > len) return JNI_FALSE;
  jshort buf[2048];
  uint64_t w = p->writeFrame.load(std::memory_order_relaxed);
  int done = 0;
  while (done < n) {
    int k = n - done < 2048 ? n - done : 2048;
    env->GetShortArrayRegion(pcm, off + done, k, buf);
    for (int i = 0; i < k; ++i) p->samples[(w + uint64_t(i)) % mm::MM_CAPACITY].store(buf[i], std::memory_order_relaxed);
    w += uint64_t(k);
    done += k;
  }
  p->writeFrame.store(w, std::memory_order_release);
  p->heartbeatNs.store(mm::mmNowNs(), std::memory_order_release);
  return JNI_TRUE;
}

// 只刷新心跳（没有新音频但仍在供音，例如等推理时）：读取端会欠载补舒适噪声而不是放行真麦
JNIEXPORT void JNICALL Java_com_taocrypt_micmask_inject_ShmSink_nBeat(JNIEnv*, jclass) {
  mm::MmPcm* p = g_pcm;
  if (p && g_open.load(std::memory_order_acquire)) p->heartbeatNs.store(mm::mmNowNs(), std::memory_order_release);
}

// 消费者槽快照，每行一个进程：pkg|pid|uid|hookMask|stage|error|lastReadAgoMs|reads|underrunMs|skippedMs|passthru|rate|ch|alive|smoothed
JNIEXPORT jstring JNICALL Java_com_taocrypt_micmask_inject_ShmSink_nStats(JNIEnv* env, jclass) {
  std::lock_guard<std::mutex> lk(g_lock);
  std::string out;
  const mm::MmStat* s = g_stat;
  if (!s) {
    std::string e;
    s = map_file<mm::MmStat>(mm::MM_STAT, false, e);
    if (!s) return env->NewStringUTF("");
    g_stat = s;
  }
  if (s->magic.load(std::memory_order_acquire) != mm::MM_STAT_MAGIC) return env->NewStringUTF("");
  // 头 version 1 = 旧模块：alpha.17 及更早是 pkg[56]（没有 smoothed，包名从 smoothed 的偏移开始），alpha.18–22 是 smoothed + pkg[48]。
  // 两者都写 version 1，按槽内容区分：smoothed 处 8 字节全是包名字符 → 旧布局（真实计数不可能长成这样）
  const bool v1 = s->version < 2;
  const uint64_t now = mm::mmNowNs();
  for (const auto& sl : s->slot) {
    int32_t pid = sl.pid.load(std::memory_order_acquire);
    if (pid <= 0) continue;
    const char* sm = reinterpret_cast<const char*>(&sl.smoothed);
    bool legacy = false;
    if (v1) {
      legacy = true;
      for (int i = 0; i < 8; ++i) {
        char c = sm[i];
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == ':')) { legacy = false; break; }
      }
    }
    constexpr size_t kLegacyPkg = sizeof(sl.pkg) + sizeof(uint64_t);   // 56
    char pkg[kLegacyPkg + 1]{};
    if (legacy) memcpy(pkg, sm, kLegacyPkg);
    else memcpy(pkg, sl.pkg, sizeof(sl.pkg));
    for (char& c : pkg) if (c == '|' || c == '\n') c = '_';
    const unsigned long long smoothed = legacy ? 0ULL : (unsigned long long)sl.smoothed.load();
    uint64_t lr = sl.lastReadNs.load(std::memory_order_relaxed);
    long long ago = lr && now >= lr ? (long long)((now - lr) / 1000000ULL) : -1;
    uint32_t rc = sl.rate.load(std::memory_order_relaxed);
    bool alive = !(kill(pid, 0) != 0 && errno == ESRCH);
    char line[400];
    snprintf(line, sizeof(line), "%s|%d|%u|%u|%u|%u|%lld|%llu|%llu|%llu|%llu|%u|%u|%d|%llu\n", pkg, pid,
             sl.uid.load(), sl.hookMask.load(), sl.stage.load(), sl.error.load(), ago,
             (unsigned long long)sl.reads.load(), (unsigned long long)(sl.underrun.load() / 48),
             (unsigned long long)(sl.skipped.load() / 48), (unsigned long long)sl.passthru.load(),
             rc & 0xffffffu, rc >> 24, alive ? 1 : 0, smoothed);
    out += line;
  }
  return env->NewStringUTF(out.c_str());
}

// 共享统计头：「version|build」（模块构建号；旧模块 build=0）；没打开 / 未初始化 → ""
JNIEXPORT jstring JNICALL Java_com_taocrypt_micmask_inject_ShmSink_nStatHdr(JNIEnv* env, jclass) {
  std::lock_guard<std::mutex> lk(g_lock);
  const mm::MmStat* s = g_stat;
  if (!s) {
    std::string e;
    s = map_file<mm::MmStat>(mm::MM_STAT, false, e);
    if (!s) return env->NewStringUTF("");
    g_stat = s;
  }
  if (s->magic.load(std::memory_order_acquire) != mm::MM_STAT_MAGIC) return env->NewStringUTF("");
  char b[48];
  snprintf(b, sizeof(b), "%u|%u", s->version, s->version >= 2 ? s->build : 0u);
  return env->NewStringUTF(b);
}

}  // extern "C"
