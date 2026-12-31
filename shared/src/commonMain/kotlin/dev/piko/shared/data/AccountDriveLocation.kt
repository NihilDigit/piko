package dev.piko.shared.data

/** Account folders shown above My Drive. These IDs are local navigation entries, never PikPak file IDs. */
object AccountDriveLocation {
    private const val ACCOUNT_PREFIX = "piko:account:"
    private const val DRIVE_PREFIX = "piko:account-drive:"

    fun accountFolderId(account: String): String = ACCOUNT_PREFIX + encode(account)

    fun driveRootEntryId(account: String): String = DRIVE_PREFIX + encode(account)

    fun accountOf(id: String): String? {
        val encoded = when {
            id.startsWith(ACCOUNT_PREFIX) -> id.removePrefix(ACCOUNT_PREFIX)
            id.startsWith(DRIVE_PREFIX) -> id.removePrefix(DRIVE_PREFIX)
            else -> return null
        }
        if (encoded.isEmpty() || encoded.length % 2 != 0) return null
        val bytes = ByteArray(encoded.length / 2)
        for (index in bytes.indices) {
            val value = encoded.substring(index * 2, index * 2 + 2).toIntOrNull(16) ?: return null
            bytes[index] = value.toByte()
        }
        return runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }
            .getOrNull()
            ?.takeIf(String::isNotEmpty)
    }

    fun accountCrumb(account: String, displayName: String): PikoPathBreadcrumb =
        PikoPathBreadcrumb(accountFolderId(account), displayName)

    fun pathToDriveRoot(account: String, displayName: String): List<PikoPathBreadcrumb> =
        pathToAccountFolder(account, displayName) + PikoDriveRepository.ROOT_BREADCRUMB

    fun pathToAccountFolder(account: String, displayName: String): List<PikoPathBreadcrumb> = listOf(
        DriveLibrary.ACCOUNTS.crumb,
        accountCrumb(account, displayName),
    )

    private fun encode(value: String): String = value.encodeToByteArray().joinToString("") { byte ->
        byte.toUByte().toString(16).padStart(2, '0')
    }
}
