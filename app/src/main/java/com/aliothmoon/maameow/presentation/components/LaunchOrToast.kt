package com.aliothmoon.maameow.presentation.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import com.aliothmoon.maameow.R
import timber.log.Timber

/** 系统没有可处理的应用时提示并返回 false，直接 launch 会崩 */
fun <I> ActivityResultLauncher<I>.launchOrToast(context: Context, input: I): Boolean = try {
    launch(input)
    true
} catch (e: ActivityNotFoundException) {
    Timber.w(e, "No activity for picker")
    Toast.makeText(context, R.string.file_picker_unavailable, Toast.LENGTH_SHORT).show()
    false
}
