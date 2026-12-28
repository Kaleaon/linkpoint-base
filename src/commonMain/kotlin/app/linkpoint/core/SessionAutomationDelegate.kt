@file:Suppress(
    "ktlint:standard:max-line-length",
    "ComplexCondition",
    "CyclomaticComplexMethod",
    "LargeClass",
    "LongMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
    "MagicNumber",
    "MaxLineLength",
    "NestedBlockDepth",
    "ReturnCount",
    "SwallowedException",
    "TooGenericExceptionCaught",
    "TooManyFunctions",
    "WildcardImport",
)

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.cmdline.CmdLine
import app.linkpoint.core.cmdline.CmdLineResult
import app.linkpoint.core.cmdline.CmdLineSettings
import app.linkpoint.core.filter.FilterLogEntry
import app.linkpoint.core.filter.MessageHaystack
import app.linkpoint.core.filter.MessageRule
import app.linkpoint.core.filter.MessageRuleEngine
import app.linkpoint.core.filter.MessageSourceType
import app.linkpoint.core.filter.OmnifilterImportResult
import app.linkpoint.core.filter.OmnifilterNotecard
import app.linkpoint.core.filter.OmnifilterRuleSet
import app.linkpoint.core.filter.OmnifilterSettings
import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.macro.EnforcementDecision
import app.linkpoint.core.macro.MacroEnforcement
import app.linkpoint.core.macro.MacroRunResult
import app.linkpoint.core.macro.MacroSettings
import app.linkpoint.core.macro.MacroSource
import app.linkpoint.core.mode.CameraOffset
import app.linkpoint.core.model.ChatEntry
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.model.GroupNotice
import app.linkpoint.core.model.NearbyAvatar
import app.linkpoint.core.model.PendingOffer
import app.linkpoint.core.net.Messages
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.Vec3
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class SessionAutomationDelegate(
    private val ctx: SessionContext,
) {
    fun updateMacroSettings(settings: MacroSettings) {
        with(ctx) {
            _macroSettings.value = settings
        }
    }

    fun setMacroEnforcement(enforcement: MacroEnforcement) {
        with(ctx) {
            macroEnforcement = enforcement
        }
    }

    suspend fun runMacro(
        text: String,
        source: MacroSource = MacroSource.CONSOLE,
    ): MacroRunResult =
        with(ctx) {
            macros.executeText(text, source, macroActions, _macroSettings.value, macroEnforcement)
        }

    suspend fun runMacroCommand(
        line: String,
        source: MacroSource,
    ): MacroRunResult {
        return with(ctx) {
            val settings = _macroSettings.value
            val prefix = if (source == MacroSource.LSL) settings.lslCommandPrefix else settings.commandPrefix
            val body = line.trim().removePrefix(prefix).trim()
            return macros.executeText(body, source, macroActions, settings, macroEnforcement)
        }
    }

    fun updateOmnifilterSettings(settings: OmnifilterSettings) {
        with(ctx) {
            _omnifilterSettings.value = settings
        }
    }

    fun loadOmnifilterSettings(text: String?) {
        with(ctx) {
            _omnifilterSettings.value = if (text == null) OmnifilterSettings.DEFAULT else OmnifilterSettings.parse(text)
        }
    }

    fun omnifilterSettingsText(): String =
        with(ctx) {
            _omnifilterSettings.value.serialize()
        }

    fun importOmnifilterRuleSet(
        name: String,
        body: String,
    ): OmnifilterImportResult {
        return with(ctx) {
            val parsed =
                OmnifilterNotecard.parse(body)
                    ?: return OmnifilterImportResult.Rejected("Not an Omnifilter notecard (bad header or version)")
            if (_omnifilterSettings.value.ruleSets.any { it.name == name }) {
                return OmnifilterImportResult.Rejected("A rule set named '$name' already exists")
            }
            val set = OmnifilterRuleSet(name, parsed.rules)
            updateOmnifilterSettings(_omnifilterSettings.value.withRuleSet(set))
            return OmnifilterImportResult.Imported(set)
        }
    }

    fun exportOmnifilterRuleSet(name: String): String? =
        with(ctx) {
            _omnifilterSettings.value.ruleSets
                .firstOrNull { it.name == name }
                ?.let { OmnifilterNotecard.serialize(it) }
        }

    fun clearFilterLog() {
        with(ctx) {
            _filterLog.value = emptyList()
        }
    }

    internal fun matchingRule(haystack: MessageHaystack): MessageRule? {
        return with(ctx) {
            val settings = _omnifilterSettings.value
            if (!settings.enabled) return null
            return MessageRuleEngine.match(settings.selectedRules(), haystack)
        }
    }

    internal fun logFilter(
        ruleName: String,
        action: String,
    ) {
        with(ctx) {
            _filterLog.update { (it + FilterLogEntry(clock(), ruleName, action)).takeLast(200) }
        }
    }

    internal fun omnifilterReplyAllowed(rule: MessageRule): Boolean {
        return with(ctx) {
            return when (val decision = macroEnforcement.check("omnifilter-reply")) {
                EnforcementDecision.Allow -> true
                is EnforcementDecision.Deny -> {
                    logFilter(rule.name, "Reply blocked by enforcement: ${decision.reason}")
                    false
                }
            }
        }
    }

    internal fun filterInboundChat(
        entry: ChatEntry,
        haystack: MessageHaystack,
    ): ChatEntry? {
        return with(ctx) {
            val rule = matchingRule(haystack) ?: return entry
            return if (rule.chatReplace.isEmpty()) {
                logFilter(rule.name, "Dropped ${haystack.type} from ${haystack.sender}")
                null
            } else {
                logFilter(rule.name, "Replaced ${haystack.type} from ${haystack.sender}")
                entry.copy(text = "Omnifilter Replacement: [${rule.chatReplace}]")
            }
        }
    }

    internal fun scheduleAutoAnswer(
        rule: MessageRule,
        actionDescription: String,
        answer: () -> Unit,
    ) {
        with(ctx) {
            logFilter(rule.name, actionDescription)
            if (rule.replyDelayMs <= 0) {
                answer()
            } else {
                scope.launch {
                    delay(rule.replyDelayMs.toLong())
                    if (_state.value == ConnectionState.CONNECTED) runCatching { answer() }
                }
            }
        }
    }

    internal fun maybeAutoAnswerOffer(
        offer: PendingOffer,
        haystack: MessageHaystack,
    ): Boolean {
        return with(ctx) {
            val rule = matchingRule(haystack) ?: return false
            val reply = rule.buttonReply
            if (reply.isBlank()) return false
            val accept =
                when {
                    reply.equals("Accept", ignoreCase = true) -> true
                    reply.equals("Decline", ignoreCase = true) -> false
                    else -> return false
                }
            if (!omnifilterReplyAllowed(rule)) return false
            scheduleAutoAnswer(
                rule,
                "Auto-answered ${haystack.type} from ${haystack.sender}: ${if (accept) "Accept" else "Decline"}",
            ) {
                if (accept) social.acceptOffer(offer) else social.declineOffer(offer)
            }
            return true
        }
    }

    internal fun maybeAutoAnswerScriptDialog(offer: PendingOffer.ScriptDialog): Boolean {
        return with(ctx) {
            val haystack =
                MessageHaystack.forDialog(
                    offer.fromName,
                    offer.text,
                    offer.buttons,
                    _region.value?.name,
                    offer.ownerId,
                )
            val rule = matchingRule(haystack) ?: return false
            if (offer.buttons.isEmpty()) {
                if (!omnifilterReplyAllowed(rule)) return false
                val reply = if (rule.textBoxReply.isEmpty()) "true" else rule.textBoxReply
                scheduleAutoAnswer(
                    rule,
                    "Auto-answered textbox dialog from ${offer.fromName} on channel ${offer.chatChannel}",
                ) {
                    social.sendChat(reply, chatType = 1, channel = offer.chatChannel)
                }
                return true
            }
            val label = rule.buttonReply
            if (label.isBlank()) return false
            val index =
                offer.buttons
                    .indexOfFirst { it == label }
                    .takeIf { it >= 0 }
                    ?: offer.buttons.indexOfFirst { it.equals(label, ignoreCase = true) }
            if (index < 0) {
                logFilter(rule.name, "No button '$label' on dialog from ${offer.fromName}; dialog shown")
                return false
            }
            if (!omnifilterReplyAllowed(rule)) return false
            scheduleAutoAnswer(rule, "Auto-answered dialog from ${offer.fromName} with '$label'") {
                social.respondToScriptDialog(offer, index)
            }
            return true
        }
    }

    internal fun maybeAutoAnswerLoadUrl(haystack: MessageHaystack): Boolean {
        return with(ctx) {
            val rule = matchingRule(haystack) ?: return false
            logFilter(rule.name, "Suppressed LoadURL offer from ${haystack.sender}")
            return true
        }
    }

    internal fun maybeAutoAnswerGroupNotice(
        notice: GroupNotice,
        senderName: String,
    ) {
        with(ctx) {
            if (notice.attachment == null) return
            val haystack =
                MessageHaystack(
                    senderName,
                    notice.subject,
                    _region.value?.name,
                    notice.groupId,
                    MessageSourceType.NOTICE,
                )
            val rule = matchingRule(haystack) ?: return
            val accept =
                when {
                    rule.buttonReply.equals("Accept", ignoreCase = true) -> true
                    rule.buttonReply.equals("Decline", ignoreCase = true) -> false
                    else -> return
                }
            if (!omnifilterReplyAllowed(rule)) return
            scheduleAutoAnswer(
                rule,
                "Auto-answered group notice attachment from $senderName: ${if (accept) "Accept" else "Decline"}",
            ) {
                social.respondToGroupNoticeAttachment(notice, accept)
            }
        }
    }

    fun updateCmdLineSettings(settings: CmdLineSettings) {
        with(ctx) {
            _cmdLineSettings.value = settings
        }
    }

    fun loadCmdLineSettings(text: String?) {
        with(ctx) {
            _cmdLineSettings.value = if (text == null) CmdLineSettings.DEFAULT else CmdLineSettings.parse(text)
        }
    }

    fun cmdLineSettingsText(): String =
        with(ctx) {
            _cmdLineSettings.value.serialize()
        }

    fun drawDistanceMeters(): Float =
        with(ctx) {
            drawDistanceOverrideMeters
                ?: _viewerMode.value.defaults.drawDistanceMeters
        }

    fun setDrawDistance(meters: Float): Float {
        return with(ctx) {
            val clamped = meters.coerceIn(16f, 1024f)
            drawDistanceOverrideMeters = clamped
            if (_state.value == ConnectionState.CONNECTED) connection.sendAgentUpdate()
            return clamped
        }
    }

    fun bandwidthKbps(): Int =
        with(ctx) {
            bandwidthKbps
        }

    fun setBandwidthKbps(kbps: Int): Int {
        return with(ctx) {
            val clamped = kbps.coerceIn(50, 3000)
            bandwidthKbps = clamped
            if (_state.value == ConnectionState.CONNECTED) {
                circuit?.send(Messages.agentThrottle(agentId, sessionId, login!!.circuitCode, throttleList()))
            }
            return clamped
        }
    }

    fun clearChat() {
        with(ctx) {
            _chat.value = emptyList()
        }
    }

    internal fun throttleList(): List<Float> {
        return with(ctx) {
            val factor = (bandwidthKbps * 1024f) / Messages.DEFAULT_THROTTLE.sum()
            return Messages.DEFAULT_THROTTLE.map { it * factor }
        }
    }

    internal fun currentPosition(): Vec3? =
        with(ctx) {
            _region.value?.position?.let { Vec3(it[0], it[1], it[2]) }
        }

    internal fun currentRegionName(): String? =
        with(ctx) {
            _region.value?.name
        }

    internal fun findNearbyByPartialName(partial: String): NearbyAvatar? {
        return with(ctx) {
            if (partial.isBlank()) return null
            return _nearby.value.firstOrNull { it.name?.contains(partial, ignoreCase = true) == true }
        }
    }

    internal suspend fun teleportHere(
        x: Float,
        y: Float,
        z: Float,
        successReport: String,
    ): CmdLineResult {
        return with(ctx) {
            val region = currentRegionName() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_UNKNOWN_REGION))
            return runCatching { connection.teleport(region, x, y, z) }.fold(
                onSuccess = { CmdLineResult.Consumed(successReport) },
                onFailure = {
                    CmdLineResult.Consumed(
                        t(
                            StringKeys.SESSION_TELEPORT_FAILED,
                            mapOf(
                                "reason" to (it.message ?: ""),
                            ),
                        ),
                    )
                },
            )
        }
    }

    suspend fun sendChatLine(
        text: String,
        chatType: Int = 1,
        channel: Int = 0,
    ): Boolean {
        return with(ctx) {
            if (channel != 0) {
                social.sendChat(text, chatType, channel)
                return false
            }
            return when (val result = runChatCommand(text)) {
                is CmdLineResult.Consumed -> {
                    system(result.report)
                    true
                }
                CmdLineResult.NotACommand, CmdLineResult.Disabled -> {
                    social.sendChat(text, chatType, channel)
                    false
                }
            }
        }
    }

    suspend fun runChatCommand(line: String): CmdLineResult {
        return with(ctx) {
            val settings = _cmdLineSettings.value
            if (!settings.enabled) return CmdLineResult.Disabled
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return CmdLineResult.NotACommand
            val word = CmdLine.firstWord(trimmed)
            val command = settings.commandForWord(word) ?: return CmdLineResult.NotACommand
            val args = CmdLine.argsAfter(trimmed)
            val connected = _state.value == ConnectionState.CONNECTED

            fun notConnected(): CmdLineResult = CmdLineResult.Consumed(t(StringKeys.CMD_NOT_CONNECTED))
            return when (command) {
                CmdLine.Command.TELEPORT_POSITION -> {
                    if (!connected) return notConnected()
                    val pos = currentPosition() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_UNKNOWN_POSITION))
                    val parsed =
                        CmdLine.parsePosition(args)
                            ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_TP_POS, mapOf("word" to word)))
                    val z = if (parsed.third.isNaN()) pos.z else parsed.third
                    teleportHere(
                        parsed.first,
                        parsed.second,
                        z,
                        t(
                            StringKeys.CMD_TELEPORTING_TO_COORDS,
                            mapOf(
                                "region" to (currentRegionName() ?: ""),
                                "x" to parsed.first.toString(),
                                "y" to parsed.second.toString(),
                                "z" to z.toString(),
                            ),
                        ),
                    )
                }
                CmdLine.Command.TELEPORT_HEIGHT -> {
                    if (!connected) return notConnected()
                    val pos = currentPosition() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_UNKNOWN_POSITION))
                    val z =
                        args.toFloatOrNull()
                            ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_TP_HEIGHT, mapOf("word" to word)))
                    teleportHere(pos.x, pos.y, z, t(StringKeys.CMD_TELEPORTING_TO_HEIGHT, mapOf("z" to z.toString())))
                }
                CmdLine.Command.TELEPORT_GROUND -> {
                    if (!connected) return notConnected()
                    val pos = currentPosition() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_UNKNOWN_POSITION))
                    val ground =
                        heightmap.at(pos.x, pos.y)
                            ?: return CmdLineResult.Consumed(t(StringKeys.CMD_GROUND_HEIGHT_UNKNOWN))
                    teleportHere(
                        pos.x,
                        pos.y,
                        ground,
                        t(
                            StringKeys.CMD_TELEPORTING_TO_GROUND,
                            mapOf(
                                "z" to ground.toString(),
                            ),
                        ),
                    )
                }
                CmdLine.Command.TELEPORT_HOME -> {
                    if (!connected) return notConnected()
                    runCatching { connection.teleportHome() }.fold(
                        onSuccess = { CmdLineResult.Consumed(t(StringKeys.CMD_TELEPORTING_HOME)) },
                        onFailure = {
                            CmdLineResult.Consumed(
                                t(
                                    StringKeys.SESSION_TELEPORT_FAILED,
                                    mapOf(
                                        "reason" to (it.message ?: ""),
                                    ),
                                ),
                            )
                        },
                    )
                }
                CmdLine.Command.TELEPORT_REGION -> {
                    if (!connected) return notConnected()
                    if (args.isBlank()) {
                        return CmdLineResult.Consumed(
                            t(StringKeys.CMD_USAGE_TP_REGION, mapOf("word" to word)),
                        )
                    }
                    runCatching { connection.teleport(args) }.fold(
                        onSuccess = {
                            CmdLineResult.Consumed(
                                t(StringKeys.CMD_TELEPORTING_TO_REGION, mapOf("region" to args)),
                            )
                        },
                        onFailure = {
                            CmdLineResult.Consumed(
                                t(
                                    StringKeys.SESSION_TELEPORT_FAILED,
                                    mapOf(
                                        "reason" to (it.message ?: ""),
                                    ),
                                ),
                            )
                        },
                    )
                }
                CmdLine.Command.DRAW_DISTANCE -> {
                    if (args.isBlank()) {
                        return CmdLineResult.Consumed(
                            t(
                                StringKeys.CMD_DRAW_DISTANCE,
                                mapOf(
                                    "meters" to drawDistanceMeters().toString(),
                                ),
                            ),
                        )
                    }
                    val value =
                        args.toFloatOrNull()
                            ?: return CmdLineResult.Consumed(
                                t(StringKeys.CMD_USAGE_DRAW_DISTANCE, mapOf("word" to word)),
                            )
                    val target =
                        if (args.startsWith("+") ||
                            args.startsWith("-")
                        ) {
                            drawDistanceMeters() + value
                        } else {
                            value
                        }
                    CmdLineResult.Consumed(
                        t(
                            StringKeys.CMD_DRAW_DISTANCE,
                            mapOf(
                                "meters" to setDrawDistance(target).toString(),
                            ),
                        ),
                    )
                }
                CmdLine.Command.UUID_TO_NAME -> {
                    if (!connected) return notConnected()
                    val id =
                        runCatching { Uuid.fromString(args) }.getOrNull()
                            ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_UUID, mapOf("word" to word)))
                    val name =
                        social
                            .resolveNames(listOf(id))[id]
                            ?.let { "${it.firstName} ${it.lastName}".trim() }
                            ?.takeIf { it.isNotEmpty() }
                    CmdLineResult.Consumed(name ?: t(StringKeys.CMD_NO_NAME_FOR_ID, mapOf("id" to id.toString())))
                }
                CmdLine.Command.OFFER_TELEPORT -> {
                    if (!connected) return notConnected()
                    val target =
                        findNearbyByPartialName(args) ?: return CmdLineResult.Consumed(
                            if (args.isBlank()) {
                                t(StringKeys.CMD_USAGE_PARTIAL_NAME, mapOf("word" to word))
                            } else {
                                t(StringKeys.CMD_NO_ONE_NEARBY, mapOf("name" to args))
                            },
                        )
                    runCatching { social.offerTeleportInternal(target.id, "Join me", report = false) }.fold(
                        onSuccess = {
                            CmdLineResult.Consumed(
                                t(
                                    StringKeys.CMD_TELEPORT_OFFER_SENT_TO,
                                    mapOf(
                                        "target" to (target.name ?: target.id.toString()),
                                    ),
                                ),
                            )
                        },
                        onFailure = {
                            CmdLineResult.Consumed(
                                t(
                                    StringKeys.CMD_TELEPORT_OFFER_FAILED,
                                    mapOf(
                                        "reason" to (it.message ?: ""),
                                    ),
                                ),
                            )
                        },
                    )
                }
                CmdLine.Command.CALC -> {
                    val value =
                        CmdLine.evaluateCalc(args)
                            ?: return CmdLineResult.Consumed(t(StringKeys.CMD_CANNOT_CALCULATE, mapOf("expr" to args)))
                    CmdLineResult.Consumed(
                        t(
                            StringKeys.CMD_CALC_RESULT,
                            mapOf(
                                "expr" to args,
                                "value" to CmdLine.formatNumber(value),
                            ),
                        ),
                    )
                }
                CmdLine.Command.CAMERA_COPY -> {
                    val state = _cameraState.value
                    CmdLineResult.Consumed(
                        CmdLine.formatCameraSpec(
                            Triple(state.position.x, state.position.y, state.position.z),
                            Triple(state.focus.x, state.focus.y, state.focus.z),
                            state.rollRadians(),
                        ),
                    )
                }
                CmdLine.Command.CAMERA_PASTE -> {
                    val spec =
                        CmdLine.parseCameraSpec(args)
                            ?: return CmdLineResult.Consumed(
                                t(StringKeys.CMD_USAGE_CAMERA_PASTE, mapOf("word" to word)),
                            )
                    val avatarPos =
                        currentPosition() ?: return CmdLineResult.Consumed(t(StringKeys.CMD_UNKNOWN_POSITION))
                    // Invert U-61's resolve: focus offset = yaw^-1 * (focus - avatar),
                    // camera offset = yaw^-1 * (position - focus), at zoom 1 / scale 1.
                    // Roll is applied onto the resolved preset (U-66, D66.15 —
                    // the D65.9 "recorded, not applied" note is superseded:
                    // the preset carries no roll, the live state does).
                    val inverse = Quat.aroundZ(bodyYaw).inversed()
                    val focusVec = Vec3(spec.focus.first, spec.focus.second, spec.focus.third)
                    val positionVec = Vec3(spec.position.first, spec.position.second, spec.position.third)
                    val focusOffset = inverse.rotate(focusVec - avatarPos)
                    val cameraOffset = inverse.rotate(positionVec - focusVec)
                    val preset =
                        app.linkpoint.core.scene.CameraPreset(
                            name = "CmdLine",
                            cameraOffset = CameraOffset(cameraOffset.x, cameraOffset.y, cameraOffset.z),
                            focusOffset = CameraOffset(focusOffset.x, focusOffset.y, focusOffset.z),
                            fovRadians = _cameraState.value.fovRadians,
                            offsetScale = 1f,
                            zoomFraction = 1f,
                        )
                    areaSearch.saveCameraPreset(preset)
                    areaSearch.applyCameraPreset("CmdLine")
                    if (spec.roll != 0f) _cameraState.value = _cameraState.value.withRoll(spec.roll)
                    CmdLineResult.Consumed(t(StringKeys.CMD_CAMERA_SET, mapOf("spec" to args)))
                }
                CmdLine.Command.DICE -> {
                    val (dice, faces) =
                        CmdLine.parseDice(args)
                            ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_DICE, mapOf("word" to word)))
                    val rolls =
                        List(dice) {
                            kotlin.random.Random.Default
                                .nextInt(1, faces + 1)
                        }
                    CmdLineResult.Consumed(
                        t(
                            StringKeys.CMD_ROLLED_DICE,
                            mapOf(
                                "dice" to dice.toString(),
                                "faces" to faces.toString(),
                                "rolls" to rolls.joinToString(" + "),
                                "total" to rolls.sum().toString(),
                            ),
                        ),
                    )
                }
                CmdLine.Command.BANDWIDTH -> {
                    if (args.isBlank()) {
                        return CmdLineResult.Consumed(
                            t(
                                StringKeys.CMD_BANDWIDTH,
                                mapOf(
                                    "kbps" to bandwidthKbps().toString(),
                                ),
                            ),
                        )
                    }
                    val kbps =
                        args.toIntOrNull()
                            ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_BANDWIDTH, mapOf("word" to word)))
                    CmdLineResult.Consumed(
                        t(StringKeys.CMD_BANDWIDTH, mapOf("kbps" to setBandwidthKbps(kbps).toString())),
                    )
                }
                CmdLine.Command.ANIMATION_OVERRIDE -> {
                    when (args.lowercase()) {
                        "on" -> {
                            areaSearch.setAnimationOverrideEnabled(true)
                            CmdLineResult.Consumed(t(StringKeys.CMD_AO_ON))
                        }
                        "off" -> {
                            areaSearch.setAnimationOverrideEnabled(false)
                            CmdLineResult.Consumed(t(StringKeys.CMD_AO_OFF))
                        }
                        "sit" -> CmdLineResult.Consumed(t(StringKeys.CMD_AO_SIT_UNAVAILABLE))
                        else -> CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_AO, mapOf("word" to word)))
                    }
                }
                CmdLine.Command.CLEAR_CHAT -> {
                    clearChat()
                    CmdLineResult.Consumed(t(StringKeys.CMD_CHAT_CLEARED))
                }
                CmdLine.Command.TELEPORT_TO_CAMERA -> {
                    if (!connected) return notConnected()
                    val cam = _cameraState.value.position
                    teleportHere(
                        cam.x,
                        cam.y,
                        cam.z,
                        t(
                            StringKeys.CMD_TELEPORTING_TO_CAMERA,
                            mapOf("x" to cam.x.toString(), "y" to cam.y.toString(), "z" to cam.z.toString()),
                        ),
                    )
                }
                CmdLine.Command.TELEPORT_TO_PERSON -> {
                    if (!connected) return notConnected()
                    val target =
                        findNearbyByPartialName(args) ?: return CmdLineResult.Consumed(
                            if (args.isBlank()) {
                                t(StringKeys.CMD_USAGE_PARTIAL_NAME, mapOf("word" to word))
                            } else {
                                t(StringKeys.CMD_NO_ONE_NEARBY, mapOf("name" to args))
                            },
                        )
                    teleportHere(
                        target.x.toFloat(),
                        target.y.toFloat(),
                        target.z.toFloat(),
                        t(
                            StringKeys.CMD_TELEPORTING_TO_PERSON,
                            mapOf("target" to (target.name ?: target.id.toString())),
                        ),
                    )
                }
                CmdLine.Command.TOUCH -> {
                    if (!connected) return notConnected()
                    val id =
                        runCatching { Uuid.fromString(args) }.getOrNull()
                            ?: return CmdLineResult.Consumed(t(StringKeys.CMD_USAGE_UUID, mapOf("word" to word)))
                    val obj =
                        scene.findByFullId(id)
                            ?: return CmdLineResult.Consumed(
                                t(StringKeys.CMD_NO_OBJECT_IN_VIEW, mapOf("id" to id.toString())),
                            )
                    runCatching { areaSearch.touchObject(obj.localId) }.fold(
                        onSuccess = { CmdLineResult.Consumed(t(StringKeys.CMD_TOUCHED, mapOf("id" to id.toString()))) },
                        onFailure = {
                            CmdLineResult.Consumed(
                                t(
                                    StringKeys.CMD_TOUCH_FAILED,
                                    mapOf(
                                        "reason" to (it.message ?: ""),
                                    ),
                                ),
                            )
                        },
                    )
                }
                CmdLine.Command.SIT_ON -> {
                    if (!connected) return notConnected()
                    runCatching { connection.sitOnGround() }.fold(
                        onSuccess = { CmdLineResult.Consumed(t(StringKeys.CMD_SITTING_ON_GROUND)) },
                        onFailure = {
                            CmdLineResult.Consumed(
                                t(
                                    StringKeys.CMD_SIT_FAILED,
                                    mapOf(
                                        "reason" to (it.message ?: ""),
                                    ),
                                ),
                            )
                        },
                    )
                }
                CmdLine.Command.STAND_UP -> {
                    if (!connected) return notConnected()
                    runCatching { connection.standUp() }.fold(
                        onSuccess = { CmdLineResult.Consumed(t(StringKeys.CMD_STANDING_UP)) },
                        onFailure = {
                            CmdLineResult.Consumed(
                                t(
                                    StringKeys.CMD_STAND_FAILED,
                                    mapOf(
                                        "reason" to (it.message ?: ""),
                                    ),
                                ),
                            )
                        },
                    )
                }
            }
        }
    }
}
