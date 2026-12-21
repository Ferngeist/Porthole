package io.github.mthli.appine

import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import java.security.MessageDigest

/** Who owns a workspace or command. A reinstall with another certificate is a different owner. */
internal data class AppOwner(
    val packageName: String,
    val certDigest: String,
)

/** A validated calling app: its Binder UID owns this package and signing certificate. */
internal data class AppCaller(
    val packageName: String,
    val uid: Int,
    val certDigest: String,
    val label: String,
) {
    fun owner(): AppOwner = AppOwner(packageName, certDigest)
}

/** Resolves installed apps from PackageManager, never from caller-supplied identity extras. */
internal object PackageIdentity {
    private const val MAX_LABEL_LENGTH = 80
    private const val HASH_BYTES = 32
    private const val BYTE_MASK = 0xff
    private const val HEX_RADIX = 16

    @Suppress("DEPRECATION")
    fun resolveCaller(
        manager: PackageManager,
        packageName: String,
        uid: Int,
    ): AppCaller? =
        runCatching {
            val info = manager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            if (info.applicationInfo?.uid != uid || info.sharedUserId != null) return null
            val digest = signingDigest(info) ?: return null
            val rawLabel = manager.getApplicationLabel(info.applicationInfo!!).toString()
            val label =
                rawLabel
                    .lineSequence()
                    .first()
                    .trim()
                    .take(MAX_LABEL_LENGTH)
                    .ifBlank { packageName }
            AppCaller(packageName, uid, digest, label)
        }.getOrNull()

    @Suppress("DEPRECATION")
    fun installedOwner(
        manager: PackageManager,
        packageName: String,
    ): AppOwner? =
        runCatching {
            val info = manager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            if (info.sharedUserId != null) return null
            signingDigest(info)?.let { AppOwner(packageName, it) }
        }.getOrNull()

    fun label(
        manager: PackageManager,
        packageName: String,
    ): String =
        runCatching {
            val info = manager.getPackageInfo(packageName, 0)
            val raw = manager.getApplicationLabel(info.applicationInfo!!).toString()
            raw
                .lineSequence()
                .first()
                .trim()
                .take(MAX_LABEL_LENGTH)
                .ifBlank { packageName }
        }.getOrDefault(packageName)

    private fun signingDigest(info: PackageInfo): String? {
        val signs = info.signingInfo?.apkContentsSigners ?: return null
        if (signs.isEmpty()) return null
        return signs.map { sha256(it) }.sorted().joinToString(":")
    }

    private fun sha256(signature: Signature): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
        require(bytes.size == HASH_BYTES)
        return bytes.joinToString("") { (it.toInt() and BYTE_MASK).toString(HEX_RADIX).padStart(2, '0') }
    }
}
