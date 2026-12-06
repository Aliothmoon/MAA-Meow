#ifndef MAAMEOW_WORKER_FRAME_BRIDGE_H
#define MAAMEOW_WORKER_FRAME_BRIDGE_H

// ControlUnit 按 library_path dlopen 本库，取 GetLockedPixels / UnlockPixels / DispatchInputMessage
// 帧从 RemoteService 交来的共享内存读，输入经 bridge socket 交给 RemoteService 注入
namespace maameow::frame {

// 接管两个 fd；同一会话同一 epoch 的重复推送保留原映射
bool AttachShm(int pixels_fd, int ctrl_fd);
void DetachShm(int epoch); // epoch < 0 表示不论 epoch

} // namespace maameow::frame

#endif // MAAMEOW_WORKER_FRAME_BRIDGE_H
