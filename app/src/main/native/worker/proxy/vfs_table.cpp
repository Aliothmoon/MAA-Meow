#include "vfs_table.h"

#include <algorithm>
#include <cerrno>
#include <climits>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <set>
#include <sys/stat.h>
#include <unistd.h>

namespace maameow::vfs {

OwnedFd::~OwnedFd() {
    if (fd >= 0) close(fd);
}

namespace {

std::shared_ptr<const Table> MakeEmptyTable() {
    auto t = std::make_shared<Table>();
    t->RebuildDirs();
    return t;
}

std::shared_ptr<const Table> g_table = MakeEmptyTable();
std::mutex g_write_mu;

// 已规整（无 "//"、"."、".."、尾部 "/"）的路径免分配直接用
bool IsClean(std::string_view sv) {
    if (sv.size() > kRoot.size() && sv.back() == '/') return false;
    for (size_t i = 0; i + 1 < sv.size(); ++i) {
        if (sv[i] != '/') continue;
        const char next = sv[i + 1];
        if (next == '/') return false;
        if (next == '.') {
            const size_t after = i + 2;
            if (after == sv.size() || sv[after] == '/') return false;
            if (sv[after] == '.' && (after + 1 == sv.size() || sv[after + 1] == '/')) return false;
        }
    }
    return true;
}

bool MatchPrefix(std::string_view norm, std::string_view mount, std::string_view &rel) {
    if (norm == mount) {
        rel = {};
        return true;
    }
    if (norm.size() > mount.size() && norm.compare(0, mount.size(), mount) == 0 &&
        norm[mount.size()] == '/') {
        rel = norm.substr(mount.size() + 1);
        return true;
    }
    return false;
}

bool UnderPrefix(std::string_view path, std::string_view prefix) {
    std::string_view rel;
    return MatchPrefix(path, prefix, rel);
}

void AddAncestors(std::map<std::string, std::map<std::string, bool>, std::less<>> &dirs,
                  std::string_view vpath, bool leaf_is_dir) {
    std::string parent(kRoot);
    size_t pos = kRoot.size();
    while (pos < vpath.size()) {
        size_t next = vpath.find('/', pos + 1);
        if (next == std::string_view::npos) next = vpath.size();
        const bool is_dir = next < vpath.size() || leaf_is_dir;
        auto &children = dirs[parent];
        auto [it, inserted] = children.emplace(std::string(vpath.substr(pos + 1, next - pos - 1)), is_dir);
        if (!inserted && is_dir) it->second = true;
        parent.assign(vpath.substr(0, next));
        if (next < vpath.size()) dirs[parent];
        pos = next;
    }
}

bool MkdirAll(const std::string &path) {
    std::string cur;
    size_t pos = 0;
    while (pos < path.size()) {
        size_t next = path.find('/', pos + 1);
        if (next == std::string::npos) next = path.size();
        cur.assign(path, 0, next);
        if (!cur.empty() && mkdir(cur.c_str(), 0771) != 0 && errno != EEXIST) return false;
        pos = next;
    }
    struct stat st{};
    return stat(path.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

bool Fail(std::string *err, std::string msg) {
    if (err) *err = std::move(msg);
    return false;
}

} // namespace

void Table::RebuildDirs() {
    dirs.clear();
    dirs[std::string(kRoot)];
    for (const auto &p: packs) AddAncestors(dirs, p.vpath, true);
    for (const auto &l: locals) AddAncestors(dirs, l.vpath, true);
    for (const auto &[vpath, _]: files) AddAncestors(dirs, vpath, false);
}

bool IsVfsPath(const char *path) {
    if (!path || std::strncmp(path, "/maa_vfs", 8) != 0) return false;
    return path[8] == '\0' || path[8] == '/';
}

bool Normalize(std::string_view raw, std::string &out) {
    std::vector<std::string_view> segs;
    size_t i = 0;
    while (i < raw.size()) {
        while (i < raw.size() && raw[i] == '/') ++i;
        if (i >= raw.size()) break;
        const size_t start = i;
        while (i < raw.size() && raw[i] != '/') ++i;
        std::string_view seg = raw.substr(start, i - start);
        if (seg == ".") continue;
        if (seg == "..") {
            if (!segs.empty()) segs.pop_back();
            continue;
        }
        segs.push_back(seg);
    }
    if (segs.empty() || segs[0] != "maa_vfs") return false;
    out.clear();
    for (auto s: segs) {
        out.push_back('/');
        out.append(s);
    }
    return true;
}

std::shared_ptr<const Table> CurrentTable() {
    return std::atomic_load(&g_table);
}

Route Resolve(const char *path) {
    Route r;
    if (!IsVfsPath(path)) return r;
    const std::string_view raw(path);
    if (IsClean(raw)) {
        r.norm.assign(raw);
    } else if (!Normalize(raw, r.norm)) {
        r.kind = RouteKind::kNotFound;
        return r;
    }
    // FIXED 先于挂载表：只碰原子变量
    if (const auto t = fixed::Match(r.norm); t != fixed::kNone) {
        r.kind = RouteKind::kFixed;
        r.fixed = t;
        return r;
    }
    r.table = CurrentTable();
    const Table &tb = *r.table;
    std::string_view rel;
    for (const auto &l: tb.locals) {
        if (MatchPrefix(r.norm, l.vpath, rel)) {
            r.kind = RouteKind::kLocal;
            r.local = &l;
            r.rel = l.real;
            if (!rel.empty()) r.rel.append("/").append(rel);
            return r;
        }
    }
    if (auto it = tb.files.find(r.norm); it != tb.files.end()) {
        r.kind = RouteKind::kFile;
        r.file = it->second;
        return r;
    }
    for (const auto &p: tb.packs) {
        if (MatchPrefix(r.norm, p.vpath, rel)) {
            r.kind = RouteKind::kPack;
            r.pack = &p;
            r.rel.assign(rel);
            return r;
        }
    }
    if (auto it = tb.dirs.find(r.norm); it != tb.dirs.end()) {
        r.kind = RouteKind::kDir;
        r.children = &it->second;
        return r;
    }
    r.kind = RouteKind::kNotFound;
    return r;
}

bool ApplyMounts(const std::vector<std::string> &clear,
                 const std::vector<wproto::MountEntry> &entries,
                 wproto::Message &msg,
                 std::string *err) {
    std::lock_guard lock(g_write_mu);
    auto next = std::make_shared<Table>(*CurrentTable());

    for (const auto &c: clear) {
        std::string prefix;
        if (!Normalize(c, prefix)) return Fail(err, "bad clear prefix " + c);
        for (auto it = next->files.begin(); it != next->files.end();) {
            it = UnderPrefix(it->first, prefix) ? next->files.erase(it) : std::next(it);
        }
        next->packs.erase(std::remove_if(next->packs.begin(), next->packs.end(),
                                         [&](const PackMount &p) { return UnderPrefix(p.vpath, prefix); }),
                          next->packs.end());
        next->locals.erase(std::remove_if(next->locals.begin(), next->locals.end(),
                                          [&](const LocalMount &l) { return UnderPrefix(l.vpath, prefix); }),
                           next->locals.end());
    }

    std::set<std::string> packs_touched;
    for (const auto &e: entries) {
        std::string vp;
        if (!Normalize(e.vpath, vp)) return Fail(err, "bad vpath " + e.vpath);
        switch (e.kind) {
            case wproto::kPack: {
                const int fd = msg.TakeFd(e.fd_index);
                if (fd < 0) return Fail(err, "pack without fd " + vp);
                uint64_t len = e.length;
                struct stat st{};
                if (len == 0 && fstat(fd, &st) == 0 && static_cast<uint64_t>(st.st_size) > e.offset) {
                    len = static_cast<uint64_t>(st.st_size) - e.offset;
                }
                auto arc = maavfs::PackArchive::OpenFromFd(fd, e.offset, len);
                close(fd);
                if (!arc) return Fail(err, "open pack failed " + vp);
                auto it = std::find_if(next->packs.begin(), next->packs.end(),
                                       [&](const PackMount &p) { return p.vpath == vp; });
                if (packs_touched.insert(vp).second) {
                    if (it == next->packs.end()) it = next->packs.insert(next->packs.end(), PackMount{vp});
                    it->layers[0] = std::move(arc);
                    it->layers[1].reset();
                } else if (!it->layers[1]) {
                    it->layers[1] = std::move(arc);
                } else {
                    return Fail(err, "too many pack layers " + vp);
                }
                it->overlay.SetArchives(it->layers[0], it->layers[1]);
                break;
            }
            case wproto::kFile: {
                const int fd = msg.TakeFd(e.fd_index);
                if (fd < 0) return Fail(err, "file without fd " + vp);
                auto src = std::make_shared<OwnedFd>(fd);
                struct stat st{};
                if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) return Fail(err, "not a regular file " + vp);
                next->files[vp] = FileNode{std::move(src), static_cast<uint64_t>(st.st_size)};
                break;
            }
            case wproto::kLocal: {
                if (e.extra_path.empty() || e.extra_path[0] != '/' || !MkdirAll(e.extra_path)) {
                    return Fail(err, "bad local root " + e.extra_path);
                }
                char buf[PATH_MAX];
                LocalMount l{vp, e.extra_path, realpath(e.extra_path.c_str(), buf) ? buf : e.extra_path};
                auto it = std::find_if(next->locals.begin(), next->locals.end(),
                                       [&](const LocalMount &x) { return x.vpath == vp; });
                if (it == next->locals.end()) next->locals.push_back(std::move(l));
                else *it = std::move(l);
                break;
            }
            case wproto::kFixed: {
                const int fd = msg.TakeFd(e.fd_index);
                if (fd < 0) return Fail(err, "fixed without fd " + vp);
                switch (e.role) {
                    case wproto::kAsstSlot0:
                        fixed::SetAsstSlot(0, fd, vp);
                        break;
                    case wproto::kAsstSlot1:
                        fixed::SetAsstSlot(1, fd, vp);
                        break;
                    case wproto::kAsstCtl:
                        fixed::SetAsstCtl(fd);
                        break;
                    case wproto::kCrashLog:
                        fixed::SetCrash(fd, vp);
                        break;
                    default:
                        close(fd);
                        return Fail(err, "unknown fixed role " + vp);
                }
                break;
            }
            default:
                return Fail(err, "unknown mount kind " + vp);
        }
    }

    next->RebuildDirs();
    std::atomic_store(&g_table, std::shared_ptr<const Table>(std::move(next)));
    return true;
}

} // namespace maameow::vfs
