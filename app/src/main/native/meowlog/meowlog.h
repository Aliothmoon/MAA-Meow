#ifndef MEOWLOG_H
#define MEOWLOG_H

#include <cstddef>
#include <cstdint>

#define MEOWLOG_API __attribute__((visibility("default")))

namespace meowlog {

MEOWLOG_API bool InitPath(const char *dir, const char *base, const char *ext,
              int64_t max_segment_bytes, int max_files,
              int32_t min_priority, int32_t tz_offset_sec, bool install_hook);

MEOWLOG_API bool InitFromStderr(int32_t min_priority, int32_t tz_offset_sec, bool install_hook);

MEOWLOG_API bool AttachFdRing(const int *fds, int count, int64_t max_segment_bytes,
                  int32_t min_priority, int32_t tz_offset_sec, bool install_hook);

MEOWLOG_API void SetMinPriority(int32_t priority);
MEOWLOG_API void SetTzOffsetSeconds(int32_t offset_sec);
MEOWLOG_API bool IsLiblogHooked();

MEOWLOG_API void WriteEntry(int32_t buffer_id, int32_t priority, const char *tag, size_t tag_len, const char *msg, size_t msg_len);
MEOWLOG_API void WriteRaw(const char *text, size_t len);
MEOWLOG_API bool ClearPathFiles();

}  // namespace meowlog

#endif  // MEOWLOG_H
