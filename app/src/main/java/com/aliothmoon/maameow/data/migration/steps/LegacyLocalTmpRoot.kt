package com.aliothmoon.maameow.data.migration.steps

import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.data.migration.RemoteMigration
import com.aliothmoon.maameow.remote.RemoteRuntimePaths
import timber.log.Timber

/** main 时代 LOCAL_TMP 存储模式的整个旧根目录（资源约 283 MB 及 debug/、cache/、crash.log），App 看不见只能交给提权侧 */
class LegacyLocalTmpRoot : RemoteMigration {

    override val id = "legacy-localtmp-root"
    override val removableSince = "0.32.0"

    override suspend fun run(remote: RemoteService) {
        val deleted = remote.runCleanup(arrayOf(RemoteRuntimePaths.LEGACY_CORE_DATA_ROOT))
        if (deleted > 0) Timber.i("%s: removed %s", id, RemoteRuntimePaths.LEGACY_CORE_DATA_ROOT)
    }
}
