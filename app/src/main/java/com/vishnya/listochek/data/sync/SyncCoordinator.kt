package com.vishnya.listochek.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.room.withTransaction
import androidx.work.WorkManager
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.functions.FirebaseFunctions
import com.vishnya.listochek.data.ShoppingListRepository
import com.vishnya.listochek.family.FamilyAction
import com.vishnya.listochek.family.FamilyState
import com.vishnya.listochek.family.FirebaseFamilyRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

internal data class ImportConsent(val previous: Profile?, val target: Scope, val session: Long) {
    fun requiresApproval(approval: ImportConsent?): Boolean {
        // У старой локальной базы может не быть сведений о владельце списка.
        val firstCloudImport = previous == null && !com.vishnya.listochek.BuildConfig.DEMO
        val different = previous != null && previous.scope != target
        return (firstCloudImport || different) && approval != this
    }
}

internal enum class Cloud { Synced, Syncing, Offline, Error, Capacity, Invalid, Isolated }

internal fun Profile.confirmedBy(active: Scope?, head: Pending?, list: Long?, catalog: Long?, sets: Long?): Boolean =
    ready && scope == active && head == null && list == revision &&
        catalogCursor >= 0 && catalogCursor >= catalogTarget && catalog == catalogCursor &&
        setsImported && setCursor >= 0 && setCursor >= setTarget && sets == setCursor

internal class SyncCoordinator(context: Context, private val repository: ShoppingListRepository) : DefaultLifecycleObserver {
    private val auth = FirebaseAuth.getInstance()
    private val provider = FirebaseSyncProvider(auth, FirebaseFunctions.getInstance("me-west1"))
    private val db = repository.database
    private val store = db.syncStore()
    private val families = FirebaseFamilyRepository(context, notifyCoordinator = false)
    private val network = context.getSystemService(ConnectivityManager::class.java)
    private val manager = WorkManager.getInstance(context)
    private val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val delivery = Mutex()
    private val mutableCloud = MutableStateFlow<Cloud?>(null)
    val cloud = mutableCloud.asStateFlow()
    private var consent: ImportConsent? = null
    private var foreground = false
    private var authSeen = false
    private var isolated = false
    private var profile: Profile? = null
    private var head: Pending? = null
    private var removedRejectedItem = false
    private var listener: (() -> Unit)? = null
    private var refreshJob: Job? = null
    private var receiveJob: Job? = null
    private var latest: JSONObject? = null
    private var observedRevision: Long? = null
    private var observedCatalog: Long? = null
    private var observedSets: Long? = null
    private var problem: Cloud? = null
    @Volatile private var confirmed: Scope? = null
    @Volatile private var local: Scope? = null
    @Volatile private var session = 0L
    private val conflicts = Channel<Pair<Scope, SyncConflict>>(Channel.BUFFERED)
    val skipped = conflicts.receiveAsFlow().transform { (scope, conflict) ->
        if (scope == active()) emit(conflict)
    }
    private var deliveryJob: Job? = null
    private var listenerGeneration = 0L
    private val engine = SyncEngine(context, db, provider, ::active, session = { session },
        conflict = { conflict -> active()?.let { conflicts.trySend(it to conflict) } })
    private var online = connected()

    private fun active() = confirmed?.takeIf { auth.currentUser?.uid == it.uid }

