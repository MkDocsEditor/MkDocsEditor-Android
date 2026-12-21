package de.markusressel.mkdocseditor.network.domain

import android.content.Context
import androidx.work.WorkManager
import de.markusressel.mkdocseditor.feature.preferences.data.KutePreferencesHolder
import de.markusressel.mkdocseditor.service.PrefetchResourcesWorker
import de.markusressel.mkdocseditor.service.enqueueOfflineSync
import de.markusressel.mkdocseditor.storage.ResourceBudget
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ScheduleOfflineCacheUpdateUseCase @Inject constructor(
    private val context: Context,
    private val preferencesHolder: KutePreferencesHolder,
) {
    /**
     * Schedules an update of the offline cache of all document files, and the prefetch of the files pages link to
     */
    operator fun invoke() {
        WorkManager.getInstance(context).enqueueOfflineSync()
        schedulePrefetch(replace = false)
    }

    /**
     * Another server or account is selected: a prefetch for the one before ends without downloading more, so one for
     * this one starts over
     */
    fun afterScopeChange() = schedulePrefetch(replace = true)

    private fun schedulePrefetch(replace: Boolean) {
        if (ResourceBudget.of(preferencesHolder.offlineFilesBudget.persistedValue.value).prefetch) {
            PrefetchResourcesWorker.schedule(context, preferencesHolder.offlineFilesMobileData.persistedValue.value, replace)
        }
    }
}
