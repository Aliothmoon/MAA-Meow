#ifndef BRIDGE_PREVIEW_H
#define BRIDGE_PREVIEW_H

#include "bridge_capture.h"
#include "bridge_internal.h"

void SetPreviewSurface(JNIEnv *env, jobject jSurface);

void SetPreviewMinIntervalMs(int intervalMs);

void ShutdownPreview(JNIEnv *env);

void DispatchPreview(const ImagePtr &image);

void DrainPreviewQueue();

// 预览直接画 AImage，不经过帧缓冲；帧缓冲换成黑帧时要另外把它画黑，否则还停在残影上
// expectedFrameCount 之后来过新帧就不画
void BlankPreview(int64_t expectedFrameCount);

#endif // BRIDGE_PREVIEW_H
