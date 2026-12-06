package com.aliothmoon.maameow.domain.service.update.resolver

data class ResolvedResourceDownload(
    val url: String,
    val incremental: Boolean = false,
)

interface ResourceDownloadUrlResolver {
    suspend fun resolve(currentVersion: String): Result<String>

    suspend fun resolveDownload(currentVersion: String): Result<ResolvedResourceDownload> =
        resolve(currentVersion).map { ResolvedResourceDownload(url = it, incremental = false) }
}
