// 主机单测：g++/clang++ -std=c++17 -O2 -I.. reader_test.cpp -o reader_test && ./reader_test
// 主机上模拟写入端 / 读取端：验证对齐、前跳、欠载补噪声、放行、重采样
#include "../reader.h"
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <vector>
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
  chk(ok && out[0]==1000 && out[479]==1000,"正常读取 48k 单声道");
  // 读掉缓冲后欠载：目标 40ms=1920 帧 cushion，连读 5 次 480 → 第 5 次欠载
  for(int i=0;i<4;i++) r.fill(P,&S,out.data(),false,1,48000,480);
  ok=r.fill(P,&S,out.data(),false,1,48000,480);
  int maxabs=0; for(int i=0;i<480;i++) maxabs=std::max(maxabs,abs(out[i]));
  chk(ok && maxabs<=3 && S.underrun.load()>0,"欠载补 ±3 LSB 舒适噪声");
  // 积压：写 500 ms 再读 → 前跳到目标延迟
  writeN(24000,2000); uint64_t sk=S.skipped.load();
  r.fill(P,&S,out.data(),false,1,48000,480);
  chk(S.skipped.load()>sk && out[0]==2000,"落后超过 目标+60ms 前跳");
  // 立体声 float 16k 下采样
  writeN(4800,-8000); std::vector<float> f(640*2);
  ok=r.fill(P,&S,f.data(),true,2,16000,640);
  chk(ok && f[0]<-0.2f && f[1]==f[0],"16k 立体声 float 下采样");
  // 心跳过期 → 放行
  P->heartbeatNs.store(mmNowNs()-600000000ULL);
  chk(!r.fill(P,&S,out.data(),false,1,48000,480),"心跳 >500ms 放行真麦");
  // generation 变 → 重新对齐
  writeN(4800,3000); P->generation.store(2);
  ok=r.fill(P,&S,out.data(),false,1,48000,480); chk(ok&&out[0]==3000,"generation 变化重新对齐");
  printf("passthru=%llu underrunFrames=%llu skipped=%llu\n",(unsigned long long)S.passthru.load(),(unsigned long long)S.underrun.load(),(unsigned long long)S.skipped.load());
  return fails;
}
