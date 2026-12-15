#include "test_main.h"
#include "vfs_fd.h"
#include "vfs_fixed.h"
#include "vfs_ops.h"
#include "vfs_table.h"

#include <algorithm>
#include <cerrno>
#include <climits>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <string>
#include <sys/mman.h>
#include <unistd.h>
#include <zlib.h>

using namespace maameow;
using namespace maameow::vfs;

namespace {

const std::string &TmpRoot() {
    static const std::string root = [] {
        std::string r = "/data/local/tmp/maameow_native_tests/vfs_" + std::to_string(getpid());
        mkdir(r.c_str(), 0771);
        return r;
    }();
    return root;
}

std::string TmpPath(const std::string &name) { return TmpRoot() + "/" + name; }

void WriteFile(const std::string &path, const std::string &content) {
    const int fd = open(path.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    (void) write(fd, content.data(), content.size());
    close(fd);
}

std::string ReadFile(const std::string &path) {
    std::string out;
    const int fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    char buf[4096];
    ssize_t n;
    while (fd >= 0 && (n = read(fd, buf, sizeof(buf))) > 0) out.append(buf, n);
    if (fd >= 0) close(fd);
    return out;
}

int OpenRo(const std::string &path) { return open(path.c_str(), O_RDONLY | O_CLOEXEC); }

int OpenAppend(const std::string &path) {
    return open(path.c_str(), O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
}

wproto::MountEntry Entry(uint8_t kind, std::string vpath, int32_t fd_index, uint8_t role = 0) {
    wproto::MountEntry e;
    e.kind = kind;
    e.role = role;
    e.vpath = std::move(vpath);
    e.fd_index = fd_index;
    return e;
}

bool Mount(std::vector<wproto::MountEntry> entries, std::vector<int> fds,
           std::vector<std::string> clear = {}) {
    wproto::Message msg;
    msg.fds = std::move(fds);
    std::string err;
    const bool ok = ApplyMounts(clear, entries, msg, &err);
    if (!ok) std::printf("  ApplyMounts: %s\n", err.c_str());
    return ok;
}

int64_t StatSize(const char *path) {
    struct stat st{};
    return ops::Stat(path, &st, false) == 0 ? static_cast<int64_t>(st.st_size) : -1;
}

bool IsDir(const char *path) {
    struct stat st{};
    return ops::Stat(path, &st, false) == 0 && S_ISDIR(st.st_mode);
}

std::vector<std::string> List(const char *path) {
    std::vector<std::string> out;
    DIR *d = ops::Opendir(path);
    if (!d) return out;
    const bool virt = IsVirtualDir(d);
    while (struct dirent *e = virt ? ReadVirtualDir(d) : readdir(d)) {
        if (std::strcmp(e->d_name, ".") && std::strcmp(e->d_name, "..")) out.emplace_back(e->d_name);
    }
    if (virt) CloseVirtualDir(d);
    else closedir(d);
    std::sort(out.begin(), out.end());
    return out;
}

std::string ReadVfsPath(const char *path) {
    const int fd = ops::Open(path, O_RDONLY | O_CLOEXEC, 0);
    auto st = LookupVfd(fd);
    std::string out;
    if (!st) return out;
    char buf[256];
    ssize_t n;
    while ((n = VfdRead(*st, buf, sizeof(buf))) > 0) out.append(buf, n);
    UnregisterVfd(fd);
    close(fd);
    return out;
}

void AppendVfs(const char *path, const std::string &text) {
    FILE *fp = ops::Fopen(path, "a");
    if (!fp) return;
    fwrite(text.data(), 1, text.size(), fp);
    fclose(fp);
}

const char *kAsst = "/maa_vfs/userdir/debug/asst.log";
const char *kAsstBak = "/maa_vfs/userdir/debug/asst.bak.log";
const char *kCrash = "/maa_vfs/userdir/crash.log";

void MountAsst(const std::string &tag) {
    Mount({Entry(wproto::kFixed, kAsst, 0, wproto::kAsstSlot0),
           Entry(wproto::kFixed, kAsstBak, 1, wproto::kAsstSlot1),
           Entry(wproto::kFixed, "/maa_vfs/userdir/debug/asst.ctl", 2, wproto::kAsstCtl)},
          {OpenAppend(TmpPath(tag + ".0.log")), OpenAppend(TmpPath(tag + ".1.log")),
           open(TmpPath(tag + ".ctl").c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0600)});
}

bool CtlIs(const std::string &tag, uint32_t gen, uint32_t current) {
    const std::string raw = ReadFile(TmpPath(tag + ".ctl"));
    if (raw.size() != sizeof(wproto::AsstCtl)) return false;
    wproto::AsstCtl c{};
    std::memcpy(&c, raw.data(), sizeof(c));
    const uLong crc = crc32(0L, reinterpret_cast<const Bytef *>(&c), offsetof(wproto::AsstCtl, crc32));
    return c.magic == wproto::kAsstCtlMagic && c.gen == gen && c.current == current && c.crc32 == crc;
}

} // namespace

TEST(normalize_paths) {
    std::string out;
    CHECK(Normalize("/maa_vfs//base/./resource/../resource/", out) && out == "/maa_vfs/base/resource");
    CHECK(!Normalize("/maa_vfs/../etc", out));
    CHECK(IsVfsPath("/maa_vfs") && IsVfsPath("/maa_vfs/x"));
    CHECK(!IsVfsPath("/maa_vfsx") && !IsVfsPath("maa_vfs/x") && !IsVfsPath(nullptr));
}

TEST(asst_rotation_clears_new_slot) {
    MountAsst("rot");
    CHECK(CtlIs("rot", 0, 0));
    AppendVfs(kAsst, std::string(100, 'a'));
    CHECK(StatSize(kAsst) == 100);
    CHECK(StatSize(kAsstBak) == 0);

    CHECK(ops::Rename(kAsst, kAsstBak) == 0);
    CHECK(StatSize(kAsst) == 0); // 新当前槽已清空，不会立刻再次轮转
    CHECK(StatSize(kAsstBak) == 100);
    CHECK(fixed::Generation() == 1 && fixed::CurrentSlot() == 1);
    CHECK(CtlIs("rot", 1, 1));

    // 两槽都写满后再轮转：新当前槽（原 slot0）同样被清空
    AppendVfs(kAsst, std::string(50, 'b'));
    CHECK(ops::Rename(kAsst, kAsstBak) == 0);
    CHECK(StatSize(kAsst) == 0);
    CHECK(StatSize(kAsstBak) == 50);
    CHECK(ReadFile(TmpPath("rot.1.log")) == std::string(50, 'b'));
    CHECK(ReadFile(TmpPath("rot.0.log")).empty());
    CHECK(CtlIs("rot", 2, 0));
}

TEST(asst_ctl_restored_on_remount) {
    MountAsst("restore");
    AppendVfs(kAsst, "x");
    CHECK(ops::Rename(kAsst, kAsstBak) == 0);
    CHECK(fixed::CurrentSlot() == 1);
    MountAsst("restore"); // 新 worker 读 asst.ctl 接着用当前槽
    CHECK(fixed::Generation() == 1 && fixed::CurrentSlot() == 1);
    AppendVfs(kAsst, "yy");
    CHECK(ReadFile(TmpPath("restore.1.log")) == "yy");
}

TEST(crash_log_appends) {
    WriteFile(TmpPath("crash.log"), "old\n");
    CHECK(Mount({Entry(wproto::kFixed, kCrash, 0, wproto::kCrashLog)},
                {OpenAppend(TmpPath("crash.log"))}));
    AppendVfs(kCrash, "one\n");
    AppendVfs(kCrash, "two\n");
    CHECK(ReadFile(TmpPath("crash.log")) == "old\none\ntwo\n");
    CHECK(ops::Remove(kCrash) == -1 && errno == EPERM);
}

TEST(local_userdir_routes_to_real_dir) {
    const std::string real = TmpPath("userdir");
    wproto::MountEntry e = Entry(wproto::kLocal, "/maa_vfs/userdir", -1);
    e.extra_path = real;
    CHECK(Mount({e}, {}));
    CHECK(IsDir("/maa_vfs/userdir"));
    CHECK(ops::Mkdir("/maa_vfs/userdir/debug", 0771) == 0 || errno == EEXIST);
    CHECK(ops::Mkdir("/maa_vfs/userdir/debug/map", 0771) == 0);

    const int fd = ops::Open("/maa_vfs/userdir/debug/map/a.png", O_WRONLY | O_CREAT | O_CLOEXEC, 0600);
    CHECK(fd >= 0);
    (void) write(fd, "png", 3);
    close(fd);
    CHECK(ReadFile(real + "/debug/map/a.png") == "png");
    CHECK(StatSize("/maa_vfs/userdir/debug/map/a.png") == 3);

    char buf[PATH_MAX];
    CHECK(ops::Realpath("/maa_vfs/userdir/debug/../debug/map/a.png", buf) &&
          std::string(buf) == "/maa_vfs/userdir/debug/map/a.png");
    CHECK(ops::Realpath("/maa_vfs/userdir", buf) && std::string(buf) == "/maa_vfs/userdir");

    CHECK(ops::Rename("/maa_vfs/userdir/debug/map/a.png", "/maa_vfs/userdir/debug/map/b.png") == 0);
    CHECK(List("/maa_vfs/userdir/debug/map") == std::vector<std::string>{"b.png"});
    CHECK(ops::Remove("/maa_vfs/userdir/debug/map/b.png") == 0);
    CHECK(ops::Access("/maa_vfs/userdir/debug/map/b.png", F_OK) == -1 && errno == ENOENT);

    // FIXED 先于 LOCAL：asst.log 不落本地目录
    CHECK(StatSize(kAsst) >= 0);
    CHECK(access((real + "/debug/asst.log").c_str(), F_OK) != 0);
}

TEST(file_nodes_form_directory_tree) {
    WriteFile(TmpPath("tasks_cn.json"), "CN");
    WriteFile(TmpPath("tasks_en.json"), "EN");
    CHECK(Mount({Entry(wproto::kFile, "/maa_vfs/hot_update/resource/tasks.json", 0),
                 Entry(wproto::kFile, "/maa_vfs/hot_update/resource/global/YoStarEN/resource/tasks.json", 1)},
                {OpenRo(TmpPath("tasks_cn.json")), OpenRo(TmpPath("tasks_en.json"))}));

    CHECK(IsDir("/maa_vfs/hot_update"));
    CHECK(IsDir("/maa_vfs/hot_update/resource/global/YoStarEN"));
    CHECK(List("/maa_vfs/hot_update/resource") == (std::vector<std::string>{"global", "tasks.json"}));
    const auto root = List("/maa_vfs");
    CHECK(std::find(root.begin(), root.end(), "hot_update") != root.end());
    CHECK(std::find(root.begin(), root.end(), "userdir") != root.end());

    CHECK(StatSize("/maa_vfs/hot_update/resource/tasks.json") == 2);
    CHECK(ReadVfsPath("/maa_vfs/hot_update/resource/global/YoStarEN/resource/tasks.json") == "EN");

    FILE *fp = ops::Fopen("/maa_vfs/hot_update/resource/tasks.json", "r");
    char buf[8] = {};
    CHECK(fp && fread(buf, 1, sizeof(buf), fp) == 2 && std::string(buf) == "CN");
    if (fp) fclose(fp);

    CHECK(!ops::Fopen("/maa_vfs/hot_update/resource/tasks.json", "w") && errno == EROFS);
    CHECK(ops::Open("/maa_vfs/hot_update/resource/x.json", O_WRONLY | O_CREAT, 0600) == -1);
    CHECK(ops::Mkdir("/maa_vfs/hot_update/resource", 0771) == -1 && errno == EEXIST);
    CHECK(ops::Remove("/maa_vfs/hot_update/resource/tasks.json") == -1 && errno == EROFS);
    CHECK(ops::Access("/maa_vfs/hot_update/resource/tasks.json", W_OK) == -1 && errno == EROFS);
    CHECK(ops::Access("/maa_vfs/hot_update/nope.json", F_OK) == -1 && errno == ENOENT);
    CHECK(!ops::Opendir("/maa_vfs/hot_update/resource/tasks.json") && errno == ENOTDIR);

    // fdopendir 接管的占位 fd 留到 closedir 才关
    const int dfd = ops::Open("/maa_vfs/hot_update/resource", O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
    auto dst = LookupVfd(dfd);
    CHECK(dst && dst->kind == VfdKind::kDir);
    DIR *dir = dst ? OpenVirtualDir(dst->dir_items, dfd) : nullptr;
    CHECK(dir && LookupVfd(dfd) && fcntl(dfd, F_GETFD) >= 0);
    CHECK(dir && CloseVirtualDir(dir));
    CHECK(!LookupVfd(dfd) && fcntl(dfd, F_GETFD) == -1 && errno == EBADF);
}

TEST(replaced_file_node_keeps_open_snapshot) {
    WriteFile(TmpPath("v1.json"), "v1");
    WriteFile(TmpPath("v2.json"), "v2-new");
    CHECK(Mount({Entry(wproto::kFile, "/maa_vfs/hot_update/resource/tasks.json", 0),
                 Entry(wproto::kFile, "/maa_vfs/hot_update/resource/extra.json", 1)},
                {OpenRo(TmpPath("v1.json")), OpenRo(TmpPath("v1.json"))}));
    const int old_fd = ops::Open("/maa_vfs/hot_update/resource/tasks.json", O_RDONLY, 0);
    CHECK(old_fd >= 0);

    CHECK(Mount({Entry(wproto::kFile, "/maa_vfs/hot_update/resource/tasks.json", 0)},
                {OpenRo(TmpPath("v2.json"))}, {"/maa_vfs/hot_update"}));
    CHECK(ReadVfsPath("/maa_vfs/hot_update/resource/tasks.json") == "v2-new");
    CHECK(ops::Access("/maa_vfs/hot_update/resource/extra.json", F_OK) == -1);
    CHECK(List("/maa_vfs/hot_update/resource") == std::vector<std::string>{"tasks.json"});

    auto st = LookupVfd(old_fd);
    char buf[8] = {};
    CHECK(st && VfdPread(*st, buf, sizeof(buf), 0) == 2 && std::string(buf) == "v1");
    UnregisterVfd(old_fd);
    close(old_fd);
}

TEST(mmap_file_node_and_mem_entry) {
    std::string content(10000, 'z');
    content[0] = 'A';
    content[9999] = 'Q';
    WriteFile(TmpPath("model.bin"), content);
    CHECK(Mount({Entry(wproto::kFile, "/maa_vfs/hot_update/resource/model.bin", 0)},
                {OpenRo(TmpPath("model.bin"))}));
    const int fd = ops::Open("/maa_vfs/hot_update/resource/model.bin", O_RDONLY, 0);
    auto st = LookupVfd(fd);
    CHECK(st != nullptr);
    if (st) {
        void *p = VfdMmap(*st, nullptr, content.size(), PROT_READ, MAP_PRIVATE, 0);
        CHECK(p != MAP_FAILED && std::memcmp(p, content.data(), content.size()) == 0);
        if (p != MAP_FAILED) munmap(p, content.size());
    }
    UnregisterVfd(fd);
    close(fd);

    // 解压条目走私有匿名页拷贝（ashmem MAP_PRIVATE 在部分机型读全 0）
    auto mem = std::make_shared<VirtualFd>();
    mem->kind = VfdKind::kMem;
    mem->mem = std::make_shared<std::vector<uint8_t>>(content.begin(), content.end());
    mem->size = content.size();
    void *p = VfdMmap(*mem, nullptr, content.size(), PROT_READ, MAP_PRIVATE, 0);
    CHECK(p != MAP_FAILED && std::memcmp(p, content.data(), content.size()) == 0);
    if (p != MAP_FAILED) munmap(p, content.size());
    CHECK(VfdMmap(*mem, nullptr, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, 0) == MAP_FAILED);
}

TEST(onnx_diag_read_and_mmap_transparent) {
    CHECK(IsOnnxPath("/maa_vfs/base/resource/onnx/skill_ready_cls.onnx"));
    CHECK(IsOnnxPath("MODEL.ONNX"));
    CHECK(!IsOnnxPath("tasks.json"));
    CHECK(!IsOnnxPath(".onx"));

    std::string content(12000, '\x5a');
    for (size_t i = 0; i < 32; ++i) content[i] = static_cast<char>(i);
    WriteFile(TmpPath("diag_test.onnx"), content);
    CHECK(Mount({Entry(wproto::kFile, "/maa_vfs/hot_update/resource/onnx/diag_test.onnx", 0)},
                {OpenRo(TmpPath("diag_test.onnx"))}));

    // 顺序读 + seek + 读完，内容与大小保持完全一致
    const int fd = ops::Open("/maa_vfs/hot_update/resource/onnx/diag_test.onnx", O_RDONLY, 0);
    auto st = LookupVfd(fd);
    CHECK(st != nullptr && st->onnx_diag != nullptr);
    if (st) {
        std::string got(content.size(), '\0');
        size_t pos = 0;
        while (pos < got.size()) {
            const ssize_t n = VfdRead(*st, got.data() + pos, 1024);
            CHECK(n > 0);
            if (n <= 0) break;
            pos += static_cast<size_t>(n);
        }
        CHECK(pos == content.size() && got == content);
        CHECK(VfdLseek(*st, 0, SEEK_SET) == 0);
        void *p = VfdMmap(*st, nullptr, content.size(), PROT_READ, MAP_PRIVATE, 0);
        CHECK(p != MAP_FAILED && std::memcmp(p, content.data(), content.size()) == 0);
        if (p != MAP_FAILED) munmap(p, content.size());
    }
    UnregisterVfd(fd);
    close(fd);

    // 部分读后提前关闭（模拟 ORT Protobuf 解析中途失败），不崩溃也不污染 errno
    FILE *fp = ops::Fopen("/maa_vfs/hot_update/resource/onnx/diag_test.onnx", "rb");
    CHECK(fp != nullptr);
    if (fp) {
        char head[16] = {};
        CHECK(std::fread(head, 1, sizeof(head), fp) == sizeof(head));
        CHECK(std::memcmp(head, content.data(), sizeof(head)) == 0);
        errno = ENOENT;
        CHECK(std::fclose(fp) == 0);
        CHECK(errno == ENOENT);
    }

    // 多次 mmap（先局部可读映射，再不可读整文件映射）：不崩溃，不把局部 CRC 错当整文件 CRC
    const int fd2 = ops::Open("/maa_vfs/hot_update/resource/onnx/diag_test.onnx", O_RDONLY, 0);
    auto st2 = LookupVfd(fd2);
    CHECK(st2 != nullptr && st2->onnx_diag != nullptr);
    if (st2) {
        void *p1 = VfdMmap(*st2, nullptr, 4096, PROT_READ, MAP_PRIVATE, 0);
        CHECK(p1 != MAP_FAILED && std::memcmp(p1, content.data(), 4096) == 0);
        if (p1 != MAP_FAILED) munmap(p1, 4096);

        void *p2 = VfdMmap(*st2, nullptr, content.size(), PROT_NONE, MAP_PRIVATE, 0);
        CHECK(p2 != MAP_FAILED);
        if (p2 != MAP_FAILED) munmap(p2, content.size());
    }
    st2.reset();
    CHECK(UnregisterVfd(fd2));
    close(fd2);
}

TEST(bad_mounts_rejected) {
    CHECK(!Mount({Entry(wproto::kFile, "/etc/hosts", 0)}, {OpenRo(TmpPath("v1.json"))}));
    CHECK(!Mount({Entry(wproto::kFile, "/maa_vfs/hot_update/a.json", 3)}, {}));
    CHECK(!Mount({Entry(42, "/maa_vfs/x", -1)}, {}));
    CHECK(!Mount({Entry(wproto::kFile, "/maa_vfs/hot_update/dir", 0)}, {OpenRo(TmpRoot())}));
}

TEST(cleanup_tmp) {
    std::string cmd = "rm -rf " + TmpRoot();
    CHECK(std::system(cmd.c_str()) == 0);
}

TEST_MAIN()
