#include "vfs_mount.h"
#include "pack_reader.h"

#include <cstring>

namespace maavfs {

namespace {

// 已规整（无 "//"、"."、".."、尾部 "/"）的路径直接切片，免分配
bool IsCleanCanonicalVfsPath(std::string_view sv) {
    if (sv.size() < kVfsRoot.size()) return false;
    if (sv.size() > kVfsRoot.size() && sv.back() == '/') return false;
    for (size_t i = 0; i + 1 < sv.size(); ++i) {
        if (sv[i] == '/') {
            const char next = sv[i + 1];
            if (next == '/') return false;
            if (next == '.') {
                const size_t after = i + 2;
                if (after == sv.size() || sv[after] == '/') return false;
                if (sv[after] == '.' && (after + 1 == sv.size() || sv[after + 1] == '/')) {
                    return false;
                }
            }
        }
    }
    return true;
}

bool MatchPrefix(std::string_view norm, std::string_view mount, std::string_view &rel_out) {
    if (norm == mount) {
        rel_out = {};
        return true;
    }
    if (norm.size() > mount.size() &&
        norm.compare(0, mount.size(), mount) == 0 &&
        norm[mount.size()] == '/') {
        rel_out = norm.substr(mount.size() + 1);
        return true;
    }
    return false;
}

} // namespace

void VfsMountTable::Configure(const PackOverlay *overlay) {
    overlay_ = overlay;
}

bool VfsMountTable::IsVfsPath(const char *path) {
    if (!path || path[0] != '/') return false;
    if (std::strncmp(path, "/maa_vfs", 8) != 0) return false;
    return path[8] == '\0' || path[8] == '/';
}

bool VfsMountTable::NormalizeVfsPath(std::string_view raw, std::string &out) {
    std::vector<std::string_view> segs;
    size_t i = 0;
    const size_t n = raw.size();
    while (i < n) {
        while (i < n && raw[i] == '/') ++i;
        if (i >= n) break;
        size_t start = i;
        while (i < n && raw[i] != '/') ++i;
        std::string_view seg = raw.substr(start, i - start);
        if (seg == ".") continue;
        if (seg == "..") {
            if (!segs.empty()) segs.pop_back();
            continue;
        }
        segs.push_back(seg);
    }
    if (segs.empty() || segs[0] != "maa_vfs") {
        return false;
    }
    out.clear();
    size_t total = 0;
    for (auto s : segs) total += 1 + s.size();
    out.reserve(total);
    for (auto s : segs) {
        out.push_back('/');
        out.append(s);
    }
    return true;
}

VfsRoute VfsMountTable::Resolve(const char *path) const {
    VfsRoute route;
    if (!IsVfsPath(path)) {
        route.kind = RouteKind::PASSTHROUGH;
        return route;
    }

    const std::string_view raw(path);
    std::string normalized_buf;
    std::string_view norm;
    if (IsCleanCanonicalVfsPath(raw)) {
        norm = raw;
        route.norm_vfs_path.assign(raw);
    } else {
        if (!NormalizeVfsPath(raw, normalized_buf)) {
            route.kind = RouteKind::NOT_FOUND;
            return route;
        }
        route.norm_vfs_path = std::move(normalized_buf);
        norm = route.norm_vfs_path;
    }

    // 1. 合成父级虚拟目录
    if (norm == "/maa_vfs") {
        route.kind = RouteKind::VIRTUAL_DIR;
        route.virtual_children = {"base", "global"};
        return route;
    }
    if (norm == "/maa_vfs/base") {
        route.kind = RouteKind::VIRTUAL_DIR;
        route.virtual_children = {"resource"};
        return route;
    }
    if (norm == "/maa_vfs/global") {
        route.kind = RouteKind::VIRTUAL_DIR;
        return route;
    }

    // 2. /maa_vfs/base/resource -> PACK_OVERLAY（热路径）
    std::string_view rel_sv;
    if (MatchPrefix(norm, "/maa_vfs/base/resource", rel_sv)) {
        route.kind = RouteKind::PACK_OVERLAY;
        route.rel_path.assign(rel_sv);
        return route;
    }

    // 3. /maa_vfs/global/<client>[/resource[/...]] -> PACK_OVERLAY 子树投影
    if (norm.size() > 16 && norm.compare(0, 16, "/maa_vfs/global/") == 0) {
        std::string_view rest = norm.substr(16);
        size_t slash = rest.find('/');
        if (slash == std::string_view::npos) {
            std::string subdir;
            subdir.reserve(7 + rest.size() + 9);
            subdir.append("global/").append(rest).append("/resource");
            if (overlay_ && overlay_->ExistsDir(subdir)) {
                route.kind = RouteKind::VIRTUAL_DIR;
                route.virtual_children = {"resource"};
            } else {
                route.kind = RouteKind::NOT_FOUND;
            }
            return route;
        }
        std::string_view client = rest.substr(0, slash);
        std::string_view after_client = rest.substr(slash + 1);
        if (after_client == "resource" ||
            (after_client.size() > 9 && after_client.compare(0, 9, "resource/") == 0)) {
            route.kind = RouteKind::PACK_OVERLAY;
            route.rel_path.reserve(7 + client.size() + 1 + after_client.size());
            route.rel_path.append("global/").append(client).push_back('/');
            route.rel_path.append(after_client);
            return route;
        }
        route.kind = RouteKind::NOT_FOUND;
        return route;
    }

    route.kind = RouteKind::NOT_FOUND;
    return route;
}

} // namespace maavfs
