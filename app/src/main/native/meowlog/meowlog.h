#ifndef MEOWLOG_H
#define MEOWLOG_H

#include <cstddef>
#include <cstdint>

namespace meowlog {

bool InitPath(const char *dir, const char *base, const char *ext,
              int64_t max_segment_bytes, int max_files,
              int32_t min_priority, int32_t tz_offset_sec, bool install_hook);

bool InitFromStderr(int32_t min_priority, int32_t tz_offset_sec, bool install_hook);

bool AttachFdRing(const int *fds, int count, int64_t max_segment_bytes,
                  int32_t min_priority, int32_t tz_offset_sec, bool install_hook);

void SetMinPriority(int32_t priority);
void SetTzOffsetSeconds(int32_t offset_sec);
bool IsLiblogHooked();

void WriteEntry(int32_t buffer_id, int32_t priority, const char *tag, size_t tag_len, const char *msg, size_t msg_len);
void WriteRaw(const char *text, size_t len);
bool ClearPathFiles();

}  // namespace meowlog

#endif  // MEOWLOG_H
