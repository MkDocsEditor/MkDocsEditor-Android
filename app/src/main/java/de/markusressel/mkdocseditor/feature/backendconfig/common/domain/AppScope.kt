package de.markusressel.mkdocseditor.feature.backendconfig.common.domain

import javax.inject.Qualifier

/** a coroutine scope as long as the process, for what is shared by the whole app */
@Qualifier
@Retention(AnnotationRetention.BINARY)
internal annotation class AppScope
