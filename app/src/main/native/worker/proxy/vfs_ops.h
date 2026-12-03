#ifndef MAAMEOW_WORKER_VFS_OPS_H
#define MAAMEOW_WORKER_VFS_OPS_H

#include <cstdio>
#include <dirent.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/types.h>
#include <time.h>

// /maa_vfs 路径操作；调用方已确认 IsVfsPath(path)
// LOCAL 换算后直接调 libc（本库不在 hook 范围内），只读层上的写操作返回 EROFS
namespace maameow::vfs::ops {

int Open(const char *path, int flags, mode_t mode);
FILE *Fopen(const char *path, const char *mode);
int Stat(const char *path, struct stat *st, bool nofollow);
int Access(const char *path, int mode);
char *Realpath(const char *path, char *resolved);
ssize_t Readlink(const char *path, char *buf, size_t size);
DIR *Opendir(const char *path);
int Mkdir(const char *path, mode_t mode);
int Rename(const char *from, const char *to); // 至少一侧是 /maa_vfs 路径
int Remove(const char *path);
int Unlink(const char *path);
int Rmdir(const char *path);
int Unlinkat(const char *path, int flags);
int Truncate(const char *path, off_t length);
int Utimensat(const char *path, const struct timespec times[2], int flags);
int Fchmodat(const char *path, mode_t mode, int flags);
int Statvfs(const char *path, struct statvfs *buf);
long Pathconf(const char *path, int name);
int Symlink(const char *target, const char *linkpath);
int Link(const char *from, const char *to);

} // namespace maameow::vfs::ops

#endif // MAAMEOW_WORKER_VFS_OPS_H
