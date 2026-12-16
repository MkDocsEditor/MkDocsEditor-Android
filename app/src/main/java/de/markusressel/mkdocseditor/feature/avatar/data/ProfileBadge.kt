package de.markusressel.mkdocseditor.feature.avatar.data

import de.markusressel.mkdocseditor.auth.api.AccountInfo

/** what the profile button shows of the own account: its picture, or the initial in its color */
internal data class ProfileBadge(
    val name: String,
    val username: String,
    val color: String?,
    val avatar: Avatar?,
) {
    companion object {
        fun of(account: AccountInfo, backendId: Long) = ProfileBadge(
            name = account.displayName.ifBlank { account.username },
            username = account.username,
            color = account.color,
            avatar = Avatar.of(account.id, account.avatar, backendId),
        )
    }
}
