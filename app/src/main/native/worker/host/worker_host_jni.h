#ifndef MAAMEOW_WORKER_HOST_JNI_H
#define MAAMEOW_WORKER_HOST_JNI_H

#include <jni.h>

bool RegisterWorkerHostNatives(JavaVM *vm, JNIEnv *env);

#endif // MAAMEOW_WORKER_HOST_JNI_H
