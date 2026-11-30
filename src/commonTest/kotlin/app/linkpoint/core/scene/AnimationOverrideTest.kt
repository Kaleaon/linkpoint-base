package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-52: the AO model, the built-in UUID table, the LLSD serial form, and the
 * engine's state transitions — pure and scripted, no sockets. Every rule
 * asserted here is traced to Firestorm's aoengine.cpp / aoset.cpp @ 4c731f55
 * (see AnimationOverride.kt's KDoc for the mapping).
 */
class AnimationOverrideTest {

    // Distinct test animation ids (never built-ins).
    private val a1 = Uuid(1001L, 1L)
    private val a2 = Uuid(1002L, 1L)
    private val a3 = Uuid(1003L, 1L)
    private val b1 = Uuid(2001L, 1L)
    private val b2 = Uuid(2002L, 1L)
    private val t1 = Uuid(3001L, 1L)
    private val t2 = Uuid(3002L, 1L)

    private fun anim(id: Uuid) = AoAnimation("anim-$id", id)
    private fun step(vararg ids: Uuid) = AoStep("step", members = ids.map { anim(it) })
    private fun track(vararg ids: Uuid, cycle: Boolean = false, random: Boolean = false, cycleTime: Float = 0f) =
        AoTrack("track", cycle = cycle, random = random, cycleTime = cycleTime, animations = ids.map { anim(it) })

    private fun cfg(
        state: AoState,
        steps: List<AoStep> = emptyList(),
        cycle: Boolean = false,
        random: Boolean = false,
        cycleTime: Float = 0f,
        tracks: List<AoTrack> = emptyList(),
    ) = AoStateConfig(state, cycle, random, cycleTime, steps, tracks)

    private fun set(
        vararg configs: AoStateConfig,
        sitOverride: Boolean = true,
        smart: Boolean = false,
        mouselookStandDisable: Boolean = false,
    ) = AoSet("Test", sitOverride = sitOverride, smart = smart, mouselookStandDisable = mouselookStandDisable, states = configs.associateBy { it.state })

    private fun sig(id: Uuid, seq: Int = 1) = AoSignaled(id, seq, null)
    private fun has(toggles: List<AoToggle>, id: Uuid, start: Boolean) = toggles.any { it.animationId == id && it.start == start }

    private fun engine(now: () -> Double = { 0.0 }, random: Random = Random.Default) = AoEngine(clock = now, random = random)

    // ------------------------------------------------------------------
    // Built-in UUID table (pinned vector — official llanimationstates.cpp @ cf586871)
    // ------------------------------------------------------------------

    @Test fun builtInUuidTableMatchesOfficialViewer() {
        val expected = mapOf(
            "STAND" to "2408fe9e-df1d-1d7d-f4ff-1384fa7b350f",
            "STAND_1" to "15468e00-3400-bb66-cecc-646d7c14458e",
            "STAND_2" to "370f3a20-6ca6-9971-848c-9a01bc42ae3c",
            "STAND_3" to "42b46214-4b44-79ae-deb8-0df61424ff4b",
            "STAND_4" to "f22fed8b-a5ed-2c93-64d5-bdd8b93c889f",
            "WALK" to "6ed24bd8-91aa-4b12-ccc7-c97c857ab4e0",
            "WALK_NEW" to "33339176-7ddc-9397-94a4-bf3403cbc8f5",
            "FEMALE_WALK" to "f5fc7433-043d-e819-8298-f519a119b688",
            "FEMALE_WALK_NEW" to "d60c41d2-7c24-7074-d3fa-6101cea22a51",
            "RUN" to "05ddbff8-aaa9-92a1-2b74-8fe77a29b445",
            "RUN_NEW" to "1ab1b236-cd08-21e6-0cbc-0d923fc6eca2",
            "FEMALE_RUN_NEW" to "85995026-eade-5d78-d364-94a64512cb66",
            "SIT" to "1a5fe8ac-a804-8a5d-7cbd-56bd83184568",
            "SIT_FEMALE" to "b1709c8d-ecd3-54a1-4f28-d55ac0840782",
            "SIT_GENERIC" to "245f3c54-f1c0-bf2e-811f-46d8eeb386e7",
            "SIT_GROUND" to "1c7600d6-661f-b87b-efe2-d7421eb93c86",
            "SIT_GROUND_CONSTRAINED" to "1a2bd58e-87ff-0df8-0b4c-53e047b0bb6e",
            "SIT_TO_STAND" to "a8dee56f-2eae-9e7a-05a2-6fb92b97e21e",
            "CROUCH" to "201f3fdf-cb1f-dbec-201f-7333e328ae7c",
            "CROUCHWALK" to "47f5f6fb-22e5-ae44-f871-73aaaf4a6022",
            "LAND" to "7a17b059-12b2-41b1-570a-186368b6aa6f",
            "MEDIUM_LAND" to "f4f00d6e-b9fe-9292-f4cb-0ae06ea58d57",
            "STANDUP" to "3da1d753-028a-5446-24f3-9c9b856d9422",
            "FALLDOWN" to "666307d9-a860-572d-6fd4-c3ab8865c094",
            "FLY" to "aec4610c-757f-bc4e-c092-c6e9caf18daf",
            "FLYSLOW" to "2b5a38b2-5e00-3a97-a495-4c826bc443e6",
            "HOVER" to "4ae8016b-31b9-03bb-c401-b1ea941db41d",
            "HOVER_DOWN" to "20f063ea-8306-2562-0b07-5c853b37b31e",
            "HOVER_UP" to "62c5de58-cb33-5743-3d07-9e4cd4352864",
            "JUMP" to "2305bd75-1ca9-b03b-1faa-b176b8a8c49e",
            "PRE_JUMP" to "7a4e87fe-de39-6fcb-6223-024b00893244",
            "TURNLEFT" to "56e0ba0d-4a9f-7f27-6117-32f2ebbf6135",
            "TURNRIGHT" to "2d6daa51-3192-6794-8e2e-a15f8338ec30",
            "TYPE" to "c541c47f-e0c0-058b-ad1a-d6ae3a4584d9",
            "AWAY" to "fd037134-85d4-f241-72c6-4f42164fedee",
            "DO_NOT_DISTURB" to "efcf670c-2d18-8128-973a-034ebc806b67",
            "SNAPSHOT" to "eae8905b-271a-99e2-4c0e-31106afd100c",
        )
        val actual = mapOf(
            "STAND" to BuiltInAnimations.STAND, "STAND_1" to BuiltInAnimations.STAND_1,
            "STAND_2" to BuiltInAnimations.STAND_2, "STAND_3" to BuiltInAnimations.STAND_3,
            "STAND_4" to BuiltInAnimations.STAND_4, "WALK" to BuiltInAnimations.WALK,
            "WALK_NEW" to BuiltInAnimations.WALK_NEW, "FEMALE_WALK" to BuiltInAnimations.FEMALE_WALK,
            "FEMALE_WALK_NEW" to BuiltInAnimations.FEMALE_WALK_NEW, "RUN" to BuiltInAnimations.RUN,
            "RUN_NEW" to BuiltInAnimations.RUN_NEW, "FEMALE_RUN_NEW" to BuiltInAnimations.FEMALE_RUN_NEW,
            "SIT" to BuiltInAnimations.SIT, "SIT_FEMALE" to BuiltInAnimations.SIT_FEMALE,
            "SIT_GENERIC" to BuiltInAnimations.SIT_GENERIC, "SIT_GROUND" to BuiltInAnimations.SIT_GROUND,
            "SIT_GROUND_CONSTRAINED" to BuiltInAnimations.SIT_GROUND_CONSTRAINED,
            "SIT_TO_STAND" to BuiltInAnimations.SIT_TO_STAND, "CROUCH" to BuiltInAnimations.CROUCH,
            "CROUCHWALK" to BuiltInAnimations.CROUCHWALK, "LAND" to BuiltInAnimations.LAND,
            "MEDIUM_LAND" to BuiltInAnimations.MEDIUM_LAND, "STANDUP" to BuiltInAnimations.STANDUP,
            "FALLDOWN" to BuiltInAnimations.FALLDOWN, "FLY" to BuiltInAnimations.FLY,
            "FLYSLOW" to BuiltInAnimations.FLYSLOW, "HOVER" to BuiltInAnimations.HOVER,
            "HOVER_DOWN" to BuiltInAnimations.HOVER_DOWN, "HOVER_UP" to BuiltInAnimations.HOVER_UP,
            "JUMP" to BuiltInAnimations.JUMP, "PRE_JUMP" to BuiltInAnimations.PRE_JUMP,
            "TURNLEFT" to BuiltInAnimations.TURNLEFT, "TURNRIGHT" to BuiltInAnimations.TURNRIGHT,
            "TYPE" to BuiltInAnimations.TYPE, "AWAY" to BuiltInAnimations.AWAY,
            "DO_NOT_DISTURB" to BuiltInAnimations.DO_NOT_DISTURB, "SNAPSHOT" to BuiltInAnimations.SNAPSHOT,
        )
        assertEquals(expected.keys, actual.keys)
        for ((name, uuid) in expected) assertEquals(name, Uuid.fromString(uuid), actual[name])
        assertEquals(listOf(BuiltInAnimations.STAND_1, BuiltInAnimations.STAND_2, BuiltInAnimations.STAND_3, BuiltInAnimations.STAND_4), BuiltInAnimations.STAND_VARIANTS)
        assertEquals(listOf(BuiltInAnimations.WALK, BuiltInAnimations.RUN, BuiltInAnimations.CROUCHWALK, BuiltInAnimations.TURNLEFT, BuiltInAnimations.TURNRIGHT), BuiltInAnimations.AGENT_WALK_ANIMS)
    }

    // ------------------------------------------------------------------
    // State mapping
    // ------------------------------------------------------------------

    @Test fun twentySixStatesInEnumOrder() {
        assertEquals(26, AoState.entries.size)
        assertEquals(AoState.STANDING, AoState.entries[0])
        assertEquals(AoState.ALWAYS, AoState.entries[25])
        assertNull(AoState.ALWAYS.remapId)
    }

    /**
     * The cleanup set holds 20 distinct states (F292.5's sweep list). A set
     * built from uninitialised enum constants collapses to one null, so the
     * size pins the lazy initialisation: [BuiltInAnimations] and [AoState]
     * reference each other, and an eager build reads nulls when [AoState] is
     * the class touched first.
     */
    @Test fun cleanupStatesAreTwentyDistinctStates() {
        assertEquals(20, BuiltInAnimations.CLEANUP_STATES.size)
        assertTrue(BuiltInAnimations.CLEANUP_STATES.contains(AoState.STANDING))
        assertTrue(BuiltInAnimations.CLEANUP_STATES.contains(AoState.WALKING))
        assertFalse(BuiltInAnimations.CLEANUP_STATES.contains(AoState.ALWAYS))
        assertFalse(BuiltInAnimations.CLEANUP_STATES.contains(AoState.TYPING))
    }

    @Test fun byRemapIdFirstMatchAndGroundSitNormalisation() {
        assertEquals(AoState.STANDING, AoState.byRemapId(BuiltInAnimations.STAND))
        assertEquals(AoState.SITTING, AoState.byRemapId(BuiltInAnimations.SIT))
        // SIT_GROUND normalises to SIT_GROUND_CONSTRAINED (aoset.cpp:164-167).
        assertEquals(AoState.SITTING_ON_GROUND, AoState.byRemapId(BuiltInAnimations.SIT_GROUND))
        assertEquals(AoState.SITTING_ON_GROUND, AoState.byRemapId(BuiltInAnimations.SIT_GROUND_CONSTRAINED))
        // Shared remap ids return the FIRST state in enum order (HOVERING before FLOATING).
        assertEquals(AoState.HOVERING, AoState.byRemapId(BuiltInAnimations.HOVER))
        assertEquals(AoState.FLYING, AoState.byRemapId(BuiltInAnimations.FLY))
        assertEquals(AoState.TYPING, AoState.byRemapId(BuiltInAnimations.TYPE))
        assertNull(AoState.byRemapId(Uuid.ZERO))
        assertNull(AoState.byRemapId(a1))
    }

    @Test fun byNameMatchesDisplayAndAlternateNames() {
        assertEquals(AoState.STANDING, AoState.byName("Standing"))
        assertEquals(AoState.STANDING, AoState.byName("Stand.1"))
        assertEquals(AoState.SITTING_ON_GROUND, AoState.byName("Sit.G"))
        assertEquals(AoState.CROUCH_WALKING, AoState.byName("Walk.C"))
        assertEquals(AoState.ALWAYS, AoState.byName("Always"))
        assertEquals(AoState.SWIMMING_DOWN, AoState.byName("swim.d"))
        assertNull(AoState.byName("Nope"))
    }

    // ------------------------------------------------------------------
    // Model: LLSD round-trip + folder names + clone
    // ------------------------------------------------------------------

    @Test fun setLlsdRoundTrip() {
        val original = AoSet(
            name = "My Set",
            inventoryId = Uuid(9L, 9L),
            sitOverride = true,
            smart = true,
            mouselookStandDisable = true,
            states = mapOf(
                AoState.STANDING to cfg(AoState.STANDING, steps = listOf(step(a1, a2), step(a3)), cycle = true, cycleTime = 2.5f, tracks = listOf(track(t1, t2, cycle = true, cycleTime = 1f))),
                AoState.ALWAYS to cfg(AoState.ALWAYS, steps = listOf(step(b1))),
                AoState.SITTING to cfg(AoState.SITTING, steps = listOf(AoStep("sit", inventoryId = Uuid(7L, 7L), sortOrder = 3, members = listOf(AoAnimation("s", b2, Uuid(8L, 8L), 5))))),
            ),
        )
        val parsed = AoSet.fromLlsdXml(original.toLlsdXml())
        assertEquals(original, parsed)
    }

    @Test fun setLlsdUnknownKeysIgnoredAndMissingKeysDefault() {
        val parsed = AoSet.fromLlsdXml(
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><llsd><map>" +
                "<key>name</key><string>Loose</string>" +
                "<key>future_key</key><string>ignored</string>" +
                "<key>states</key><map>" +
                "<key>Standing</key><map><key>steps</key><array><map>" +
                "<key>name</key><string>s</string>" +
                "<key>members</key><array><map><key>name</key><string>x</string>" +
                "<key>asset_id</key><uuid>${a1}</uuid></map></array>" +
                "</map></array></map>" +
                "<key>Nope</key><map></map>" +
                "</map></map></llsd>",
        )
        assertEquals("Loose", parsed.name)
        assertEquals(listOf(a1), parsed.states[AoState.STANDING]?.steps?.firstOrNull()?.members?.map { it.assetId })
        assertEquals(1, parsed.states.size)
    }

    @Test fun folderNameEncodings() {
        assertEquals("My Set:SO:SM", AoInventoryLayout.setFolderName(AoSet("My Set", sitOverride = true, smart = true)))
        assertEquals("Standing:CT2.50:CY", AoInventoryLayout.stateFolderName(cfg(AoState.STANDING, cycle = true, cycleTime = 2.5f)))
        assertEquals("Bob:TR:CT1.00:CY:RN", AoInventoryLayout.trackFolderName(AoTrack("Bob", cycle = true, random = true, cycleTime = 1f)))
        assertEquals("Duo:OR3", AoInventoryLayout.groupFolderName(AoStep("Duo", sortOrder = 3)))
        assertEquals("#Firestorm", AoInventoryLayout.ROOT_FOLDER_NAME)
        assertEquals("#AO", AoInventoryLayout.AO_FOLDER_NAME)
    }

    @Test fun cloneRenamesAndDropsInventoryId() {
        val original = AoSet("Old", inventoryId = Uuid(4L, 4L), states = mapOf(AoState.STANDING to cfg(AoState.STANDING, steps = listOf(step(a1)))))
        val cloned = original.clone("New")
        assertEquals("New", cloned.name)
        assertEquals(Uuid.ZERO, cloned.inventoryId)
        assertEquals(original.states, cloned.states)
    }

    // ------------------------------------------------------------------
    // Engine: disabled tracking, enable, basic override
    // ------------------------------------------------------------------

    @Test fun disabledEngineTracksLastMotionButSendsNothing() {
        val e = engine()
        val s = set(cfg(AoState.STANDING, steps = listOf(step(a1))))
        e.selectSet(s)
        val toggles = e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertTrue(toggles.isEmpty())
        assertEquals(BuiltInAnimations.STAND, e.lastMotion)
        assertEquals(BuiltInAnimations.STAND, e.lastOverriddenMotion)
        assertEquals(listOf(BuiltInAnimations.STAND), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
    }

    @Test fun enableStopsOverriddenBuiltInAndStartsReplacement() {
        val e = engine()
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1)))))
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND))) // tracked while disabled
        val toggles = e.enable()
        assertTrue(has(toggles, BuiltInAnimations.STAND, false))
        assertTrue(has(toggles, a1, true))
        // The sim has not echoed the replacement yet: the playlist carries it with a synthetic sequence id.
        val playlist = e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND)))
        assertEquals(listOf(a1), playlist.map { it.id })
        assertTrue(e.playing.contains(a1))
    }

    @Test fun basicOverrideStartPersistStop() {
        val e = engine()
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1)))))
        e.enable()
        // Fresh start: the replacement starts.
        val start = e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertTrue(has(start, a1, true))
        assertEquals(listOf(a1), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
        // Persisting across lists: no-op (no re-start, no cycle advance).
        assertTrue(e.onSignaled(listOf(sig(BuiltInAnimations.STAND, seq = 1))).isEmpty())
        // Disappearing: the override stops.
        val stop = e.onSignaled(emptyList())
        assertTrue(has(stop, a1, false))
        assertTrue(e.effectivePlaylist(emptyList()).isEmpty())
        assertTrue(e.playing.isEmpty())
    }

    @Test fun enableWithNoMotionStartsOnlyAlways() {
        val e = engine()
        e.selectSet(set(cfg(AoState.ALWAYS, steps = listOf(step(b1)))))
        val toggles = e.enable()
        assertTrue(has(toggles, b1, true))
        assertEquals(1, toggles.size)
    }

    @Test fun enableWithEmptyStepsStartsOnlyAlways() {
        val e = engine()
        e.selectSet(set(cfg(AoState.STANDING), cfg(AoState.ALWAYS, steps = listOf(step(b1)))))
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        val toggles = e.enable()
        assertTrue(has(toggles, b1, true))
        assertFalse(has(toggles, BuiltInAnimations.STAND, false))
    }

    @Test fun disableStopsAllAndRestoresBuiltIn() {
        val e = engine()
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1))), cfg(AoState.ALWAYS, steps = listOf(step(b1)))))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        val toggles = e.disable()
        assertTrue(has(toggles, a1, false))
        assertTrue(has(toggles, b1, false))
        assertTrue(has(toggles, BuiltInAnimations.STAND, true))
        assertTrue(e.playing.isEmpty())
        assertEquals(listOf(BuiltInAnimations.STAND), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
    }

    @Test fun enableStopsWalkVariants() {
        val e = engine()
        e.selectSet(set(cfg(AoState.WALKING, steps = listOf(step(a1)))))
        e.onSignaled(listOf(sig(BuiltInAnimations.WALK)))
        val toggles = e.enable()
        assertTrue(has(toggles, BuiltInAnimations.WALK, false))
        assertTrue(has(toggles, BuiltInAnimations.WALK_NEW, false))
        assertTrue(has(toggles, BuiltInAnimations.FEMALE_WALK, false))
        assertTrue(has(toggles, BuiltInAnimations.FEMALE_WALK_NEW, false))
        assertTrue(has(toggles, a1, true))
    }

    @Test fun ignoreMotionStopOnceSurvivesEnableEcho() {
        val e = engine()
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1)))))
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        e.enable() // sends STOP(STAND); the sim echoes by dropping STAND from the list
        val echo = e.onSignaled(emptyList())
        assertFalse(has(echo, a1, false)) // the override survives the echo
        assertTrue(e.playing.contains(a1))
        // A genuine re-appearance restarts the step, and a genuine stop then stops it.
        val reappear = e.onSignaled(listOf(sig(BuiltInAnimations.STAND, seq = 2)))
        assertTrue(has(reappear, a1, true))
        val stop = e.onSignaled(emptyList())
        assertTrue(has(stop, a1, false))
        assertTrue(e.playing.isEmpty())
    }

    // ------------------------------------------------------------------
    // Engine: cycle off-by-one, random, manual cycling
    // ------------------------------------------------------------------

    @Test fun cycleOffByOneFirstPlayIsStepOne() {
        var now = 0.0
        val e = engine(now = { now })
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1), step(a2), step(a3)), cycle = true, cycleTime = 5f)))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertEquals(listOf(a2), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
        now = 5.0
        e.tick(now)
        assertEquals(listOf(a3), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
        now = 10.0
        e.tick(now)
        assertEquals(listOf(a1), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
    }

    @Test fun cycleOffFirstPlayIsStepZero() {
        val e = engine()
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1), step(a2), step(a3)), cycleTime = 5f)))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertEquals(listOf(a1), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
        // Timed cycling is off, so the tick does nothing.
        assertTrue(e.tick(5.0).isEmpty())
    }

    @Test fun randomCyclePicksUniformlyWithRepeatsAllowed() {
        val seed = 7L
        val e = engine(random = Random(seed))
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1), step(a2), step(a3)), cycle = true, random = true, cycleTime = 1f)))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        val expected = Random(seed)
        val ids = listOf(a1, a2, a3)
        // The engine's picks must match a Random(seed) driven the same way.
        assertEquals(listOf(ids[expected.nextInt(3)]), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
        e.tick(1.0)
        assertEquals(listOf(ids[expected.nextInt(3)]), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
        e.tick(2.0)
        assertEquals(listOf(ids[expected.nextInt(3)]), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
    }

    @Test fun manualCycleNextPreviousWrapAndNoopOnSingleStep() {
        val e = engine()
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1), step(a2), step(a3)))))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertEquals(listOf(a1), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
        e.cycle(CycleMode.NEXT)
        assertEquals(listOf(a2), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
        e.cycle(CycleMode.NEXT)
        assertEquals(listOf(a3), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
        e.cycle(CycleMode.NEXT)
        assertEquals(listOf(a1), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
        e.cycle(CycleMode.PREVIOUS)
        assertEquals(listOf(a3), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
    }

    @Test fun manualCycleSkippedWhenSittingWithSitOverrideOff() {
        val e = engine()
        e.selectSet(set(cfg(AoState.SITTING, steps = listOf(step(a1), step(a2))), sitOverride = false))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.SIT)))
        // The sit override never started (sit override off), so there is nothing to cycle.
        assertTrue(e.cycle(CycleMode.NEXT).isEmpty())
    }

    @Test fun cycleSharedAnimationsNotRestarted() {
        val e = engine()
        // Step 0 = [a1, a2], step 1 = [a2, a3]: a2 is shared.
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1, a2), step(a2, a3)), cycle = true, cycleTime = 1f)))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        val first = e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND)))
        assertEquals(setOf(a2, a3), first.map { it.id }.toSet())
        val firstSeq = first.first { it.id == a2 }.sequenceId
        e.tick(1.0) // cycles back to step 0: a1 starts, a3 stops, a2 keeps its sequence id
        val second = e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND)))
        assertEquals(setOf(a1, a2), second.map { it.id }.toSet())
        assertEquals(firstSeq, second.first { it.id == a2 }.sequenceId)
    }

    // ------------------------------------------------------------------
    // Engine: tracks
    // ------------------------------------------------------------------

    @Test fun trackStartsWithStateAndCyclesOnItsTimer() {
        var now = 0.0
        val e = engine(now = { now })
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1)), tracks = listOf(track(t1, t2, cycle = true, cycleTime = 1f)))))
        e.enable()
        val start = e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertTrue(has(start, a1, true))
        // Cycle on: the track's first play is index 1.
        assertTrue(has(start, t2, true))
        now = 1.0
        val tick1 = e.tick(now)
        assertTrue(has(tick1, t1, true))
        assertTrue(has(tick1, t2, false))
        assertTrue(has(tick1, a1, false).not()) // the step is untouched by the track timer
        now = 2.0
        val tick2 = e.tick(now)
        assertTrue(has(tick2, t2, true))
        assertTrue(has(tick2, t1, false))
    }

    @Test fun trackWithoutCycleNeverAdvances() {
        var now = 0.0
        val e = engine(now = { now })
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1)), tracks = listOf(track(t1, t2, cycleTime = 1f)))))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        // No cycle: the first track animation plays, and no timer is armed.
        assertEquals(setOf(a1, t1), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id }.toSet())
        assertTrue(e.tick(10.0).isEmpty())
    }

    @Test fun stateChangeStopsOldTracks() {
        val e = engine()
        e.selectSet(
            set(
                cfg(AoState.STANDING, steps = listOf(step(a1)), tracks = listOf(track(t1))),
                cfg(AoState.WALKING, steps = listOf(step(b1)), tracks = listOf(track(t2))),
            ),
        )
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertTrue(e.playing.contains(t1))
        val change = e.onSignaled(listOf(sig(BuiltInAnimations.WALK)))
        assertTrue(has(change, a1, false))
        assertTrue(has(change, t1, false))
        assertTrue(has(change, b1, true))
        assertTrue(has(change, t2, true))
        assertFalse(e.playing.contains(t1))
    }

    /**
     * The live-leg sequence (U-52 leg A): the sim signals STAND while
     * disabled, the AO enables, the sim echoes the replacement (STAND
     * gone, replacement present), then the sim signals WALK. The echo
     * changes the diff — the stopped set is the replacement, not the
     * built-in — so the old step must be stopped by the cleanup in the
     * new state's start, not by the built-in's stop branch.
     */
    @Test fun stateChangeAfterReplacementEchoStopsOldStep() {
        val e = engine()
        e.selectSet(
            set(
                cfg(AoState.STANDING, steps = listOf(step(a1))),
                cfg(AoState.WALKING, steps = listOf(step(b1))),
            ),
        )
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND))) // tracked while disabled
        val enabled = e.enable()
        assertTrue(has(enabled, BuiltInAnimations.STAND, false))
        assertTrue(has(enabled, a1, true))
        // The sim echoes the replacement: no toggles, still held.
        assertTrue(e.onSignaled(listOf(sig(a1, seq = 2))).isEmpty())
        assertEquals(setOf(a1), e.playing)
        assertEquals(AoState.STANDING, e.currentState)
        // The sim signals WALK: the old step stops, the new one starts.
        val change = e.onSignaled(listOf(sig(BuiltInAnimations.WALK)))
        assertTrue(has(change, a1, false))
        assertTrue(has(change, b1, true))
        assertEquals(setOf(b1), e.playing)
        assertEquals(AoState.WALKING, e.currentState)
    }

    // ------------------------------------------------------------------
    // Engine: Always
    // ------------------------------------------------------------------

    @Test fun alwaysStartsOneStepPlusTracksAndCycles() {
        var now = 0.0
        val e = engine(now = { now })
        e.selectSet(set(cfg(AoState.ALWAYS, steps = listOf(step(b1), step(b2)), cycle = true, cycleTime = 5f, tracks = listOf(track(t1, t2)))))
        val toggles = e.enable()
        // Cycle on: the Always step's first play is step 1 (one step, not all steps).
        assertTrue(has(toggles, b2, true))
        assertFalse(has(toggles, b1, true))
        assertTrue(has(toggles, t1, true))
        now = 5.0
        e.tick(now)
        assertEquals(setOf(b1, t1), e.effectivePlaylist(emptyList()).map { it.id }.toSet())
    }

    @Test fun alwaysReassertsMissingAnimations() {
        val e = engine()
        e.selectSet(set(cfg(AoState.ALWAYS, steps = listOf(step(b1)))))
        e.enable()
        // The sim has echoed the Always animation: no re-assert.
        assertTrue(e.onSignaled(listOf(sig(b1))).isEmpty())
        // The sim dropped it: re-asserted on the next signal.
        val missing = e.onSignaled(emptyList())
        assertTrue(has(missing, b1, true))
    }

    @Test fun alwaysKeepsPlayingAcrossPostureChanges() {
        val e = engine()
        e.selectSet(
            set(
                cfg(AoState.ALWAYS, steps = listOf(step(b1))),
                cfg(AoState.STANDING, steps = listOf(step(a1))),
                cfg(AoState.WALKING, steps = listOf(step(a2))),
            ),
        )
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertTrue(e.playing.contains(b1))
        e.onSignaled(listOf(sig(BuiltInAnimations.WALK)))
        assertTrue(e.playing.contains(b1))
        assertTrue(e.playing.contains(a2))
        assertFalse(e.playing.contains(a1))
    }

    // ------------------------------------------------------------------
    // Engine: TYPE overlay, transient motions, sit
    // ------------------------------------------------------------------

    @Test fun typingOverlaysPostureWithoutStoppingIt() {
        val e = engine()
        e.selectSet(
            set(
                cfg(AoState.STANDING, steps = listOf(step(a1)), tracks = listOf(track(t1))),
                cfg(AoState.TYPING, steps = listOf(step(b1))),
            ),
        )
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        val typeStart = e.onSignaled(listOf(sig(BuiltInAnimations.STAND), sig(BuiltInAnimations.TYPE)))
        assertTrue(has(typeStart, b1, true))
        assertTrue(e.playing.contains(a1))
        assertTrue(e.playing.contains(t1))
        assertEquals(setOf(a1, t1, b1), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND), sig(BuiltInAnimations.TYPE))).map { it.id }.toSet())
        // Typing stops: the posture step and its track keep playing.
        val typeStop = e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertTrue(has(typeStop, b1, false))
        assertTrue(e.playing.contains(a1))
        assertTrue(e.playing.contains(t1))
    }

    @Test fun transientLandPlaysReplacementAlongsideBuiltIn() {
        val e = engine()
        e.selectSet(set(cfg(AoState.LANDING, steps = listOf(step(a1)))))
        e.enable()
        val start = e.onSignaled(listOf(sig(BuiltInAnimations.LAND)))
        assertTrue(has(start, a1, true))
        // The built-in passes through: Firestorm returns null for transient motions.
        assertEquals(setOf(a1, BuiltInAnimations.LAND), e.effectivePlaylist(listOf(sig(BuiltInAnimations.LAND))).map { it.id }.toSet())
        val stop = e.onSignaled(emptyList())
        assertTrue(has(stop, a1, false))
    }

    @Test fun sitStartSendsCoverUpAndSmartSitBacksOffOnForeign() {
        var now = 0.0
        val e = engine(now = { now })
        e.selectSet(set(cfg(AoState.SITTING, steps = listOf(step(a1))), sitOverride = true, smart = true))
        e.enable()
        val start = e.onSignaled(listOf(sig(BuiltInAnimations.SIT)))
        assertTrue(has(start, a1, true))
        assertTrue(has(start, BuiltInAnimations.SIT_GENERIC, true))
        // No foreign animations: the sit-cancel timer fires harmlessly.
        e.tick(1.0)
        assertTrue(e.playing.contains(a1))
        // A seat-scripted animation starts: the sit override backs off within the ~1 s window.
        e.foreignAnimations = true
        val cancel = e.tick(1.1)
        assertTrue(has(cancel, a1, false))
        assertTrue(has(cancel, BuiltInAnimations.SIT_GENERIC, false))
        assertFalse(e.playing.contains(a1))
    }

    @Test fun sitStopStopsVariants() {
        val e = engine()
        e.selectSet(set(cfg(AoState.SITTING, steps = listOf(step(a1))), sitOverride = true))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.SIT)))
        val stop = e.onSignaled(emptyList())
        assertTrue(has(stop, BuiltInAnimations.SIT_FEMALE, false))
        assertTrue(has(stop, BuiltInAnimations.SIT_GENERIC, false))
        assertTrue(has(stop, BuiltInAnimations.SIT_GROUND, false))
        assertTrue(has(stop, BuiltInAnimations.SIT_GROUND_CONSTRAINED, false))
    }

    @Test fun sitStopSkipsGroundSitWhenSeatedOnPrim() {
        val e = engine()
        e.sittingOnPrim = true
        e.selectSet(set(cfg(AoState.SITTING, steps = listOf(step(a1))), sitOverride = true))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.SIT)))
        val stop = e.onSignaled(emptyList())
        assertTrue(has(stop, BuiltInAnimations.SIT_FEMALE, false))
        assertFalse(has(stop, BuiltInAnimations.SIT_GROUND, false))
        assertFalse(has(stop, BuiltInAnimations.SIT_GROUND_CONSTRAINED, false))
    }

    @Test fun sitOverrideOffLeavesBuiltInAlone() {
        val e = engine()
        e.selectSet(set(cfg(AoState.SITTING, steps = listOf(step(a1))), sitOverride = false))
        e.enable()
        val toggles = e.onSignaled(listOf(sig(BuiltInAnimations.SIT)))
        assertTrue(toggles.isEmpty())
        assertEquals(listOf(BuiltInAnimations.SIT), e.effectivePlaylist(listOf(sig(BuiltInAnimations.SIT))).map { it.id })
    }

    // ------------------------------------------------------------------
    // Engine: set switching, state editing, underwater
    // ------------------------------------------------------------------

    @Test fun selectSetSwitchesOverToNewSet() {
        val e = engine()
        val first = set(cfg(AoState.STANDING, steps = listOf(step(a1))))
        val second = set(cfg(AoState.STANDING, steps = listOf(step(a2))))
        e.selectSet(first)
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        val toggles = e.selectSet(second)
        assertTrue(has(toggles, a1, false))
        assertTrue(has(toggles, a2, true))
    }

    @Test fun updateAoStateResyncsPlayingState() {
        val e = engine()
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1), step(a2)))))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertEquals(listOf(a1), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND))).map { it.id })
        val toggles = e.updateAoState(AoState.STANDING, cfg(AoState.STANDING, steps = listOf(step(b1), step(b2))))
        assertTrue(has(toggles, a1, false))
        assertTrue(has(toggles, b1, true))
    }

    @Test fun updateAoStateThatShrinksTracksStopsOrphanedTracks() {
        val e = engine()
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1)), tracks = listOf(track(t1), track(t2)))))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertEquals(setOf(a1, t1, t2), e.playing)
        val toggles = e.updateAoState(AoState.STANDING, cfg(AoState.STANDING, steps = listOf(step(a1))))
        assertTrue(has(toggles, t1, false))
        assertTrue(has(toggles, t2, false))
        assertEquals(setOf(a1), e.playing)
    }

    @Test fun updateAoStateOfIdleStateIsSilent() {
        val e = engine()
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1))), cfg(AoState.WALKING, steps = listOf(step(a2)))))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertTrue(e.updateAoState(AoState.WALKING, cfg(AoState.WALKING, steps = listOf(step(b1)))).isEmpty())
        assertEquals(listOf(b1), e.currentSet?.states?.get(AoState.WALKING)?.steps?.first()?.members?.map { it.assetId })
    }

    @Test fun underwaterMapsHoverToFloatingWhenItHasSteps() {
        val e = engine()
        e.selectSet(
            set(
                cfg(AoState.HOVERING, steps = listOf(step(a1))),
                cfg(AoState.FLOATING, steps = listOf(step(b1))),
            ),
        )
        e.underWater = true
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.HOVER)))
        assertEquals(listOf(b1), e.effectivePlaylist(listOf(sig(BuiltInAnimations.HOVER))).map { it.id })
    }

    @Test fun underwaterFallsBackWhenSwimStateHasNoSteps() {
        val e = engine()
        e.selectSet(set(cfg(AoState.HOVERING, steps = listOf(step(a1))), cfg(AoState.FLOATING)))
        e.underWater = true
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.HOVER)))
        assertEquals(listOf(a1), e.effectivePlaylist(listOf(sig(BuiltInAnimations.HOVER))).map { it.id })
    }

    @Test fun unknownMotionsPassThroughUntouched() {
        val e = engine()
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1)))))
        e.enable()
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        val gesture = Uuid(4242L, 1L)
        val toggles = e.onSignaled(listOf(sig(BuiltInAnimations.STAND), sig(gesture)))
        assertTrue(toggles.isEmpty())
        assertEquals(setOf(a1, gesture), e.effectivePlaylist(listOf(sig(BuiltInAnimations.STAND), sig(gesture))).map { it.id }.toSet())
    }

    @Test fun currentStateFollowsLastMotion() {
        val e = engine()
        e.selectSet(set(cfg(AoState.STANDING, steps = listOf(step(a1))), cfg(AoState.WALKING, steps = listOf(step(a2)))))
        e.enable()
        assertNull(e.currentState)
        e.onSignaled(listOf(sig(BuiltInAnimations.STAND)))
        assertEquals(AoState.STANDING, e.currentState)
        e.onSignaled(listOf(sig(BuiltInAnimations.WALK)))
        assertEquals(AoState.WALKING, e.currentState)
    }
}
