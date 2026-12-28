package com.vishnya.listochek

import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.MemoryCacheSettings
import com.google.firebase.functions.FirebaseFunctions

internal fun ListochekApplication.configureDemo() {
    val host = BuildConfig.EMULATOR_HOST
    FirebaseApp.initializeApp(this, FirebaseOptions.Builder()
        .setApplicationId("1:123456789:android:abcdef1234567890")
        .setProjectId("demo-listochek").setApiKey("AIza" + "0".repeat(35)).build())
    FirebaseAuth.getInstance().useEmulator(host, 9099)
    FirebaseFunctions.getInstance("me-west1").useEmulator(host, 5001)
    FirebaseFirestore.getInstance().apply {
        firestoreSettings = FirebaseFirestoreSettings.Builder()
            .setLocalCacheSettings(MemoryCacheSettings.newBuilder().build()).build()
        useEmulator(host, 8080)
    }
}