    init {
        repository.coordinator = this
        db.syncScope = { local?.takeIf { it.uid == auth.currentUser?.uid } }
        jobs.launch {
            db.invalidationTracker.createFlow("sync_profile", "sync_outbox")
                .map {
                    db.withTransaction {
                        val pending = store.head()
                        val removed = pending?.fullHash != null && pending.addedId()?.let {
                            db.shoppingItemDao().findById(it) == null
                        } == true
                        Triple(store.profile(), pending, removed)
                    }
                }
                .distinctUntilChanged()
                .collect { (current, pending, removed) ->
                    val recoverable = removed && pending?.failure?.startsWith("FULL:") == true
                    removedRejectedItem = removed
                    val changed = pending?.operationId != head?.operationId
                    profile = current
                    head = pending
                    if (!isolated && current != null && local == null && current.uid == auth.currentUser?.uid) local = current.scope
                    if (current != null && current.uid != auth.currentUser?.uid && confirmed == null) problem = Cloud.Isolated
                    if (current != null && pending == null && (current.catalogCursor in 0 until current.catalogTarget || current.setsPending) && current.scope == active()) wake(current)
                    if (pending != null && current != null &&
                        ((changed && pending.failure == null) || recoverable)) {
                        if (current.scope == active()) wake(current)
                        else if (!isolated && current.uid == auth.currentUser?.uid && problem != Cloud.Isolated)
                            scheduleSync(manager, current)
                    }
                    update()
                }
        }
        auth.addAuthStateListener {
            SyncLog.event("auth", "signedIn=${it.currentUser != null}")
            if (authSeen) stop()
            authSeen = true
            if (foreground) refresh()
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = networkChanged()
            override fun onLost(network: Network) = networkChanged()
        }
        // При смене Wi-Fi и мобильной сети важна сеть по умолчанию для приложения.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            network.registerDefaultNetworkCallback(callback)
        } else {
            network.registerNetworkCallback(NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), callback)
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    private fun connected() = network.getNetworkCapabilities(network.activeNetwork)
        ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true

    private fun networkChanged() {
        jobs.launch {
            online = connected()
            if (online && foreground) refresh()
            update()
        }
    }

    override fun onStart(owner: LifecycleOwner) {
        SyncLog.event("start")
        foreground = true
        refresh()
    }

    override fun onStop(owner: LifecycleOwner) {
        SyncLog.event("stop")
        foreground = false
        refreshJob?.cancel()
        unsubscribe()
    }

    private fun unsubscribe() {
        listenerGeneration++
        if (listener != null) SyncLog.event("listener_stop")
        listener?.invoke()
        listener = null
        receiveJob?.cancel()
        latest = null
        observedRevision = null
        observedCatalog = null
        observedSets = null
    }

    fun membershipChanged(uid: String, state: FamilyState) {
        if (auth.currentUser?.uid != uid) return
        val family = (state as? FamilyState.Active)?.family
        val current = confirmed ?: local
        if (state is FamilyState.Empty || (current != null && family != null &&
                current != Scope(uid, family.id, family.me.membershipId))) stop()
    }

    private fun stop() {
        session++
        consent = null
        SyncLog.event("isolated", "session=$session")
        confirmed = null
        local = null
        isolated = true
        deliveryJob?.cancel()
        refreshJob?.cancel()
        unsubscribe()
        profile?.let { manager.cancelUniqueWork("sync-${it.importId}") }
        problem = if (profile != null) Cloud.Isolated else null
        update()
    }

    fun refresh() = refresh(null)

