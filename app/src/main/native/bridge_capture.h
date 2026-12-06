#ifndef BRIDGE_CAPTURE_H
#define BRIDGE_CAPTURE_H

#include "bridge_internal.h"

#include <media/NdkImage.h>

#include <memory>
#include <string>

using ImagePtr = std::shared_ptr<AImage>;

jobject SetupNativeCapturer(JNIEnv *env, int width, int height);

void ReleaseNativeCapturer();

bool EnsureLatestFrameConverted();

void DiscardPendingCaptureFrame(int64_t expectedFrameCount);

std::string DescribeReleaseStage();

#endif // BRIDGE_CAPTURE_H
