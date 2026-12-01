package app.linkpoint.core.voice

/**
 * Trust ranks (design §14 U-62, the games extension) — the CLIENT-SIDE
 * slice only.
 *
 * VRChat's ranks (Visitor → New User → User → Known User → Trusted User,
 * plus Nuisance: blocked and muted by default) gate what a user can do
 * and feed Safety Shield levels. Second Life publishes NO such signal:
 * the server says nothing about how others treat an avatar, and blocks
 * / mutes by others are invisible to the client — so a faithful
 * VRChat-style rank is NOT computable client-side, and this file never
 * claims to compute one.
 *
 * What it does compute, from data the client actually has (account age,
 * friend status, shared groups, our own mute list): a display badge and
 * LOCAL defaults (default-mute a nuisance; default-mute a brand-new
 * stranger in a crowded parcel — a local mute-list action the core can
 * already do via `setPeerMuted`). It gates nothing server-side and
 * confers no moderation power; the nameplate/badge half is a shell UI
 * decision. Never present it as moderation.
 *
 * The thresholds below are LINKPOINT-CHOSEN heuristics, labelled as
 * such — VRChat's inner workings are intentionally hidden, so no
 * threshold here is VRChat's.
 */
enum class TrustRank {
    VISITOR,
    NEW_USER,
    USER,
    KNOWN_USER,
    TRUSTED_USER,
    NUISANCE;

    /** The nameplate badge text. */
    val label: String
        get() = when (this) {
            VISITOR -> "Visitor"
            NEW_USER -> "New User"
            USER -> "User"
            KNOWN_USER -> "Known User"
            TRUSTED_USER -> "Trusted User"
            NUISANCE -> "Nuisance"
        }

    companion object {
        /** Days of account age below which an avatar is brand-new. */
        const val NEW_USER_DAYS: Long = 7L
        /** Days of account age below which an avatar is still new. */
        const val USER_DAYS: Long = 30L
        /** Days of account age at which an avatar is known. */
        const val KNOWN_USER_DAYS: Long = 180L
        /** Days of account age at which an avatar may be trusted (with a friend or a shared group — see [forAvatar]). */
        const val TRUSTED_USER_DAYS: Long = 365L
        /** Participants at or above this count make a parcel "crowded" for the visitor default-mute. */
        const val CROWD_THRESHOLD: Int = 10

        /**
         * The rank for one avatar, from client-side inputs only.
         * [ageDays] is null when the account age is unknown (no profile
         * fetched yet) — unknown age never promotes above Visitor on
         * its own. A friend is at least a User; Trusted User needs a
         * year of age AND a friend or a shared group. Locally blocked
         * or muted (our own mute list) is always Nuisance.
         */
        fun forAvatar(
            ageDays: Long?,
            isFriend: Boolean,
            sharedGroupCount: Int,
            locallyBlockedOrMuted: Boolean,
        ): TrustRank {
            if (locallyBlockedOrMuted) return NUISANCE
            val base = when {
                ageDays == null -> VISITOR
                ageDays < NEW_USER_DAYS -> VISITOR
                ageDays < USER_DAYS -> NEW_USER
                ageDays < KNOWN_USER_DAYS -> USER
                ageDays < TRUSTED_USER_DAYS -> KNOWN_USER
                isFriend || sharedGroupCount > 0 -> TRUSTED_USER
                else -> KNOWN_USER
            }
            if (!isFriend) return base
            // A friend is at least a User, whatever their age.
            return if (base == VISITOR || base == NEW_USER) USER else base
        }

        /**
         * Whether the local client should mute this participant by
         * default (a local mute-list action, applied by the shell via
         * `setPeerMuted`): always for Nuisance; for a brand-new
         * stranger only in a crowded parcel. Everything else is left
         * alone — the rank is a badge, not a ban.
         */
        fun suggestLocalMute(rank: TrustRank, participantCount: Int): Boolean =
            rank == NUISANCE || (rank == VISITOR && participantCount >= CROWD_THRESHOLD)
    }
}