    private fun refresh(approval: ImportConsent?, retry: Boolean = false) {
        refreshJob?.cancel()
        refreshJob = jobs.launch {
            val uid = auth.currentUser?.uid
            if (uid == null) {
                stop()
                return@launch
            }
            online = connected()
            if (!online) {
                update()
                return@launch
            }
            try {
                val started = SyncLog.now()
                val state = families.execute(uid, FamilyAction.Get, null).state
                SyncLog.event("membership", "state=${state.javaClass.simpleName}", started)
                if (uid != auth.currentUser?.uid || !foreground) return@launch
                when (state) {
                    is FamilyState.Active -> connect(Scope(uid, state.family.id, state.family.me.membershipId), approval, retry)
                    is FamilyState.Empty -> stop()
                    is FamilyState.Offline -> {
                        online = false
                        update()
                    }
                    else -> {
                        problem = Cloud.Error
                        update()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                SyncLog.event("connect_error", "type=${failure.javaClass.simpleName}")
                if (failure is Rejected && failure.message == "PERMISSION_DENIED") {
                    stop()
                    return@launch
                }
                problem = when (failure.message) {
                    "capacity" -> Cloud.Capacity
                    "invalid item" -> Cloud.Invalid
                    else -> Cloud.Error
                }
                update()
            }
        }
    }

    private suspend fun connect(scope: Scope, approval: ImportConsent?, retry: Boolean) {
        if (confirmed != null && confirmed != scope) {
            stop()
            refresh()
            return
        }
        if (!provider.canSync(scope) || !foreground) {
            stop()
            return
        }
        val current = store.profile()
        val different = current != null && current.scope != scope
        if (ImportConsent(current, scope, session).requiresApproval(approval)) {
            stop()
            consent = ImportConsent(current, scope, session)
            if (current == null) SyncLog.event("first_import_consent")
            else SyncLog.event("profile_blocked", "accountChanged=${current.uid != scope.uid} familyChanged=${current.familyId != scope.familyId} memberChanged=${current.membershipId != scope.membershipId}")
            update()
            return
        }
        consent = null
        if (confirmed != scope) unsubscribe()
        isolated = false
        confirmed = scope
        local = scope
        problem = null
        update()
        val connected = engine.connect(scope, current.takeIf { different })
        if (active() != scope || !foreground) return
        if (retry) db.withTransaction {
            val pending = store.head() ?: return@withTransaction
            if (pending.scope == active() && pending.failure != null && pending.lease == null) {
                val failure = if (pending.failure.startsWith("STOP:") || pending.failure.startsWith("RECOVER:"))
                    "RECOVER:${pending.fullHash}" else null
                store.update(pending.copy(failure = failure, retryAt = 0))
            }
        }
        if (listener == null) {
            SyncLog.event("listener_start")
            val generation = listenerGeneration
            listener = provider.listen(scope) { result ->
                if (generation == listenerGeneration && foreground && active() == scope) {
                    result.fold({ snapshot ->
                        if (snapshot == null) {
                            receiveJob?.cancel()
                            latest = null
                            observedRevision = null
                            observedCatalog = null
                            observedSets = null
                            update()
                        } else {
                            SyncLog.event("snapshot", "revision=${snapshot.optLong("revision")}")
                            latest = snapshot
                            receive(scope)
                        }
                    }, { error ->
                        SyncLog.event("listener_error", "type=${error.javaClass.simpleName}")
                        if (error is Rejected || (error as? FirebaseFirestoreException)?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED)
                            stop()
                        else {
                            unsubscribe()
                            problem = Cloud.Error
                            update()
                        }
                    })
                }
            }
        }
        if (store.head()?.let { it.failure == null || it.fullHash != null } == true ||
            connected.catalogCursor in 0 until connected.catalogTarget || connected.setsPending) wake(connected)
        update()
    }

    private fun receive(scope: Scope) {
        val snapshot = latest ?: return
        receiveJob?.cancel()
        receiveJob = jobs.launch {
            try {
                val catalogRevision = snapshot.optLong("catalogRevision", -1)
                if (catalogRevision >= 0) engine.observeCatalog(scope, catalogRevision)
                if (engine.receive(scope, snapshot)) {
                    observedCatalog = catalogRevision
                    observedSets = snapshot.optLong("setRevision", -1)
                    observedRevision = snapshot.getLong("revision")
                    if (problem == Cloud.Error && catalogRevision >= 0) problem = null
                }
                update()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is Rejected) stop()
                else {
                    problem = Cloud.Error
                    update()
                }
            }
        }
    }

    private fun wake(profile: Profile) {
        scheduleSync(manager, profile)
        if (foreground && online && deliveryJob?.isActive != true) {
            deliveryJob = jobs.launch { drain(profile) }
        }
    }

    suspend fun work(id: String): Boolean = kotlinx.coroutines.withContext(Dispatchers.Main.immediate) {
        runWorker(id)
    }

    private suspend fun runWorker(id: String): Boolean {
        val start = session
        val current = store.profile() ?: return true
        val pending = store.head()
        if (pending == null && current.catalogCursor !in 0 until current.catalogTarget && !current.setsPending) return true
        if (start != session || isolated) return true
        if (current.importId != id || pending != null && pending.scope != current.scope) return true
        if (pending?.failure != null && pending.fullHash == null) return true
        if (auth.currentUser?.uid != current.uid) return true
        // Проверка familySync внутри серверной транзакции обязательна и для foreground.
        // Worker использует уже подтверждённое членство текущей сессии.
        if (foreground && active() == current.scope) return drain(current)
        val started = SyncLog.now()
        val state = families.execute(current.uid, FamilyAction.Get, null).state
        SyncLog.event("worker_membership", "state=${state.javaClass.simpleName}", started)
        if (start != session || auth.currentUser?.uid != current.uid) return true
        if (state is FamilyState.Offline || state is FamilyState.Error) return false
        val family = (state as? FamilyState.Active)?.family
        if (family?.id != current.familyId || family.me.membershipId != current.membershipId) {
            stop()
            return true
        }
        try {
            if (!provider.canSync(current.scope)) {
                stop()
                return true
            }
        } catch (failure: Rejected) {
            stop()
            return true
        } catch (failure: java.io.IOException) {
            return false
        }
        if (store.profile()?.importId != id || start != session || auth.currentUser?.uid != current.uid) return true
        confirmed = current.scope
        local = current.scope
        return drain(current)
    }

    private suspend fun drain(current: Profile, started: Long = SyncLog.now()): Boolean = delivery.withLock {
        SyncLog.event("drain", "foreground=$foreground", started)
        val generation = session
        if (active() != current.scope || store.profile()?.importId != current.importId) return@withLock true
        try {
            while (true) {
                if (generation != session || active() != current.scope) return@withLock true
                when (engine.deliver()) {
                    Delivery.Sent -> {
                        problem = null
                        if (foreground) receive(current.scope)
                    }
                    Delivery.Recover -> continue
                    Delivery.Idle -> return@withLock true
                    Delivery.Waiting -> {
                        update()
                        return@withLock false
                    }
                    Delivery.Blocked -> {
                        val failure = store.head()?.failure
                        if (generation == session && failure in listOf("PERMISSION_DENIED", "UNAUTHENTICATED")) stop()
                        update()
                        return@withLock true
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (generation == session) {
                if (failure is Rejected && failure.message in listOf("PERMISSION_DENIED", "UNAUTHENTICATED")) stop()
                else {
                    problem = Cloud.Error
                    update()
                }
            }
            true
        }
    }

    fun rejectedName(): String? {
        val pending = head ?: return null
        if (pending.fullHash == null || pending.addedId() == null) return null
        return JSONObject(pending.payload).getJSONArray("items").getJSONObject(0).getString("name")
    }

    fun importConsent() = consent

    // Состояние координатора в момент композиции, а не подтверждение отрисовки кадра.
    fun logUi(event: String, fields: String) {
        SyncLog.event(event, "$fields profileRevision=${profile?.revision} headOp=${head?.let { SyncLog.trace(it.operationId) }}")
    }

    fun approveImport(approval: ImportConsent) {
        if (approval == consent && foreground) refresh(approval)
    }

    fun retry() {
        SyncLog.event("retry")
        jobs.launch {
            unsubscribe()
            refresh(null, retry = true)
        }
    }

    private fun update() {
        val current = profile
        val next = when {
            auth.currentUser == null -> null
            consent != null -> Cloud.Isolated
            current == null && confirmed == null -> null
            problem == Cloud.Isolated -> Cloud.Isolated
            !online -> Cloud.Offline
            problem != null -> problem
            current?.catalogCursor == -1L && observedCatalog == -1L -> Cloud.Error
            current?.setCursor == -1L && observedRevision != null -> Cloud.Error
            head?.failure?.startsWith("STOP:") == true -> Cloud.Error
            removedRejectedItem && head?.failure?.startsWith("FULL:") == true -> Cloud.Error
            head?.failure?.startsWith("RECOVER:") == true -> Cloud.Syncing
            head?.failure == "FAILED_PRECONDITION" || head?.fullHash != null -> Cloud.Capacity
            head?.failure == "INVALID_ARGUMENT" -> Cloud.Invalid
            head?.failure != null -> Cloud.Error
            current?.confirmedBy(active(), head, observedRevision, observedCatalog, observedSets) == true -> Cloud.Synced
            else -> Cloud.Syncing
        }
        if (next != mutableCloud.value) SyncLog.event("cloud", "state=$next")
        mutableCloud.value = next
    }
}
