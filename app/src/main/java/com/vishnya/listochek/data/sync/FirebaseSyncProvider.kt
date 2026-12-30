package com.vishnya.listochek.data.sync

import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Source
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject

internal class FirebaseSyncProvider(
    private val auth: FirebaseAuth,
    private val functions: FirebaseFunctions,
    private val firestore: FirebaseFirestore = FirebaseFirestore.getInstance(),
) : SyncProvider {
    override suspend fun exchange(profile: Profile, operation: JSONObject) = send(profile, operation, null)

    override suspend fun recover(profile: Profile, operation: JSONObject, hash: String) = send(profile, operation, hash)

    private suspend fun send(profile: Profile, operation: JSONObject, hash: String?): JSONObject {
        val scope = profile.scope
        checkAccount(scope)
        val request = mutableMapOf<String, Any>(
            "protocol" to 2, "clientId" to profile.importId, "sequence" to profile.sequence + 1,
            "familyId" to scope.familyId, "membershipId" to scope.membershipId,
            "operations" to listOf(encode(operation)),
        )
        if (hash != null) request["recover"] = hash
        val reply = functions.getHttpsCallable("familySync").withTimeout(35, TimeUnit.SECONDS)
            .call(request).awaitResult()
        checkAccount(scope)
        return JSONObject(reply.data as Map<*, *>)
    }

    override suspend fun catalog(profile: Profile, operation: JSONObject?): JSONObject? {
        val scope = profile.scope
        checkAccount(scope)
        val request = mutableMapOf<String, Any>(
            "protocol" to 3, "clientId" to profile.importId,
            "familyId" to scope.familyId, "membershipId" to scope.membershipId,
        )
        if (operation == null) request["after"] = profile.catalogCursor.coerceAtLeast(0)
        else {
            request["sequence"] = profile.catalogSequence + 1
            request["operationId"] = operation.getString("operationId")
            request["initial"] = operation.getBoolean("initial")
            request["changes"] = requireNotNull(encode(operation.getJSONArray("changes")))
        }
        val reply = try {
            functions.getHttpsCallable("familySync").withTimeout(35, TimeUnit.SECONDS)
                .call(request).awaitResult()
        } catch (failure: Rejected) {
            if (profile.catalogCursor < 0 && failure.message == "INVALID_ARGUMENT") return null
            throw failure
        }
        checkAccount(scope)
        return JSONObject(reply.data as Map<*, *>)
    }

    override suspend fun sets(profile: Profile, operation: JSONObject?): JSONObject? {
        val scope = profile.scope
        checkAccount(scope)
        val request = mutableMapOf<String, Any>(
            "protocol" to 4, "clientId" to profile.importId,
            "familyId" to scope.familyId, "membershipId" to scope.membershipId,
        )
        if (operation != null) {
            request["sequence"] = profile.setSequence + 1
            request["operationId"] = operation.getString("operationId")
            request["change"] = requireNotNull(encode(operation.getJSONObject("change")))
        }
        val reply = try {
            functions.getHttpsCallable("familySync").withTimeout(35, TimeUnit.SECONDS)
                .call(request).awaitResult()
        } catch (failure: Rejected) {
            if (profile.setCursor < 0 && failure.message == "INVALID_ARGUMENT") return null
            throw failure
        }
        checkAccount(scope)
        return JSONObject(reply.data as Map<*, *>)
    }

    override fun validateImport(operation: JSONObject) {
        val rows = operation.getJSONArray("items")
        if (rows.length() > 200 || operation.toString().toByteArray().size > 256 * 1024 - 1024)
            throw Rejected("capacity")
        for (row in rows.objects()) {
            if (runCatching { java.util.UUID.fromString(row.getString("id")).toString() }.getOrNull() != row.getString("id"))
                throw Rejected("invalid item")
            for (key in row.keys()) {
                val value = row.get(key) as? String ?: continue
                val max = when (key) {
                    "note" -> 500
                    "key" -> 256
                    else -> 120
                }
                if (key == "quantity" && !Regex("""\d{1,32}([,./]\d{1,32})?""").matches(value))
                    throw Rejected("invalid item")
                if (value.isBlank() || value.length > max || value.any(Char::isISOControl))
                    throw Rejected("invalid item")
            }
        }
    }

    private fun checkAccount(scope: Scope) {
        if (auth.currentUser?.uid != scope.uid) throw Rejected("account changed")
    }

    // Проверяем доступ до создания профиля и помещения первого импорта в очередь.
    suspend fun canSync(scope: Scope): Boolean {
        if (com.vishnya.listochek.BuildConfig.DEMO) return true
        val account = auth.currentUser ?: return false
        if (account.uid != scope.uid || account.isAnonymous || account.providerData.none { it.providerId == "google.com" })
            return false
        val member = firestore.document("families/${scope.familyId}/members/${scope.uid}")
            .get(Source.SERVER).awaitResult()
        return !member.metadata.isFromCache && !member.metadata.hasPendingWrites() &&
            member.getString("membershipId") == scope.membershipId && auth.currentUser?.uid == scope.uid
    }

    fun listen(scope: Scope, receive: (Result<JSONObject?>) -> Unit): () -> Unit {
        val family = firestore.collection("families").document(scope.familyId)
        var memberConfirmed = false
        var cached: Boolean? = null
        var latest: JSONObject? = null
        val member = family.collection("members").document(scope.uid)
            .addSnapshotListener(MetadataChanges.INCLUDE) { doc, error ->
                memberConfirmed = false
                when {
                    error != null -> receive(Result.failure(error))
                    doc == null || doc.metadata.isFromCache || doc.metadata.hasPendingWrites() ->
                        receive(Result.success(null))
                    !doc.exists() || doc.getString("membershipId") != scope.membershipId ||
                        doc.getString("uid") != auth.currentUser?.uid ->
                        receive(Result.failure(Rejected("membership changed")))
                    else -> {
                        memberConfirmed = true
                        latest?.let { receive(Result.success(it)) }
                    }
                }
            }
        val registration = family.collection("sync").document("list")
            .addSnapshotListener(MetadataChanges.INCLUDE) { doc, error ->
                if (error != null) {
                    receive(Result.failure(error))
                } else if (doc != null && auth.currentUser?.uid == scope.uid) {
                    if (cached != doc.metadata.isFromCache) {
                        cached = doc.metadata.isFromCache
                        SyncLog.event("listener_source", "cache=$cached")
                    }
                    val result = runCatching {
                        if (doc.metadata.isFromCache || doc.metadata.hasPendingWrites() || !doc.exists() ||
                            doc.getBoolean("initialized") != true) null
                        else JSONObject().put("protocol", 2)
                            .put("revision", doc.getLong("revision"))
                            .put("eventRevision", doc.getLong("eventRevision"))
                            .put("catalogRevision", doc.getLong("catalogRevision"))
                            .put("setRevision", doc.getLong("setRevision"))
                            .put("items", JSONArray(requireNotNull(doc.getString("snapshot"))))
                    }
                    latest = result.getOrNull()
                    latest?.let { SyncLog.event("snapshot_arrived", "revision=${it.optLong("revision")}") }
                    if (memberConfirmed || result.isFailure) receive(result)
                }
            }
        return {
            member.remove()
            registration.remove()
        }
    }

    override suspend fun events(scope: Scope, after: Long, through: Long): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        var cursor = after
        while (cursor < through) {
            checkAccount(scope)
            val page = firestore.collection("families/${scope.familyId}/events")
                .whereGreaterThan("revision", cursor).whereLessThanOrEqualTo("revision", through)
                .orderBy("revision").limit(100).get(Source.SERVER).awaitResult()
            if (page.isEmpty || page.metadata.isFromCache) throw IOException("Incomplete event stream")
            for (doc in page.documents) {
                result += JSONObject(requireNotNull(doc.data))
                cursor = requireNotNull(doc.getLong("revision"))
            }
        }
        return result
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
        addOnCompleteListener { task ->
            if (task.isSuccessful) continuation.resume(task.result)
            else {
                val error = task.exception
                val code = (error as? FirebaseFunctionsException)?.code
                val temporary = error is FirebaseNetworkException || code in setOf(
                    FirebaseFunctionsException.Code.UNAVAILABLE, FirebaseFunctionsException.Code.ABORTED,
                    FirebaseFunctionsException.Code.INTERNAL, FirebaseFunctionsException.Code.DEADLINE_EXCEEDED,
                    FirebaseFunctionsException.Code.RESOURCE_EXHAUSTED, FirebaseFunctionsException.Code.UNKNOWN,
                )
                val failure = when {
                    error is FirebaseFirestoreException && error.code == FirebaseFirestoreException.Code.PERMISSION_DENIED ->
                        Rejected("PERMISSION_DENIED")
                    temporary || code == null -> IOException(error)
                    code == FirebaseFunctionsException.Code.FAILED_PRECONDITION -> {
                        val details = error.details as? Map<*, *>
                        val hash = details?.get("fullHash") as? String
                        if (hash != null && hash.matches(Regex("[a-f0-9]{64}"))) Rejected("FULL:$hash")
                        else Rejected(code.name)
                    }
                    else -> Rejected(code.name)
                }
                continuation.resumeWithException(failure)
            }
        }
    }

    private fun encode(value: Any): Any? = when (value) {
        JSONObject.NULL -> null
        is JSONObject -> value.keys().asSequence().associateWith { encode(value.get(it)) }
        is JSONArray -> List(value.length()) { encode(value.get(it)) }
        else -> value
    }
}
