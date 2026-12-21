// MaaCore 对 libandroid 的依赖已在部署时删掉（它会拉进 libicu.so），这里补上它导入的符号
// 只有 ncnn 的 AAssetManager 入口引用，从不调用；导出在可执行文件里，RTLD_LOCAL 加载的 MaaCore 才解析得到

#include <android/asset_manager.h>

#define STUB __attribute__((visibility("default")))

STUB AAsset *AAssetManager_open(AAssetManager *mgr, const char *filename, int mode) {
    (void) mgr, (void) filename, (void) mode;
    return NULL;
}

STUB int AAsset_read(AAsset *asset, void *buf, size_t count) {
    (void) asset, (void) buf, (void) count;
    return -1;
}

STUB off_t AAsset_seek(AAsset *asset, off_t offset, int whence) {
    (void) asset, (void) offset, (void) whence;
    return -1;
}

STUB void AAsset_close(AAsset *asset) {
    (void) asset;
}

STUB const void *AAsset_getBuffer(AAsset *asset) {
    (void) asset;
    return NULL;
}

STUB off64_t AAsset_getRemainingLength64(AAsset *asset) {
    (void) asset;
    return 0;
}
