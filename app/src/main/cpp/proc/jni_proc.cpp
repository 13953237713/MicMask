// MicMask (GPL-3.0)：给 Tailscale 插件宿主进程 :ts 用的进程小工具（第 6 轮）。
// Go 的 c-shared 库在 Android 上不读 C 环境变量（runtime 用的是 rt0_android_lib 里写死的空 envp），
// App 侧 Os.setenv 对插件的 os.Getenv 无效；但 os.Getwd 走 getcwd 系统调用。tailscale logpolicy.LogsDir 在
// TS_LOGS_DIR / UserCacheDir 都拿不到时会用「当前目录（不是 /）」，所以加载插件前先 chdir 到可写目录就不会 panic
// （「no safe place found to store log state」）。不需要重发插件。
#include <jni.h>
#include <unistd.h>
#include <errno.h>

extern "C" JNIEXPORT jint JNICALL
Java_com_taocrypt_micmask_link_TsProc_chdir(JNIEnv* env, jclass, jstring path) {
    if (path == nullptr) return -EINVAL;
    const char* p = env->GetStringUTFChars(path, nullptr);
    if (p == nullptr) return -ENOMEM;
    int r = ::chdir(p);
    int e = errno;
    env->ReleaseStringUTFChars(path, p);
    return r == 0 ? 0 : -e;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_taocrypt_micmask_link_TsProc_getcwd(JNIEnv* env, jclass) {
    char buf[1024];
    if (::getcwd(buf, sizeof buf) == nullptr) return nullptr;
    return env->NewStringUTF(buf);
}
