package de.markusressel.mkdocseditor.feature.backendconfig.common.data

import de.markusressel.mkdocseditor.auth.domain.BackendRef
import de.markusressel.mkdocseditor.data.persistence.entity.BackendConfigEntity


data class BackendConfig(
    val id: Long = 0L,
    val name: String,
    val description: String,
    val serverConfig: BackendServerConfig?,
    val isSelected: Boolean,
    /** the web client of the server, from `GET /server-info/`; null while it is not known */
    val webClientUrl: String? = null,
)

internal fun BackendConfigEntity.toBackendConfig() = BackendConfig(
    id = entityId,
    name = name,
    description = description,
    isSelected = isSelected,
    serverConfig = serverConfig.target.toServerConfig(),
    webClientUrl = webClientUrl,
)

/**
 * @return the backend as the auth layer sees it, or null without server config
 */
fun BackendConfig.toBackendRef(): BackendRef? = serverConfig?.let { BackendRef(id = id, baseUrl = it.baseUrl) }
