package app.linkpoint.core.voice

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.ParcelInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * U-62 moderation eligibility tests (pure, commonTest): the viewer's
 * `isNearbyChatModerator()` decision tree, pinned from
 * `llnearbyvoicemoderation.cpp:197-224` @ cf586871, plus the parcel
 * flag decoding (`llparcelflags.h:62-63`) and the group power
 * (`roles_constants.h:146`).
 */
class VoiceModerationTest {

    private val self = Uuid.fromString("11111111-1111-1111-1111-111111111111")
    private val group = Uuid.fromString("22222222-2222-2222-2222-222222222222")
    private val stranger = Uuid.fromString("33333333-3333-3333-3333-333333333333")
    private val regionOwner = Uuid.fromString("44444444-4444-4444-4444-444444444444")

    /** A parcel using its own voice channel, voice allowed, owned by the given id. */
    private fun restrictedParcel(owner: Uuid?) = VoiceModeration.ParcelView(
        localId = 7, ownerId = owner, groupId = group, isGroupOwned = owner == group,
        voiceRestricted = true, allowsVoice = true,
    )

    /** A parcel on the region (estate) voice channel, voice allowed. */
    private fun estateParcel() = VoiceModeration.ParcelView(
        localId = 7, ownerId = self, groupId = null, isGroupOwned = false,
        voiceRestricted = false, allowsVoice = true,
    )

    private fun ctx(
        webRtc: Boolean = true,
        spatial: Boolean = true,
        connected: Boolean = true,
        parcel: VoiceModeration.ParcelView? = estateParcel(),
        godlike: Boolean = false,
        estateManager: Boolean = false,
        owner: Uuid? = regionOwner,
        powers: (Uuid, Long) -> Boolean = { _, _ -> false },
    ) = VoiceModeration.Context(
        regionWebRtcEnabled = webRtc,
        isSpatialChannel = spatial,
        voiceConnected = connected,
        parcel = parcel,
        isGodlike = godlike,
        isEstateManager = estateManager,
        regionOwnerId = owner,
        localAgentId = self,
        hasGroupPower = powers,
    )

    // ---- Gates: every one must hold before ownership is even asked ----

    @Test fun regionWithoutWebRtcIsNeverModerator() {
        assertFalse(VoiceModeration.isNearbyChatModerator(ctx(webRtc = false, estateManager = true)))
    }

    @Test fun groupCallIsNeverModerator() {
        assertFalse(VoiceModeration.isNearbyChatModerator(ctx(spatial = false, estateManager = true)))
    }

    @Test fun notConnectedIsNeverModerator() {
        assertFalse(VoiceModeration.isNearbyChatModerator(ctx(connected = false, estateManager = true)))
    }

    @Test fun parcelDisallowingVoiceIsNeverModerator() {
        val noVoice = estateParcel().copy(allowsVoice = false)
        assertFalse(VoiceModeration.isNearbyChatModerator(ctx(parcel = noVoice, estateManager = true)))
    }

    // ---- Restricted parcels: the parcel owner decides ----

    @Test fun restrictedParcelOwnerIsModerator() {
        assertTrue(VoiceModeration.isNearbyChatModerator(ctx(parcel = restrictedParcel(self))))
    }

    @Test fun restrictedParcelGroupOfficerIsModerator() {
        val powers: (Uuid, Long) -> Boolean = { gid, power ->
            gid == group && power == VoiceModeration.GP_SESSION_MODERATOR
        }
        assertTrue(VoiceModeration.isNearbyChatModerator(ctx(parcel = restrictedParcel(group), powers = powers)))
    }

    @Test fun restrictedParcelGroupMemberWithoutPowerIsNotModerator() {
        assertFalse(VoiceModeration.isNearbyChatModerator(ctx(parcel = restrictedParcel(group))))
    }

    @Test fun restrictedParcelStrangerIsNotModerator() {
        assertFalse(VoiceModeration.isNearbyChatModerator(ctx(parcel = restrictedParcel(stranger))))
    }

    @Test fun restrictedParcelPublicLandIsNotModerator() {
        assertFalse(VoiceModeration.isNearbyChatModerator(ctx(parcel = restrictedParcel(null))))
    }

