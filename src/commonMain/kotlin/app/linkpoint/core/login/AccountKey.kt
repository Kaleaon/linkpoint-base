package app.linkpoint.core.login

import app.linkpoint.core.digest.Digests

/**
 * Storage key for one account on one grid. "First Last", "first.last" and "first_last" name the same
 * account, and a bare name is a "Resident" account, so they all share a key. Hashed so the account
 * list is not readable from the preferences file.
 *
 * The hash is the common [Digests] SHA-256 (WORK-QUEUE seam #5), so the key is identical on every
 * platform; the pinned value in `AccountKeyTest` catches any change that would silently re-key
 * stored accounts.
 */
object AccountKey {
    fun of(gridKey: String, loginName: String): String {
        var name = loginName.trim().lowercase().replace('.', ' ').replace('_', ' ').replace(Regex("\\s+"), " ")
        if (!name.contains(' ')) name += " resident"
        return Digests.sha256Hex("$gridKey\n$name")
    }
}
