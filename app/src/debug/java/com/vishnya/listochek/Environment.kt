package com.vishnya.listochek

import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.MemoryCacheSettings

internal fun ListochekApplication.configureDemo() {
    check(FirebaseApp.getInstance().options.projectId == "vishnya-listochek")
    FirebaseFirestore.getInstance().firestoreSettings = FirebaseFirestoreSettings.Builder()
        .setLocalCacheSettings(MemoryCacheSettings.newBuilder().build()).build()
}
