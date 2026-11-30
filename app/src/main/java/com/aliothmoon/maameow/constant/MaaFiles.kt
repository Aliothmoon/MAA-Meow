package com.aliothmoon.maameow.constant

object MaaFiles {
    const val MAA = "Maa"
    const val RESOURCE = "resource"
    const val CACHE = "cache"
    const val DEBUG = "debug"
    const val SCREENSHOTS = "screenshots"

    /** 提权侧运行期启动日志在日志包里的目录名 */
    const val EXPORT_REMOTE_DIR = "remote"

    /** 旧版热更包留档（根目录下），仅剩旧目录清理引用 */
    const val LAST_RESOURCE_UPDATE_ZIP = "last_resource_update.zip"
    const val VERSION_FILE = "version.json"
    const val APP_VERSION_FILE = ".version"

    /** release 版 MaaCore 写在 UserDir 根，不在 debug/ 下 */
    const val MAACORE_CRASH_LOG = "crash.log"

    /** Android 特化覆盖目录名 */
    const val OVERRIDES = "overrides"

    /** overrides 内置模板在 assets 中的路径 */
    const val OVERRIDES_ASSET_TASKS = "overrides/resource/tasks/tasks.json"

    /** 自定义游戏包名生成的资源层 */
    const val GAME_PACKAGE_DIR = "game_package"

    /** 自动战斗辅助编队用的干员练度，core 经 operbox_data_path 读 */
    const val OPER_BOX_DATA_DIR = "operbox"
    const val OPER_BOX_DATA_FILE = "OperBoxData.json"
}