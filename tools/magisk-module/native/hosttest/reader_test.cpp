// 主机单测：clang++ -std=c++17 -O2 -I.. reader_test.cpp -o reader_test && ./reader_test（zig c++ 需加 -mcpu=baseline）
// 主机上模拟写入端 / 读取端：验证对齐、前跳、欠载补噪声、放行、重采样
#include "../reader.h"
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <vector>
#include <cmath>
using namespace mm;
static MmPcm* P; static MmSlot S{};
static void writeN(int n, int16_t v){ uint64_t w=P->writeFrame.load(); for(int i=0;i<n;i++) P->samples[(w+i)%MM_CAPACITY].store(v); P->writeFrame.store(w+n); P->heartbeatNs.store(mmNowNs()); }
int main(){ setvbuf(stdout,nullptr,_IONBF,0);
  auto mem = std::unique_ptr<MmPcm>(static_cast<MmPcm*>(calloc(1,sizeof(MmPcm)))); P=mem.get();
  Reader r; std::vector<int16_t> out(4800);
  int fails=0; auto chk=[&](bool c,const char* m){ printf("%s %s\n", c?"PASS":"FAIL", m); if(!c) fails++; };
  // 未初始化 → 放行
  chk(!r.fill(P,&S,out.data(),false,1,48000,480),"未初始化放行");
  P->version=1;P->rate=48000;P->capacity=MM_CAPACITY;P->magic.store(MM_PCM_MAGIC);P->targetMs.store(40);P->generation.store(1);
  writeN(4800,1000); P->state.store(0);
  chk(!r.fill(P,&S,out.data(),false,1,48000,480),"state=0 放行");
  P->state.store(1); writeN(480,1000);
  bool ok=r.fill(P,&S,out.data(),false,1,48000,480);
  // 第 6 轮：从真麦切到共享音频时前 8 ms（384 帧）与缓冲里原有内容交叉淡化，之后是原样
  chk(ok && out[400]==1000 && out[479]==1000,"正常读取 48k 单声道（前 8 ms 交叉淡化）");
  // 读掉缓冲后欠载：目标 40ms=1920 帧 cushion，连读 5 次 480 → 第 5 次欠载
  for(int i=0;i<4;i++) r.fill(P,&S,out.data(),false,1,48000,480);
  ok=r.fill(P,&S,out.data(),false,1,48000,480);
  int maxabs=0; for(int i=0;i<480;i++) maxabs=std::max(maxabs,abs(out[i]));
  chk(ok && maxabs<=3 && S.underrun.load()>0,"欠载补 ±3 LSB 舒适噪声");
  // 积压：写 500 ms 再读 → 前跳到目标延迟
  writeN(24000,2000); uint64_t sk=S.skipped.load();
  r.fill(P,&S,out.data(),false,1,48000,480);
  chk(S.skipped.load()>sk && out[479]==2000,"落后超过 目标+60ms 前跳（8 ms 拼接后到新位置）");
  // 立体声 float 16k 下采样
  writeN(4800,-8000); std::vector<float> f(640*2);
  ok=r.fill(P,&S,f.data(),true,2,16000,640);
  chk(ok && f[0]<-0.2f && f[1]==f[0],"16k 立体声 float 下采样");
  // 心跳过期 → 放行
  P->heartbeatNs.store(mmNowNs()-600000000ULL);
  // 第 6 轮：心跳过期后第一次读取先淡回真麦（返回 true），之后才放行
  bool fadeBack=r.fill(P,&S,out.data(),false,1,48000,480);
  chk(fadeBack && !r.fill(P,&S,out.data(),false,1,48000,480),"心跳 >500ms 放行真麦（先淡回一次）");
  // generation 变 → 重新对齐
  writeN(4800,3000); P->generation.store(2);
  ok=r.fill(P,&S,out.data(),false,1,48000,480); chk(ok&&out[479]==3000,"generation 变化重新对齐");
  // ---------------- 第 6 轮：平滑拼接 ----------------
  auto maxStep=[](const std::vector<int16_t>& v,int a,int b){int m=0;for(int i=a+1;i<b;i++)m=std::max(m,abs(v[i]-v[i-1]));return m;};
  auto writeSine=[&](int n,int amp,double hz,uint64_t& ph){uint64_t w=P->writeFrame.load();for(int i=0;i<n;i++){P->samples[(w+i)%MM_CAPACITY].store(int16_t(amp*std::sin(2*M_PI*hz*double(ph++)/48000.0)));}P->writeFrame.store(w+n);P->heartbeatNs.store(mmNowNs());};
  {
    // 真麦 → 共享：缓冲里放「真麦」常数 8000，共享是 0 附近的正弦；第一段不应硬跳（交叉淡化 8 ms = 384 帧）
    Reader r2; MmSlot S2{}; uint64_t ph=0; P->generation.store(7); P->state.store(1);
    writeSine(9600,6000,220,ph);
    std::vector<int16_t> o(480,8000);
    bool ok2=r2.fill(P,&S2,o.data(),false,1,48000,480);
    int st=std::max(abs(o[0]-8000),maxStep(o,0,480));
    chk(ok2 && st<400,"第6轮 真麦→共享 交叉淡化无硬跳");
    printf("  真麦→共享 最大跳变 %d（交叉淡化前直接切换约 8000）\n",st);
    // 连续读若干次（写入端同步写）后共享 → 真麦（state=0）：本次应改写为淡回真麦
    for(int k=0;k<5;k++){writeSine(480,6000,220,ph);std::vector<int16_t> t(480);r2.fill(P,&S2,t.data(),false,1,48000,480);}
    std::vector<int16_t> prev(480); writeSine(480,6000,220,ph); r2.fill(P,&S2,prev.data(),false,1,48000,480);
    P->state.store(0);
    std::vector<int16_t> o2(480,-7000);
    bool mod=r2.fill(P,&S2,o2.data(),false,1,48000,480);
    int st2=std::max(abs(o2[0]-prev[479]),maxStep(o2,0,480));
    chk(mod && o2[479]>-7100 && o2[479]<-6800 && st2<600,"第6轮 共享→真麦 淡回真麦（本次改写，之后放行）");
    printf("  共享→真麦 接缝跳变 %d，末样本 %d\n",st2,o2[479]);
    std::vector<int16_t> o3(480,-7000);
    chk(!r2.fill(P,&S2,o3.data(),false,1,48000,480) && o3[0]==-7000,"第6轮 之后照常放行真麦");
    P->state.store(1);
    // 前跳：积压 400 ms 的正弦，读取端落后 → 前跳，拼接处无硬跳变（正弦 220 Hz 幅度 6000，每样本最大变化约 173）
    Reader r3; MmSlot S3{}; P->generation.store(8);
    writeSine(4800,6000,220,ph);
    std::vector<int16_t> a(480); r3.fill(P,&S3,a.data(),false,1,48000,480);
    writeSine(19200,6000,220,ph);     // 400 ms 积压 > 目标 40 + 60
    std::vector<int16_t> b(960); r3.fill(P,&S3,b.data(),false,1,48000,960);
    std::vector<int16_t> ab(a); ab.insert(ab.end(),b.begin(),b.end());
    int js=maxStep(ab,0,int(ab.size()));
    chk(S3.skipped.load()>0 && S3.smoothed.load()>=1 && js<400,"第6轮 前跳 WSOLA 拼接无硬跳变");
    printf("  前跳 %llu 帧，平滑 %llu 次，最大跳变 %d（正弦本身约 173）\n",(unsigned long long)S3.skipped.load(),(unsigned long long)S3.smoothed.load(),js);
    // 欠载：读空后最后一个样本 5 ms 淡出；恢复时 5 ms 淡入
    Reader r4; MmSlot S4{}; P->generation.store(9);
    { uint64_t w=P->writeFrame.load(); for(int i=0;i<1920;i++) P->samples[(w+i)%MM_CAPACITY].store(9000); P->writeFrame.store(w+1920); P->heartbeatNs.store(mmNowNs()); }
    std::vector<int16_t> u(2400); r4.fill(P,&S4,u.data(),false,1,48000,2400);   // 1920 有数据 + 480 欠载
    int us=maxStep(u,1900,2400);
    chk(S4.underrun.load()>0 && us<500 && abs(u[2399])<=3,"第6轮 欠载 5 ms 淡出到舒适噪声");
    { uint64_t w=P->writeFrame.load(); for(int i=0;i<4800;i++) P->samples[(w+i)%MM_CAPACITY].store(9000); P->writeFrame.store(w+4800); P->heartbeatNs.store(mmNowNs()); }
    std::vector<int16_t> u2(480); r4.fill(P,&S4,u2.data(),false,1,48000,480);
    int us2=maxStep(u2,0,480);
    chk(abs(u2[0])<500 && u2[479]==9000 && us2<500,"第6轮 欠载恢复 5 ms 淡入");
    printf("  欠载淡出最大跳变 %d，恢复淡入最大跳变 %d\n",us,us2);
  }
  printf("passthru=%llu underrunFrames=%llu skipped=%llu\n",(unsigned long long)S.passthru.load(),(unsigned long long)S.underrun.load(),(unsigned long long)S.skipped.load());
  return fails;
}
