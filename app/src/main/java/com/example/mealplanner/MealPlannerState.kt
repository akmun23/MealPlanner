package com.example.mealplanner

import android.content.Context
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.NumberFormat
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

/** Matches the shopping_extras check constraint. */
private const val MAX_SHOPPING_EXTRA_BASE = 1_000_000_000.0

// Local-only mode has one household. Its snapshot writer must survive Activity
// recreation as a single queue, including the new Activity's initial read.
private val localSnapshotMutex = Mutex()
// A snapshot is a full-household replacement, so a second live window must
// not persist its older copy. These tokens carry no Activity reference.
private var localSnapshotOwner by mutableStateOf<Any?>(null) // writers hold localSnapshotMutex
private const val OLD_LOCAL_VIEW = "Denne visning kan ikke gemme. Luk det andet vindue, og hent den seneste madplan."

class MealPlannerState(
    context: Context,
    private val householdId: String,
    parentScope: CoroutineScope,
) {
    // Keep household work isolated from other UI and household scopes.
    private val scope = CoroutineScope(
        parentScope.coroutineContext +
                SupervisorJob(parentScope.coroutineContext[Job])
    )
    private val localSnapshotToken = Any()
    private val isLocalOnly = householdId == "local-household-1"
    val isLocalMode: Boolean get() = isLocalOnly
    val householdIdentifier: String get() = householdId
    private val repository = CloudMealRepository(
        context = context.applicationContext,
        householdId = householdId
    )
    private val roomCache = RoomSnapshotCache(
        context = context.applicationContext,
        householdId = householdId
    )
    private val offlineSyncQueue = OfflineSyncQueue(
        context = context.applicationContext,
        householdId = householdId
    )
    private val plannerSettingsStore = PlannerSettingsStore(
        context.applicationContext
    )
    private val networkMonitor = NetworkConnectivityMonitor(context.applicationContext)
    private val reconnectMutex = Mutex()
    private val reloadMutex = Mutex()
    private val mutationQueueMutex = if (isLocalOnly) localSnapshotMutex else Mutex()
    private fun localViewIsCurrent(): Boolean = localSnapshotOwner === localSnapshotToken
    val needsLocalReload: Boolean get() = isLocalOnly && (isLoading || !localViewIsCurrent())
    val canReopenLocalView: Boolean get() = needsLocalReload && !isLoading && localSnapshotOwner == null

    private val mutationEnqueueMonitor = Any()
    private var pendingMutationEnqueues = 0
    private var mutationEnqueuesIdle = CompletableDeferred<Unit>().apply {
        complete(Unit)
    }
    private var cachePersistJob: Job? = null
    private val syncTracker = SyncGenerationTracker()
    private var syncStatusClearJob: Job? = null
    private val amountFormatter = NumberFormat
        .getNumberInstance(Locale.forLanguageTag("da-DK"))
        .apply {
            maximumFractionDigits = 2
            minimumFractionDigits = 0
            isGroupingUsed = false
        }

    val ingredients = mutableStateListOf<Ingredient>()
    val ingredientCategories = mutableStateListOf<IngredientCategory>()
    val recipeCategories = mutableStateListOf<RecipeCategoryOption>()
    val recipes = mutableStateListOf<Recipe>()
    val pantry = mutableStateMapOf<String, Double>()
    val pantryLots = mutableStateListOf<PantryLot>()
    val dayModes = mutableStateMapOf<DayOfWeek, DayMode>()
    val dayMaxPrepMinutes = mutableStateMapOf<DayOfWeek, Int?>()
    val plan = mutableStateMapOf<DayOfWeek, String?>()
    val lockedDays = mutableStateSetOf<DayOfWeek>()
    private val localShoppingReceipts = mutableStateSetOf<String>()
    fun hasLocalShoppingReceipt(ingredientId: String): Boolean = ingredientId in localShoppingReceipts

    val shoppingChecked = mutableStateMapOf<String, Boolean>()
    val shoppingIncluded = mutableStateMapOf<String, Boolean>()
    /** Extra amount (base unit) to buy per ingredient, on top of the recipes. */
    val shoppingExtra = mutableStateMapOf<String, Double>()
    val selectedLunchRecipeIds = mutableStateListOf<String>()
    val history = mutableStateListOf<MealHistoryEntry>()

    /** Name-sorted category lists, shared by pickers and filters. */
    val sortedIngredientCategories: List<IngredientCategory> by derivedStateOf {
        ingredientCategories.sortedBy { it.name.lowercase() }
    }
    val sortedRecipeCategories: List<RecipeCategoryOption> by derivedStateOf {
        recipeCategories.sortedBy { it.name.lowercase() }
    }

    /** Cached lookup so day cards do not rescan every recipe per lookup. */
    val recipesById: Map<String, Recipe> by derivedStateOf {
        recipes.associateBy { it.id }
    }

    /**
     * The shopping list is expensive (it aggregates every planned recipe and
     * sorts), and the tab badge and the shopping screen both need it. This
     * derived value computes it once per underlying change and shares it.
     * Imperative code that must observe the list between two mutations keeps
     * calling [shoppingItems] directly.
     */
    val shoppingList: List<ShoppingItem> by derivedStateOf { shoppingItems() }

    // Explicit unlocks are session-scoped: completed meals are locked again
    // when the user reopens the app or navigates to another week.
    private val editableCompletedDates = mutableStateSetOf<LocalDate>()
    private val unlockedRegenerationWeeks = mutableStateSetOf<LocalDate>()

    var weeklySandwichRecipeId by mutableStateOf<String?>(null)
        private set

    var sandwichDay by mutableStateOf<DayOfWeek?>(null)
        private set

    var weeklyPlanId by mutableStateOf<String?>(null)
        private set

    var displayedWeekStart by mutableStateOf(currentWeekStart())
        private set

    var isWeekChanging by mutableStateOf(false)
        private set

    var isLoading by mutableStateOf(true)
        private set

    var isPlanning by mutableStateOf(false)
        private set

    var plannerWeights by mutableStateOf(
        plannerSettingsStore.load(householdId)
    )
        private set

    fun updatePlannerWeights(weights: PlannerWeights) {
        plannerSettingsStore.save(householdId, weights)
        plannerWeights = weights
    }

    fun resetPlannerWeights() {
        plannerSettingsStore.reset(householdId)
        plannerWeights = PlannerWeights()
    }

    /**
     * Export the latest visible state, including changes not yet synchronized
     * to the cloud. No auth/session secrets are included.
     */
    suspend fun exportPortableBackup(): String {
        val snapshot = currentSnapshot()
        return withContext(Dispatchers.Default) {
            SnapshotBackupCodec.encode(snapshot)
        }
    }

    /**
     * Restore backups only into an explicitly local-only household. Importing
     * directly into a shared cloud household would bypass conflict tracking
     * and overwrite other people's edits.
     */
    suspend fun restoreLocalBackup(payload: String) {
        require(isLocalOnly) { "Import requires local-only mode" }
        val restored = withContext(Dispatchers.Default) {
            SnapshotBackupCodec.decode(payload)
        }.copy(
            weeklyPlanId = "local-week-${currentWeekStart()}"
        )
        cachePersistJob?.cancelAndJoin()
        mutationQueueMutex.withLock {
            check(localViewIsCurrent()) { OLD_LOCAL_VIEW }
            // Persist first: the UI remains unchanged if disk persistence
            // fails, and the restored data survives process termination.
            withContext(Dispatchers.IO) {
                roomCache.save(restored)
            }
            applySnapshot(restored)
            syncTracker.markLocalChange(CloudSyncDomain.entries.toSet())
            syncIndicator = SyncIndicator.SAVED
        }
    }

    var lastError by mutableStateOf<String?>(null)
        private set

    internal var syncIndicator by mutableStateOf(SyncIndicator.IDLE)
        private set

    internal var syncConflictCount by mutableIntStateOf(0)
        private set

    internal var pendingSyncCount by mutableIntStateOf(0)
        private set

    internal var failedSyncCount by mutableIntStateOf(0)
        private set

    init {
        orderedWeekDays.forEach { day ->
            dayModes[day] = DayMode.AUTO
            dayMaxPrepMinutes[day] = null
            plan[day] = null
        }

        if (!isLocalOnly) scope.launch {
            observeSyncQueue()
        }

        val initialLoad = scope.launch {
            if (isLocalOnly) mutationQueueMutex.withLock {
                // A second window must not evict an owner mid-edit or discard
                // its unsaved Compose draft. It can reopen when that owner exits.
                if (localSnapshotOwner == null) loadLocalView() else isLoading = false
            } else initialize()
        }
        // Do not prefetch 150 full household thumbnails after startup.
        // Background network/bitmap work competes with user flings; the
        // LazyColumn's visible images are fetched on demand by Coil.
        if (!isLocalOnly) scope.launch {
            // During initial load, initialize() already attempts a refresh.
            // Start listening once it has finished, then react to later
            // offline-to-online transitions without polling.
            initialLoad.join()
            networkMonitor.connected.drop(1).collect { online ->
                if (online) {
                    try {
                        reconnectAndRefresh()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        syncIndicator = SyncIndicator.OFFLINE
                    }
                } else if (!offlineSyncQueue.hasPendingMutations()) {
                    syncIndicator = SyncIndicator.OFFLINE
                }
            }
        }
    }

    /** Refresh cloud data on demand; pending local edits must sync first. */
    fun refreshNow() {
        if (isLocalOnly) return
        scope.launch {
            try {
                reconnectAndRefresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                syncIndicator = if (offlineSyncQueue.hasPendingMutations()) {
                    SyncIndicator.PENDING
                } else {
                    SyncIndicator.OFFLINE
                }
                lastError = "Kunne ikke hente nyeste data. De lokale data er stadig tilgængelige."
            }
        }
    }

    private suspend fun reconnectAndRefresh() = reconnectMutex.withLock {
        mutationQueueMutex.withLock {
            if (offlineSyncQueue.hasPendingMutations()) {
                offlineSyncQueue.drainInApp(repository)
            }
        }
        // A full reload is only safe after all optimistic edits have been sent.
        if (!offlineSyncQueue.hasPendingMutations()) {
            reload()
        }
        repository.startRealtime(scope) { event ->
            handleRealtime(event)
        }
        if (
            syncIndicator == SyncIndicator.OFFLINE &&
            !offlineSyncQueue.hasPendingMutations()
        ) {
            syncIndicator = SyncIndicator.IDLE
        }
    }

    /** Reopen from Room, never from this window's stale in-memory snapshot. */
    suspend fun reopenLocalView(): Boolean {
        if (!isLocalOnly) return false
        return mutationQueueMutex.withLock {
            if (localSnapshotOwner != null) return@withLock false
            loadLocalView()
        }
    }

    /** Caller holds the local snapshot lock until the new owner has loaded. */
    private suspend fun loadLocalView(): Boolean {
        isLoading = true
        val priorOwner = localSnapshotOwner
        localSnapshotOwner = localSnapshotToken
        return try {
            val today = currentWeekStart()
            val snapshot = withContext(Dispatchers.IO) { roomCache.load(strict = true) }
                ?: CloudSnapshot.EMPTY.copy(weeklyPlanId = "local-week-$today", viewWeekStart = today)
            applySnapshot(snapshot)
            if (weeklyPlanId == null) weeklyPlanId = "local-week-$today"
            lastError = null
            syncIndicator = SyncIndicator.IDLE
            true
        } catch (cancelled: CancellationException) {
            localSnapshotOwner = priorOwner
            throw cancelled
        } catch (_: Exception) {
            localSnapshotOwner = priorOwner
            lastError = "Den lokale madplan kunne ikke hentes. Prøv igen."
            false
        } finally {
            isLoading = false
        }
    }

    private suspend fun initialize() {
        var hasCachedSnapshot = false
        withContext(Dispatchers.IO) {
            runCatching { roomCache.load() }.getOrNull()
        }?.let { cached ->
            applySnapshot(cached)
            hasCachedSnapshot = true
            isLoading = false
        }

        val hasPendingMutations =
            runCatching {
                offlineSyncQueue.hasPendingMutations()
            }.getOrDefault(false)

        if (hasPendingMutations) {
            try {
                mutationQueueMutex.withLock {
                    offlineSyncQueue.drainInApp(repository)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Local outbox entries remain durable for the next reconnect.
            }
        }

        try {
            val stillPending = offlineSyncQueue.hasPendingMutations()
            if (!stillPending) {
                // Even if there were edits when the app started, a successful
                // drain must be followed by reconciliation with the server.
                reload()
                // No automatic backfill: planned dishes must never be
                // recorded as eaten without user confirmation.
            } else if (!hasCachedSnapshot) {
                lastError = "Lokale ændringer afventer synkronisering. Prøv igen, når du er online."
            }
            repository.startRealtime(scope) { event ->
                handleRealtime(event)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (hasCachedSnapshot) {
                syncIndicator = if (hasPendingMutations) {
                    SyncIndicator.PENDING
                } else {
                    SyncIndicator.OFFLINE
                }
            } else {
                lastError =
                    "Data kunne ikke hentes lige nu. Tjek forbindelsen og prøv igen."
            }
        } finally {
            isLoading = false
        }
    }

    private suspend fun observeSyncQueue() {
        var previousCount = 0

        combine(
            offlineSyncQueue.observePendingCount(),
            offlineSyncQueue.observeFailedCount(),
            offlineSyncQueue.observeConflictCount()
        ) { count, failedCount, conflictCount ->
            Triple(count, failedCount, conflictCount)
        }.collectLatest { (count, failedCount, conflictCount) ->
            pendingSyncCount = count
            failedSyncCount = failedCount
            syncConflictCount = conflictCount

            when {
                conflictCount > 0 -> {
                    syncStatusClearJob?.cancel()
                    syncIndicator = SyncIndicator.CONFLICT
                }

                failedCount > 0 -> {
                    syncStatusClearJob?.cancel()
                    syncIndicator = SyncIndicator.DELAYED
                }

                count > 0 -> {
                    syncStatusClearJob?.cancel()
                    syncIndicator = SyncIndicator.PENDING
                }

                previousCount > 0 -> {
                    val generationSnapshot =
                        CloudSyncDomain.entries
                            .associateWith(syncTracker::generation)

                    syncIndicator = SyncIndicator.SAVED
                    delay(250L.milliseconds)

                    if (
                        !offlineSyncQueue.hasPendingMutations() &&
                        syncTracker.isCurrent(generationSnapshot)
                    ) {
                        runCatching {
                            reload(
                                expectedGenerations =
                                    generationSnapshot
                            )
                        }
                    }

                    syncStatusClearJob?.cancel()
                    syncStatusClearJob = scope.launch {
                        delay(1200L.milliseconds)
                        if (
                            !offlineSyncQueue
                                .hasPendingMutations()
                        ) {
                            syncIndicator =
                                SyncIndicator.IDLE
                        }
                    }
                }

                syncIndicator == SyncIndicator.PENDING -> {
                    syncIndicator = SyncIndicator.IDLE
                }
            }

            previousCount = count
        }
    }

    fun retryPendingSync() {
        scope.launch {
            syncIndicator = SyncIndicator.SAVING
            mutationQueueMutex.withLock {
                offlineSyncQueue.resetAttempts()
                offlineSyncQueue.drainInApp(repository)
                syncIndicator = if (!offlineSyncQueue.hasPendingMutations()) {
                    SyncIndicator.SAVED
                } else {
                    SyncIndicator.PENDING
                }
            }
        }
    }

    fun keepMyConflictingChanges() {
        scope.launch {
            offlineSyncQueue.forceConflicts()
            syncIndicator = SyncIndicator.PENDING
        }
    }

    fun useSharedConflictingChanges() {
        scope.launch {
            val domains =
                offlineSyncQueue.discardConflicts()

            domains.forEach { domain ->
                runCatching {
                    reload(domain)
                }
            }

            if (!offlineSyncQueue.hasPendingMutations()) {
                syncIndicator = SyncIndicator.SAVED
            }
        }
    }

    suspend fun close() {
        try {
            cachePersistJob?.join()
            repository.stopRealtime()
        } finally {
            // Stop database observers and pending network work on household exit.
            scope.cancel()
            if (isLocalOnly) withContext(NonCancellable) {
                mutationQueueMutex.withLock {
                    if (localViewIsCurrent()) localSnapshotOwner = null
                }
            }
        }
    }

    fun clearError() {
        lastError = null
    }

    private suspend fun reload(
        expectedGenerations: Map<CloudSyncDomain, Long>? = null
    ) {
        // Avoid applying a server response that began before a local edit.
        val startingGenerations = CloudSyncDomain.entries
            .associateWith(syncTracker::generation)
        if (offlineSyncQueue.hasPendingMutations()) return
        val requestedWeek = displayedWeekStart
        val snapshot = repository.loadCurrent(requestedWeek)

        var applied = false
        reloadMutex.withLock {
            if (
                !syncTracker.isCurrent(startingGenerations) ||
                (expectedGenerations != null &&
                        !syncTracker.isCurrent(expectedGenerations)) ||
                offlineSyncQueue.hasPendingMutations() ||
                displayedWeekStart != requestedWeek
            ) {
                return@withLock
            }

            applySnapshot(snapshot)
            applied = true
        }

        if (applied) {
            scheduleCachePersist(delayMillis = 0L)
        }
    }

    private suspend fun reload(domain: CloudSyncDomain) {
        if (offlineSyncQueue.hasPending(domain)) return

        var applied = false

        reloadMutex.withLock {
            val generationSnapshot = when (domain) {
                CloudSyncDomain.WEEK -> mapOf(
                    CloudSyncDomain.WEEK to
                            syncTracker.generation(CloudSyncDomain.WEEK),
                    CloudSyncDomain.SHOPPING to
                            syncTracker.generation(CloudSyncDomain.SHOPPING)
                )

                else -> mapOf(
                    domain to syncTracker.generation(domain)
                )
            }

            when (domain) {
                CloudSyncDomain.INGREDIENTS -> {
                    val snapshot = repository.loadIngredientsSnapshot()
                    if (!syncTracker.isCurrent(generationSnapshot)) {
                        return@withLock
                    }
                    applyIngredientsSnapshot(snapshot)
                    applied = true
                }

                CloudSyncDomain.RECIPES -> {
                    val snapshot = repository.loadRecipesSnapshot()
                    if (!syncTracker.isCurrent(generationSnapshot)) {
                        return@withLock
                    }
                    applyRecipesSnapshot(snapshot)
                    applied = true
                }

                CloudSyncDomain.PANTRY -> {
                    val snapshot = repository.loadPantrySnapshot()
                    if (!syncTracker.isCurrent(generationSnapshot)) {
                        return@withLock
                    }
                    syncMap(
                        target = pantry,
                        incoming = snapshot
                    )
                    val lots = repository.loadPantryLotsSnapshot()
                    if (!syncTracker.isCurrent(generationSnapshot)) {
                        return@withLock
                    }
                    syncListByKey(
                        target = pantryLots,
                        incoming = lots,
                        key = PantryLot::id
                    )
                    applied = true
                }

                CloudSyncDomain.WEEK -> {
                    val requestedWeek = displayedWeekStart
                    val week = repository.loadWeekSnapshot(requestedWeek)
                    val shopping = repository.loadShoppingSnapshot(
                        week.weeklyPlanId
                    )
                    if (!syncTracker.isCurrent(generationSnapshot) ||
                        displayedWeekStart != requestedWeek
                    ) {
                        return@withLock
                    }
                    applyWeekSnapshot(week)
                    applyShoppingSnapshot(shopping)
                    applied = true
                }

                CloudSyncDomain.SHOPPING -> {
                    val planId = weeklyPlanId
                        ?: return@withLock
                    val snapshot =
                        repository.loadShoppingSnapshot(planId)
                    if (!syncTracker.isCurrent(generationSnapshot)) {
                        return@withLock
                    }
                    applyShoppingSnapshot(snapshot)
                    applied = true
                }

                CloudSyncDomain.HISTORY -> {
                    val snapshot = repository.loadHistorySnapshot()
                    if (!syncTracker.isCurrent(generationSnapshot)) {
                        return@withLock
                    }
                    syncListByKey(
                        target = history,
                        incoming = snapshot,
                        key = {
                            it.recipeId to it.eatenOn
                        }
                    )
                    applied = true
                }
            }
        }

        if (applied) {
            scheduleCachePersist()
        }
    }

    private suspend fun handleRealtime(
        event: CloudRealtimeEvent
    ) {
        if (offlineSyncQueue.hasPending(event.domain)) return

        when (event) {
            is CloudRealtimeEvent.DomainChanged -> {
                reload(event.domain)
            }

            is CloudRealtimeEvent.PantryChanged -> {
                if (event.amountBase == null) {
                    pantry.remove(event.ingredientId)
                } else if (
                    pantry[event.ingredientId] != event.amountBase
                ) {
                    pantry[event.ingredientId] = event.amountBase
                }
                scheduleCachePersist()
            }

            is CloudRealtimeEvent.ShoppingCheckedChanged -> {
                if (event.weeklyPlanId != weeklyPlanId) return
                if (event.checked == null) {
                    shoppingChecked.remove(event.ingredientId)
                } else if (
                    shoppingChecked[event.ingredientId] != event.checked
                ) {
                    shoppingChecked[event.ingredientId] =
                        event.checked
                }
                scheduleCachePersist()
            }

            is CloudRealtimeEvent.ShoppingIncludedChanged -> {
                if (event.weeklyPlanId != weeklyPlanId) return
                if (event.included == null) {
                    shoppingIncluded.remove(event.ingredientId)
                } else if (
                    shoppingIncluded[event.ingredientId] !=
                    event.included
                ) {
                    shoppingIncluded[event.ingredientId] =
                        event.included
                }
                scheduleCachePersist()
            }
        }
    }

    private fun applySnapshot(snapshot: CloudSnapshot) = Snapshot.withMutableSnapshot {
        syncListByKey(
            target = ingredients,
            incoming = snapshot.ingredients,
            key = Ingredient::id
        )
        syncListByKey(
            target = ingredientCategories,
            incoming = snapshot.ingredientCategories,
            key = IngredientCategory::id
        )
        syncListByKey(
            target = recipeCategories,
            incoming = snapshot.recipeCategories,
            key = RecipeCategoryOption::id
        )
        syncListByKey(
            target = recipes,
            incoming = snapshot.recipes,
            key = Recipe::id
        )

        syncMap(
            target = pantry,
            incoming = snapshot.pantry
        )
        syncListByKey(
            target = pantryLots,
            incoming = snapshot.pantryLots,
            key = PantryLot::id
        )
        syncMap(
            target = dayModes,
            incoming = orderedWeekDays.associateWith { day ->
                snapshot.dayModes[day] ?: DayMode.AUTO
            }
        )
        syncMap(
            target = dayMaxPrepMinutes,
            incoming = orderedWeekDays.associateWith { day ->
                snapshot.dayMaxPrepMinutes[day]
            }
        )
        syncMap(
            target = plan,
            incoming = orderedWeekDays.associateWith { day ->
                snapshot.plan[day]
            }
        )
        syncSet(
            target = lockedDays,
            incoming = snapshot.lockedDays
        )
        syncMap(
            target = shoppingChecked,
            incoming = snapshot.shoppingChecked
        )
        syncMap(
            target = shoppingIncluded,
            incoming = snapshot.shoppingIncluded
        )
        syncMap(
            target = shoppingExtra,
            incoming = snapshot.shoppingExtra
        )
        syncListByKey(
            target = selectedLunchRecipeIds,
            incoming = snapshot.selectedLunchRecipeIds,
            key = { it }
        )
        syncListByKey(
            target = history,
            incoming = snapshot.history,
            key = {
                it.recipeId to it.eatenOn
            }
        )

        syncSet(localShoppingReceipts, snapshot.localShoppingReceipts)
        weeklyPlanId = snapshot.weeklyPlanId
            .takeUnless { it.startsWith("offline-week-") }
        displayedWeekStart = snapshot.viewWeekStart
        weeklySandwichRecipeId = snapshot.weeklySandwichRecipeId
        sandwichDay = snapshot.sandwichDay
    }

    private fun applyIngredientsSnapshot(
        snapshot: CloudIngredientsSnapshot
    ) = Snapshot.withMutableSnapshot {
        syncListByKey(
            target = ingredients,
            incoming = snapshot.ingredients,
            key = Ingredient::id
        )
        syncListByKey(
            target = ingredientCategories,
            incoming = snapshot.ingredientCategories,
            key = IngredientCategory::id
        )
    }

    private fun applyRecipesSnapshot(
        snapshot: CloudRecipesSnapshot
    ) = Snapshot.withMutableSnapshot {
        syncListByKey(
            target = recipeCategories,
            incoming = snapshot.recipeCategories,
            key = RecipeCategoryOption::id
        )
        syncListByKey(
            target = recipes,
            incoming = snapshot.recipes,
            key = Recipe::id
        )
    }

    private fun applyWeekSnapshot(
        snapshot: CloudWeekSnapshot
    ) = Snapshot.withMutableSnapshot {
        syncMap(
            target = dayModes,
            incoming = orderedWeekDays.associateWith { day ->
                snapshot.dayModes[day] ?: DayMode.AUTO
            }
        )
        syncMap(
            target = dayMaxPrepMinutes,
            incoming = orderedWeekDays.associateWith { day ->
                snapshot.dayMaxPrepMinutes[day]
            }
        )
        syncMap(
            target = plan,
            incoming = orderedWeekDays.associateWith { day ->
                snapshot.plan[day]
            }
        )
        syncSet(
            target = lockedDays,
            incoming = snapshot.lockedDays
        )
        syncListByKey(
            target = selectedLunchRecipeIds,
            incoming = snapshot.selectedLunchRecipeIds,
            key = { it }
        )

        weeklyPlanId = snapshot.weeklyPlanId
        weeklySandwichRecipeId = snapshot.weeklySandwichRecipeId
        sandwichDay = snapshot.sandwichDay
    }

    private fun applyShoppingSnapshot(
        snapshot: CloudShoppingSnapshot
    ) = Snapshot.withMutableSnapshot {
        syncMap(
            target = shoppingChecked,
            incoming = snapshot.checked
        )
        syncMap(
            target = shoppingIncluded,
            incoming = snapshot.included
        )
        syncMap(
            target = shoppingExtra,
            incoming = snapshot.extra
        )
    }

    private fun currentSnapshot(): CloudSnapshot {
        // A temporary week id lets unrelated pantry and recipe edits
        // persist even before a real weekly plan is available.
        val planId = weeklyPlanId ?: "offline-week-${currentWeekStart()}"

        return CloudSnapshot(
            ingredients = ingredients.toList(),
            ingredientCategories = ingredientCategories.toList(),
            recipeCategories = recipeCategories.toList(),
            recipes = recipes.toList(),
            pantry = pantry.toMap(),
            pantryLots = pantryLots.toList(),
            dayModes = dayModes.toMap(),
            dayMaxPrepMinutes = dayMaxPrepMinutes.toMap(),
            plan = plan.toMap(),
            lockedDays = lockedDays.toSet(),
            shoppingChecked = shoppingChecked.toMap(),
            shoppingIncluded = shoppingIncluded.toMap(),
            shoppingExtra = shoppingExtra.toMap(),
            localShoppingReceipts = localShoppingReceipts.toSet(),
            selectedLunchRecipeIds =
                selectedLunchRecipeIds.toList(),
            weeklyPlanId = planId,
            weeklySandwichRecipeId = weeklySandwichRecipeId,
            sandwichDay = sandwichDay,
            history = history.toList(),
            viewWeekStart = displayedWeekStart
        )
    }

    private fun scheduleCachePersist(
        delayMillis: Long = 100L
    ) {
        val generations = CloudSyncDomain.entries
            .associateWith(syncTracker::generation)

        cachePersistJob?.cancel()
        cachePersistJob = scope.launch {
            delay(delayMillis.milliseconds)
            // The outbox transaction must remain the last writer of local
            // optimistic state. A delayed remote cache write is never allowed
            // to replace a newer edit or a pending mutation.
            mutationQueueMutex.withLock {
                if (
                    (!isLocalOnly || localViewIsCurrent()) &&
                    syncTracker.isCurrent(generations) &&
                    !offlineSyncQueue.hasPendingMutations()
                ) {
                    roomCache.save(currentSnapshot())
                }
            }
        }
    }

    private fun enqueueMutation(
        mutation: QueuedMutation
    ) {
        enqueueMutations(listOf(mutation))
    }

    private fun beginMutationEnqueue() {
        synchronized(mutationEnqueueMonitor) {
            if (pendingMutationEnqueues == 0) {
                mutationEnqueuesIdle = CompletableDeferred()
            }
            pendingMutationEnqueues += 1
        }
    }

    private fun finishMutationEnqueue() {
        val completed = synchronized(mutationEnqueueMonitor) {
            pendingMutationEnqueues -= 1
            check(pendingMutationEnqueues >= 0)
            mutationEnqueuesIdle.takeIf { pendingMutationEnqueues == 0 }
        }
        completed?.complete(Unit)
    }

    private suspend fun awaitPendingMutationEnqueues() {
        val idle = synchronized(mutationEnqueueMonitor) {
            mutationEnqueuesIdle
        }
        idle.await()
    }

    private fun enqueueMutations(
        mutations: List<QueuedMutation>
    ) {
        if (mutations.isEmpty()) return

        val domains = mutations
            .flatMap { it.domains() }
            .toSet()

        syncTracker.markLocalChange(domains)
        syncIndicator = SyncIndicator.SAVING

        if (isLocalOnly) {
            // Local-only updates are durable in Room, without creating an
            // outbox entry or a WorkManager task requiring cloud credentials.
            cachePersistJob?.cancel()
            cachePersistJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    mutationQueueMutex.withLock {
                        if (!localViewIsCurrent()) {
                            syncIndicator = SyncIndicator.ERROR
                            lastError = OLD_LOCAL_VIEW
                            return@launch
                        }
                        // Read after earlier transactions have published their results.
                        roomCache.save(currentSnapshot())
                    }
                    syncIndicator = SyncIndicator.SAVED
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    syncIndicator = SyncIndicator.ERROR
                    lastError = "Ændringen kunne ikke gemmes lokalt."
                }
            }
            return
        }

        beginMutationEnqueue()
        val job = scope.launch {
            mutationQueueMutex.withLock {
                try {
                    // Capture the current view only after this write has its
                    // place in the serialized queue. A delayed old-week job
                    // must never replace the newly selected week in Room.
                    offlineSyncQueue.enqueue(
                        snapshot = currentSnapshot(),
                        mutations = mutations
                    )
                    val drainResult = offlineSyncQueue.drainInApp(repository)
                    if (!offlineSyncQueue.hasPendingMutations()) {
                        syncIndicator = SyncIndicator.SAVED
                    } else if (drainResult == OfflineSyncDrainResult.RETRY) {
                        syncIndicator = SyncIndicator.PENDING
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (offlineSyncQueue.hasPendingMutations()) {
                        syncIndicator = SyncIndicator.PENDING
                    } else {
                        lastError =
                            "Ændringen kunne ikke gemmes på telefonen. Prøv igen."
                        syncIndicator = SyncIndicator.ERROR
                    }
                }
            }
        }
        // invokeOnCompletion also releases the barrier if the scope is
        // cancelled before the coroutine gets its first dispatch.
        job.invokeOnCompletion { finishMutationEnqueue() }
    }

    private fun weekStateMutation(
        weeklyPlanId: String
    ): QueuedMutation.SetWeekState =
        QueuedMutation.SetWeekState(
            weeklyPlanId = weeklyPlanId,
            plan = plan.mapKeys { it.key.name },
            dayModes = dayModes
                .mapKeys { it.key.name }
                .mapValues { it.value.name },
            lockedDays = lockedDays.map { it.name },
            sandwichRecipeId = weeklySandwichRecipeId,
            sandwichDay = sandwichDay?.name
        )

    private fun manuallyAddedShoppingIds(): Set<String> =
        shoppingItems().asSequence()
            .filter { it.manualOnly }
            .map { it.ingredient.id }
            .toSet()

    private fun persistWeek(
        clearChecks: Boolean = false,
        updateHouseholdSandwich: Boolean = false,
        retainManualIds: Set<String> = emptySet()
    ) {
        val id = weeklyPlanId ?: return

        val mutations = buildList {
            if (updateHouseholdSandwich) {
                add(
                    QueuedMutation.SetHouseholdSandwich(
                        weeklySandwichRecipeId
                    )
                )
            }

            add(weekStateMutation(id))

            if (clearChecks) {
                shoppingChecked.clear()
                shoppingIncluded.clear()
                add(QueuedMutation.ClearShopping(id))
                // Regenerating meals clears only recipe-derived shopping
                // selections; explicitly added household items remain.
                retainManualIds.forEach { ingredientId ->
                    if (ingredients.any { it.id == ingredientId }) {
                        shoppingIncluded[ingredientId] = true
                        add(QueuedMutation.SetShoppingIncluded(id, ingredientId, true))
                    }
                }
            }
        }

        enqueueMutations(mutations)
    }

    private fun canEditWeek(): Boolean {
        if (isWeekChanging || isPlanning) return false
        if (weeklyPlanId != null) return true
        lastError =
            "Ugeplanen kan opdateres, når forbindelsen er tilbage. Lager og opskrifter virker offline."
        return false
    }

    private fun dateFor(day: DayOfWeek): LocalDate =
        displayedWeekStart.plusDays((day.value - 1).toLong())

    fun isCompletedDayLocked(day: DayOfWeek): Boolean =
        WeekRules.completedDayLocked(dateFor(day), history, editableCompletedDates)

    fun isDayLocked(day: DayOfWeek): Boolean =
        isCompletedDayLocked(day) || day in lockedDays

    fun isWeekRegenerationLocked(): Boolean =
        WeekRules.requiresRegenerationUnlock(
            displayedWeekStart, history, unlockedRegenerationWeeks
        )

    /** This unlocks only regeneration; individual completed dinners stay protected. */
    fun unlockWeekRegeneration() {
        if (!canEditWeek() || !isWeekRegenerationLocked()) return
        unlockedRegenerationWeeks.add(displayedWeekStart)
    }

    fun unlockRegisteredMeal(date: LocalDate) {
        if (isWeekChanging || isPlanning || !WeekRules.completedOn(date, history)) return
        editableCompletedDates.add(date)
        if (date in displayedWeekStart..displayedWeekStart.plusDays(6)) {
            lockedDays.remove(date.dayOfWeek)
            persistWeek()
        }
    }

    fun isRegisteredMealEditable(date: LocalDate): Boolean =
        !WeekRules.completedOn(date, history) || date in editableCompletedDates

    fun toggleLockDay(day: DayOfWeek) {
        if (!canEditWeek()) return
        val date = dateFor(day)
        if (!WeekRules.completedOn(date, history) &&
            (dayModes[day] == DayMode.AWAY || recipeFor(day) == null)
        ) return
        if (WeekRules.completedOn(date, history)) {
            if (date in editableCompletedDates) {
                editableCompletedDates.remove(date)
                lockedDays.add(day)
            } else {
                editableCompletedDates.add(date)
                lockedDays.remove(day)
            }
        } else if (day in lockedDays) {
            lockedDays.remove(day)
        } else {
            lockedDays.add(day)
        }
        persistWeek()
    }


    /** A meal may be moved only while both calendar dates are editable. */
    fun canMoveDinner(source: DayOfWeek, destination: DayOfWeek): Boolean =
        !isWeekChanging && !isPlanning && weeklyPlanId != null &&
            WeekMealMoveRules.allowed(
                source = source,
                destination = destination,
                plan = plan,
                dayModes = dayModes,
                lockedDays = orderedWeekDays.filterTo(mutableSetOf()) { isDayLocked(it) },
                sandwichDay = sandwichDay,
                sandwichRecipeId = weeklySandwichRecipeId
            )

    /**
     * Swap two day assignments without changing selected recipes or shopping
     * totals. Persist both days in a single week-state mutation for partners.
     */
    fun moveDinner(source: DayOfWeek, destination: DayOfWeek): Boolean {
        if (!canMoveDinner(source, destination)) {
            lastError = "Vælg to dage, som ikke er låst, spist eller markeret som ude."
            return false
        }
        val swapped = WeekMealMoveRules.swappedPlan(source, destination, plan)
        val newSandwichDay = WeekMealMoveRules.movedSandwichDay(
            source, destination, sandwichDay
        )
        Snapshot.withMutableSnapshot {
            plan[source] = swapped[source]
            plan[destination] = swapped[destination]
            sandwichDay = newSandwichDay
        }
        // Shopping selections stay intact: all seven dinner quantities are unchanged.
        persistWeek()
        return true
    }

    fun setRecipeForDay(day: DayOfWeek, recipeId: String?) {
        if (!canEditWeek()) return
        if (isCompletedDayLocked(day)) {
            lastError = "Retten er markeret som spist. Lås dagen op før ændringer."
            return
        }
        if (day == sandwichDay) return
        if (plan[day] == recipeId &&
            (recipeId == null || dayModes[day] != DayMode.AWAY)
        ) return // Re-selecting the same meal must not reset shopping progress.

        val previousItems = shoppingItems()
        val previousChecked = shoppingChecked.toMap()
        val previousIncluded = shoppingIncluded.toMap()

        plan[day] = recipeId
        if (recipeId != null) dayModes[day] = DayMode.AUTO

        val retainedIds = ShoppingRetentionRules.unchangedIngredientIds(
            previousItems, shoppingItems()
        )
        shoppingChecked.clear()
        shoppingIncluded.clear()
        retainedIds.forEach { ingredientId ->
            previousIncluded[ingredientId]?.let { shoppingIncluded[ingredientId] = it }
            previousChecked[ingredientId]?.let { shoppingChecked[ingredientId] = it }
        }

        // Clear and restore retained choices in the same durable outbox
        // transaction so offline/cloud clients see the same shopping state.
        val id = weeklyPlanId ?: return
        enqueueMutations(buildList {
            add(weekStateMutation(id))
            add(QueuedMutation.ClearShopping(id))
            shoppingIncluded.forEach { (ingredientId, included) ->
                add(QueuedMutation.SetShoppingIncluded(id, ingredientId, included))
            }
            shoppingChecked.forEach { (ingredientId, checked) ->
                add(QueuedMutation.SetShoppingChecked(id, ingredientId, checked))
            }
        })
    }

    fun isIngredientNameAvailable(
        name: String,
        excludingId: String? = null
    ): Boolean {
        val clean = name.trim()
        return clean.isNotBlank() && ingredients.none {
            it.id != excludingId &&
                    it.name.trim().equals(clean, ignoreCase = true)
        }
    }

    fun addIngredient(
        name: String,
        type: QuantityType,
        shoppingCategoryId: String?,
        isProtein: Boolean,
        imageUri: String? = null,
        preferredUnit: MeasurementUnit = MeasurementUnit.defaultFor(type),
        neverBuy: Boolean = false,
        unitConversions: List<IngredientUnitConversion> = emptyList()
    ): Boolean {
        val clean = name.normalizedDisplayName()
        if (clean.isBlank() || preferredUnit.quantityType != type) return false
        if (!isIngredientNameAvailable(clean)) {
            lastError = "Ingrediensen findes allerede."
            return false
        }

        if (unitConversions.any {
            !it.baseAmountPerUnit.isFinite() || it.baseAmountPerUnit <= 0.0 ||
                it.baseAmountPerUnit > 1e9
        } || unitConversions.map { it.unit }.distinct().size != unitConversions.size) {
            lastError = "Kontrollér ingrediensens omregningsfaktorer."
            return false
        }

        val ingredient = Ingredient(
            id = UUID.randomUUID().toString(),
            name = clean,
            quantityType = type,
            preferredUnit = preferredUnit,
            shoppingCategoryId = shoppingCategoryId,
            isProtein = isProtein,
            neverBuy = neverBuy,
            imageUri = imageUri,
            unitConversions = unitConversions,
            unitConversionRevision = if (unitConversions.isEmpty()) 0L else 1L
        )

        ingredients += ingredient
        enqueueMutations(
            listOf(QueuedMutation.UpsertIngredient(ingredient)) +
                if (unitConversions.isEmpty()) emptyList() else listOf(
                    QueuedMutation.SaveIngredientConversions(
                        ingredientId = ingredient.id,
                        conversions = unitConversions,
                        expectedRevision = 0L
                    )
                )
        )
        return true
    }

    fun canChangeIngredientQuantityType(id: String, newType: QuantityType): Boolean {
        val ingredient = ingredients.find { it.id == id } ?: return false
        return canChangeIngredientQuantityType(
            ingredient = ingredient,
            newType = newType,
            pantryBase = pantry[id] ?: 0.0,
            recipes = recipes.toList()
        )
    }

    fun updateIngredient(
        id: String,
        name: String,
        type: QuantityType,
        shoppingCategoryId: String?,
        isProtein: Boolean,
        preferredUnit: MeasurementUnit,
        imageUri: String? = null,
        neverBuy: Boolean = false,
        unitConversions: List<IngredientUnitConversion>? = null
    ): Boolean {
        val index = ingredients.indexOfFirst { it.id == id }
        if (
            index < 0 ||
            name.isBlank() ||
            preferredUnit.quantityType != type
        ) return false

        if (!canChangeIngredientQuantityType(id, type)) {
            lastError =
                "Typen kan ikke ændres, mens ingrediensen er på lager eller bruges i en opskrift."
            return false
        }

        if (!isIngredientNameAvailable(name, excludingId = id)) {
            lastError = "Ingrediensen findes allerede."
            return false
        }

        val conversions = unitConversions ?: ingredients[index].unitConversions
        if (conversions.any {
            !it.baseAmountPerUnit.isFinite() || it.baseAmountPerUnit <= 0.0 ||
                it.baseAmountPerUnit > 1e9
        } || conversions.map { it.unit }.distinct().size != conversions.size) {
            lastError = "Kontrollér ingrediensens omregningsfaktorer."
            return false
        }

        val previous = ingredients[index]
        val conversionChanged = previous.unitConversions != conversions
        val updated = previous.copy(
            name = name.normalizedDisplayName(),
            quantityType = type,
            preferredUnit = preferredUnit,
            shoppingCategoryId = shoppingCategoryId,
            isProtein = isProtein,
            neverBuy = neverBuy,
            imageUri = imageUri,
            unitConversions = conversions,
            unitConversionRevision = previous.unitConversionRevision +
                if (conversionChanged) 1L else 0L
        )
        ingredients[index] = updated
        if (conversionChanged) {
            // The cloud CAS RPC makes the same update atomically to all known
            // recipe snapshots. Apply the projection locally for an immediate
            // and consistent shopping-list calculation while offline.
            val revisedRecipes = recipes.map { recipe ->
                if (recipe.ingredients.none { it.ingredientId == id }) recipe
                else recipe.copy(ingredients = recipe.ingredients.map { requirement ->
                    if (requirement.ingredientId == id) {
                        RecipeQuantityRules.correctedIngredientMeasure(
                            requirement, previous.unitConversions, conversions
                        )
                    } else requirement
                })
            }
            syncListByKey(recipes, revisedRecipes, Recipe::id)
        }
        enqueueMutations(
            listOf(QueuedMutation.UpsertIngredient(updated)) +
                if (!conversionChanged) emptyList() else listOf(
                    QueuedMutation.SaveIngredientConversions(
                        ingredientId = id,
                        conversions = conversions,
                        expectedRevision = previous.unitConversionRevision
                    )
                )
        )
        return true
    }

    fun isIngredientCategoryNameAvailable(
        name: String,
        excludingId: String? = null
    ): Boolean {
        val clean = name.trim()
        return clean.isNotBlank() && ingredientCategories.none {
            it.id != excludingId &&
                    it.name.trim().equals(clean, ignoreCase = true)
        }
    }

    fun addIngredientCategory(name: String): Boolean {
        val clean = name.normalizedDisplayName()
        if (!isIngredientCategoryNameAvailable(clean)) {
            lastError = "Kategorien findes allerede."
            return false
        }

        val category = IngredientCategory(
            id = UUID.randomUUID().toString(),
            name = clean,
            position =
                (ingredientCategories.maxOfOrNull { it.position } ?: -1) + 1
        )

        ingredientCategories += category
        ingredientCategories.sortWith(
            compareBy<IngredientCategory> { it.position }
                .thenBy { it.name.lowercase() }
        )
        enqueueMutation(
            QueuedMutation.UpsertIngredientCategory(category)
        )
        return true
    }

    fun moveIngredientCategory(categoryId: String, delta: Int) {
        val index = ingredientCategories.indexOfFirst { it.id == categoryId }
        val reordered = reorderCategory(
            items = ingredientCategories.toList(),
            index = index,
            delta = delta,
            withPosition = { category, position ->
                category.copy(position = position)
            }
        ) ?: return
        syncListByKey(ingredientCategories, reordered, IngredientCategory::id)
        enqueueMutations(reordered.map { QueuedMutation.UpsertIngredientCategory(it) })
    }

    fun renameIngredientCategory(
        categoryId: String,
        name: String
    ): Boolean {
        val clean = name.normalizedDisplayName()
        if (!isIngredientCategoryNameAvailable(clean, excludingId = categoryId)) {
            lastError = "Kategorien findes allerede."
            return false
        }

        val index = ingredientCategories.indexOfFirst { it.id == categoryId }
        if (index < 0) return false

        val updated =
            ingredientCategories[index].copy(name = clean)
        ingredientCategories[index] = updated

        enqueueMutation(
            QueuedMutation.UpsertIngredientCategory(updated)
        )
        return true
    }

    fun ingredientCategoryName(categoryId: String?): String =
        ingredientCategories
            .find { it.id == categoryId }
            ?.name
            ?: "Andet"

    fun isRecipeCategoryNameAvailable(
        name: String,
        excludingId: String? = null
    ): Boolean {
        val clean = name.normalizedDisplayName()
        return clean.isNotBlank() && recipeCategories.none {
            it.id != excludingId &&
                    it.name.equals(clean, ignoreCase = true)
        }
    }

    fun addRecipeCategory(name: String): Boolean {
        val clean = name.normalizedDisplayName()
        if (!isRecipeCategoryNameAvailable(clean)) {
            lastError = "Kategorien findes allerede."
            return false
        }

        val category = RecipeCategoryOption(
            id = UUID.randomUUID().toString(),
            name = clean,
            position =
                (recipeCategories.maxOfOrNull { it.position } ?: -1) + 1
        )

        recipeCategories += category
        recipeCategories.sortWith(
            compareBy<RecipeCategoryOption> { it.position }
                .thenBy { it.name.lowercase() }
        )
        enqueueMutation(
            QueuedMutation.UpsertRecipeCategory(category)
        )
        return true
    }

    fun moveRecipeCategory(categoryId: String, delta: Int) {
        val index = recipeCategories.indexOfFirst { it.id == categoryId }
        val reordered = reorderCategory(
            items = recipeCategories.toList(),
            index = index,
            delta = delta,
            withPosition = { category, position ->
                category.copy(position = position)
            }
        ) ?: return
        syncListByKey(recipeCategories, reordered, RecipeCategoryOption::id)
        enqueueMutations(reordered.map { QueuedMutation.UpsertRecipeCategory(it) })
    }

    fun renameRecipeCategory(
        categoryId: String,
        name: String
    ): Boolean {
        val clean = name.normalizedDisplayName()
        if (!isRecipeCategoryNameAvailable(clean, excludingId = categoryId)) {
            lastError = "Kategorien findes allerede."
            return false
        }

        val index = recipeCategories.indexOfFirst { it.id == categoryId }
        if (index < 0) return false

        val updated =
            recipeCategories[index].copy(name = clean)
        recipeCategories[index] = updated

        enqueueMutation(
            QueuedMutation.UpsertRecipeCategory(updated)
        )
        return true
    }

    fun deleteRecipeCategory(categoryId: String): Boolean {
        val index = recipeCategories.indexOfFirst { it.id == categoryId }
        if (index < 0) return false
        if (recipeCategories.size <= 1) {
            lastError = "Der skal være mindst én kategori."
            return false
        }

        recipeCategories.removeAt(index)
        val fallbackId = recipeCategories.firstOrNull()?.id ?: ""
        recipes.forEach { recipe ->
            if (recipe.categoryId == categoryId) {
                val rIndex = recipes.indexOfFirst { it.id == recipe.id }
                if (rIndex >= 0) {
                    val updated = recipes[rIndex].copy(categoryId = fallbackId)
                    recipes[rIndex] = updated
                    enqueueMutation(QueuedMutation.UpsertRecipe(updated))
                }
            }
        }

        enqueueMutation(QueuedMutation.DeleteRecipeCategory(categoryId))
        return true
    }

    fun deleteIngredientCategory(categoryId: String): Boolean {
        val index = ingredientCategories.indexOfFirst { it.id == categoryId }
        if (index < 0) return false
        if (ingredientCategories.size <= 1) {
            lastError = "Der skal være mindst én kategori."
            return false
        }

        ingredientCategories.removeAt(index)
        val fallbackId = ingredientCategories.firstOrNull()?.id ?: ""
        ingredients.forEach { ingredient ->
            if (ingredient.shoppingCategoryId == categoryId) {
                val iIndex = ingredients.indexOfFirst { it.id == ingredient.id }
                if (iIndex >= 0) {
                    val updated = ingredients[iIndex].copy(shoppingCategoryId = fallbackId)
                    ingredients[iIndex] = updated
                    enqueueMutation(QueuedMutation.UpsertIngredient(updated))
                }
            }
        }

        enqueueMutation(QueuedMutation.DeleteIngredientCategory(categoryId))
        return true
    }

    fun recipeCategoryName(recipe: Recipe): String =
        recipeCategories
            .find { it.id == recipe.categoryId }
            ?.name
            ?: "Andet"

    fun recipeProteinNames(recipe: Recipe): List<String> {
        val ingredientsById = ingredients.associateBy { it.id }
        return recipe.ingredients
            .asSequence()
            .mapNotNull { ingredientsById[it.ingredientId] }
            .filter { it.isProtein }
            .map { it.name }
            .distinct()
            .sortedBy { it.lowercase() }
            .toList()
    }

    fun deleteIngredient(ingredientId: String): Boolean {
        if (recipes.any { recipe ->
                recipe.ingredients.any {
                    it.ingredientId == ingredientId
                } ||
                        recipe.pantryPrerequisites.any {
                            it.ingredientId == ingredientId
                        }
            }
        ) {
            lastError =
                "Ingrediensen bruges i en opskrift og kan derfor ikke slettes."
            return false
        }

        val ingredient = ingredients.find {
            it.id == ingredientId
        } ?: return false

        ingredients.removeAll { it.id == ingredientId }
        pantry.remove(ingredientId)
        localShoppingReceipts.remove(ingredientId)
        shoppingChecked.remove(ingredientId)
        shoppingIncluded.remove(ingredientId)
        shoppingExtra.remove(ingredientId)

        enqueueMutation(
            QueuedMutation.DeleteIngredient(
                ingredientId = ingredientId,
                imagePath = ingredient.imagePath
            )
        )
        return true
    }

    fun isRecipeNameAvailable(
        name: String,
        excludingId: String? = null
    ): Boolean {
        val clean = name.trim()
        return clean.isNotBlank() && recipes.none {
            it.id != excludingId &&
                    it.name.trim().equals(clean, ignoreCase = true)
        }
    }

    fun addRecipe(
        name: String,
        mealType: MealType,
        autoRotationEnabled: Boolean,
        prepMinutes: Int?,
        categoryId: String?,
        notes: String = "",
        imageUri: String? = null,
        pantryPrerequisites: List<DraftRequirement> = emptyList(),
        requirements: List<DraftRequirement>,
        instructionSteps: List<RecipeInstructionStep> = emptyList(),
        sourceUrl: String? = null
    ): String? {
        if (!isRecipeNameAvailable(name)) {
            lastError = "Opskriften findes allerede."
            return null
        }

        val recipe = buildRecipe(
            id = UUID.randomUUID().toString(),
            name = name,
            mealType = mealType,
            autoRotationEnabled = autoRotationEnabled,
            prepMinutes = prepMinutes,
            categoryId = categoryId,
            notes = notes,
            imageUri = imageUri,
            imagePath = null,
            pantryPrerequisites = pantryPrerequisites,
            requirements = requirements,
            instructionSteps = instructionSteps,
            sourceUrl = sourceUrl
        ) ?: return null

        recipes += recipe
        enqueueMutation(
            QueuedMutation.UpsertRecipe(recipe)
        )
        return recipe.id
    }

    fun updateRecipe(
        id: String,
        name: String,
        mealType: MealType,
        autoRotationEnabled: Boolean,
        prepMinutes: Int?,
        categoryId: String?,
        notes: String = "",
        imageUri: String? = null,
        pantryPrerequisites: List<DraftRequirement> = emptyList(),
        requirements: List<DraftRequirement>,
        instructionSteps: List<RecipeInstructionStep> = emptyList(),
        sourceUrl: String? = null,
        explicitlyEditedRequirementIds: Set<String> = emptySet()
    ): Boolean {
        val index = recipes.indexOfFirst { it.id == id }
        if (index < 0) return false

        if (!isRecipeNameAvailable(name, excludingId = id)) {
            lastError = "Opskriften findes allerede."
            return false
        }

        val existing = recipes[index]
        val rebuilt = buildRecipe(
            id = id,
            name = name,
            mealType = mealType,
            autoRotationEnabled = autoRotationEnabled,
            prepMinutes = prepMinutes,
            categoryId = categoryId,
            notes = notes,
            imageUri = imageUri,
            imagePath = existing.imagePath,
            pantryPrerequisites = pantryPrerequisites,
            requirements = requirements,
            instructionSteps = instructionSteps,
            sourceUrl = sourceUrl
        ) ?: return false

        // The current editor can only edit the legacy measurement dimension.
        // Retain frozen cross-dimension display text on metadata-only edits.
        val previousRequirements = existing.ingredients.associateBy { it.ingredientId }
        val updated = rebuilt.copy(
            ingredients = rebuilt.ingredients.map { edited ->
                val ingredient = ingredients.find { it.id == edited.ingredientId }
                if (ingredient == null) edited else RecipeQuantityRules.retainUneditableSnapshot(
                    previousRequirements[edited.ingredientId], edited, ingredient,
                    displayExplicitlyEdited = edited.ingredientId in explicitlyEditedRequirementIds
                )
            }
        )

        val retainedManual = manuallyAddedShoppingIds()
        recipes[index] = updated

        var weekChanged = false
        var removedFromLunch = false

        if (updated.mealType == MealType.LUNCH) {
            orderedWeekDays.forEach { day ->
                if (plan[day] == id) {
                    plan[day] = null
                    lockedDays.remove(day)
                    weekChanged = true
                }
            }

            if (weeklySandwichRecipeId == id) {
                weeklySandwichRecipeId = null
                sandwichDay = null
                weekChanged = true
            }
        } else if (selectedLunchRecipeIds.remove(id)) {
            removedFromLunch = true
            weekChanged = true
        }

        if (weekChanged) {
            shoppingChecked.clear()
            shoppingIncluded.clear()
            retainedManual.filter { id -> ingredients.any { it.id == id } }
                .forEach { shoppingIncluded[it] = true }
        }

        val mutations = buildList {
            add(QueuedMutation.UpsertRecipe(updated))

            val currentPlanId = weeklyPlanId
            if (removedFromLunch && currentPlanId != null) {
                add(
                    QueuedMutation.ReplaceLunch(
                        weeklyPlanId = currentPlanId,
                        recipeIds = selectedLunchRecipeIds.toList()
                    )
                )
            }

            if (weekChanged && currentPlanId != null) {
                add(
                    QueuedMutation.SetHouseholdSandwich(
                        weeklySandwichRecipeId
                    )
                )
                add(weekStateMutation(currentPlanId))
                add(QueuedMutation.ClearShopping(currentPlanId))
                shoppingIncluded.filterValues { it }.keys.forEach { ingredientId ->
                    add(QueuedMutation.SetShoppingIncluded(currentPlanId, ingredientId, true))
                }
            }
        }

        enqueueMutations(mutations)
        return true
    }

    private fun buildRecipe(
        id: String,
        name: String,
        mealType: MealType,
        autoRotationEnabled: Boolean,
        prepMinutes: Int?,
        categoryId: String?,
        notes: String,
        imageUri: String?,
        imagePath: String?,
        pantryPrerequisites: List<DraftRequirement>,
        requirements: List<DraftRequirement>,
        instructionSteps: List<RecipeInstructionStep>,
        sourceUrl: String?
    ): Recipe? {
        val clean = name.normalizedDisplayName()
        val cleanPrepMinutes = prepMinutes?.takeIf { it in 1..1440 }
        if (
            clean.isBlank() ||
            requirements.isEmpty() ||
            (
                    categoryId != null &&
                            recipeCategories.none { it.id == categoryId }
                    )
        ) return null

        val converted = requirements.mapNotNull { draft ->
            val ingredient = ingredients.find { it.id == draft.ingredientId }
                ?: return@mapNotNull null

            if (
                draft.amount <= 0.0 ||
                draft.unit.quantityType != ingredient.quantityType
            ) return@mapNotNull null

            // Freeze physical quantity from the factor shown to the author.
            // Historical package sizes stay stable even if today’s profile
            // changes. Native drafts continue to use exact legacy factors.
            if (draft.displayUnit != null) {
                val factor = draft.displayFactor ?: return@mapNotNull null
                if (!factor.isFinite() || factor <= 0.0 || factor > 1e9) {
                    return@mapNotNull null
                }
                RecipeQuantityRules.freeze(
                    ingredient = ingredient,
                    displayAmount = draft.amount,
                    displayUnit = draft.displayUnit,
                    rules = listOf(IngredientUnitConversion(
                        unit = draft.displayUnit,
                        baseAmountPerUnit = factor,
                        approximate = draft.displayApproximate
                    ))
                )?.copy(conversionApproximate = draft.displayApproximate)
                    ?: return@mapNotNull null
            } else {
                RecipeQuantityRules.freeze(
                    ingredientId = draft.ingredientId,
                    displayAmount = draft.amount,
                    displayUnit = draft.unit
                ) ?: return@mapNotNull null
            }
        }

        if (converted.size != requirements.size) return null

        val convertedPrerequisites = if (mealType == MealType.DINNER) {
            pantryPrerequisites.mapNotNull { draft ->
                val ingredient = ingredients.find {
                    it.id == draft.ingredientId
                } ?: return@mapNotNull null

                if (
                    draft.amount <= 0.0 ||
                    draft.unit.quantityType != ingredient.quantityType
                ) return@mapNotNull null

                RecipePantryPrerequisite(
                    ingredientId = draft.ingredientId,
                    minimumAmountBase = draft.unit.toBase(draft.amount)
                )
            }
        } else {
            emptyList()
        }

        if (
            mealType == MealType.DINNER &&
            convertedPrerequisites.size != pantryPrerequisites.size
        ) return null

        return Recipe(
            id = id,
            name = clean,
            mealType = mealType,
            autoRotationEnabled = autoRotationEnabled,
            prepMinutes = cleanPrepMinutes,
            categoryId = categoryId,
            notes = notes.trim(),
            instructionSteps = instructionSteps.filter { it.text.isNotBlank() }
                .map { it.copy(text = it.text.trim(), level = it.level.coerceIn(0, 1)) },
            sourceUrl = sourceUrl?.trim()?.takeIf { it.isNotBlank() },
            imageUri = imageUri,
            imagePath = imagePath,
            ingredients = RecipeRequirementRules.combineIngredients(converted),
            pantryPrerequisites = RecipeRequirementRules.combinePrerequisites(convertedPrerequisites)
        )
    }

    fun deleteRecipe(recipeId: String) {
        val recipe = recipes.find { it.id == recipeId } ?: return
        val retainedManual = manuallyAddedShoppingIds()

        recipes.removeAll { it.id == recipeId }
        selectedLunchRecipeIds.remove(recipeId)
        plan.keys.forEach { day ->
            if (plan[day] == recipeId) plan[day] = null
        }

        if (weeklySandwichRecipeId == recipeId) {
            weeklySandwichRecipeId = null
            sandwichDay = null
        }

        shoppingChecked.clear()
        shoppingIncluded.clear()
        retainedManual.filter { id -> ingredients.any { it.id == id } }
            .forEach { shoppingIncluded[it] = true }

        val mutations = buildList {
            val planId = weeklyPlanId
            if (planId != null) {
                add(
                    QueuedMutation.ReplaceLunch(
                        weeklyPlanId = planId,
                        recipeIds = selectedLunchRecipeIds.toList()
                    )
                )
                add(
                    QueuedMutation.SetHouseholdSandwich(
                        weeklySandwichRecipeId
                    )
                )
                add(weekStateMutation(planId))
                add(QueuedMutation.ClearShopping(planId))
                shoppingIncluded.filterValues { it }.keys.forEach { ingredientId ->
                    add(QueuedMutation.SetShoppingIncluded(planId, ingredientId, true))
                }
            }

            add(
                QueuedMutation.DeleteRecipe(
                    recipeId = recipeId,
                    imagePath = recipe.imagePath
                )
            )
        }

        enqueueMutations(mutations)
    }

    fun removeSandwichThisWeek() {
        if (!canEditWeek()) return
        if (sandwichDay?.let(::isCompletedDayLocked) == true) {
            lastError = "Den spiste sandwich er låst. Lås dagen op før ændringer."
            return
        }
        if (weeklySandwichRecipeId == null && sandwichDay == null) return

        val retainedManual = manuallyAddedShoppingIds()
        weeklySandwichRecipeId = null
        sandwichDay = null
        persistWeek(clearChecks = true, retainManualIds = retainedManual)
    }

    fun setWeeklySandwichRecipe(recipeId: String) {
        if (!canEditWeek()) return
        if (recipes.none { it.id == recipeId && it.mealType == MealType.DINNER }) return

        val targetDay = if (sandwichDay == null ||
            sandwichDay?.let { dayModes[it] == DayMode.AWAY } == true
        ) {
            WeeklyPlanner.preferredSandwichDay(dayModes)
        } else sandwichDay

        if (sandwichDay?.let(::isCompletedDayLocked) == true ||
            targetDay?.let(::isCompletedDayLocked) == true
        ) {
            lastError = "En spist sandwichdag er låst. Lås dagen op før ændringer."
            return
        }

        val retainedManual = manuallyAddedShoppingIds()
        weeklySandwichRecipeId = recipeId
        sandwichDay = targetDay
        persistWeek(
            clearChecks = true,
            updateHouseholdSandwich = true,
            retainManualIds = retainedManual
        )
    }

    fun toggleEatingAtHome(day: DayOfWeek) {
        if (!canEditWeek()) return
        if (isCompletedDayLocked(day)) {
            lastError = "Dagen er markeret som spist og er låst."
            return
        }
        val result = WeekRules.toggleHome(
            day = day,
            modes = dayModes.toMap(),
            currentSandwichDay = sandwichDay,
            hasSandwichRecipe = weeklySandwichRecipeId != null
        )
        if (result.sandwichDay != sandwichDay &&
            (sandwichDay?.let(::isCompletedDayLocked) == true ||
                    result.sandwichDay?.let(::isCompletedDayLocked) == true)
        ) {
            lastError = "En spist sandwichdag kan ikke flyttes uden at låse dagen op."
            return
        }

        val retainedManual = manuallyAddedShoppingIds()
        syncMap(
            target = dayModes,
            incoming = result.modes
        )
        sandwichDay = result.sandwichDay

        if (dayModes[day] == DayMode.AWAY) {
            lockedDays.remove(day)
        }

        persistWeek(clearChecks = true, retainManualIds = retainedManual)
    }

    fun setDayMaxPrepMinutes(
        day: DayOfWeek,
        maxPrepMinutes: Int?
    ) {
        if (!canEditWeek()) return
        if (isCompletedDayLocked(day)) {
            lastError = "Dagen er markeret som spist og er låst."
            return
        }
        val normalized = maxPrepMinutes?.takeIf { it in 1..1440 }
        dayMaxPrepMinutes[day] = normalized

        val planId = weeklyPlanId ?: return
        enqueueMutation(
            QueuedMutation.SetDayPrep(
                weeklyPlanId = planId,
                day = day.name,
                maxPrepMinutes = normalized
            )
        )
    }

    /** Add each confirmed retail package as its own durable lot. */
    fun addPantryPackages(
        ingredientId: String,
        packageCount: Int,
        amountPerPackage: Double,
        unit: MeasurementUnit,
        opened: Boolean = false,
        bestBefore: String? = null
    ): Boolean {
        val ingredient = ingredients.firstOrNull { it.id == ingredientId } ?: return false
        if (packageCount !in 1..100 || ingredient.quantityType == QuantityType.PACKAGE ||
            unit.quantityType != ingredient.quantityType || !amountPerPackage.isFinite() ||
            amountPerPackage <= 0.0
        ) return false

        if (bestBefore != null && runCatching {
            LocalDate.parse(bestBefore)
        }.isFailure) return false

        val base = unit.toBase(amountPerPackage)
        val total = base * packageCount
        if (!base.isFinite() || base <= 0.0 || base > 1e10 ||
            !total.isFinite() || total > 1e10
        ) return false

        val lots = (1..packageCount).map {
            PantryLot(
                ingredientId = ingredientId,
                originalBase = base,
                remainingBase = base,
                opened = opened,
                legacyUnknown = false,
                bestBefore = bestBefore,
                createdAt = java.time.Instant.now().toString()
            )
        }
        pantryLots.addAll(lots)
        pantry[ingredientId] = (pantry[ingredientId] ?: 0.0) + total
        enqueueMutations(lots.map {
            QueuedMutation.UpsertPantryLot(lot = it, expectedVersion = 0L)
        })
        return true
    }

    fun updatePantryLot(
        lotId: String, remainingBase: Double, opened: Boolean
    ): Boolean {
        val index = pantryLots.indexOfFirst { it.id == lotId }
        if (index < 0 || !remainingBase.isFinite()) return false
        val previous = pantryLots[index]
        val next = previous.copy(
            remainingBase = remainingBase, opened = opened,
            version = previous.version + 1
        )
        if (!PantryLotRules.valid(next)) return false
        if (remainingBase <= 0.0) {
            pantryLots.removeAt(index)
        } else {
            pantryLots[index] = next
        }
        val current = pantry[previous.ingredientId] ?: 0.0
        pantry[previous.ingredientId] =
            (current + remainingBase - previous.remainingBase).coerceAtLeast(0.0)
        enqueueMutation(QueuedMutation.UpsertPantryLot(
            lot = next, expectedVersion = previous.version
        ))
        return true
    }

    /**
     * Manual usage or disposal does not require completing a recipe. Physical
     * lots are consumed opened-first through the existing idempotent server
     * RPC; older total-only stock retains the legacy SetPantry path.
     */
    fun usePantryAmount(
        ingredientId: String,
        amount: Double,
        unit: MeasurementUnit
    ): Boolean {
        val ingredient = ingredients.find { it.id == ingredientId } ?: return false
        if (unit.quantityType != ingredient.quantityType ||
            !amount.isFinite() || amount <= 0.0
        ) return false
        val usedBase = unit.toBase(amount)
        val current = pantry[ingredientId] ?: 0.0
        if (!usedBase.isFinite() || usedBase <= 0.0 || usedBase > 1e10 ||
            !current.isFinite() || current <= 0.0 ||
            usedBase > current
        ) return false

        val liveLots = pantryLots.filter {
            it.ingredientId == ingredientId && it.remainingBase > 0.0
        }
        if (liveLots.isNotEmpty()) {
            val after = PantryLotRules.consume(
                pantryLots.toList(), ingredientId, usedBase
            ) ?: run {
                lastError = "Lagerpakkerne stemmer ikke med beholdningen. Opdatér lageret."
                return false
            }
            // A single offline event is applied at most once by the cloud.
            syncListByKey(pantryLots, after, PantryLot::id)
            pantry[ingredientId] = (current - usedBase).coerceAtLeast(0.0)
            enqueueMutation(QueuedMutation.ConsumePantryLots(
                ingredientId = ingredientId,
                amountBase = usedBase,
                transactionId = UUID.randomUUID().toString()
            ))
        } else {
            setPantry(
                ingredientId,
                (current - usedBase).coerceAtLeast(0.0),
                ingredient.quantityType.baseMeasurementUnit()
            )
        }
        return true
    }

    fun setPantry(
        ingredientId: String,
        amount: Double,
        unit: MeasurementUnit
    ) {
        val ingredient = ingredients.find { it.id == ingredientId } ?: return
        if (unit.quantityType != ingredient.quantityType) return

        if (!amount.isFinite() || amount < 0.0) return
        val base = unit.toBase(amount)
        if (!base.isFinite()) return
        pantry[ingredientId] = base

        enqueueMutation(
            QueuedMutation.SetPantry(
                ingredientId = ingredientId,
                amountBase = base
            )
        )
    }

    /** Credit and receipt are one Room transaction. The UI cannot confirm a failed write. */
    suspend fun recordLocalShoppingPurchase(
        expectedWeekId: String,
        ingredientId: String,
        amountBase: Double
    ): Boolean {
        if (!isLocalOnly) return false
        return mutationQueueMutex.withLock {
            if (!localViewIsCurrent()) {
                lastError = OLD_LOCAL_VIEW
                return@withLock false
            }
            if (weeklyPlanId != expectedWeekId || ingredients.none { it.id == ingredientId } ||
                !amountBase.isFinite() || amountBase <= 0.0 || amountBase > 10_000_000.0
            ) return@withLock false
            val newAmount = (pantry[ingredientId] ?: 0.0) + amountBase
            if (!newAmount.isFinite()) return@withLock false
            val next = currentSnapshot().copy(
                pantry = pantry.toMap() + (ingredientId to newAmount),
                localShoppingReceipts = localShoppingReceipts.toSet() + ingredientId
            )
            // Once the write begins, finish committing and publishing as a unit,
            // even if the dialog is disposed during an Activity recreation.
            withContext(NonCancellable) {
                try {
                    roomCache.save(next)
                } catch (_: Exception) {
                    return@withContext false
                }
                Snapshot.withMutableSnapshot {
                    pantry[ingredientId] = newAmount
                    localShoppingReceipts.add(ingredientId)
                }
                true
            }
        }
    }

    fun consumeRecipeIngredients(
        recipeId: String,
        deductions: Map<String, Double>? = null
    ) {
        val recipe = recipes.find { it.id == recipeId } ?: return
        val updates = mutableMapOf<String, Double>()

        if (deductions != null) {
            deductions.forEach { (ingredientId, deductBase) ->
                if (deductBase > 0.0) {
                    val current = pantry[ingredientId] ?: 0.0
                    val next = (current - deductBase).coerceAtLeast(0.0)
                    updates[ingredientId] = next
                }
            }
        } else {
            updates.putAll(
                PantryRules.remainingAfterCooking(
                    recipe = recipe,
                    pantry = pantry
                )
            )
        }

        if (updates.isEmpty()) return

        var projectedLots = pantryLots.toList()
        val operations = mutableListOf<QueuedMutation>()
        val transactionId = UUID.randomUUID().toString()
        for ((ingredientId, amountBase) in updates) {
            val previous = pantry[ingredientId] ?: 0.0
            val deducted = (previous - amountBase).coerceAtLeast(0.0)
            if (deducted <= 0.0) continue
            if (projectedLots.any { it.ingredientId == ingredientId &&
                    it.remainingBase > 0.0 }) {
                val after = PantryLotRules.consume(projectedLots, ingredientId, deducted)
                if (after == null) {
                    lastError = "Opdatér Lager: pakkerne stemmer ikke med den viste beholdning."
                    return
                }
                projectedLots = after
                operations += QueuedMutation.ConsumePantryLots(
                    ingredientId, deducted, transactionId
                )
            } else {
                operations += QueuedMutation.SetPantry(ingredientId, amountBase)
            }
        }
        syncListByKey(pantryLots, projectedLots, PantryLot::id)
        updates.forEach { (ingredientId, amountBase) ->
            pantry[ingredientId] = amountBase
        }
        enqueueMutations(operations)
    }

    /**
     * Finish a planned dinner and record the explicitly reviewed pantry usage
     * in one offline-sync batch. A second tap cannot consume stock again;
     * corrections to history remain possible in the separate history screen
     * without repeating pantry deductions.
     */
    fun completePlannedDinner(
        date: LocalDate,
        recipeId: String,
        deductions: Map<String, Double>
    ): Boolean {
        if (isPlanning || isWeekChanging) {
            lastError = "Vent til madplanen er opdateret, før du registrerer retten."
            return false
        }
        if (!MealCompletionRules.mayFinish(date, LocalDate.now(), history)) {
            lastError =
                "Dagen er allerede registreret, eller datoen ligger uden for de seneste 90 dage."
            return false
        }
        val recipe = recipes.find { it.id == recipeId && it.mealType == MealType.DINNER }
        if (date in displayedWeekStart..displayedWeekStart.plusDays(6) &&
            recipeFor(date.dayOfWeek)?.id != recipeId
        ) {
            lastError = "Dagens planlagte ret er ændret. Luk vinduet og prøv igen."
            return false
        }
        if (recipe == null) {
            lastError = "Opskriften findes ikke længere."
            return false
        }
        val remaining = MealCompletionRules.remainingAfterMeal(recipe, pantry, deductions)
        if (remaining == null) {
            lastError = "Kontrollér lagerforbruget. En mængde er ugyldig eller større end lageret."
            return false
        }

        val consumptionMutations = mutableListOf<QueuedMutation>()
        val spentByIngredient = linkedMapOf<String, Double>()
        var projectedLots = pantryLots.toList()
        // A stable meal-transaction UUID deduplicates concurrent phone
        // submissions, as well as retries after a lost network response.
        val mealTransactionId = UUID.nameUUIDFromBytes(
            "${householdId}:${date}:${recipeId}".toByteArray(Charsets.UTF_8)
        ).toString()
        remaining.forEach { (ingredientId, newBase) ->
            val oldBase = pantry[ingredientId] ?: 0.0
            val spent = (oldBase - newBase).coerceAtLeast(0.0)
            if (spent <= 0.0) return@forEach
            spentByIngredient[ingredientId] = spent
            if (projectedLots.any { it.ingredientId == ingredientId &&
                    it.remainingBase > 0.0 }) {
                val after = PantryLotRules.consume(projectedLots, ingredientId, spent)
                if (after == null) {
                    lastError = "Lagerpakkerne stemmer ikke med den viste beholdning. Opdatér lageret."
                    return false
                }
                projectedLots = after
                consumptionMutations += QueuedMutation.ConsumePantryLots(
                    ingredientId, spent, mealTransactionId
                )
            } else {
                if (!isLocalOnly) {
                    lastError = "Lageret mangler pakkeoplysninger. Opdatér lageret før måltidet."
                    return false
                }
                consumptionMutations += QueuedMutation.SetPantry(ingredientId, newBase)
            }
        }
        syncListByKey(pantryLots, projectedLots, PantryLot::id)
        remaining.forEach { (ingredientId, value) -> pantry[ingredientId] = value }
        history.add(MealHistoryEntry(recipeId, date))
        // Completion and the persisted day lock share an offline outbox batch.
        val lockMutation = if (date in displayedWeekStart..displayedWeekStart.plusDays(6)) {
            lockedDays.add(date.dayOfWeek)
            weeklyPlanId?.let(::weekStateMutation)
        } else null
        val commitMutations = if (isLocalOnly) {
            consumptionMutations + QueuedMutation.SetMealEaten(
                eatenOn = date.toString(), recipeId = recipeId
            )
        } else {
            listOf(QueuedMutation.CompleteMealWithLots(
                eatenOn = date.toString(),
                recipeId = recipeId,
                deductions = spentByIngredient,
                transactionId = mealTransactionId
            ))
        }
        enqueueMutations(commitMutations + listOfNotNull(lockMutation))
        return true
    }

    /**
     * Confirm or correct the actual dinner eaten on a date. Unconfirmed
     * planning entries are intentionally excluded from meal history.
     */
    fun recordEaten(date: LocalDate, recipeId: String?) {
        if (isPlanning || isWeekChanging) {
            lastError = "Vent til madplanen er opdateret, før du retter historikken."
            return
        }
        if (date.isAfter(LocalDate.now()) ||
            date.isBefore(LocalDate.now().minusDays(89))
        ) {
            lastError = "Vælg en dag inden for de seneste 90 dage."
            return
        }
        if (recipeId != null && recipes.none { it.id == recipeId }) {
            lastError = "Opskriften findes ikke længere."
            return
        }
        if (!isRegisteredMealEditable(date)) {
            lastError = "Det spiste måltid er låst. Lås op før du retter historikken."
            return
        }
        val previous = history.find { it.eatenOn == date }?.recipeId
        if (previous == recipeId) {
            // A confirmation of the existing registration must not leave an
            // already-completed day permanently unlocked in this session.
            editableCompletedDates.remove(date)
            if (recipeId != null && date in displayedWeekStart..displayedWeekStart.plusDays(6)) {
                lockedDays.add(date.dayOfWeek)
                persistWeek()
            }
            return
        }

        history.removeAll { it.eatenOn == date }
        if (recipeId != null) {
            history.add(MealHistoryEntry(recipeId, date))
        }
        // Editing a historic entry is a one-time operation; relock afterwards.
        editableCompletedDates.remove(date)
        val lockMutation = if (date in displayedWeekStart..displayedWeekStart.plusDays(6)) {
            if (recipeId == null) lockedDays.remove(date.dayOfWeek)
            else lockedDays.add(date.dayOfWeek)
            weeklyPlanId?.let(::weekStateMutation)
        } else null
        enqueueMutations(
            listOf(
                QueuedMutation.SetMealEaten(
                    eatenOn = date.toString(),
                    recipeId = recipeId
                )
            ) + listOfNotNull(lockMutation)
        )
    }

    fun generateWeek() {
        if (isPlanning || isWeekChanging || weeklyPlanId == null) return
        if (isWeekRegenerationLocked()) {
            lastError = "Ugen indeholder spiste måltider. Lås genplanlægning op først."
            return
        }

        val recipesSnapshot = recipes.toList()
        val pantrySnapshot = pantry.toMap()
        val modeSnapshot = dayModes.toMap()
        val maxPrepSnapshot = dayMaxPrepMinutes.toMap()
        val planSnapshot = plan.toMap()
        val lockSnapshot = lockedDays.toSet() +
                WeekRules.completedDaysForWeek(displayedWeekStart, history).filter {
                    isCompletedDayLocked(it)
                }
        val historySnapshot = history.toList()
        val weightsSnapshot = plannerWeights
        val proteinIngredientIds = ingredients
            .asSequence()
            .filter { it.isProtein }
            .map { it.id }
            .toSet()
        val sandwichRecipe = weeklySandwichRecipeId
        val currentSandwichDay = sandwichDay
        val weekStartSnapshot = displayedWeekStart
        val retainedManual = manuallyAddedShoppingIds()

        isPlanning = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.Default) {
                    WeeklyPlanner.generate(
                        recipes = recipesSnapshot,
                        pantry = pantrySnapshot,
                        dayModes = modeSnapshot,
                        maxPrepMinutesByDay = maxPrepSnapshot,
                        weeklySandwichRecipeId = sandwichRecipe,
                        currentPlan = planSnapshot,
                        currentSandwichDay = currentSandwichDay,
                        lockedDays = lockSnapshot,
                        history = historySnapshot,
                        proteinIngredientIds = proteinIngredientIds,
                        weekStart = weekStartSnapshot,
                        weights = weightsSnapshot
                    )
                }

                plan.putAll(result.plan)
                sandwichDay = result.sandwichDay
                persistWeek(clearChecks = true, retainManualIds = retainedManual)
            } catch (_: Exception) {
                lastError =
                    "Madplanen kunne ikke opdateres. Prøv igen."
            } finally {
                isPlanning = false
            }
        }
    }

    fun reroll(day: DayOfWeek) {
        if (!canEditWeek() || isPlanning) return
        if (isWeekRegenerationLocked() || isCompletedDayLocked(day)) {
            lastError = "Ugen eller dagen er låst efter registrering af et måltid."
            return
        }
        if (
            day in lockedDays ||
            dayModes[day] == DayMode.AWAY ||
            day == sandwichDay
        ) return

        val recipesSnapshot = recipes.toList()
        val pantrySnapshot = pantry.toMap()
        val modeSnapshot = dayModes.toMap()
        val maxPrepSnapshot = dayMaxPrepMinutes.toMap()
        val planSnapshot = plan.toMap()
        val historySnapshot = history.toList()
        val weightsSnapshot = plannerWeights
        val weekStartSnapshot = displayedWeekStart
        val proteinIngredientIds = ingredients
            .asSequence()
            .filter { it.isProtein }
            .map { it.id }
            .toSet()
        val retainedManual = manuallyAddedShoppingIds()

        isPlanning = true
        scope.launch {
            try {
                val updated = withContext(Dispatchers.Default) {
                    WeeklyPlanner.rerollDay(
                        day = day,
                        recipes = recipesSnapshot,
                        pantry = pantrySnapshot,
                        dayModes = modeSnapshot,
                        maxPrepMinutesByDay = maxPrepSnapshot,
                        weeklySandwichRecipeId = weeklySandwichRecipeId,
                        sandwichDay = sandwichDay,
                        currentPlan = planSnapshot,
                        history = historySnapshot,
                        proteinIngredientIds = proteinIngredientIds,
                        weekStart = weekStartSnapshot,
                        weights = weightsSnapshot
                    )
                }

                if (isWeekRegenerationLocked() || isCompletedDayLocked(day)) return@launch
                plan.putAll(updated)
                persistWeek(clearChecks = true, retainManualIds = retainedManual)
            } catch (_: Exception) {
                lastError =
                    "Retten kunne ikke skiftes. Prøv igen."
            } finally {
                isPlanning = false
            }
        }
    }

    fun moveSandwich() {
        if (!canEditWeek()) return
        if (weeklySandwichRecipeId == null) return
        val nextDay = WeekRules.nextSandwichDay(
            current = sandwichDay,
            modes = dayModes.toMap()
        )
        if (sandwichDay?.let(::isCompletedDayLocked) == true ||
            nextDay?.let(::isCompletedDayLocked) == true
        ) {
            lastError = "En spist sandwichdag er låst. Lås dagen op først."
            return
        }

        val retainedManual = manuallyAddedShoppingIds()
        sandwichDay = nextDay
        persistWeek(clearChecks = true, retainManualIds = retainedManual)
    }

    fun sandwichDay(): DayOfWeek? = sandwichDay

    fun canMake(recipe: Recipe): Boolean =
        PantryRules.canMake(
            recipe = recipe,
            pantry = pantry
        )

    fun recipeFor(day: DayOfWeek): Recipe? {
        if (dayModes[day] == DayMode.AWAY) return null

        val id = if (
            day == sandwichDay &&
            weeklySandwichRecipeId != null
        ) {
            weeklySandwichRecipeId
        } else {
            plan[day]
        }

        return id?.let(recipesById::get)
    }

    fun shoppingItems(): List<ShoppingItem> {
        val totals = mutableMapOf<String, Double>()
        val recipesById = recipes.associateBy { it.id }

        orderedWeekDays.forEach { day ->
            if (dayModes[day] == DayMode.AWAY) return@forEach

            val recipeId = if (
                day == sandwichDay &&
                weeklySandwichRecipeId != null
            ) {
                weeklySandwichRecipeId
            } else {
                plan[day]
            }

            val recipe = recipeId?.let(recipesById::get) ?: return@forEach
            recipe.ingredients.forEach { req ->
                totals[req.ingredientId] =
                    (totals[req.ingredientId] ?: 0.0) + req.amountBase
            }
        }

        selectedLunchRecipeIds.forEach { recipeId ->
            val recipe = recipesById[recipeId]
                ?.takeIf { it.mealType == MealType.LUNCH }
                ?: return@forEach

            recipe.ingredients.forEach { req ->
                totals[req.ingredientId] =
                    (totals[req.ingredientId] ?: 0.0) + req.amountBase
            }
        }

        val ingredientsById = ingredients.associateBy { it.id }
        val categoriesById = ingredientCategories.associateBy { it.id }

        val plannedItems = totals.mapNotNull { (ingredientId, requiredBase) ->
            val ingredient = ingredientsById[ingredientId]
                ?: return@mapNotNull null
            if (!ShoppingIngredientRules.isAutomaticallyPurchased(ingredient)) return@mapNotNull null

            val extra = shoppingExtra[ingredientId]?.takeIf { it > 0.0 } ?: 0.0
            ShoppingItem(
                ingredient = ingredient,
                requiredBase = requiredBase + extra,
                pantryBase = pantry[ingredientId] ?: 0.0,
                extraBase = extra
            )
        }
        // Existing shopping_inclusions already syncs across household members.
        // Explicitly included ingredient IDs that are not needed by recipes
        // appear as independent shopping-list rows (one row per ingredient).
        val manualItems = ManualShoppingRules.additionalItems(
            planned = plannedItems,
            ingredients = ingredients,
            pantry = pantry,
            inclusion = shoppingIncluded,
            extras = shoppingExtra
        )
        return (plannedItems + manualItems).sortedWith(
            compareBy(
                {
                    categoriesById[it.ingredient.shoppingCategoryId]
                        ?.position
                        ?: Int.MAX_VALUE
                },
                {
                    categoriesById[it.ingredient.shoppingCategoryId]
                        ?.name
                        ?.lowercase()
                        ?: "andet"
                },
                { it.ingredient.name.lowercase() }
            )
        )
    }

    fun lunchRecipes(): List<Recipe> {
        val recipesById = recipes.associateBy { it.id }
        return selectedLunchRecipeIds.mapNotNull { recipeId ->
            recipesById[recipeId]
                ?.takeIf { it.mealType == MealType.LUNCH }
        }
    }

    private fun persistLunchChange(retainedManual: Set<String>) {
        val planId = weeklyPlanId ?: return
        shoppingChecked.clear()
        shoppingIncluded.clear()
        retainedManual.forEach { id ->
            if (ingredients.any { it.id == id }) shoppingIncluded[id] = true
        }
        enqueueMutations(buildList {
            add(QueuedMutation.ReplaceLunch(planId, selectedLunchRecipeIds.toList()))
            add(QueuedMutation.ClearShopping(planId))
            shoppingIncluded.filterValues { it }.keys.forEach { id ->
                add(QueuedMutation.SetShoppingIncluded(planId, id, true))
            }
        })
    }

    fun addLunchRecipe(recipeId: String) {
        if (!canEditWeek()) return
        val recipe = recipes.find {
            it.id == recipeId && it.mealType == MealType.LUNCH
        } ?: return
        if (recipe.id in selectedLunchRecipeIds) return

        val retainedManual = manuallyAddedShoppingIds()
        selectedLunchRecipeIds += recipe.id
        persistLunchChange(retainedManual)
    }

    fun removeLunchRecipe(recipeId: String) {
        if (!canEditWeek() || recipeId !in selectedLunchRecipeIds) return
        val retainedManual = manuallyAddedShoppingIds()
        selectedLunchRecipeIds.remove(recipeId)
        persistLunchChange(retainedManual)
    }

    /**
     * Adds a recipe-independent line to the current household week's list.
     * Reuses an existing ingredient (case-insensitive) or creates it and
     * enqueues the ingredient before the shopping inclusion mutation.
     */
    fun addShoppingIngredient(name: String, type: QuantityType): Boolean {
        if (!canEditWeek()) return false
        val normalized = name.normalizedDisplayName()
        if (normalized.isBlank()) {
            lastError = "Skriv navnet på den vare, der mangler."
            return false
        }
        val existing = ingredients.firstOrNull {
            it.name.trim().equals(normalized, ignoreCase = true)
        }
        if (existing?.neverBuy == true) {
            // The server intentionally rejects purchase credit for neverBuy.
            // Do not add a line that the user will be unable to record.
            lastError = "Ingrediensen er markeret 'Køb aldrig'. Ret dette på ingrediensen først."
            return false
        }
        if (existing != null && shoppingItems().any {
                it.ingredient.id == existing.id && isShoppingIncluded(existing.id)
            }
        ) {
            lastError = "${existing.name} står allerede på indkøbslisten."
            return false
        }
        val ingredient = existing ?: Ingredient(
            id = UUID.randomUUID().toString(),
            name = normalized,
            quantityType = type,
            preferredUnit = MeasurementUnit.defaultFor(type)
        ).also { ingredients.add(it) }

        shoppingIncluded[ingredient.id] = true
        shoppingChecked[ingredient.id] = false
        val id = weeklyPlanId ?: return false
        // One durable outbox batch guarantees that a newly created ingredient
        // is synced before its shopping inclusion's foreign key is referenced.
        enqueueMutations(
            buildList {
                if (existing == null) add(QueuedMutation.UpsertIngredient(ingredient))
                add(QueuedMutation.SetShoppingIncluded(id, ingredient.id, true))
                add(QueuedMutation.SetShoppingChecked(id, ingredient.id, false))
            }
        )
        return true
    }

    fun isShoppingIncluded(ingredientId: String): Boolean =
        shoppingIncluded[ingredientId] ?: true

    fun setShoppingIncluded(
        ingredientId: String,
        included: Boolean
    ) {
        if (!canEditWeek()) return
        shoppingIncluded[ingredientId] = included
        if (!included) {
            shoppingChecked[ingredientId] = false
        }

        val id = weeklyPlanId ?: return
        enqueueMutation(
            QueuedMutation.SetShoppingIncluded(
                weeklyPlanId = id,
                ingredientId = ingredientId,
                included = included
            )
        )
    }

    /**
     * Ask for [amountBase] more of an ingredient than the recipes need, e.g.
     * milk for coffee. A value of zero (or less) removes the extra.
     */
    fun setShoppingExtra(
        ingredientId: String,
        amountBase: Double
    ) {
        if (!canEditWeek()) return
        if (!amountBase.isFinite() || amountBase > MAX_SHOPPING_EXTRA_BASE) {
            lastError = "Mængden er ugyldig."
            return
        }
        if (amountBase > 0.0) {
            shoppingExtra[ingredientId] = amountBase
        } else {
            shoppingExtra.remove(ingredientId)
        }
        val id = weeklyPlanId ?: return
        enqueueMutation(
            QueuedMutation.SetShoppingExtra(
                weeklyPlanId = id,
                ingredientId = ingredientId,
                amountBase = amountBase.coerceAtLeast(0.0)
            )
        )
    }

    fun setShoppingChecked(
        ingredientId: String,
        checked: Boolean
    ) {
        if (!canEditWeek()) return
        if (!isShoppingIncluded(ingredientId) && checked) return
        shoppingChecked[ingredientId] = checked
        val id = weeklyPlanId ?: return
        enqueueMutation(
            QueuedMutation.SetShoppingChecked(
                weeklyPlanId = id,
                ingredientId = ingredientId,
                checked = checked
            )
        )
    }

    fun submitFeedback(
        message: String,
        onResult: (Boolean) -> Unit
    ) {
        val clean = message.trim()
        if (clean.length < 3) {
            onResult(false)
            return
        }

        scope.launch {
            try {
                repository.submitFeedback(clean)
                onResult(true)
            } catch (_: Exception) {
                onResult(false)
            }
        }
    }

    fun formatBaseAmount(
        ingredient: Ingredient,
        amountBase: Double
    ): String {
        val unit = ingredient.preferredUnit
        val value = unit.fromBase(amountBase)
        return "${formatNumber(value)} ${unit.labelFor(value)}"
    }

    /**
     * Navigate between server-backed weekly plans. All pending changes are
     * persisted before switching, and each week has its own plan/checks/locks.
     * The local-only mode keeps the existing single-week behavior for now.
     */
    fun changeDisplayedWeek(offsetWeeks: Long) {
        if (offsetWeeks == 0L || isWeekChanging || isPlanning || isLocalOnly) return
        val target = displayedWeekStart.plusWeeks(offsetWeeks)
        isWeekChanging = true
        scope.launch {
            try {
                // A user action marks its state immediately, then enqueues
                // asynchronously. Wait for those enqueues before draining and
                // replacing the active week snapshot.
                awaitPendingMutationEnqueues()
                mutationQueueMutex.withLock {
                    if (offlineSyncQueue.hasPendingMutations()) {
                        offlineSyncQueue.drainInApp(repository)
                    }
                    if (offlineSyncQueue.hasPendingMutations()) {
                        // Never replace the only cached snapshot while the
                        // previous week's optimistic writes still need syncing.
                        lastError =
                            "Ugeskift er sat på pause, fordi lokale ændringer endnu ikke er synkroniseret. " +
                                    "Dine data er ikke slettet. Prøv igen efter synkronisering."
                        return@launch
                    }
                    reloadMutex.withLock {
                        val week = repository.loadWeekSnapshot(target)
                        val shopping = repository.loadShoppingSnapshot(week.weeklyPlanId)

                        // Persist the complete target view first. If disk
                        // persistence fails, the UI stays on its previous week
                        // instead of showing an incompletely saved transition.
                        val nextSnapshot = currentSnapshot().copy(
                            dayModes = week.dayModes,
                            dayMaxPrepMinutes = week.dayMaxPrepMinutes,
                            plan = week.plan,
                            lockedDays = week.lockedDays,
                            selectedLunchRecipeIds = week.selectedLunchRecipeIds,
                            weeklyPlanId = week.weeklyPlanId,
                            weeklySandwichRecipeId = week.weeklySandwichRecipeId,
                            sandwichDay = week.sandwichDay,
                            shoppingChecked = shopping.checked,
                            shoppingIncluded = shopping.included,
                            viewWeekStart = target
                        )
                        roomCache.save(nextSnapshot)
                        Snapshot.withMutableSnapshot {
                            applyWeekSnapshot(week)
                            applyShoppingSnapshot(shopping)
                            displayedWeekStart = target
                            editableCompletedDates.clear()
                            unlockedRegenerationWeeks.clear()
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                lastError = "Ugen kunne ikke hentes. Tjek forbindelsen og prøv igen."
            } finally {
                isWeekChanging = false
            }
        }
    }

    fun showCurrentWeek() {
        if (isWeekChanging || isPlanning || isLocalOnly) return
        val current = currentWeekStart()
        val delta = java.time.temporal.ChronoUnit.WEEKS.between(displayedWeekStart, current)
        changeDisplayedWeek(delta)
    }

    private fun currentWeekStart(): LocalDate =
        LocalDate.now().with(
            TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)
        )

    private fun formatNumber(value: Double): String =
        amountFormatter.format(value)
}
