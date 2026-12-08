package com.vishnya.listochek

import android.app.Application
import com.vishnya.listochek.data.ShoppingListRepository
import com.vishnya.listochek.data.local.ShoppingListDatabase

class ListochekApplication : Application() {
    internal val shoppingListRepository: ShoppingListRepository by lazy {
        val database = ShoppingListDatabase.open(this)
        ShoppingListRepository(database.shoppingItemDao())
    }
}
