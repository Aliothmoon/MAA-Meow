#ifndef BRIDGE_FRAME_BUFFER_H
#define BRIDGE_FRAME_BUFFER_H

#include "bridge_internal.h"

#include <android/hardware_buffer.h>
#include <jni.h>
#include <string>

void InitShmNotifier(JavaVM *vm, JNIEnv *env, jclass nativeBridgeClass);
void ReleaseShmNotifier(JNIEnv *env);

void InitFrameBuffers(int width, int height);
void ReleaseFrameBuffers();
void ClearRemotePinnedSlot();
void PushCurrentShm();

std::string DescribeFrameBufferRelease();
void PublishArrivedFrame(int64_t frameId);
bool WriteHardwareBufferToFrame(AHardwareBuffer *buffer, int64_t frameId, int32_t imageWidth, int32_t imageHeight);
jobject CreateFrameBufferBitmap(JNIEnv *env);
int64_t GetFrameCount();

// 把当前帧换成黑帧，换了才返回 true。截图照常成功，尺寸不变
bool BlankFrame(int64_t expectedFrameCount);

#endif // BRIDGE_FRAME_BUFFER_H
