package com.aliothmoon.maameow.buildlogic

import com.aliothmoon.maameow.data.resource.PackFormat
import com.aliothmoon.maameow.data.resource.PackIndexSerializer
import com.android.build.api.variant.AndroidComponentsExtension
import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import java.io.File

/**
 * 将 app/maa-resources 打包为单一只读容器 assets/maa_base.pak（MAAPAK v1）
 *
 * 二进制布局、扩展名策略与索引序列化统一复用 pack-format 模块（PackFormat / PackIndexSerializer）
 */
abstract class GenerateMaaResourcePackTask : DefaultTask() {

    @get:InputDirectory
    @get:Optional
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputAssetsDir: DirectoryProperty

    companion object {
        private const val DEFLATE_LEVEL = 9
    }

    @TaskAction
    fun generate() {
        val src = sourceDir.orNull?.asFile
        val outDir = outputAssetsDir.get().asFile
        outDir.mkdirs()
        val packFile = File(outDir, PackFormat.BASE_PACK_FILE_NAME)

        val stats = PackIndexSerializer.packDirectoryToFile(
            srcDir = src,
            outPackFile = packFile,
            level = DEFLATE_LEVEL,
        )

        logger.lifecycle(
            "Generated {}: {} files, {} dirs, total={} MB (stored={} MB, deflate={} -> {} MB, index={} KB, ver={})",
            PackFormat.BASE_PACK_FILE_NAME,
            stats.meta.fileCount,
            stats.meta.dirCount,
            String.format("%.2f", packFile.length() / 1048576.0),
            String.format("%.2f", stats.storedBytes / 1048576.0),
            String.format("%.2f", stats.compressedRawBytes / 1048576.0),
            String.format("%.2f", stats.compressedBytes / 1048576.0),
            String.format("%.1f", stats.meta.indexSize / 1024.0),
            stats.version.ifEmpty { "<none>" },
        )
    }
}

class MaaResourcePackPlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val androidComponents = project.extensions.getByType(AndroidComponentsExtension::class.java)
        androidComponents.onVariants { variant ->
            val variantName = variant.name.replaceFirstChar { it.uppercaseChar() }
            val taskProvider = project.tasks.register(
                "generate${variantName}MaaResourcePack",
                GenerateMaaResourcePackTask::class.java,
            ) {
                description = "Pack app/maa-resources into single maa_base.pak"
                group = "build"
                val src = project.layout.projectDirectory.dir("maa-resources")
                if (src.asFile.exists()) {
                    sourceDir.set(src)
                }
            }
            variant.sources.assets?.addGeneratedSourceDirectory(
                taskProvider,
                GenerateMaaResourcePackTask::outputAssetsDir,
            )
        }
    }
}
