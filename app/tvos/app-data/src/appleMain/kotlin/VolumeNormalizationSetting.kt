/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */
package me.him188.ani.app.domain.media.loudness

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** 统一不同视频音量的开关, 默认关闭, 与其他平台一致. 由所有账号共用. */
class VolumeNormalizationSetting(
    /** 上游保存设置的位置 */
    private val store: DataStore<Preferences>,
) {
    val enabled: Flow<Boolean> = store.data.map { it[KEY] ?: false }.distinctUntilChanged()

    suspend fun setEnabled(enabled: Boolean) {
        store.edit { it[KEY] = enabled }
    }

    private companion object {
        private val KEY = booleanPreferencesKey("tvos_volume_normalization")
    }
}
