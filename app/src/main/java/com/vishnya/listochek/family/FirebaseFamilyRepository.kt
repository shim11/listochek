package com.vishnya.listochek.family

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject

internal class FirebaseFamilyRepository(context: Context) : FamilyRepository {
    private val cache = context.getSharedPreferences("family", Context.MODE_PRIVATE)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val functions = FirebaseFunctions.getInstance("me-west1")

    override suspend fun execute(uid: String, action: FamilyAction, current: Family?): FamilyResult {
        if (FirebaseAuth.getInstance().currentUser?.uid != uid) return FamilyResult(FamilyState.Error(false))
        if (!connected()) return offline(uid)
        return try {
            val response = call(payload(action, current))
            val family = response.optJSONObject("family")
            val state = if (family == null) {
                check(response.has("family") && response.isNull("family"))
                cache.edit().remove(uid).apply()
                FamilyState.Empty(response.getString("epoch"))
            } else {
                val parsed = parseFamily(family, uid)
                cache.edit().putString(uid, family.toString()).apply()
                FamilyState.Active(parsed)
            }
            FamilyResult(state, response.optBoolean("stale"))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val code = (failure as? FirebaseFunctionsException)?.code
            if (code == FirebaseFunctionsException.Code.UNAVAILABLE || failure is FirebaseNetworkException ||
                failure is IOException || failure.cause is IOException || !connected()
            ) {
                offline(uid)
            } else {
                FamilyResult(FamilyState.Error(code == FirebaseFunctionsException.Code.RESOURCE_EXHAUSTED))
            }
        }
    }

    private fun connected(): Boolean {
        val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
        return capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }

    private fun offline(uid: String): FamilyResult {
        val cached = runCatching { cache.getString(uid, null)?.let { parseFamily(JSONObject(it), uid) } }.getOrNull()
        return FamilyResult(FamilyState.Offline(cached))
    }

    private suspend fun call(data: Map<String, Any>): JSONObject = suspendCancellableCoroutine { continuation ->
        functions.getHttpsCallable("family").withTimeout(25, TimeUnit.SECONDS).call(data)
            .addOnCompleteListener { task ->
                if (!task.isSuccessful) {
                    continuation.resumeWithException(task.exception ?: IllegalStateException())
                } else {
                    continuation.resumeWith(runCatching { JSONObject(task.result.data as Map<*, *>) })
                }
            }
    }

    private fun payload(action: FamilyAction, current: Family?): Map<String, Any> {
        if (action == FamilyAction.Get) return mapOf("action" to "get")
        if (action is FamilyAction.Create) return mapOf("action" to "create", "epoch" to action.epoch)
        val family = requireNotNull(current)
        val fields = mapOf("membershipId" to family.me.membershipId, "revision" to family.revision)
        return fields + when (action) {
            is FamilyAction.Rename -> mapOf("action" to "rename", "name" to action.name)
            is FamilyAction.Profile -> mapOf("action" to "profile", "name" to action.name)
            is FamilyAction.Remove -> mapOf("action" to "remove", "target" to action.target.membershipId)
            is FamilyAction.Transfer -> mapOf("action" to "transfer", "target" to action.target.membershipId)
            FamilyAction.Delete -> mapOf("action" to "delete")
        }
    }

    private fun parseFamily(data: JSONObject, uid: String): Family {
        val rows = data.getJSONArray("members")
        val members = List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            Member(row.getString("uid"), row.getString("name"), row.getString("membershipId"),
                row.getString("role") == "owner")
        }
        check(members.size == data.getInt("memberCount") && members.size in 1..10)
        return Family(data.getString("name"), data.getLong("revision"), members, members.single { it.uid == uid })
    }
}
