// MicMask — GPL-3.0-or-later（接口改写自 GlassMic native/capture.h，GPL-3.0）
#pragma once
#include "micmask_shm.h"
#include <jni.h>
namespace mm {
extern const MmPcm* mappedAudio;
extern MmSlot* mappedStats;
bool fillAudio(void* out,bool floating,int channels,int rate,int frames,const void* stream);
void installAudioHooks();
void installRecordMetadata(JNIEnv* env,void* api);
void installOpenSl();
}