    @Test fun godlikeIsModeratorEverywhere() {
        assertTrue(VoiceModeration.isNearbyChatModerator(ctx(parcel = restrictedParcel(stranger), godlike = true)))
        assertTrue(VoiceModeration.isNearbyChatModerator(ctx(parcel = estateParcel(), godlike = true)))
    }

    // ---- Unrestricted parcels: the estate decides ----

    @Test fun unrestrictedParcelEstateManagerIsModerator() {
        assertTrue(VoiceModeration.isNearbyChatModerator(ctx(estateManager = true)))
    }

    @Test fun unrestrictedParcelRegionOwnerIsModerator() {
        val c = ctx(owner = self)
        assertTrue(VoiceModeration.isNearbyChatModerator(c))
    }

    @Test fun unrestrictedParcelOrdinaryResidentIsNotModerator() {
        assertFalse(VoiceModeration.isNearbyChatModerator(ctx()))
    }

    @Test fun unrestrictedParcelOwnerIsNotModeratorWithoutEstate() {
        // Owning the parcel is not enough on the region channel — the
        // viewer asks the estate, not the parcel owner, there.
        assertFalse(VoiceModeration.isNearbyChatModerator(ctx(parcel = estateParcel())))
    }

    // ---- No parcel known yet: the estate branch ----

    @Test fun noParcelEstateManagerIsModerator() {
        assertTrue(VoiceModeration.isNearbyChatModerator(ctx(parcel = null, estateManager = true)))
    }

    @Test fun noParcelOrdinaryResidentIsNotModerator() {
        assertFalse(VoiceModeration.isNearbyChatModerator(ctx(parcel = null)))
    }

    // ---- Parcel flag decoding ----

    @Test fun parcelFlagsDecode() {
        val flags = (1 shl 29) // voice allowed, estate channel (bit 30 clear = restricted)
        val info = ParcelInfo(
            localId = 7, name = "P", description = "", areaSqm = 1024, ownerId = self,
            maxPrims = null, totalPrims = null, musicUrl = "", mediaUrl = "",
            parcelFlags = flags, groupId = null, isGroupOwned = false,
        )
        val view = VoiceModeration.ParcelView.from(info)!!
        assertTrue(view.voiceRestricted)
        assertTrue(view.allowsVoice)

        val estate = info.copy(parcelFlags = (1 shl 29) or (1 shl 30))
        val estateView = VoiceModeration.ParcelView.from(estate)!!
        assertFalse(estateView.voiceRestricted)
        assertTrue(estateView.allowsVoice)

        val silent = info.copy(parcelFlags = 0)
        val silentView = VoiceModeration.ParcelView.from(silent)!!
        assertTrue(silentView.voiceRestricted)
        assertFalse(silentView.allowsVoice)
    }

    @Test fun parcelViewIsNullWithoutFlags() {
        val info = ParcelInfo(
            localId = 7, name = "P", description = "", areaSqm = 1024, ownerId = self,
            maxPrims = null, totalPrims = null, musicUrl = "", mediaUrl = "",
        )
        assertNull(VoiceModeration.ParcelView.from(info))
        assertNull(VoiceModeration.ParcelView.from(null))
    }

    // ---- The constants themselves ----

    @Test fun constantsMatchTheViewer() {
        assertEquals(1 shl 29, VoiceModeration.PARCEL_FLAG_ALLOW_VOICE_CHAT)
        assertEquals(1 shl 30, VoiceModeration.PARCEL_FLAG_USE_ESTATE_VOICE_CHAN)
        assertEquals(1L shl 37, VoiceModeration.GP_SESSION_MODERATOR)
    }

    @Test fun canManageEstateMatchesTheViewer() {
        assertTrue(VoiceModeration.canManageEstate(ctx(godlike = true)))
        assertTrue(VoiceModeration.canManageEstate(ctx(estateManager = true)))
        assertTrue(VoiceModeration.canManageEstate(ctx(owner = self)))
        assertFalse(VoiceModeration.canManageEstate(ctx()))
        assertFalse(VoiceModeration.canManageEstate(ctx(owner = null)))
    }
}
