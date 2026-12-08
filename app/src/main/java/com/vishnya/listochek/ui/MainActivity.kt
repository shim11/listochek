package com.vishnya.listochek.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.vishnya.listochek.ListochekApplication

class MainActivity : ComponentActivity() {
    private val viewModel: ShoppingListViewModel by viewModels {
        viewModelFactory {
            initializer {
                val listochek = application as ListochekApplication
                ShoppingListViewModel(listochek.shoppingListRepository)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val items by viewModel.items.collectAsStateWithLifecycle()
            val colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()

            MaterialTheme(colorScheme = colorScheme) {
                ShoppingListScreen(items)
            }
        }
    }
}
