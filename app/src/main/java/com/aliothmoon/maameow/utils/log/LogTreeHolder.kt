package com.aliothmoon.maameow.utils.log

import com.aliothmoon.maameow.data.log.ApplicationLogWriter
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import timber.log.Timber

class LogTreeHolder(
    private val writer: ApplicationLogWriter,
    private val appSettings: AppSettingsManager,
) {
    fun getTrees(): Array<Timber.Tree> = arrayOf(
        AppLogTree(writer, appSettings.debugMode),
    )

    fun setup() {
        writer.initNative()
        getTrees().forEach { Timber.plant(it) }
    }
}
