package com.vishnya.listochek.data.sync

import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject

internal class FirebaseSyncProvider(
    private val auth: FirebaseAuth,
    private val functions: FirebaseFunctions,
) : SyncProvider {
    override suspend fun exchange(scope: Scope, operation: JSONObject): JSONObject {
        if (auth.currentUser?.uid != scope.uid) throw Rejected("account changed")
        val request = mapOf(
            "protocol" to 1, "familyId" to scope.familyId, "membershipId" to scope.membershipId,
            "operations" to listOf(encode(operation)),
        )
        return suspendCancellableCoroutine { continuation ->
            functions.getHttpsCallable("familySync").withTimeout(35, TimeUnit.SECONDS).call(request)
                .addOnCompleteListener { task ->
                    if (task.isSuccessful) {
                        continuation.resumeWith(runCatching { JSONObject(task.result.data as Map<*, *>) })
                    } else {
                        val error = task.exception
                        val code = (error as? FirebaseFunctionsException)?.code
                        val temporary = error is FirebaseNetworkException || code in setOf(
                            FirebaseFunctionsException.Code.UNAVAILABLE, FirebaseFunctionsException.Code.ABORTED,
                            FirebaseFunctionsException.Code.INTERNAL, FirebaseFunctionsException.Code.DEADLINE_EXCEEDED,
                            FirebaseFunctionsException.Code.RESOURCE_EXHAUSTED, FirebaseFunctionsException.Code.UNKNOWN,
                        )
                        continuation.resumeWithException(if (temporary) IOException(error) else Rejected(code.toString()))
                    }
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
