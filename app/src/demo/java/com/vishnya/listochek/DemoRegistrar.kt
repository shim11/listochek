package com.vishnya.listochek

import com.google.android.gms.tasks.Tasks
import com.google.firebase.components.Component
import com.google.firebase.components.ComponentRegistrar
import com.google.firebase.iid.internal.FirebaseInstanceIdInternal

// Functions требует провайдер токена push. В демо нет регистрации устройства в FCM.
class DemoRegistrar : ComponentRegistrar {
    override fun getComponents(): List<Component<*>> = listOf(
        Component.of(object : FirebaseInstanceIdInternal {
            override fun getId() = "demo"
            override fun getToken(): String? = null
            override fun getTokenTask() = Tasks.forResult<String>(null)
            override fun deleteToken(sender: String, scope: String) = Unit
            override fun addNewTokenListener(listener: FirebaseInstanceIdInternal.NewTokenListener) = Unit
        }, FirebaseInstanceIdInternal::class.java)
    )
}
