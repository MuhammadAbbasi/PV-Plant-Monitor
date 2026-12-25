package com.example.pvmonitor.logic

import com.example.pvmonitor.data.AppInfo

private const val CHECK_EVERY_MS = 6 * 60 * 60 * 1000L

/** A release newer than the [installed] version code, with a size to check the download against. */
fun updateAvailable(installed: Long, info: AppInfo): Boolean =
    info.versionCode != null && info.versionCode > installed && info.size != null && info.size > 0

/** [last]: when the server last answered, null if it has not since the app started. */
fun checkDue(last: Long?, now: Long): Boolean = last == null || now - last >= CHECK_EVERY_MS
