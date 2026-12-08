package com.vishnya.listochek.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.vishnya.listochek.R
import com.vishnya.listochek.data.ShoppingItem

@Composable
internal fun ShoppingListScreen(shoppingItems: List<ShoppingItem>?) {
    Scaffold { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .padding(horizontal = 24.dp, vertical = 16.dp),
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.headlineMedium,
            )

            Box(modifier = Modifier.weight(1f).padding(top = 16.dp)) {
                when {
                    shoppingItems == null -> CircularProgressIndicator(Modifier.align(Alignment.CenterStart))
                    shoppingItems.isEmpty() -> Text(
                        text = stringResource(R.string.shopping_list_empty),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    else -> LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(shoppingItems, key = { item -> item.id }) { item ->
                            Text(
                                text = item.displayName,
                                modifier = Modifier.padding(vertical = 8.dp),
                                style = MaterialTheme.typography.bodyLarge,
                            )
                        }
                    }
                }
            }
        }
    }
}
