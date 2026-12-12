package com.example.core.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.noticeDataStore by preferencesDataStore(name = "exammaker_preferences")

class NoticePreferences(private val context: Context) {
    private val keyAcknowledged = booleanPreferencesKey("privacy_notice_acknowledged_v1")

    val isNoticeAcknowledged: Flow<Boolean> = context.noticeDataStore.data.map { prefs ->
        prefs[keyAcknowledged] ?: false
    }

    suspend fun markNoticeAcknowledged() {
        context.noticeDataStore.edit { prefs ->
            prefs[keyAcknowledged] = true
        }
    }
}
