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
import app.linkpoint.core.model.BuyObjectResult
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.model.EstateCovenantInfo
import app.linkpoint.core.model.ObjectPayPriceInfo
import app.linkpoint.core.money.LindeXUrls
import app.linkpoint.core.money.MoneyTransactionType
import app.linkpoint.core.money.TransactionFlags
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.render.RenderDecision
import app.linkpoint.core.render.RenderDecisionInputs
import app.linkpoint.core.render.RenderExceptions
import app.linkpoint.core.render.RenderInfoEntry
import app.linkpoint.core.render.RenderSettings
import app.linkpoint.core.render.VisualMuteSettings
import app.linkpoint.core.render.computeTooSlow
import app.linkpoint.core.render.decideRender
import app.linkpoint.core.render.isTooComplex
import app.linkpoint.core.scene.AnimeshSettings
import app.linkpoint.core.scene.JointPose
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class SessionEconomyRenderDelegate(
    private val ctx: SessionContext,
) {
    fun refreshBalance() {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.moneyBalanceRequest(agentId, sessionId))
        }
    }

    fun payResident(
        residentId: Uuid,
        amount: Int,
        description: String = "",
    ) = with(ctx) {
        transferMoney(residentId, amount, MoneyTransactionType.GIFT.code, TransactionFlags.NONE, description)
    }

    fun payGroup(
        groupId: Uuid,
        amount: Int,
        description: String = "",
    ) = with(ctx) {
        transferMoney(groupId, amount, MoneyTransactionType.GIFT.code, TransactionFlags.DEST_GROUP, description)
    }

    fun payObject(
        objectId: Uuid,
        amount: Int,
        objectName: String,
    ) = with(ctx) {
        transferMoney(objectId, amount, MoneyTransactionType.PAY_OBJECT.code, TransactionFlags.NONE, objectName)
    }

    fun transferMoney(
        destId: Uuid,
        amount: Int,
        transactionType: Int,
        flags: Int,
        description: String,
    ) {
        with(ctx) {
            requireConnected()
            require(amount > 0) { "Payment amount must be positive, was $amount" }
            require(destId != Uuid.ZERO) { "Payment destination must not be the null id" }
            circuit!!.send(
                Messages.moneyTransferRequest(agentId, sessionId, destId, amount, transactionType, flags, description),
            )
        }
    }

    /** Returns the most recently received PayPriceReply for [objectId], if cached. */
    fun cachedObjectPayPrice(objectId: Uuid): ObjectPayPriceInfo? = ctx.objectPayPrices[objectId]

    /** Fires a non-blocking RequestPayPrice (Low 161) to populate [cachedObjectPayPrice]. */
    fun requestObjectPayPriceAsync(objectId: Uuid): Boolean {
        with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return false
            val activeCircuit = circuit ?: return false
            activeCircuit.send(Messages.requestPayPrice(objectId))
            return true
        }
    }

    /**
     * Sends RequestPayPrice (Low 161) and awaits PayPriceReply (Low 162) up to
     * [timeoutMs], caching and returning the result (or null on timeout).
     */
    suspend fun requestObjectPayPrice(
        objectId: Uuid,
        timeoutMs: Long = 5_000L,
    ): ObjectPayPriceInfo? =
        with(ctx) {
            requireConnected()
            val waiter = CompletableDeferred<ObjectPayPriceInfo>()
            payPriceWaits[objectId]?.cancel()
            payPriceWaits[objectId] = waiter
            circuit!!.send(Messages.requestPayPrice(objectId))
            try {
                withTimeoutOrNull(timeoutMs) { waiter.await() }
            } finally {
                if (payPriceWaits[objectId] === waiter) payPriceWaits.remove(objectId)
            }
        }

    /**
     * Single-shot in-world object purchase (`ObjectBuy`, Low 102).
     *
     * Money safety: validates connection, `localId > 0`, `saleType in 1..3`,
     * `salePrice >= 0`, and known L$ balance before sending any UDP bytes,
     * never retries automatically on timeout or reconnect, and triggers
     * [refreshBalance] after transmitting.
     */
    suspend fun buyObjectAsync(
        localId: Long,
        saleType: Int,
        salePrice: Int,
        categoryId: Uuid? = null,
    ): BuyObjectResult =
        with(ctx) {
            val activeCircuit = circuit
            if (_state.value != ConnectionState.CONNECTED || activeCircuit == null) {
                return@with BuyObjectResult.Disconnected
            }
            if (localId <= 0L) {
                return@with BuyObjectResult.InvalidSale("Object local ID must be positive.")
            }
            if (saleType !in 1..3 || salePrice < 0) {
                return@with BuyObjectResult.InvalidSale("Object is not validly listed for sale.")
            }
            val knownBalance = _balance.value
            if (salePrice > 0 && knownBalance != null && knownBalance < salePrice) {
                return@with BuyObjectResult.InsufficientBalance(balance = knownBalance, price = salePrice)
            }
            val destFolderId = resolveBuyDestinationFolder(localId, saleType, categoryId)
            activeCircuit.send(
                Messages.objectBuy(
                    agentId = agentId,
                    sessionId = sessionId,
                    localId = localId,
                    saleType = saleType,
                    salePrice = salePrice,
                    categoryId = destFolderId,
                ),
            )
            refreshBalance()
            BuyObjectResult.Sent(destinationFolderId = destFolderId)
        }

    private fun receivedItemsOrObjectsFolderId(): Uuid {
        val inv = ctx._inventory.value
        inv.folders.values
            .firstOrNull { it.typeDefault == FOLDER_TYPE_RECEIVED_ITEMS }
            ?.let { return it.id }
        inv.folders.values
            .firstOrNull { it.typeDefault == FOLDER_TYPE_OBJECTS }
            ?.let { return it.id }
        return inv.rootId ?: Uuid.ZERO
    }

    private suspend fun resolveBuyDestinationFolder(
        localId: Long,
        saleType: Int,
        explicitCategoryId: Uuid?,
    ): Uuid {
        if (explicitCategoryId != null && explicitCategoryId != Uuid.ZERO) {
            return explicitCategoryId
        }
        val baseFolder = receivedItemsOrObjectsFolderId()
        if (saleType == SALE_TYPE_CONTENTS) {
            if (baseFolder == Uuid.ZERO) return Uuid.ZERO
            val objectName = resolveObjectNameForPurchase(localId)
            return try {
                ctx.inventoryDelegate.createInventoryFolder(baseFolder, objectName)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                baseFolder
            }
        }
        return ctx._inventory.value.folders.values
            .firstOrNull { it.typeDefault == FOLDER_TYPE_OBJECTS }
            ?.id ?: baseFolder
    }

    private fun resolveObjectNameForPurchase(localId: Long): String {
        val fullId = ctx.scene.get(localId)?.fullId
        val propName =
            fullId?.let { id ->
                ctx._objectProperties.value[id]
                    ?.name
                    ?.takeIf { it.isNotBlank() }
                    ?: ctx.propertiesStore
                        .get(id)
                        ?.name
                        ?.takeIf { it.isNotBlank() }
            }
        return propName ?: "Object"
    }

    // ---- Parcel Land Transaction & Estate Covenant Verbs --------------------------------------------

    fun buyParcel(
        localId: Int,
        forGroup: Boolean,
        groupId: Uuid?,
        removeContribution: Boolean,
        parcelArea: Int,
        parcelPrice: Int,
    ): Boolean =
        with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return false
            val c = circuit ?: return false
            if (forGroup && (groupId == null || groupId == Uuid.ZERO)) return false
            val targetGroupId = if (forGroup) (groupId ?: Uuid.ZERO) else Uuid.ZERO
            c.send(
                Messages.parcelBuy(
                    agentId = agentId,
                    sessionId = sessionId,
                    groupId = targetGroupId,
                    isGroupOwned = forGroup,
                    removeContribution = removeContribution,
                    localId = localId,
                    final = true,
                    price = parcelPrice.coerceAtLeast(0),
                    area = parcelArea.coerceAtLeast(0),
                ),
            )
            true
        }

    fun buyParcelPass(localId: Int): Boolean =
        with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return false
            val c = circuit ?: return false
            if (localId < 0) return false
            val currentParcel = _parcel.value
            if (currentParcel != null && currentParcel.localId == localId) {
                if (!currentParcel.canBuyPass) return false
                val currentBalance = _balance.value ?: return false
                if (currentBalance < currentParcel.passPrice) return false
            }
            c.send(Messages.parcelBuyPass(agentId, sessionId, localId))
            c.send(Messages.moneyBalanceRequest(agentId, sessionId))
            true
        }

    fun deedParcelToGroup(
        localId: Int,
        groupId: Uuid,
        @Suppress("UNUSED_PARAMETER") contributeWithDeed: Boolean,
    ): Boolean =
        with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return false
            val c = circuit ?: return false
            if (groupId == Uuid.ZERO) return false
            c.send(
                Messages.parcelDeedToGroup(
                    agentId = agentId,
                    sessionId = sessionId,
                    groupId = groupId,
                    localId = localId,
                ),
            )
            true
        }

    fun abandonParcel(localId: Int): Boolean =
        with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return false
            val c = circuit ?: return false
            c.send(
                Messages.parcelRelease(
                    agentId = agentId,
                    sessionId = sessionId,
                    localId = localId,
                ),
            )
            true
        }

    suspend fun requestEstateCovenant(timeoutMs: Long = 8_000L): EstateCovenantInfo? =
        with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return null
            val c = circuit ?: return null
            val seq = estateCovenantSequence++
            val waiter = CompletableDeferred<EstateCovenantInfo>()
            estateCovenantWaits[seq] = waiter
            c.send(Messages.estateCovenantRequest(agentId, sessionId))
            try {
                withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) { waiter.await() }
            } catch (ce: CancellationException) {
                if (!currentCoroutineContext().isActive) throw ce
                null
            } finally {
                if (estateCovenantWaits[seq] === waiter) {
                    estateCovenantWaits.remove(seq)
                }
            }
        }

    internal fun onEstateCovenantReply(reply: Incoming.EstateCovenantReply) {
        with(ctx) {
            val info =
                EstateCovenantInfo(
                    covenantId = reply.covenantId,
                    covenantTimestamp = reply.covenantTimestamp,
                    estateName = reply.estateName,
                    estateOwnerId = reply.estateOwnerId,
                    covenantText = "",
                    estateOwnerName = nameStore.nameOf(reply.estateOwnerId),
                )
            for ((seq, _) in estateCovenantWaits.entriesSnapshot()) {
                estateCovenantWaits.remove(seq)?.complete(info)
            }
        }
    }

    fun buyCurrencyUrl(
        gridLoginUrl: String? = null,
        gridKey: String? = null,
        configuredUrl: String? = null,
    ): String? =
        LindeXUrls.buyCurrencyUrl(
            gridLoginUrl = gridLoginUrl,
            gridKey = gridKey,
            configuredUrl = configuredUrl,
        )

    fun transactionHistoryUrl(
        gridLoginUrl: String? = null,
        gridKey: String? = null,
        configuredUrl: String? = null,
    ): String? =
        LindeXUrls.transactionHistoryUrl(
            gridLoginUrl = gridLoginUrl,
            gridKey = gridKey,
            configuredUrl = configuredUrl,
        )

    companion object {
        private const val FOLDER_TYPE_OBJECTS = 6
        private const val FOLDER_TYPE_RECEIVED_ITEMS = 50
        private const val SALE_TYPE_CONTENTS = 3
    }

    fun setRenderSettings(settings: RenderSettings) {
        with(ctx) {
            _renderSettings.value = settings
        }
    }

    fun setAvatarRenderSetting(
        id: Uuid,
        setting: VisualMuteSettings,
    ) {
        with(ctx) {
            _renderExceptions.value = _renderExceptions.value.with(id, setting)
        }
    }

    fun clearAvatarRenderSetting(id: Uuid) {
        with(ctx) {
            _renderExceptions.value = _renderExceptions.value.without(id)
        }
    }

    fun loadRenderExceptions(text: String?) {
        with(ctx) {
            _renderExceptions.value = RenderExceptions.parse(text)
        }
    }

    fun renderExceptionsText(): String =
        with(ctx) {
            _renderExceptions.value.serialize()
        }

    fun setAvatarRenderTime(
        id: Uuid,
        ms: Float?,
    ) {
        with(ctx) {
            if (ms == null) avatarRenderTimes.remove(id) else avatarRenderTimes[id] = ms
        }
    }

    fun complexityFor(id: Uuid): Long? =
        with(ctx) {
            _avatarComplexity.value[id] ?: _controlAvatarComplexity.value[id]
        }

    fun controlAvatarComplexityFor(id: Uuid): Long? =
        with(ctx) {
            _controlAvatarComplexity.value[id]
        }

    fun reportedComplexityFor(id: Uuid): Int? =
        with(ctx) {
            _reportedComplexity.value[id]
        }

    internal fun scheduleComplexityRecompute() {
        with(ctx) {
            complexityTrigger.trySend(Unit)
            synchronized(complexityWorkerLock) {
                if (complexityWorkerJob?.isActive != true) {
                    complexityWorkerJob =
                        scope.launch(complexityDispatcher) {
                            complexityRecomputeLoop()
                        }
                }
            }
        }
    }

    internal fun cancelComplexityWorker() {
        with(ctx) {
            val job =
                synchronized(complexityWorkerLock) {
                    complexityWorkerJob.also { complexityWorkerJob = null }
                }
            job?.cancel()
            complexityTrigger.tryReceive()
        }
    }

    internal suspend fun complexityRecomputeLoop() {
        with(ctx) {
            val debounceMs = complexityDebounceMs.coerceAtLeast(0L)
            val maxWaitMs = complexityMaxWaitMs.coerceAtLeast(debounceMs)
            while (currentCoroutineContext().isActive) {
                complexityTrigger.receive()
                if (debounceMs > 0L) {
                    val deadline = clock() + maxWaitMs
                    while (true) {
                        val remaining = deadline - clock()
                        if (remaining <= 0L) break
                        val waitMs = minOf(debounceMs, remaining)
                        val gotMore = withTimeoutOrNull(waitMs) { complexityTrigger.receive() }
                        if (gotMore == null) break
                    }
                }
                recomputeAvatarComplexity()
            }
        }
    }

    fun recomputeAvatarComplexity() {
        with(ctx) {
            val index = complexityGatherer.snapshotIndex()
            val ids = LinkedHashSet<Uuid>()
            for (obj in index.objects) if (obj.isAvatar) obj.fullId?.let { ids += it }
            if (isAgentIdInitialized) ids += agentId
            _avatarComplexity.value =
                complexityGatherer
                    .gatherAll(ids, complexityProviders, index)
                    .mapValues { it.value.total }
            // U-58: one cost per known animesh root (attached or in-world),
            // so the control avatar's own render decision reads its own
            // complexity; attached roots additionally join their owner's
            // total through the gatherer's control-avatar component.
            _controlAvatarComplexity.value =
                animesh.snapshot().associate { record ->
                    val root = index.byLocalId[record.rootLocalId]
                    record.objectId to
                        (
                            root?.let { complexityGatherer.controlAvatarCost(it, complexityProviders, index).toLong() }
                                ?: 0L
                        )
                }
            _complexityRecomputeCount.incrementAndGet()
        }
    }

    fun renderDecisionFor(
        id: Uuid,
        visibilityRank: Int,
    ): RenderDecision =
        with(ctx) {
            decideRender(renderDecisionInputs(id), _renderSettings.value, visibilityRank)
        }

    fun renderInfoEntries(): List<RenderInfoEntry> {
        return with(ctx) {
            val settings = _renderSettings.value
            return _avatarComplexity.value.entries.mapNotNull { (id, weight) ->
                if (weight <= 0) return@mapNotNull null
                RenderInfoEntry(id, weight, isTooComplex(renderDecisionInputs(id), settings))
            }
        }
    }

    internal fun renderDecisionInputs(id: Uuid): RenderDecisionInputs {
        return with(ctx) {
            val settings = _renderSettings.value
            val isSelf = isAgentIdInitialized && id == agentId
            val setting = _renderExceptions.value.settingFor(id)
            val isFriend = _friends.value.any { it.id == id }
            val base =
                RenderDecisionInputs(
                    isSelf = isSelf,
                    setting = setting,
                    isMuted = muteStore.isMutedAny(id, null),
                    isFriend = isFriend,
                    isException =
                        setting == VisualMuteSettings.ALWAYS_RENDER ||
                            (settings.friendsAlwaysFull && isFriend) ||
                            (settings.nearbyExceptions && isNearbyAvatar(id, settings.nearbyRangeMeters)),
                    // Control avatars (U-58): the id is the animesh root's full id, and the
                    // U-57 hiding modes exempt it (RenderAvatarFriendsOnly "does not affect
                    // inworld control avatars (animeshes), nor self").
                    isControlAvatar = animesh.isAnimesh(id),
                    // An animesh reads its own control-avatar cost here (U-58):
                    // complexityFor falls back to the control map.
                    complexity = complexityFor(id) ?: 0,
                    tooSlow = false,
                )
            val renderTime = avatarRenderTimes[id]
            val tooSlow = if (renderTime != null) computeTooSlow(renderTime, settings, base).first else false
            return base.copy(tooSlow = tooSlow)
        }
    }

    internal fun isNearbyAvatar(
        id: Uuid,
        rangeMeters: Float,
    ): Boolean {
        return with(ctx) {
            if (!isAgentIdInitialized) return false
            val selfObj = scene.findByFullId(agentId)?.takeIf { it.isAvatar } ?: return false
            val other = scene.findByFullId(id)?.takeIf { it.isAvatar } ?: return false
            val dx = selfObj.position.x - other.position.x
            val dy = selfObj.position.y - other.position.y
            val dz = selfObj.position.z - other.position.z
            return dx * dx + dy * dy + dz * dz <= rangeMeters * rangeMeters
        }
    }

    fun setAnimeshSettings(settings: AnimeshSettings) {
        with(ctx) {
            _animeshSettings.value = settings
        }
    }

    fun animeshPose(
        rootId: Uuid,
        now: Double = ctx.inventoryDelegate.animationNow(),
    ): Map<String, JointPose> =
        with(ctx) {
            directorPoser.posedPose(rootId, now)
        }

    fun animeshBounds(
        rootId: Uuid,
        now: Double = ctx.inventoryDelegate.animationNow(),
    ): app.linkpoint.core.scene.Aabb? {
        return with(ctx) {
            val record = animesh.objectFor(rootId) ?: return null
            val rig = record.rig ?: return null
            val rootObj = scene.get(record.rootLocalId) ?: return null
            val meshId =
                rootObj.sculpt?.takeIf { it.kind == app.linkpoint.core.scene.SculptKind.MESH }?.assetId ?: return null
            return inventoryDelegate.computeSkinnedBounds(rootId, meshId, rig, now)
        }
    }

    fun requestAnimeshRig(localId: Long): Boolean {
        return with(ctx) {
            val obj = scene.get(localId) ?: return false
            val rootObj = scene.linkRoot(obj) ?: return false
            val objectId = rootObj.fullId ?: return false
            if (animesh.objectFor(objectId) == null) return false
            val meshId =
                rootObj.sculpt?.takeIf { it.kind == app.linkpoint.core.scene.SculptKind.MESH }?.assetId ?: return false
            if (animesh.objectFor(objectId)?.rigResolved == true) return false
            return inventoryDelegate.launchRigResolution(
                meshId = meshId,
                onUnresolved = { animesh.markRigResolved(objectId) },
                onResolved = { rig ->
                    // The root's full id is stable while the object lives; use the
                    // captured id, not a re-read (a child id would miss the record).
                    animesh.setRig(objectId, rig)
                },
            )
        }
    }
}
