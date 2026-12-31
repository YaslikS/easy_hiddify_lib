package com.yasliks.hiddify_library_lib.utils

import android.content.Context
import com.yasliks.hiddify_library_lib.prefs.HiddifyPrefs
import java.io.File
import java.security.SecureRandom

class HiddifyCoreUtils(private val context: Context) {

    fun getWorkingDir(): String {
        val dir = File(context.filesDir, HiddifyPrefs.HIDDIFY_SMALL)
        if (!dir.exists()) dir.mkdirs()
        return dir.absolutePath
    }

    fun getTempDir(): String {
        val dir = File(context.cacheDir, HiddifyPrefs.EASY_HIDDIFY_TEMP)
        if (!dir.exists()) dir.mkdirs()
        return dir.absolutePath
    }

    fun generateSecret(): String {
        val bytes = ByteArray(HiddifyPrefs.LENGH_RANDOM_HEX / 2)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString(separator = "") { "%02x".format(it) }
    }
}
