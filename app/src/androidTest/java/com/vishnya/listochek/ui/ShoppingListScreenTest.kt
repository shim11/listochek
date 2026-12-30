package com.vishnya.listochek.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.luminance
import androidx.lifecycle.SavedStateHandle
import androidx.room.withTransaction
import com.vishnya.listochek.data.sync.Cloud
import com.vishnya.listochek.data.sync.encode
import com.vishnya.listochek.data.sync.operation
import com.vishnya.listochek.data.sync.pending
import org.json.JSONArray
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.auth.Account
import com.vishnya.listochek.auth.AuthError
import com.vishnya.listochek.auth.AuthProvider
import com.vishnya.listochek.data.ItemWriteResult
import com.vishnya.listochek.data.IngredientDraft
import com.vishnya.listochek.data.ProductSetDraft
import com.vishnya.listochek.data.ProductSetSaveResult
import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.ShoppingListRepository
import com.vishnya.listochek.data.amount
import com.vishnya.listochek.data.catalog.CatalogEdits
import com.vishnya.listochek.data.itemNameKey
import com.vishnya.listochek.data.input.AdditionMode
import com.vishnya.listochek.data.input.PurchaseDraftRow
import com.vishnya.listochek.data.input.SpeechAttempt
import com.vishnya.listochek.data.input.SpeechEvents
import com.vishnya.listochek.data.input.SpeechMethod
import com.vishnya.listochek.data.input.SpeechProblem
import com.vishnya.listochek.data.input.SpeechSource
import com.vishnya.listochek.data.input.SpeechSession
import com.vishnya.listochek.data.input.VoiceOptions
import java.util.concurrent.CopyOnWriteArrayList
import com.vishnya.listochek.data.local.ShoppingListDatabase
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import androidx.core.content.IntentCompat
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShoppingListScreenTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ui = instrumentation.uiAutomation
    private val context = instrumentation.targetContext
    private val editorTags = mapOf(
        "Название" to "editor-Name", "Кол-во" to "editor-Quantity", "Единица" to "editor-Unit",
        "Примечание" to "editor-Note", "Поиск категории" to "editor-Category", "Другое название" to "editor-Alias",
    )

    @Test
    fun deletedWhileEditingShowsWarning(): Unit = withList(1) { repo, items ->
        val item = items.single()
        openEditor(item)
        setEditable("5", "Кол-во")
        repo.deleteItem(item.id)
        val replacement = (repo.addItem(item.displayName) as ItemWriteResult.Saved).item
        repo.editItem(replacement.id, replacement.displayName, "9", "шт.", "")
        clickVisible(text = "Сохранить")
        bounds(text = context.getString(com.vishnya.listochek.R.string.edit_deleted))
        val row = repo.database.shoppingItemDao().itemsToClear(false).single()
        assertEquals(replacement.id, row.id)
        assertEquals("9", row.quantity)
    }

    @Test
    fun demoSwitchRequiresConsent(): Unit = runBlocking {
        assumeTrue(com.vishnya.listochek.BuildConfig.DEMO)
        assumeTrue(Build.FINGERPRINT.contains("generic") || Build.FINGERPRINT.contains("emulator") ||
            Build.PRODUCT.startsWith("sdk_gphone"))
        val app = context.applicationContext as com.vishnya.listochek.ListochekApplication
        val repo = app.shoppingListRepository
        val store = repo.database.syncStore()
        val sync = requireNotNull(app.sync)
        val auth = com.google.firebase.auth.FirebaseAuth.getInstance()
        val families = com.vishnya.listochek.family.FirebaseFamilyRepository(context)
        val activity = androidx.test.core.app.ActivityScenario.launch(MainActivity::class.java)
        val email = "${UUID.randomUUID()}@example.org"
        val password = UUID.randomUUID().toString()
        fun network(mode: String) {
            for (transport in listOf("wifi", "data")) {
                AutoCloseInputStream(ui.executeShellCommand("svc $transport $mode")).use { it.readBytes() }
            }
        }
        suspend fun createFamily() {
            val result = families.execute(auth.currentUser!!.uid, com.vishnya.listochek.family.FamilyAction.Create(""), null)
            assertTrue(result.state is com.vishnya.listochek.family.FamilyState.Active)
        }
        try {
            assertNull(store.profile())
            assertTrue(context.getString(com.vishnya.listochek.R.string.family_sign_in_error).contains("тестовый аккаунт"))
            repo.addItem("Хлеб")
            com.google.android.gms.tasks.Tasks.await(auth.createUserWithEmailAndPassword(email, password),
                20, java.util.concurrent.TimeUnit.SECONDS)
            createFamily()
            waitUntil("Первый импорт") { sync.cloud.value == com.vishnya.listochek.data.sync.Cloud.Synced }
            val first = requireNotNull(store.profile())
            network("disable")
            waitUntil("Офлайн") { sync.cloud.value == com.vishnya.listochek.data.sync.Cloud.Offline }
            repo.addItem("Сыр")
            auth.signOut()
            waitUntil("Выход с очередью") { sync.cloud.value == null }
            assertEquals(first.scope, store.head()!!.scope)
            network("enable")
            waitUntil("Подключение") { context.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork != null }
            com.google.android.gms.tasks.Tasks.await(auth.signInWithEmailAndPassword(email, password),
                20, java.util.concurrent.TimeUnit.SECONDS)
            waitUntil("Возобновление") { sync.cloud.value == com.vishnya.listochek.data.sync.Cloud.Synced }
            val old = requireNotNull(store.profile())
            assertEquals(first.importId, old.importId)
            assertEquals(first.sequence + 1, old.sequence)
            assertTrue(store.queue().isEmpty())
            network("disable")
            waitUntil("Повторный офлайн") { sync.cloud.value == com.vishnya.listochek.data.sync.Cloud.Offline }
            val queued = (repo.addItem("Крупа") as ItemWriteResult.Saved).item
            auth.signOut()
            waitUntil("Выход") { sync.cloud.value == null }
            network("enable")
            waitUntil("Подключение") { context.getSystemService(android.net.ConnectivityManager::class.java).activeNetwork != null }
            com.google.android.gms.tasks.Tasks.await(auth.signInAnonymously(), 20, java.util.concurrent.TimeUnit.SECONDS)
            createFamily()
            waitUntil("Подтверждение") { sync.importConsent() != null }
            val previous = sync.importConsent()
            instrumentation.runOnMainSync { sync.retry() }
            waitUntil("Повторная проверка") { sync.importConsent() != null && sync.importConsent() != previous }
            assertEquals(old, store.profile())
            assertEquals(old.scope, store.head()!!.scope)
            assertEquals(queued.id, repo.database.shoppingItemDao().findById(queued.id)!!.id)
            clickVisible(description = context.getString(com.vishnya.listochek.R.string.sync_isolated))
            clickVisible(text = "Подключить к новой семье")
            clickVisible(text = "Передать список")
            waitUntil("Новый импорт") { sync.cloud.value == com.vishnya.listochek.data.sync.Cloud.Synced }
            val fresh = requireNotNull(store.profile())
            assertTrue(fresh.uid != old.uid && fresh.importId != old.importId)
            assertEquals(1L, fresh.sequence)
            assertEquals(old.copy(slot = 2), store.archivedProfile(2))
            assertEquals(old.scope, store.archivedQueue(2).single().scope)
            assertEquals(setOf("Хлеб", "Сыр", "Крупа"),
                repo.database.shoppingItemDao().itemsToClear(false).map { it.displayName }.toSet())
        } finally {
            network("enable")
            activity.close()
            auth.signOut()
        }
    }

    @Test
    fun demoCloudRecoversAfterDeletingRejectedItem(): Unit = runBlocking {
        assumeTrue(com.vishnya.listochek.BuildConfig.DEMO)
        val app = context.applicationContext as com.vishnya.listochek.ListochekApplication
        val repo = app.shoppingListRepository
        val sync = requireNotNull(app.sync)
        val auth = com.google.firebase.auth.FirebaseAuth.getInstance()
        val store = repo.database.syncStore()
        val items = repo.database.shoppingItemDao()
        assertNull(store.profile())
        val milk = (repo.addItem("Молоко") as ItemWriteResult.Saved).item
        val row = items.findById(milk.id)!!
        repo.database.withTransaction {
            repeat(199) {
                items.insert(row.copy(id = UUID.randomUUID().toString(), displayName = "Товар $it",
                    nameKey = "товар $it", productId = null, sortKey = it.toLong() + 1))
            }
        }
        val activity = androidx.test.core.app.ActivityScenario.launch(MainActivity::class.java)
        try {
            com.google.android.gms.tasks.Tasks.await(auth.signInAnonymously(), 20, java.util.concurrent.TimeUnit.SECONDS)
            val families = com.vishnya.listochek.family.FirebaseFamilyRepository(context)
            val uid = requireNotNull(auth.currentUser).uid
            families.execute(uid, com.vishnya.listochek.family.FamilyAction.Create(""), null)
            waitUntil("Импорт") { sync.cloud.value == Cloud.Synced }
            val profile = requireNotNull(store.profile())
            // Старая очередь с 201-й строкой, записанная до появления клиентской проверки.
            val extra = row.copy(id = UUID.randomUUID().toString(), displayName = "Лишний товар",
                nameKey = "лишний товар", productId = null, sortKey = -1)
            val add = profile.operation("add").put("items", JSONArray().put(repo.catalog().encode(extra)))
            repo.database.withTransaction {
                items.insert(extra)
                store.insert(profile.pending(add))
            }
            waitUntil("Переполнение") { sync.cloud.value == Cloud.Capacity }
            clickVisible(description = context.getString(com.vishnya.listochek.R.string.sync_capacity))
            bounds(text = context.getString(com.vishnya.listochek.R.string.sync_full_item, extra.displayName))
            clickVisible(text = "Готово")
            repo.deleteItem(extra.id)
            val worker = async(Dispatchers.Default) { sync.work(profile.importId) }
            waitUntil("Восстановление") { sync.cloud.value == Cloud.Synced }
            assertTrue(worker.await())
            assertEquals(profile.sequence, store.profile()!!.sequence)
            assertTrue(store.queue().isEmpty())
            assertEquals(200, items.itemsToClear(false).size)
            java.io.File(context.noBackupFilesDir, "recovery-${add.getString("operationId")}.json").delete()
        } finally {
            activity.close()
            auth.signOut()
        }
    }

    @Test
    fun demoCoordinatorAndCloud(): Unit = runBlocking {
        assumeTrue(com.vishnya.listochek.BuildConfig.DEMO)
        val app = context.applicationContext as com.vishnya.listochek.ListochekApplication
        val repo = app.shoppingListRepository
        val sync = requireNotNull(app.sync)
        val auth = com.google.firebase.auth.FirebaseAuth.getInstance()
        val settings = AppearanceSettings(context)
        val old = settings.values.first()
        val activity = androidx.test.core.app.ActivityScenario.launch(MainActivity::class.java)
        val store = repo.database.syncStore()
        try {
            assertNull(store.profile())
            repo.addItem("Молоко")
            assertNull(sync.cloud.value)
            com.google.android.gms.tasks.Tasks.await(auth.signInAnonymously(), 20, java.util.concurrent.TimeUnit.SECONDS)
            val families = com.vishnya.listochek.family.FirebaseFamilyRepository(context)
            val uid = requireNotNull(auth.currentUser).uid
            val created = families.execute(uid, com.vishnya.listochek.family.FamilyAction.Create(""), null)
            assertTrue(created.state is com.vishnya.listochek.family.FamilyState.Active)
            waitUntil("Обмен") { sync.cloud.value == com.vishnya.listochek.data.sync.Cloud.Synced }
            val profile = requireNotNull(store.profile())
            val label = context.getString(com.vishnya.listochek.R.string.sync_done)
            for (palette in Palette.entries) {
                settings.select(palette)
                for (size in ListSize.entries) {
                    settings.select(size)
                    instrumentation.waitForIdleSync()
                    val cloud = bounds(description = label)
                    val mode = bounds(text = "Покупки")
                    val sheet = bounds(description = "Новый листочек")
                    assertTrue("$palette $size $cloud",
                        (cloud.left >= mode.right || cloud.top >= mode.bottom) && cloud.right <= sheet.left)
                    assertEquals(bounds(text = "Дома").height(), mode.height())
                    assertTrue(cloud.width() >= 47 * context.resources.displayMetrics.density)
                    assertTrue(cloud.height() >= 47 * context.resources.displayMetrics.density)
                }
            }
            assertTrue(store.queue().isEmpty())
            clickVisible(description = label)
            bounds(text = label)
            clickVisible(text = "Готово")
            clickVisible(description = "Новый листочек")
            bounds(text = "Перенести некупленные позиции")
            bounds(text = "Очистить весь список")
            clickVisible(text = "Отмена")
            assertEquals(1, repo.database.shoppingItemDao().itemsToClear(false).size)
            val emulator = Build.FINGERPRINT.contains("generic") || Build.FINGERPRINT.contains("emulator") ||
                Build.PRODUCT.startsWith("sdk_gphone")
            fun airplane(mode: String) {
                AutoCloseInputStream(ui.executeShellCommand("cmd connectivity airplane-mode $mode"))
                    .use { it.readBytes() }
            }
            if (emulator) {
                airplane("enable")
                try {
                    waitUntil("Потеря сети") { sync.cloud.value == com.vishnya.listochek.data.sync.Cloud.Offline }
                    bounds(description = context.getString(com.vishnya.listochek.R.string.sync_offline))
                    activity.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                    delay(1100)
                    repo.addItem("Хлеб")
                    repo.addItem("Сыр")
                    assertEquals(2, store.queue().size)
                    assertEquals(profile.sequence, store.profile()!!.sequence)
                } finally {
                    airplane("disable")
                }
            } else {
                activity.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                delay(1100)
                repo.addItem("Хлеб")
                repo.addItem("Сыр")
            }
            kotlinx.coroutines.withTimeout(30000) {
                store.observeProfile().first { it != null && it.sequence == profile.sequence + 2 }
            }
            assertTrue(store.queue().isEmpty())
            val work = androidx.work.WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkLiveData("sync-${profile.importId}")
            val result = kotlinx.coroutines.CompletableDeferred<Unit>()
            val observer = androidx.lifecycle.Observer<List<androidx.work.WorkInfo>> { jobs ->
                if (jobs.any { it.state == androidx.work.WorkInfo.State.SUCCEEDED }) result.complete(Unit)
            }
            instrumentation.runOnMainSync { work.observeForever(observer) }
            try {
                kotlinx.coroutines.withTimeout(10000) { result.await() }
            } finally {
                instrumentation.runOnMainSync { work.removeObserver(observer) }
            }
            activity.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            waitUntil("Повторное подключение") { sync.cloud.value == com.vishnya.listochek.data.sync.Cloud.Synced }
            auth.signOut()
            waitUntil("Выход") { sync.cloud.value == null }
            assertEquals(3, repo.database.shoppingItemDao().itemsToClear(false).size)
            assertTrue(runCatching { repo.addItem("Чужой товар") }.isFailure)
            com.google.android.gms.tasks.Tasks.await(auth.signInAnonymously(), 20, java.util.concurrent.TimeUnit.SECONDS)
            val other = requireNotNull(auth.currentUser).uid
            assertTrue(uid != other)
            families.execute(other, com.vishnya.listochek.family.FamilyAction.Create(""), null)
            delay(1000)
            assertEquals(uid, store.profile()!!.uid)
            assertEquals(profile.sequence + 2, store.profile()!!.sequence)
            assertTrue(runCatching { repo.addItem("Чужой товар") }.isFailure)
        } finally {
            activity.close()
            settings.select(old.palette)
            settings.select(old.size)
            auth.signOut()
        }
    }

    @Test
    fun familySessionPreservesLocalList(): Unit {
        val provider = object : AuthProvider(CoroutineScope(Dispatchers.Main), null) {
            override suspend fun requestAccount() = Account("test", "Анна", "anna@example.org", null)
            override fun signInError(failure: Exception) = AuthError.SignIn
            override fun endSession() = Unit
            override suspend fun clearCredentials() = Unit
        }
        withList(3, purchasedCount = 1, familyProvider = provider) { repo, _ ->
            val before = repo.observeItems().first()
            clickVisible(description = "Действия со списком")
            clickVisible(text = "Семья")
            clickVisible(text = "Войти через Google")
            bounds(text = "Анна")
            bounds(text = "anna@example.org")
            bounds(text = "Вы пока не в семье")
            assertEquals(before, repo.observeItems().first())
            clickVisible(text = "Выйти из аккаунта")
            bounds(text = "Войти через Google")
            systemBack()
            bounds(text = "Добавить товар")
            assertEquals(before, repo.observeItems().first())
        }
    }

    @Test
    fun shoppingModePreservesOrderAndUpdatesProgress(): Unit = withList(2) { repo, items ->
        val settings = AppearanceSettings(context)
        val before = settings.values.first()
        try {
            settings.selectShoppingMode(false)
            assertTrue(repo.moveItem(items.last().id, items.first().id))
            val manual = repo.observeItems().first()
            bounds(description = handleOf(manual.first()))
            clickVisible(text = "Покупки")
            bounds(text = "Куплено 0 из 2")
            bounds(text = "Другое")
            bounds(description = "Редактировать: ${manual.first().displayName}")
            assertFalse(exists(description = handleOf(manual.first())))
            assertEquals(manual, repo.observeItems().first())
            clickVisible(text = manual.first().displayName)
            bounds(text = "Куплено 1 из 2")
            clickVisible(text = manual.last().displayName)
            bounds(text = "Куплено 2 из 2")
            bounds(text = "Все товары куплены.")
            assertFalse(exists(text = "Другое"))
            clickVisible(text = "Купленные (2)")
            clickVisible(text = manual.first().displayName)
            bounds(text = "Куплено 1 из 2")
            clickVisible(description = "Очистить купленные позиции")
            bounds(text = "Куплено 0 из 1")
            clickVisible(text = "Отменить")
            bounds(text = "Куплено 1 из 2")
            val after = repo.observeItems().first()
            clickVisible(text = "Дома")
            bounds(description = handleOf(manual.first()))
            assertFalse(exists(text = "Куплено 1 из 2"))
            assertEquals(after, repo.observeItems().first())
        } finally {
            settings.selectShoppingMode(before.shopping)
        }
    }

    @Test
    fun historySelectionSurvivesSearchAndModeChangeAndSupportsUndo(): Unit = withList(2, purchasedCount = 1) { repo, rows ->
        val settings = AppearanceSettings(context)
        val before = settings.historyByProduct.first()
        val palette = settings.values.first().palette
        try {
            InstrumentationRegistry.getArguments().getString("testPalette")?.let {
                settings.select(if (it == "dark") Palette.Dark else Palette.Paper)
            }
            settings.selectHistoryMode(false)
            tap(bounds(description = "Действия со списком"))
            tap(bounds(text = "История покупок"))
            bounds(text = rows.last().displayName)
            tap(bounds(description = "Выбрать покупку"))
            bounds(text = "Добавить в список (1)")
            tap(bounds(text = "По товарам"))
            bounds(description = "Снять выбор покупки")
            tap(bounds(text = "Поиск по названию"))
            waitUntil { hasKeyboard() }
            assertAboveKeyboard(bounds(text = "Добавить в список (1)"))
            setEditable("Несуществующее")
            bounds(text = "Покупки не найдены.")
            bounds(text = "Добавить в список (1)")
            tap(bounds(text = "Добавить в список (1)"))
            repo.awaitItems("повторная покупка") { list -> list.none { it.isPurchased } }
            assertEquals(1, repo.history.observeCount().first())
            tap(bounds(text = "Отменить"))
            repo.awaitItems("отмена повторной покупки") { list -> list.any { it.id == rows.last().id && it.isPurchased } }
            assertEquals(1, repo.history.observeCount().first())
        } finally {
            settings.selectHistoryMode(before)
            settings.select(palette)
        }
    }

    @Test
    fun backReturnsOneLevelThroughScreensDialogsAndKeyboard(): Unit = withList(1, purchasedCount = 1) { _, _ ->
        fun open(label: String) {
            clickVisible(description = "Действия со списком")
            clickVisible(text = label)
        }
        fun main() { bounds(text = "Добавить товар") }

        open("История покупок")
        tap(bounds(text = "Поиск по названию"))
        waitUntil { hasKeyboard() }
        systemBack()
        waitUntil { !hasKeyboard() }
        bounds(text = "История покупок")
        clickVisible(description = "Действия со списком")
        clickVisible(text = "Очистить за период")
        bounds(text = "Очистить историю за период")
        systemBack()
        bounds(text = "История покупок")
        systemBack()
        main()

        open("Оформление")
        bounds(text = "Готово")
        systemBack()
        main()
        open("Наборы продуктов")
        clickVisible(text = "Создать набор")
        bounds(text = "Название набора")
        systemBack()
        bounds(text = "Наборы продуктов")
        clickVisible(text = "Создать набор")
        tap(bounds(text = "Название набора"))
        waitUntil { hasKeyboard() }
        setEditable("Несохранённый набор")
        systemBack()
        waitUntil { !hasKeyboard() }
        systemBack()
        bounds(text = "Не сохранять")
        systemBack()
        bounds(text = "Несохранённый набор")
        systemBack()
        clickVisible(text = "Не сохранять")
        bounds(text = "Наборы продуктов")
        systemBack()
        main()

        open("История покупок")
        clickVisible(text = "Назад")
        main()
        open("Оформление")
        clickVisible(text = "Готово")
        main()
    }

    @Test
    fun groupDetailsKeepSelectionAndSupportDeletion(): Unit = withList(2, purchasedCount = 1) { repo, rows ->
        val settings = AppearanceSettings(context)
        val previous = settings.historyByProduct.first()
        try {
            settings.selectHistoryMode(true)
            clickVisible(description = "Действия со списком")
            clickVisible(text = "История покупок")
            val name = rows.last().displayName
            clickVisible(text = name)
            clickVisible(description = "Выбрать покупку")
            bounds(text = "Добавить в список (1)")
            assertEquals(1, ui.rootInActiveWindow.descendants().count { it.text?.toString() == name })
            clickVisible(text = name)
            bounds(text = "Добавить в список (1)")
            clickVisible(text = name)
            bounds(description = "Снять выбор покупки")
            clickVisible(description = "Удалить покупку из истории")
            bounds(text = "Удалить покупку из истории")
            systemBack()
            assertEquals(1, repo.history.observeCount().first())
            clickVisible(description = "Удалить покупку из истории")
            clickVisible(text = "Удалить")
            bounds(text = "Здесь будут появляться товары, которые вы отметите купленными.")
            assertEquals(0, repo.history.observeCount().first())
            assertEquals(2, repo.observeItems().first().size)
        } finally {
            settings.selectHistoryMode(previous)
        }
    }

    @Test
    fun historyVariantCardKeepsSelectionOnCancelAndRepeatsChosenDetails(): Unit =
        withList(0) { repo, _ ->
            val settings = AppearanceSettings(context)
            val previous = settings.historyByProduct.first()
            try {
                val milk = (repo.addItem("Молоко") as ItemWriteResult.Saved).item
                repo.editItem(milk.id, milk.displayName, "2", "л", "Для кофе")
                repo.setPurchased(milk.id, true)
                repo.addItem(milk.displayName)
                repo.editItem(milk.id, milk.displayName, "1", "л", "Для кофе")
                repo.setPurchased(milk.id, true)
                val before = repo.observeItems().first()
                settings.selectHistoryMode(true)
                clickVisible(description = "Действия со списком")
                clickVisible(text = "История покупок")
                clickVisible(text = milk.displayName)
                tap(bounds(description = "Выбрать покупку"))
                bounds(text = "Добавить в список (1)")
                tap(bounds(description = "Выбрать покупку"))
                clickVisible(text = "Добавить в список (2)")
                bounds(text = "Какую покупку повторить?")
                systemBack()
                bounds(text = "Добавить в список (2)")
                assertEquals(before, repo.observeItems().first())
                clickVisible(text = "Добавить в список (2)")
                clickVisible(text = "2 л")
                val row = repo.awaitItems("выбранный вариант") { it.singleOrNull()?.isPurchased == false }.single()
                assertEquals(listOf("2", "л", "Для кофе"), listOf(row.quantity, row.unit, row.note))
                clickVisible(text = "Отменить")
                repo.awaitItems("отмена выбора варианта") { it == before }
            } finally {
                settings.selectHistoryMode(previous)
            }
        }

    @Test
    fun periodConfirmationCanBeCancelledWithoutDeletion(): Unit = withList(1, purchasedCount = 1) { repo, _ ->
        clickVisible(description = "Действия со списком")
        clickVisible(text = "История покупок")
        clickVisible(description = "Действия со списком")
        clickVisible(text = "Очистить за период")
        clickVisible(text = "Неделя")
        bounds(text = "Неделя")
        clickVisible(text = "С начала истории")
        clickVisible(text = "Удалить")
        bounds(text = "Записей к удалению: 1.")
        systemBack()
        bounds(text = "Очистить историю за период")
        assertEquals(1, repo.history.observeCount().first())
        clickVisible(text = "Удалить")
        bounds(text = "Записей к удалению: 1.")
        tap(bounds(text = "Удалить"))
        bounds(text = "История очищена.")
        assertEquals(0, repo.history.observeCount().first())
        assertTrue(repo.observeItems().first().single().isPurchased)
    }

    @Test
    fun informationMenuShowsAndCopiesInstalledVersion(): Unit = withList(0) { _, _ ->
        @Suppress("DEPRECATION")
        val installed = context.packageManager.getPackageInfo(context.packageName, 0)
        val version = "Версия ${installed.versionName}"
        val build = "Сборка ${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(installed)}"
        val news = "Новое в версии ${installed.versionName}"
        clickVisible(description = "Действия со списком")
        clickVisible(text = news)
        bounds(text = news)
        systemBack()
        clickVisible(description = "Действия со списком")
        clickVisible(text = "О Листочке")
        bounds(text = version)
        bounds(text = build)
        clickVisible(text = "Скопировать версию")
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        waitUntil { clipboard.primaryClip?.getItemAt(0)?.text?.toString() == "Листочек\n$version\n$build" }
    }

    private fun systemBack() {
        AutoCloseInputStream(ui.executeShellCommand("input keyevent KEYCODE_BACK")).use { it.readBytes() }
    }

    @Test
    fun rapidInputPublishesLastRevealInSubmissionOrder(): Unit = runBlocking {
        val dbName = "rapid-${UUID.randomUUID()}.db"
        val database = ShoppingListDatabase.open(context, dbName)
        val repository = ShoppingListRepository(database)
        val model = ShoppingListViewModel(repository, SavedStateHandle())
        try {
            val names = (1..10).map { "Добавление $it" }
            instrumentation.runOnMainSync {
                for (name in names) {
                    model.changeDraft(name)
                    model.addItem()
                }
                model.changeDraft("Черновик")
            }
            val rows = repository.awaitItems("серия добавлений") { it.size == names.size }
            assertEquals(names.reversed(), rows.map { it.displayName })
            waitUntil { model.reveal.value?.id == rows.first().id }
            assertEquals("Черновик", model.draft.value)
        } finally {
            model.viewModelScope.cancel()
            database.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun incomingRowsRespectVisibleAnchorAndMode(): Unit = withList(30) { repo, items ->
        suspend fun incoming(name: String) {
            // Вставка в Room без локальной команды показа, как при получении снимка.
            repo.addItem(name)
            repo.awaitItems(name) { it.first().displayName == name }
            ui.waitForIdle(300, 3000)
        }
        incoming("Первый новый")
        bounds(text = "Первый новый")
        val list = ui.rootInActiveWindow.descendants().first { it.isScrollable && !it.isEditable }
        list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        ui.waitForIdle(300, 3000)
        waitUntil { !exists(text = "Первый новый") }
        val anchor = items.first { exists(text = it.displayName) }
        val position = bounds(text = anchor.displayName)
        incoming("Второй новый")
        assertEquals(position, bounds(text = anchor.displayName))
        assertFalse(exists(text = "Второй новый"))
        tap(bounds(text = "Покупки"))
        bounds(text = "Второй новый")
        val shoppingAnchor = bounds(text = "Второй новый")
        incoming("Третий новый")
        assertEquals(shoppingAnchor, bounds(text = "Второй новый"))
    }

    @Test
    fun modeBarFitsBothLabels(): Unit = withList(1) { _, _ ->
        val home = bounds(text = "Дома")
        val shopping = bounds(text = "Покупки")
        assertEquals(home.height(), shopping.height())
        assertTrue(home.right <= shopping.left)
        val sheet = bounds(description = "Новый листочек")
        val menu = bounds(description = "Действия со списком")
        assertTrue(sheet.right <= menu.left)
        assertTrue(sheet.width() >= 47 * context.resources.displayMetrics.density)
        tap(shopping)
        ui.waitForIdle(250, 3000)
        tap(home)
        ui.waitForIdle(250, 3000)
    }

    @Test
    fun longListRevealsAdditionAndKeepsFocus(): Unit = withList(25) { repository, items ->
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        tap(bounds(text = "Добавить товар"))
        waitUntil { hasKeyboard() }
        for ((name, expected) in listOf("Абрикос" to "Абрикосы", "Персик" to "Персики",
            items.last().displayName.let { it to it })) {
            val top = repository.observeItems().first().first()
            repeat(2) {
                val list = ui.rootInActiveWindow.descendants().first { it.isScrollable && !it.isEditable }
                list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                ui.waitForIdle(200, 3000)
            }
            waitUntil { !exists(description = handleOf(top)) }
            setEditable(name)
            waitUntil("Ожидается ввод $name") { editable()?.text?.toString() == name }
            tap(bounds(description = "Добавить"))
            val rows = repository.awaitItems("добавление сверху $expected") { it.first().displayName == expected }
            assertAboveKeyboard(bounds(description = "Редактировать: $expected"))
            assertTrue(editable()?.isFocused == true && hasKeyboard())
            if (name == items.last().displayName) {
                assertEquals(27, rows.size)
                openEditor(rows.first())
            }
        }
    }

    @Test
    fun appearanceAndPreviewAreIndependentOfRoom(): Unit = withList(1) { repository, items ->
        val settings = AppearanceSettings(context)
        val before = settings.values.first()
        val catalog = repository.observeCatalog().first()
        try {
            // У выбранной радиокнопки Android не публикует действие повторного выбора.
            settings.select(Palette.Dark)
            settings.select(ListSize.Largest)
            clickVisible(description = "Действия со списком")
            clickVisible(text = "Оформление")
            bounds(text = "Готово")
            fun choose(label: String) {
                waitUntil("Прокрутка до $label") {
                    ui.waitForIdle(250, 3000)
                    if (exists(text = label)) return@waitUntil true
                    ui.rootInActiveWindow?.descendants()?.firstOrNull { it.isScrollable && it.isVisibleToUser }
                        ?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                    false
                }
                clickVisible(text = label)
            }
            for (palette in Palette.entries) {
                choose(context.getString(palette.label))
                waitUntil("Гамма $palette") { runBlocking { settings.values.first().palette == palette } }
            }
            for (size in ListSize.entries) {
                choose(context.getString(size.label))
                waitUntil("Размер $size") { runBlocking { settings.values.first().size == size } }
            }
            choose("Помидоры")
            waitUntil { !exists(description = "Изменить порядок: Помидоры") }
            choose("Помидоры")
            assertEquals(items, repository.observeItems().first())
            val after = repository.observeCatalog().first()
            for (name in listOf("Помидоры", "Молоко", "Мазло", "Яблоки", "Хлеб")) {
                assertEquals(catalog.resolve(name), after.resolve(name))
                after.resolve(name)?.let { assertEquals(catalog.preference(it), after.preference(it)) }
            }
            clickVisible(text = "Готово")
            bounds(description = handleOf(items.first()))
            repository.startNewSheet(1)
            assertTrue(repository.observeItems().first().isEmpty())
            assertEquals(Appearance(Palette.Dark, ListSize.Largest), AppearanceSettings(context).values.first())
        } finally {
            settings.select(before.palette)
            settings.select(before.size)
        }
    }

    @Test
    fun largestTextWrapsAndKeepsActionsReachable(): Unit = withList(2) { repository, items ->
        val settings = AppearanceSettings(context)
        val before = settings.values.first()
        try {
            settings.select(ListSize.Largest)
            val name = "Помидоры сливовидные спелые для салата"
            val edited = repository.editItem(items.first().id, name, "1,5", "кг", "Выбрать небольшие и мягкие")
                as ItemWriteResult.Saved
            val handle = bounds(description = handleOf(edited.item))
            val pencil = bounds(description = "Редактировать: $name")
            assertTrue(pencil.right <= handle.left)
            val title = bounds(text = name)
            assertTrue(title.right <= pencil.left || title.top >= pencil.bottom)
            openEditor(edited.item)
            clickVisible(text = "Отмена")
            bounds(description = handleOf(edited.item))
            ui.waitForIdle(300, 4000)
            clickVisible(text = name)
            repository.awaitItems("покупка") { rows -> rows.any { it.isPurchased } }
            Unit
        } finally {
            settings.select(before.size)
        }
    }

    @Test
    fun palettesHaveReadableText() {
        for (palette in Palette.entries) with(palette.scheme) {
            fun checkContrast(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color) {
                val x = a.luminance() + .05f
                val y = b.luminance() + .05f
                assertTrue("$palette $a $b", maxOf(x,y) / minOf(x,y) >= 4.5f)
            }
            for (bg in listOf(surface, surfaceContainerHigh, tertiaryContainer)) {
                checkContrast(onSurface, bg)
                checkContrast(onSurfaceVariant, bg)
                checkContrast(error, bg)
            }
            checkContrast(primary, surfaceContainerHigh)
            checkContrast(onPrimary, primary)
            checkContrast(onSecondaryContainer, secondaryContainer)
            checkContrast(onError, error)
            checkContrast(inversePrimary, inverseSurface)
        }
    }

    @Test
    fun dragHandleAndRowHaveDistinctGestures(): Unit = withList(4) { repository, items ->
        val first = items[0]
        val second = items[1]
        val third = items[2]
        val firstTitleY = bounds(text = first.displayName).centerY()
        val handle = bounds(description = handleOf(first))
        val thirdRow = bounds(description = handleOf(third))
        tap(handle)
        assertEquals(items, repository.observeItems().first())
        assertFalse(exists(text = "Редактировать товар"))

        drag(handle, thirdRow.centerY() + thirdRow.height() / 4)
        repository.awaitItems("порядок после перетаскивания") { rows ->
            rows.map { it.id } == listOf(second.id, third.id, first.id, items[3].id)
        }
        waitUntil("Первая строка должна занять новое место") {
            findBounds(text = second.displayName)?.centerY() == firstTitleY
        }
        ui.waitForIdle(300, 4_000)
        assertFalse(exists(text = "Редактировать товар"))
        assertFalse(exists(text = "Купленные (1)"))

        tap(bounds(text = second.displayName))
        repository.awaitItems("отметка покупки") { rows -> rows.any { it.id == second.id && it.isPurchased } }
        clickVisible(text = "Купленные (1)")
        val purchased = bounds(text = second.displayName)
        assertFalse(exists(description = handleOf(second)))
        tap(purchased)
        repository.awaitItems("возврат купленного товара") { rows -> rows.none { it.isPurchased } }

        bounds(description = handleOf(second))
        waitUntil("Возвращённый товар должен завершить анимацию на первом месте") {
            findBounds(text = second.displayName)?.centerY() == firstTitleY
        }
        ui.waitForIdle(300, 4_000)
        hold(bounds(text = second.displayName))
        bounds(text = "Редактировать товар")
        assertTrue("Редактор должен относиться к возвращённому товару", exists(text = second.displayName))
        tap(bounds(description = "Удалить товар"))
        repository.awaitItems("удаление") { rows -> rows.none { it.id == second.id } }
        tap(bounds(text = "Отменить"))
        repository.awaitItems("отмена удаления") { rows -> rows.firstOrNull()?.id == second.id }
        Unit
    }

    @Test
    fun draggingAtTheEdgeMovesPastInitiallyVisibleRowsAndSurvivesReopen() {
        val databaseName = "test-ui-${UUID.randomUUID()}.db"
        try {
            val moved = withList(36, databaseName) { repository, items ->
                val first = items.first()
                val initiallyVisible = items.mapNotNull { findBounds(description = handleOf(it)) }
                assertTrue(initiallyVisible.size in 2 until items.size)
                val handle = initiallyVisible.first()
                val window = Rect().apply { ui.rootInActiveWindow.getBoundsInScreen(this) }
                val edgeY = window.bottom - handle.height() / 2 - 6
                drag(handle, edgeY, edgeHoldMs = 1_400)
                val reordered = repository.awaitItems("перетаскивание с прокруткой") { rows ->
                    rows.indexOfFirst { it.id == first.id } > 0
                }
                assertTrue(reordered.indexOfFirst { it.id == first.id } >= initiallyVisible.size)
                reordered
            }
            val reopened = ShoppingListDatabase.open(context, databaseName)
            try {
                val actual = runBlocking { ShoppingListRepository(reopened).observeItems().first() }
                assertEquals(moved, actual)
            } finally {
                reopened.close()
            }
        } finally {
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun saveCancelAndDeleteStayReachableWithDecimalKeyboardOpen(): Unit = withList(1) { repository, items ->
        hold(bounds(text = items.single().displayName))
        assertFalse(exists(text = "Автор — вы"))
        clickEditorSection("Сведения о товаре")
        bounds(text = "Автор — вы")
        clickEditorSection("Сведения о товаре", forward = false)
        waitUntil("Сведения должны свернуться") { !exists(text = "Автор — вы") }

        val quantity = editorControl("Кол-во", forward = false)
        val unit = bounds(text = "Единица")
        assertEquals(quantity.top, unit.top)
        assertTrue(quantity.right < unit.left)
        val info = ui.serviceInfo
        ui.serviceInfo = info.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        tap(quantity)
        val keyboard = Rect()
        waitUntil("Цифровая клавиатура должна открыться") {
            val window = ui.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            window?.getBoundsInScreen(keyboard)
            window != null && keyboard.height() > 0
        }
        AutoCloseInputStream(ui.executeShellCommand("input text 1.5")).use { it.readBytes() }

        val save = bounds(text = "Сохранить")
        assertTrue(save.bottom <= keyboard.top)
        assertTrue(bounds(text = "Отмена").bottom <= keyboard.top)
        assertTrue(bounds(description = "Удалить товар").bottom <= keyboard.top)
        tap(save)
        repository.awaitItems("сохранение дробного количества") { rows -> rows.single().quantity == "1.5" }
        bounds(text = "1.5")
        Unit
    }

    @Test
    fun suggestionsRefreshAfterBackspaceAndKeepKeyboardWhenSelected(): Unit = withList(1) { repository, _ ->
        val info = ui.serviceInfo
        ui.serviceInfo = info.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        tap(bounds(text = "Добавить товар"))
        waitUntil("Должна открыться клавиатура") { hasKeyboard() }
        setEditable("м")
        bounds(text = "Молоко")
        setEditable("мо")
        bounds(text = "Молоко")
        setEditable("мор")
        bounds(text = "Морковь")
        waitUntil("Молоко должно уйти из подсказок") { !exists(text = "Молоко") }
        setEditable("мо")
        waitUntil("Молоко должно снова появиться") { exists(text = "Молоко") }
        tap(bounds(text = "Молоко"))
        repository.awaitItems("выбор подсказки") { rows -> rows.firstOrNull()?.displayName == "Молоко" }
        bounds(text = "Добавить товар")
        assertTrue(hasKeyboard())
        setEditable("молоко")
        bounds(description = "Уже в списке")
        tap(bounds(description = "Уже в списке"))
        repository.awaitItems("поднять активный товар") { rows -> rows.firstOrNull()?.displayName == "Молоко" }
        assertFalse(exists(text = "Редактировать товар"))
        assertFalse(exists(text = "«Молоко» уже в списке."))
        Unit
    }

    @Test
    fun pencilOpensEditorAndCancellingDiscardsNewCategory(): Unit = withList(1) { repository, items ->
        val item = items.single()
        tap(bounds(description = "Редактировать: ${item.displayName}"))
        bounds(text = "Редактировать товар")
        assertEquals(listOf(item), repository.observeItems().first())
        tap(bounds(text = "Категория · Другое"))
        focusField("Поиск категории")
        setEditable("Халави", "Поиск категории")
        tap(bounds(text = "+ Создать «Халави»"))
        bounds(text = "Категория · Халави")
        tap(bounds(text = "Отмена"))
        assertEquals(listOf(item), repository.observeItems().first())
        assertFalse(repository.observeCatalog().first().findCategories("Халави").any {
            itemNameKey(it.label) == "халави"
        })
        Unit
    }

    @Test
    fun saveAddsPendingAliasAndMakesItSearchable(): Unit = withList(1) { repository, items ->
        openAliases(items.single())
        focusField("Другое название")
        setEditable("  Утренний   перекусон  ", "Другое название")
        clickVisible(text = "Сохранить")
        waitUntil("Редактор должен закрыться") { !exists(text = "Сохранить") }
        val catalog = repository.observeCatalog().first()
        assertEquals(listOf("Утренний перекусон"), catalog.aliases(items.single().productId).map { it.name })
        assertEquals(items.single().productId, catalog.suggest("утренний пере", items, 0).first().productId)
        openAliases(items.single())
        aliasChip("Утренний перекусон")
        Unit
    }

    @Test
    fun familyAliasRequiresConfirmationOnAddAndSave(): Unit = withList(2, familyCatalog = true) { repository, items ->
        val alias = "Наш перекус"
        val second = items.last()
        openAliases(second)
        focusField("Другое название")
        setEditable(alias, "Другое название")
        clickVisible(description = "Добавить название")
        bounds(text = "Общий синоним")
        clickVisible(text = "Отмена")
        assertEquals(items.first().productId, repository.catalog().resolve(alias))
        clickVisible(text = "Сохранить")
        bounds(text = "Общий синоним")
        clickVisible(text = "Связать")
        ui.waitForIdle(250, 4_000)
        waitUntil("Редактор должен закрыться") { !exists(text = "Сохранить") }
        val updated = kotlinx.coroutines.withTimeout(10_000) {
            repository.observeCatalog().first { it.inputOwners(alias).size == 2 }
        }
        assertEquals(items.map { it.productId }.toSet(), updated.inputOwners(alias).toSet())
    }

    @Test
    fun plusStagesAliasAndAddingItAgainIsIdempotent(): Unit = withList(1) { repository, items ->
        val item = items.single()
        openAliases(item)
        focusField("Другое название")
        setEditable("Наш перекус", "Другое название")
        clickVisible(description = "Добавить название")
        aliasChip("Наш перекус")
        assertTrue(repository.observeCatalog().first().aliases(item.productId).isEmpty())
        clickVisible(text = "Сохранить")
        waitUntil("Редактор должен закрыться") { !exists(text = "Сохранить") }

        openAliases(item)
        focusField("Другое название")
        setEditable("НАШ ПЕРЕКУС", "Другое название")
        waitUntil("Поле должно содержать повторный синоним") {
            editable("Другое название")?.text?.toString()?.contains("НАШ ПЕРЕКУС") == true
        }
        clickVisible(text = "Сохранить")
        waitUntil("Повторный синоним не блокирует сохранение") { !exists(text = "Сохранить") }
        assertEquals(listOf("Наш перекус"), repository.observeCatalog().first().aliases(item.productId).map { it.name })
    }

    @Test
    fun keyboardDoneStagesAliasAndClearsTheField(): Unit = withList(1) { repository, items ->
        assumeTrue("ACTION_IME_ENTER requires API 30", Build.VERSION.SDK_INT >= 30)
        openAliases(items.single())
        focusField("Другое название")
        setEditable("Домашний перекус", "Другое название")
        waitUntil("IME Done должно принять синоним") {
            editable("Другое название")?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
        }
        aliasChip("Домашний перекус")
        waitUntil("После IME Done поле синонима должно очиститься") { isFieldEmpty("Другое название") }
        assertTrue(hasKeyboard())
        assertTrue(repository.observeCatalog().first().aliases(items.single().productId).isEmpty())
        clickVisible(text = "Сохранить")
        waitUntil("Редактор должен закрыться") { !exists(text = "Сохранить") }
        assertEquals(items.single().productId, repository.observeCatalog().first().resolve("Домашний перекус"))
    }

    @Test
    fun conflictKeepsInputAndShowsErrorAboveOpenKeyboardWithoutPartialSave(): Unit = withList(1) { repository, items ->
        val item = items.single()
        openEditor(item)
        focusField("Кол-во")
        setEditable("2", "Кол-во")
        hideKeyboard()
        clickEditorSection("Другие названия товара")
        focusField("Другое название")
        setEditable("Наш перекус", "Другое название")
        clickVisible(description = "Добавить название")
        aliasChip("Наш перекус")
        assertTrue(hasKeyboard())
        setEditable("Творог", "Другое название")
        clickVisible(text = "Сохранить")

        val error = "Название «Творог» уже относится к другому товару."
        assertAboveKeyboard(bounds(text = error))
        assertAboveKeyboard(bounds(description = "Добавить название"))
        assertTrue(editable("Другое название")?.text.toString().contains("Творог"))
        assertEquals(listOf(item), repository.observeItems().first())
        assertTrue(repository.observeCatalog().first().aliases(item.productId).isEmpty())
        assertEditorActionsAboveKeyboard()

        setEditable("Молоко", "Другое название")
        waitUntil("Изменение ввода должно убрать ошибку") { !exists(text = error) }
        clickVisible(description = "Добавить название")
        assertAboveKeyboard(bounds(text = "Название «Молоко» уже относится к другому товару."))
        setEditable("Второй перекус", "Другое название")
        clickVisible(text = "Сохранить")
        repository.awaitItems("сохранение исправленного редактора") { it.single().quantity == "2" }
        assertEquals(setOf("Наш перекус", "Второй перекус"),
            repository.observeCatalog().first().aliases(item.productId).map { it.name }.toSet())
    }

    @Test
    fun cancellingEditorDiscardsAddedAndRemovedAliases(): Unit = withList(1) { repository, items ->
        val item = items.single()
        repository.editItem(item.id, item.displayName, "", "", "",
            CatalogEdits(addedAliases = listOf("Старое название")))
        openAliases(item)
        tap(aliasChip("Старое название"))
        focusField("Другое название")
        setEditable("Временное название", "Другое название")
        clickVisible(description = "Добавить название")
        aliasChip("Временное название")
        clickVisible(text = "Отмена")
        waitUntil("Редактор должен закрыться") { !exists(text = "Сохранить") }
        assertEquals(listOf("Старое название"), repository.observeCatalog().first().aliases(item.productId).map { it.name })
    }

    @Test
    fun unfinishedCategorySearchCanBeCancelledIndependently(): Unit = withList(1) { repository, items ->
        val item = items.single()
        openEditor(item)
        focusField("Кол-во")
        setEditable("3", "Кол-во")
        hideKeyboard()
        clickEditorSection("Категория · Другое")
        focusField("Поиск категории")
        setEditable("мол", "Поиск категории")
        assertAboveKeyboard(bounds(text = "Молочные продукты"))
        clickVisible(text = "Сохранить")
        assertAboveKeyboard(bounds(text = "Выберите категорию или сбросьте поиск кнопкой ×."))
        assertTrue(editable("Поиск категории")?.text.toString().contains("мол"))
        assertEquals(listOf(item), repository.observeItems().first())
        assertEquals(null, repository.observeCatalog().first().categoryWithName("мол"))
        clickVisible(description = "Отменить поиск категории")
        waitUntil("Отмена поиска должна очистить поле") {
            isFieldEmpty("Поиск категории") && !exists(description = "Отменить поиск категории")
        }
        clickVisible(text = "Сохранить")
        val saved = repository.awaitItems("сохранение количества после сброса поиска") { it.single().quantity == "3" }
        assertEquals(item.categoryId, saved.single().categoryId)
        assertEquals(null, repository.observeCatalog().first().categoryWithName("мол"))
    }

    @Test
    fun typingAndDeletingCategoryQueryKeepsKeyboardAndUpdatesSuggestions(): Unit = withList(1) { repository, items ->
        assertTrue(repository.addItem("Молоко") is ItemWriteResult.Saved)
        openEditor(items.single())
        clickEditorSection("Категория · Другое")
        focusField("Поиск категории")

        AutoCloseInputStream(ui.executeShellCommand("input text d")).use { it.readBytes() }
        bounds(text = "+ Создать «d»")
        AutoCloseInputStream(ui.executeShellCommand("input text airy")).use { it.readBytes() }
        waitUntil("Поиск должен найти существующую категорию") {
            editable("Поиск категории")?.text.toString() == "dairy" && exists(text = "Молочные продукты")
        }
        assertFalse(exists(text = "+ Создать «dairy»"))

        AutoCloseInputStream(ui.executeShellCommand("input keyevent KEYCODE_DEL KEYCODE_DEL KEYCODE_DEL KEYCODE_DEL"))
            .use { it.readBytes() }
        bounds(text = "+ Создать «d»")
        AutoCloseInputStream(ui.executeShellCommand("input keyevent KEYCODE_DEL")).use { it.readBytes() }
        waitUntil("Очистка поля должна вернуть начальные подсказки") {
            isFieldEmpty("Поиск категории") && !exists(description = "Отменить поиск категории")
        }

        setEditable("м", "Поиск категории")
        assertAboveKeyboard(bounds(text = "+ Создать «м»"))
        setEditable("мол", "Поиск категории")
        assertAboveKeyboard(bounds(text = "Молочные продукты"))
        setEditable("ъ", "Поиск категории")
        assertAboveKeyboard(bounds(text = "+ Создать «ъ»"))
        waitUntil("После смены поиска должна исчезнуть прежняя подсказка") {
            !exists(text = "Молочные продукты")
        }
        assertTrue(hasKeyboard())
        assertEditorActionsAboveKeyboard()
    }

    @Test
    fun aliasExchangePreviewIsRecomputedAndCancelDiscardsIt(): Unit = withList(1) { repository, _ ->
        val item = (repository.addItem("Лурпак") as ItemWriteResult.Saved).item
        repository.editItem(item.id, item.displayName, "", "", "",
            CatalogEdits(addedAliases = listOf("Мазло", "Утренний помазон")))
        openAliases(item)
        aliasChip("Мазло")
        focusField("Название", scrollForward = false)
        setEditable("Мазло", "Название")
        setEditable("Другое имя", "Название")
        setEditable("Утренний помазон", "Название")
        setEditable("Мазло", "Название")
        hideKeyboard()
        editorControl("Лурпак")
        bounds(text = "Лурпак")
        aliasChip("Утренний помазон")
        assertFalse(exists(text = "Другое имя"))
        assertTrue(ui.rootInActiveWindow?.descendants()?.none {
            !it.isEditable && it.text?.toString() == "Мазло"
        } == true)
        clickVisible(text = "Отмена")
        waitUntil("Редактор должен закрыться") { !exists(text = "Сохранить") }
        assertEquals(item.displayName, repository.observeItems().first().single { it.id == item.id }.displayName)
        assertEquals(setOf("Мазло", "Утренний помазон"),
            repository.observeCatalog().first().aliases(item.productId).map { it.name }.toSet())

        openAliases(item)
        focusField("Название", scrollForward = false)
        setEditable("Мазло", "Название")
        hideKeyboard()
        focusField("Другое название", scrollForward = true)
        setEditable("Лурпак", "Другое название")
        clickVisible(description = "Добавить название")
        waitUntil("Повтор прежнего названия должен очистить поле") { isFieldEmpty("Другое название") }
        clickVisible(text = "Сохранить")
        repository.awaitItems("сохранение обмена") { rows -> rows.any { it.id == item.id && it.displayName == "Мазло" } }
        assertEquals(setOf("Лурпак", "Утренний помазон"),
            repository.observeCatalog().first().aliases(item.productId).map { it.name }.toSet())
        Unit
    }

    @Test
    fun nameStaysVisibleWhenKeyboardOpensWithBothCatalogSectionsExpanded(): Unit = withList(1) { _, items ->
        openEditor(items.single())
        clickEditorSection("Категория · Другое")
        clickEditorSection("Другие названия товара")
        focusField("Название", scrollForward = false)
        assertFocusedEditorFieldAboveKeyboard("Название")
        assertEditorActionsAboveKeyboard()
    }

    @Test
    fun editorQuantityAndUnitLabelsFitAtCurrentFontScale(): Unit = withList(1) { _, items ->
        openEditor(items.single())
        val quantity = bounds(text = "Кол-во")
        val unit = bounds(text = "Единица")
        val scale = context.resources.configuration.fontScale
        if (scale >= 1.8f) assertTrue(unit.top > quantity.bottom)
        if (scale == 1f && context.resources.configuration.screenWidthDp >= 390) {
            assertEquals(quantity.top, unit.top)
        }
        val unitField = Rect().also(requireNotNull(editable("Единица"))::getBoundsInScreen)
        assertTrue(unitField.height() >= 48 * context.resources.displayMetrics.density)
        assertTrue(unit.height() <= unitField.height())
        assertTrue(editable("Кол-во") != null && editable("Единица") != null)
    }

    @Test
    fun openEditorFollowsCorrectedNameAndKeepsUnsavedNote(): Unit = withList(1, familyCatalog = true) { repo, items ->
        val item = items.single()
        openEditor(item)
        setEditable("свежее", "Примечание")
        val name = "Обновлённое название"
        repo.database.withTransaction {
            val id = item.productId!!
            repo.database.userCatalogDao().renameProduct(id, name)
            repo.database.userCatalogDao().save(repo.catalog().preference(id).copy(preferredName = name))
            repo.repairFamilyNames()
        }
        waitUntil("Имя обновилось в открытом редакторе") { editable("Название")?.text?.toString() == name }
        assertEquals("свежее", editable("Примечание")?.text?.toString())
        clickVisible(text = "Сохранить")
        val saved = repo.awaitItems("сохранение примечания") { it.single().note == "свежее" }.single()
        assertEquals(item.productId, saved.productId)
        assertEquals(name, saved.displayName)
    }

    @Test
    fun focusedEditorFieldStaysVisibleWithBothCatalogSectionsExpanded(): Unit = withList(1) { _, items ->
        openEditor(items.single())
        clickEditorSection("Категория · Другое")
        clickEditorSection("Другие названия товара")
        val fields = listOf(
            "Название" to false, "Кол-во" to true, "Единица" to true, "Примечание" to true,
            "Поиск категории" to true, "Другое название" to true,
        )
        for ((label, forward) in fields) {
            focusField(label, scrollForward = forward)
            assertFocusedEditorFieldAboveKeyboard(label)
        }
        assertEditorActionsAboveKeyboard()
    }

    @Test
    fun categoryCreationIsVisibleAboveKeyboardAndPersistsForTheNextAddition(): Unit = withList(1) { repository, items ->
        val item = items.single()
        openEditor(item)
        clickEditorSection("Категория · Другое")
        focusField("Поиск категории")
        setEditable("Халави", "Поиск категории")
        val create = bounds(text = "+ Создать «Халави»")
        assertAboveKeyboard(create)
        assertEditorActionsAboveKeyboard()
        clickVisible(text = "+ Создать «Халави»")
        bounds(text = "Категория · Халави")
        assertEquals(null, repository.observeCatalog().first().categoryWithName("Халави"))
        clickVisible(text = "Сохранить")
        val saved = repository.awaitItems("назначение новой категории") { it.single().categoryId != item.categoryId }.single()
        assertEquals("Халави", repository.observeCatalog().first().category(saved.categoryId)?.label)
        repository.deleteItem(item.id)
        val readded = (repository.addItem(item.displayName) as ItemWriteResult.Saved).item
        assertEquals(saved.categoryId, readded.categoryId)
    }

    @Test
    fun catalogDeletionCanBeCancelledAndThenConfirmedForAnActiveItem(): Unit = withList(1) { repository, items ->
        val item = items.single()
        val productId = requireNotNull(item.productId)
        openEditor(item)
        bounds(description = "Удалить товар")
        clickCatalogDeletion()
        bounds(text = "Удалить «${item.displayName}» из каталога?")
        bounds(text = "Товар находится в активном списке покупок и будет удалён также из него.")
        assertFalse(exists(text = "Товар находится в разделе купленных и будет удалён также из него."))
        clickVisible(text = "Отмена")
        bounds(description = "Удалить товар")
        assertEquals(listOf(item), repository.observeItems().first())
        assertTrue(repository.observeCatalog().first().isUserProduct(productId))

        clickCatalogDeletion()
        clickVisible(text = "Удалить")
        repository.awaitItems("удаление из каталога") { it.isEmpty() }
        bounds(text = "Список покупок пока пуст.")
        assertFalse(exists(description = "Удалить товар"))
        assertFalse(exists(text = "Отменить"))
        assertFalse(repository.observeCatalog().first().isUserProduct(productId))
    }

    @Test
    fun catalogDeletionOfPurchasedItemShowsPurchasedWarning(): Unit = withList(1, purchasedCount = 1) { repository, items ->
        val item = items.single()
        clickVisible(text = "Купленные (1)")
        bounds(text = item.displayName)
        ui.waitForIdle(250, 4_000)
        waitUntil("Долгое нажатие открывает купленную позицию") {
            visibleNode(item.displayName, null)?.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK) == true
        }
        bounds(text = "Редактировать товар")
        clickCatalogDeletion()
        bounds(text = "Товар находится в разделе купленных и будет удалён также из него.")
        assertFalse(exists(text = "Товар находится в активном списке покупок и будет удалён также из него."))
        clickVisible(text = "Удалить")
        repository.awaitItems("удаление из купленных") { it.isEmpty() }
        bounds(text = "Список покупок пока пуст.")
    }

    @Test
    fun builtInEditorOnlyAllowsRemovingTheListRow(): Unit = withList(1) { repository, _ ->
        val milk = (repository.addItem("Молоко") as ItemWriteResult.Saved).item
        openEditor(milk)
        editorControl("Сведения о товаре")
        assertFalse(exists(text = "Удалить из каталога"))
        clickVisible(description = "Удалить товар")
        repository.awaitItems("обычное удаление встроенного товара") { rows -> rows.none { it.id == milk.id } }
        bounds(text = "Товар удалён")
        assertEquals(milk.productId, repository.observeCatalog().first().resolve("Молоко"))
    }

    @Test
    fun clearPurchasedWorksInBothSectionStatesAndCanBeUndone(): Unit = withList(5, purchasedCount = 2) { repository, items ->
        val before = repository.observeItems().first()
        val clearDescription = "Очистить купленные позиции"
        bounds(text = "Купленные (2)")
        assertFalse(exists(text = items.last().displayName))
        clickVisible(description = clearDescription)
        assertEquals(before.filterNot { it.isPurchased }, repository.awaitItems("очистка купленных") { it.size == 3 })
        bounds(text = "Купленные позиции удалены")
        clickVisible(text = "Отменить")
        assertEquals(before, repository.awaitItems("отмена очистки") { it.size == 5 })
        bounds(text = "Купленные (2)")
        assertFalse(exists(text = items.last().displayName))

        clickVisible(text = "Купленные (2)")
        bounds(text = items.last().displayName)
        clickVisible(description = clearDescription)
        repository.awaitItems("очистка раскрытого раздела") { it.size == 3 }
        clickVisible(text = "Отменить")
        bounds(text = items.last().displayName)
        assertEquals(before, repository.observeItems().first())
    }

    @Test
    fun newSheetWithActiveRowsShowsCountCanBeCancelledAndUndoes(): Unit = withList(3, purchasedCount = 1) { repository, items ->
        ui.serviceInfo = ui.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        val before = repository.observeItems().first()
        val label = "Новый листочек"
        clickVisible(description = label)
        bounds(text = "Некупленных товаров в списке: 2. Начать новый листочек?")
        clickVisible(text = "Отмена")
        bounds(text = items.first().displayName)
        assertEquals(before, repository.observeItems().first())

        clickVisible(description = label)
        clickVisible(text = "Начать")
        repository.awaitItems("пустой листочек") { it.isEmpty() }
        bounds(text = "Список покупок пока пуст.")
        bounds(text = "Добавить товар")
        bounds(text = label)
        assertFalse(hasKeyboard())
        val button = generateSequence(visibleNode(null, label)) { it.parent }.first { it.isClickable }
        assertFalse(button.isEnabled)
        clickVisible(text = "Отменить")
        assertEquals(before, repository.awaitItems("восстановление листочка") { it.size == 3 })
    }

    @Test
    fun newSheetWithOnlyPurchasedRowsStartsWithoutConfirmation(): Unit = withList(2, purchasedCount = 2) { repository, _ ->
        val before = repository.observeItems().first()
        bounds(text = "Все товары куплены.")
        bounds(text = "Купленные (2)")
        clickVisible(description = "Новый листочек")
        repository.awaitItems("очистка без активных строк") { it.isEmpty() }
        assertFalse(exists(text = "Начать"))
        bounds(text = "Новый листочек")
        clickVisible(text = "Отменить")
        assertEquals(before, repository.awaitItems("возврат купленных строк") { it.size == 2 })
    }

    @Test
    fun intelligentTextPreviewCancelEditAndUndo(): Unit = withList(1) { repository, before ->
        val settings = VoiceSettings(context)
        val options = settings.values.first()
        try {
            settings.select(AdditionMode.Hybrid)
            val phrase = "Два литра молока, десять яиц, хлеб"
            submitPhrase(phrase)
            bounds(text = "Предварительный просмотр")
            bounds(text = "Добавить (3)")
            assertEquals(before, repository.observeItems().first())
            clickVisible(text = "Отмена")
            waitUntil { editable()?.text?.toString() == phrase }
            assertEquals(before, repository.observeItems().first())

            clickVisible(description = "Добавить")
            bounds(text = "Добавить (3)")
            clickVisible(description = "Включить в список: Хлеб")
            clickVisible(description = "Редактировать: Молоко")
            setEditable("3", "Количество")
            clickVisible(text = "Добавить (2)")
            val rows = repository.awaitItems("запись выбранных позиций") { it.size == 3 }
            assertEquals(listOf("Молоко", "Яйца", before.single().displayName), rows.map { it.displayName })
            assertEquals("3", rows.first().quantity)
            assertEquals("л", rows.first().unit)
            clickVisible(text = "Отменить")
            assertEquals(before, repository.awaitItems("отмена добавления") { it == before })
        } finally {
            settings.select(options.addition)
        }
    }

    @Test
    fun newProductCanBeExcludedOrConfirmedWithoutWritingTheDraft(): Unit = withList(1) { repository, before ->
        val settings = VoiceSettings(context)
        val old = settings.values.first().addition
        val phrase = "Зубная паста, люфа, шампунь"
        try {
            settings.select(AdditionMode.Hybrid)
            submitPhrase(phrase)
            bounds(text = "Новый товар")
            assertNull(repository.observeCatalog().first().resolve("Люфа"))
            clickVisible(text = "Отмена")
            assertEquals(before, repository.observeItems().first())
            assertNull(repository.observeCatalog().first().resolve("Люфа"))

            clickVisible(description = "Добавить")
            clickVisible(description = "Включить в список: Люфа")
            clickVisible(text = "Добавить (2)")
            repository.awaitItems("новый товар исключён") { it.size == 3 }
            assertNull(repository.observeCatalog().first().resolve("Люфа"))
            clickVisible(text = "Отменить")
            repository.awaitItems("исходный список") { it == before }

            submitPhrase(phrase)
            clickVisible(text = "Добавить (3)")
            repository.awaitItems("новый товар добавлен одной группой") { it.size == 4 }
            val catalog = repository.observeCatalog().first()
            assertTrue(catalog.isUserProduct(catalog.resolve("Люфа")))
            clickVisible(text = "Отменить")
            repository.awaitItems("исходный список и каталог") { it == before }
            assertNull(repository.observeCatalog().first().resolve("Люфа"))

            submitPhrase("Зубная паста, мочалка, шампунь")
            clickVisible(text = "Добавить (3)")
            val rows = repository.awaitItems("все три товара из каталога") { it.size == 4 }
            assertEquals(listOf("Зубная паста", "Мочалка", "Шампунь"), rows.take(3).map { it.displayName })
            assertEquals("b0732", rows[1].productId)
        } finally {
            settings.select(old)
        }
    }

    @Test
    fun loggedPhraseOmitsTextAndSkipsOnlyTheTwoFillers(): Unit = withList(1) { repository, before ->
        val settings = VoiceSettings(context)
        val old = settings.values.first()
        val log = settings.diagnostics
        val phrase = "200 г орешков в килограмм помидоров 2 л молока пачку масла в упаковку яиц"
        try {
            settings.select(AdditionMode.Hybrid)
            log.clear()
            settings.setDiagnostics(true)
            submitPhrase(phrase)
            clickVisible(text = "Добавить (5)")
            val rows = repository.awaitItems("пять товаров из журнала") { it.size == 6 }
            assertEquals(listOf("Орешки", "Помидоры", "Молоко", "Масло", "Яйца"), rows.take(5).map { it.displayName })
            assertEquals(listOf("200 г", "1 кг", "2 л", "1 пач.", "1 уп."),
                rows.take(5).map { listOfNotNull(it.quantity, it.unit).joinToString(" ") })
            val chooser = log.share()
            val intent = IntentCompat.getParcelableExtra(chooser, Intent.EXTRA_INTENT, Intent::class.java)
            val uri = requireNotNull(intent?.clipData).getItemAt(0).uri
            val exported = context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
            assertTrue(exported.contains("positions=5 ignored=2"))
            assertFalse(exported.contains(phrase))
            assertFalse(exported.contains("Орешки"))
            clickVisible(text = "Отменить")
            repository.awaitItems("отмена добавления пяти товаров") { it == before }
        } finally {
            settings.select(old.addition)
            settings.setDiagnostics(old.diagnostics)
        }
    }

    @Test
    fun immediateAndPreviewModesRespectExplicitSubmission(): Unit = withList(1) { repository, before ->
        val settings = VoiceSettings(context)
        val options = settings.values.first()
        try {
            clickVisible(description = "Действия со списком")
            clickVisible(text = "Голосовой ввод")
            clickVisible(text = "Английский")
            waitUntil { runBlocking { settings.values.first().language == "en-US" } }
            settings.select(AdditionMode.Preview)
            settings.select(SpeechMethod.Local)
            waitUntil { runBlocking { VoiceSettings(context).values.first() ==
                VoiceOptions("en-US", AdditionMode.Preview, SpeechMethod.Local) } }
            clickVisible(text = "Готово")
            submitPhrase("Молоко")
            clickVisible(text = "Добавить (1)")
            repository.awaitItems("одно молоко") { it.size == 2 }
            hideKeyboard()
            clickVisible(description = "Действия со списком")
            clickVisible(text = "Голосовой ввод")
            waitUntil("Настройка немедленного добавления") {
                if (exists(text = "Немедленное добавление")) return@waitUntil true
                val scroller = appRoot()?.descendants()?.firstOrNull { it.isScrollable && it.isVisibleToUser }
                    ?: return@waitUntil false
                val viewport = Rect().also(scroller::getBoundsInScreen)
                val distance = viewport.height() / 4
                val pastOptions = exists(text = "Только локально") || exists(text = "Системное распознавание")
                val target = viewport.centerY() + if (pastOptions) distance else -distance
                drag(Rect(viewport.centerX(), viewport.centerY(), viewport.centerX() + 1, viewport.centerY() + 1), target)
                false
            }
            clickVisible(text = "Немедленное добавление")
            waitUntil { runBlocking { settings.values.first().addition == AdditionMode.Immediate } }
            clickVisible(text = "Готово")
            submitPhrase("Помидоры; яйца")
            waitUntil("Группа без общего предварительного просмотра") {
                runBlocking { repository.observeItems().first().size == 4 }
            }
            val rows = repository.observeItems().first()
            assertEquals(listOf("Помидоры", "Яйца"), rows.take(2).map { it.displayName })
            assertEquals(before.single().id, rows.last().id)
        } finally {
            settings.selectLanguage(options.language)
            settings.select(options.addition)
            settings.select(options.method)
        }
    }

    @Test
    fun clarificationRemembersAliasOnlyAfterConfirmation(): Unit = withList(1) { repository, before ->
        val name = "Котедш"
        fun chooseAndStage() {
            submitPhrase(name)
            bounds(text = "Распознано: Котедш")
            clickVisible(text = "Котедж")
            clickVisible(description = "Запомнить «Котедш» как синоним")
        }
        chooseAndStage()
        clickVisible(text = "Отмена")
        assertEquals(null, repository.observeCatalog().first().resolve(name))
        assertEquals(before, repository.observeItems().first())
        chooseAndStage()
        clickVisible(text = "Добавить (1)")
        repository.awaitItems("уточнённое название") { it.size == 2 }
        assertEquals("i0001", repository.observeCatalog().first().resolve(name))
    }

    @Test
    fun fakeSpeechKeepsDraftAfterRetryIgnoresLateResultsAndLeavesKeyboardClosed(): Unit = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 28)
        ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val fake = TestSpeechSource()
        withList(1, voiceSource = fake) { repository, before ->
            hold(bounds(description = "Ввести голосом"))
            waitUntil { fake.attempts.size == 1 }
            val first = fake.attempts[0]
            bounds(text = "Подготовка микрофона…")
            assertFalse(exists(text = "Слушаю…"))
            instrumentation.runOnMainSync { first.events.ready() }
            bounds(text = "Слушаю…")
            instrumentation.runOnMainSync {
                first.events.beginning()
                first.events.partial("Мол")
                first.events.level(0.6f)
            }
            bounds(text = "Диктовка…")
            bounds(text = "Мол")
            instrumentation.runOnMainSync { first.events.processing() }
            bounds(text = "Распознаю…")
            instrumentation.runOnMainSync {
                first.events.result("Два литра молока")
                first.events.result("Два литра молока")
            }
            waitUntil { fake.attempts.size == 2 }
            bounds(text = "Диктовка продолжается…")
            val second = fake.attempts[1]
            instrumentation.runOnMainSync {
                second.events.ready()
                second.events.partial("хлеб")
                second.events.error(SpeechProblem.Network)
            }
            waitUntil { fake.attempts.size == 3 }
            assertEquals(before, repository.observeItems().first())
            val third = fake.attempts[2]
            clickVisible(description = "Завершить запись")
            bounds(text = "Завершение диктовки…")
            instrumentation.runOnMainSync {
                third.events.result("Яйца")
                third.events.result("Яйца")
            }
            bounds(text = "Добавить (3)")
            assertEquals(before, repository.observeItems().first())
            assertFalse(hasKeyboard())
            clickVisible(text = "Добавить (3)")
            val after = repository.awaitItems("голосовая группа") { it.size == 4 }
            assertEquals(listOf("Молоко", "Хлеб", "Яйца"), after.take(3).map { it.displayName })
            assertFalse(exists(text = "Завершение диктовки…"))
            instrumentation.runOnMainSync { third.events.error(SpeechProblem.Silence) }
            assertFalse(exists(text = "Речь не распознана. Нажмите на микрофон и произнесите товар."))
            assertFalse(hasKeyboard())
        }
    }

    @Test
    fun fakeSpeechServiceErrorAndBackgroundInterruptionAreRecoverable(): Unit = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 28)
        ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val fake = TestSpeechSource()
        withList(1, voiceSource = fake) { repository, before ->
            clickVisible(description = "Ввести голосом")
            waitUntil { fake.attempts.size == 1 }
            instrumentation.runOnMainSync { fake.attempts[0].events.error(SpeechProblem.ServiceMissing) }
            bounds(text = "На устройстве недоступен сервис распознавания речи.")
            clickVisible(description = "Ввести голосом")
            waitUntil { fake.attempts.size == 2 }
            val interrupted = fake.attempts[1]
            instrumentation.runOnMainSync {
                interrupted.events.ready()
                interrupted.events.partial("Молоко два литра")
                context.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            waitUntil { interrupted.closed }
            instrumentation.runOnMainSync { interrupted.events.result("Яйца") }
            AutoCloseInputStream(ui.executeShellCommand("input keyevent KEYCODE_BACK")).use { it.readBytes() }
            bounds(text = "Добавить (1)")
            assertEquals(before, repository.observeItems().first())
            clickVisible(text = "Отмена")
            bounds(text = "Запись прервана.")
            submitPhrase("хлеб")
            repository.awaitItems("текст после прерывания") { it.size == 2 }
        }
    }

    @Test
    fun unavailableSettingsAreHandledWithTheExactPackageUri() {
        val target = "org.example.recognizer"
        val unavailable = object : android.content.ContextWrapper(context) {
            override fun startActivity(intent: Intent) {
                assertEquals(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
                assertEquals("package:$target", intent.dataString)
                throw android.content.ActivityNotFoundException()
            }
        }
        assertFalse(unavailable.openApplicationSettings(target))
    }

    @Test
    fun servicePermissionDialogWaitsForAnotherTapAfterSettings() {
        assumeTrue(Build.VERSION.SDK_INT >= 28)
        ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val fake = TestSpeechSource()
        withList(1, voiceSource = fake) { _, _ ->
            val title = "Сервису распознавания недоступен микрофон"
            clickVisible(description = "Ввести голосом")
            waitUntil { fake.attempts.size == 1 }
            val first = fake.attempts.single()
            instrumentation.runOnMainSync {
                first.events.ready()
                first.events.error(SpeechProblem.ServicePermission)
                first.events.error(SpeechProblem.ServicePermission)
            }
            bounds(text = title)
            assertTrue(first.closed)
            assertFalse(exists(text = "Открыть настройки"))
            clickVisible(text = "Отмена")
            bounds(description = "Ввести голосом")
            assertFalse(exists(text = title))
            hold(bounds(description = "Ввести голосом"))
            waitUntil { fake.attempts.size == 2 }
            instrumentation.runOnMainSync {
                fake.attempts.last().events.error(SpeechProblem.ServicePermission,
                    com.vishnya.listochek.data.input.SpeechService("com.android.settings", "Сервис теста"))
            }
            bounds(text = title)
            bounds(text = context.getString(com.vishnya.listochek.R.string.voice_service_permission_message, "Сервис теста"))
            clickVisible(text = "Открыть настройки")
            waitUntil { ui.rootInActiveWindow?.packageName == "com.android.settings" }
            AutoCloseInputStream(ui.executeShellCommand("input keyevent KEYCODE_BACK")).use { it.readBytes() }
            bounds(description = "Ввести голосом")
            assertEquals(2, fake.attempts.size)
            clickVisible(description = "Ввести голосом")
            waitUntil { fake.attempts.size == 3 }
            clickVisible(description = "Завершить запись")
            instrumentation.runOnMainSync { fake.attempts.last().events.error(SpeechProblem.Silence) }
            bounds(description = "Ввести голосом")
        }
    }

    @Test
    fun blockedMicrophoneOpensAppSettingsAndWaitsForAnotherTap() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("voicePermissionPrompt") == "blocked")
        assumeTrue(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
        val fake = TestSpeechSource()
        withList(1, voiceSource = fake) { _, _ ->
            val history = context.getSharedPreferences("voice_permission", 0)
            history.edit().putBoolean("blocked", true).apply()
            clickVisible(description = "Ввести голосом")
            bounds(text = "Нет доступа к микрофону")
            bounds(text = "Разрешите Листочку использовать микрофон в настройках приложения")
            clickVisible(text = "Отмена")
            assertTrue(fake.attempts.isEmpty())
            clickVisible(description = "Ввести голосом")
            clickVisible(text = "Открыть настройки")
            waitUntil { ui.rootInActiveWindow?.packageName == "com.android.settings" }
            ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
            AutoCloseInputStream(ui.executeShellCommand("input keyevent KEYCODE_BACK")).use { it.readBytes() }
            bounds(description = "Ввести голосом")
            waitUntil { !history.contains("blocked") }
            assertTrue(fake.attempts.isEmpty())
            clickVisible(description = "Ввести голосом")
            waitUntil { fake.attempts.size == 1 }
        }
    }

    @Test
    fun microphoneGrantStartsOnlyTheRequestedSession() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("voicePermissionPrompt") == "grant")
        val fake = TestSpeechSource()
        withList(1, voiceSource = fake) { _, _ ->
            ui.serviceInfo = ui.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
            clickVisible(description = "Ввести голосом")
            waitUntil("Системный диалог микрофона") {
                val grant = ui.rootInActiveWindow?.descendants()?.firstOrNull {
                    it.viewIdResourceName?.endsWith(":id/permission_allow_foreground_only_button") == true
                }
                grant?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            }
            waitUntil { fake.attempts.size == 1 }
            bounds(description = "Завершить запись")
        }
    }

    @Test
    fun microphonePermissionCanBeDeniedWithoutBlockingText(): Unit = withList(1) { repository, _ ->
        assumeTrue(InstrumentationRegistry.getArguments().getString("voicePermissionPrompt") == "deny")
        ui.serviceInfo = ui.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
        clickVisible(description = "Ввести голосом")
        waitUntil("Системный диалог микрофона") {
            val deny = ui.rootInActiveWindow?.descendants()?.firstOrNull {
                it.viewIdResourceName?.endsWith(":id/permission_deny_button") == true
            }
            deny?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
        bounds(text = "Доступ к микрофону не предоставлен.")
        submitPhrase("хлеб")
        repository.awaitItems("поле после отказа") { it.size == 2 }
        Unit
    }

    @Test
    fun realSpeechAdapterHandlesLocalModelOrServiceAvailability(): Unit = withList(1) { repository, before ->
        assumeTrue(InstrumentationRegistry.getArguments().getString("voicePlatform") == "local")
        val settings = VoiceSettings(context)
        val options = settings.values.first()
        try {
            settings.selectLanguage("ru-RU")
            settings.select(SpeechMethod.Local)
            clickVisible(description = "Ввести голосом")
            waitUntil("Локальная модель или объяснение об её отсутствии") {
                exists(text = "Слушаю…") ||
                    exists(text = "Для выбранного языка нет подтверждённой локальной модели. Проверьте языковые пакеты и версию Android.") ||
                    exists(text = "Сервис не поддерживает выбранный язык или его модель недоступна.") ||
                    exists(text = "Речь не распознана. Нажмите на микрофон и произнесите товар.")
            }
            val observed = ui.rootInActiveWindow?.descendants()?.mapNotNull { it.text?.toString() }
                ?.filter { it.contains("модел") || it == "Слушаю…" || it.startsWith("Речь не распознана") }
                ?.joinToString(" · ").orEmpty()
            instrumentation.sendStatus(2, Bundle().apply { putString("voicePlatformObserved", observed) })
            if (exists(description = "Завершить запись")) clickVisible(description = "Завершить запись")
            assertEquals(before, repository.observeItems().first())
        } finally {
            settings.selectLanguage(options.language)
            settings.select(options.method)
        }
    }

    @Test
    fun probeRealSystemSpeechReadiness(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("voicePlatform") == "system")
        ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val events = CopyOnWriteArrayList<String>()
        val session = SpeechSession(AndroidSpeechSource(context), scope, {},
            now = SystemClock::elapsedRealtime, log = events::add)
        try {
            withContext(Dispatchers.Main) { session.start(VoiceOptions(method = SpeechMethod.System), true) }
            withTimeoutOrNull(8_000) {
                while (events.none { "readyInMs=" in it || "finish" in it }) delay(25)
            }
            withContext(Dispatchers.Main) { session.stop() }
            withTimeoutOrNull(6_000) {
                while (events.none { "finish" in it }) delay(25)
            }
            assertTrue(events.any { "recognizer=system" in it || "ServiceMissing" in it })
            instrumentation.sendStatus(2, Bundle().apply { putString("voicePlatformEvents", events.joinToString("\n")) })
        } finally {
            withContext(Dispatchers.Main) { session.interrupt() }
            scope.cancel()
        }
    }

    @Test
    fun possibleDuplicateCanBeCancelledOrMergedFromCompactDialog(): Unit = withList(1) { repository, before ->
        val milk = (repository.addItem("Молоко") as ItemWriteResult.Saved).item
        repository.editItem(milk.id, milk.displayName, "3", "л", "для гостей")
        val settings = VoiceSettings(context)
        val old = settings.values.first().addition
        try {
            settings.select(AdditionMode.Immediate)
            submitPhrase("Молоко трёхпроцентное")
            bounds(text = "Существующий товар — Молоко — 3 л")
            clickVisible(text = "Отмена")
            assertEquals(2, repository.observeItems().first().size)
            assertEquals(milk.productId, repository.observeItems().first()[0].productId)
            submitPhrase("Трёхпроцентное молоко")
            clickVisible(text = "Объединить")
            val rows = repository.awaitItems("объединение похожего товара") { it.first().displayName == "Молоко 3%" }
            assertEquals(listOf(milk.id, before.single().id), rows.map { it.id })
            assertEquals("3", rows[0].quantity)
            assertEquals("для гостей", rows[0].note)
            clickVisible(text = "Отменить")
            assertEquals(milk.id, repository.awaitItems("отмена объединения") { it.first().displayName == "Молоко" }[0].id)
        } finally {
            settings.select(old)
        }
    }

    @Test
    fun fakeSpeechScreenOffKeepsPendingTextForReview(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("voiceScreenOff") == "1")
        ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val fake = TestSpeechSource()
        withList(1, voiceSource = fake) { repository, before ->
            clickVisible(description = "Ввести голосом")
            waitUntil { fake.attempts.size == 1 }
            val attempt = fake.attempts.single()
            instrumentation.runOnMainSync {
                attempt.events.ready()
                attempt.events.partial("Молоко")
            }
            try {
                AutoCloseInputStream(ui.executeShellCommand("input keyevent KEYCODE_SLEEP")).use { it.readBytes() }
                waitUntil("Микрофон освобождён при выключении экрана") { attempt.closed }
                instrumentation.runOnMainSync { attempt.events.result("Яйца") }
            } finally {
                AutoCloseInputStream(ui.executeShellCommand("input keyevent KEYCODE_WAKEUP")).use { it.readBytes() }
                AutoCloseInputStream(ui.executeShellCommand("wm dismiss-keyguard")).use { it.readBytes() }
            }
            bounds(text = "Добавить (1)")
            assertEquals(before, repository.observeItems().first())
            clickVisible(text = "Добавить (1)")
            assertEquals("Молоко", repository.awaitItems("товар после разблокировки") { it.size == 2 }.first().displayName)
        }
    }

    @Test
    fun voiceCorrectionIsOnlySavedAfterConfirmationAndCanBeUndone() {
        ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val fake = TestSpeechSource()
        withList(1, voiceSource = fake) { repository, before ->
            fun dictate() {
                val attempt = fake.attempts.size
                clickVisible(description = "Ввести голосом")
                waitUntil { fake.attempts.size == attempt + 1 }
                instrumentation.runOnMainSync { fake.attempts[attempt].events.result("Хобус") }
                clickVisible(description = "Редактировать: Хобус")
                bounds(text = "Какой товар вы имели в виду?")
                clickVisible(text = "Хумус")
            }
            dictate()
            clickVisible(text = "Отмена")
            assertEquals(before, repository.observeItems().first())
            assertTrue(repository.observeVoiceCorrections().first().isEmpty())

            dictate()
            val label = "Запомнить исправление для голосового ввода"
            waitUntil("Галочка запоминания включена по умолчанию") {
                visibleNode(null, label)?.isChecked == true
            }
            clickVisible(text = "Добавить (1)")
            repository.awaitItems("подтверждение Хумуса") { it.first().displayName == "Хумус" }
            assertEquals("хобус", repository.observeVoiceCorrections().first().single().spellingKey)
            clickVisible(text = "Отменить")
            repository.awaitItems("отмена Хумуса") { it == before }
            assertTrue(repository.observeVoiceCorrections().first().isEmpty())
        }
    }

    @Test
    fun voicePreviewStructuralEditsAndCancellation() {
        ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val fake = TestSpeechSource()
        val settings = VoiceSettings(context)
        val previous = runBlocking { settings.values.first().addition }
        try {
            runBlocking { settings.select(AdditionMode.Preview) }
            withList(0, voiceSource = fake) { repository, before ->
                fun dictate(text: String) {
                    val index = fake.attempts.size
                    clickVisible(description = "Ввести голосом")
                    waitUntil { fake.attempts.size == index + 1 }
                    instrumentation.runOnMainSync { fake.attempts[index].events.result(text) }
                    bounds(text = "Предварительный просмотр")
                }
                dictate("Туалетная бумага")
                clickVisible(description = "Редактировать: Туалетная бумага")
                clickVisible(text = "Разделить товар")
                clickVisible(text = "Туалетная | бумага")
                bounds(text = "Добавить (2)")
                clickVisible(description = "Редактировать: Туалетная")
                clickVisible(text = "Объединить со следующим")
                bounds(text = "Добавить (1)")
                bounds(text = "Туалетная бумага")
                clickVisible(text = "Отмена")
                assertEquals(before, repository.observeItems().first())
                dictate("Квазиромашка Квазиперсик")
                bounds(text = "Добавить (2)")
                clickVisible(text = "Отмена")
                assertEquals(before, repository.observeItems().first())
                assertNull(repository.observeCatalog().first().resolve("Квазиромашка"))
                assertNull(repository.observeCatalog().first().resolve("Квазиперсик"))
            }
        } finally {
            runBlocking { settings.select(previous) }
        }
    }

    @Test
    fun previewButtonsRemainReachableWithScaledFontAndKeyboard(): Unit = withList(1) { repository, before ->
        val appearance = AppearanceSettings(context)
        val old = appearance.values.first()
        try {
            val palette = InstrumentationRegistry.getArguments().getString("testPalette")
            appearance.select(if (palette == "light") Palette.Paper else Palette.Dark)
            appearance.select(ListSize.Largest)
            submitPhrase("Два литра молока; десять яиц; Красное сухое вино")
            bounds(text = "Предварительный просмотр")
            bounds(text = "Добавить (3)")
            clickVisible(description = "Редактировать: Молоко")
            focusField("Количество")
            setEditable("4", "Количество")
            assertTrue(hasKeyboard())
            bounds(text = "Отмена")
            clickVisible(text = "Добавить (3)")
            val rows = repository.awaitItems("проверка крупного предпросмотра") { it.size == 4 }
            assertEquals("4", rows.first().quantity)
            assertEquals(before.single().id, rows.last().id)
        } finally {
            appearance.select(old.palette)
            appearance.select(old.size)
        }
    }

    private fun submitPhrase(phrase: String) {
        setEditable(phrase)
        waitUntil("Поле должно содержать фразу") { editable()?.text?.toString() == phrase }
        waitUntil("Кнопка добавления должна стать доступной") {
            visibleNode(null, "Добавить")?.let { it.isEnabled && it.isVisibleToUser } == true
        }
        clickVisible(description = "Добавить")
    }

    @Test
    fun importNoticeWaitsForCompletedImportAndFirstVisibleSetsScreen(): Unit = withList(0) { repository, _ ->
        val store = repository.database.syncStore()
        val profile = com.vishnya.listochek.data.sync.Profile("uid", "family", "member", UUID.randomUUID().toString(),
            ready = true, setCursor = 0, setNotice = true)
        store.insert(profile)
        val message = context.getString(com.vishnya.listochek.R.string.set_import_notice)
        fun openSets() {
            clickVisible(description = "Действия со списком")
            clickVisible(text = "Наборы продуктов")
            bounds(text = "Создать набор")
        }
        openSets()
        assertFalse(exists(text = message))
        clickVisible(text = "Готово")
        store.update(profile.copy(setsImported = true))
        assertTrue(repository.setNotice().first())
        openSets()
        bounds(text = message)
        assertEquals(false, withTimeoutOrNull(5000) { repository.setNotice().first { !it } })
        bounds(text = message)
        clickVisible(text = "Готово")
        openSets()
        assertFalse(exists(text = message))
    }

    @Test
    fun productSetEditorRoutesDictationToDraftAndCanSaveAndAddSet() {
        ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val fake = TestSpeechSource()
        withList(0, voiceSource = fake) { repository, _ ->
            clickVisible(description = "Действия со списком")
            clickVisible(text = "Наборы продуктов")
            bounds(text = "Создавайте наборы продуктов для любимых блюд и регулярных покупок")
            clickVisible(text = "Создать набор")
            setEditable("Жужка", "Название набора")
            clickVisible(description = "Ввести голосом")
            waitUntil { fake.attempts.size == 1 }
            instrumentation.runOnMainSync { fake.attempts.single().events.result("Килограмм помидоров и три зубчика чеснока") }
            clickVisible(text = "Добавить (2)")
            assertTrue(repository.observeItems().first().isEmpty())
            assertTrue(repository.observeProductSets().first().isEmpty())
            if (hasKeyboard()) {
                AutoCloseInputStream(ui.executeShellCommand("input keyevent KEYCODE_BACK")).use { it.readBytes() }
                waitUntil { !hasKeyboard() }
            }
            val first = bounds(description = "Изменить порядок: Помидоры")
            val second = bounds(description = "Изменить порядок: Чеснок")
            gesture(second, first.centerY(), steps = 20, pressMs = 650)
            clickVisible(text = "Сохранить")
            val set = withTimeoutOrNull(6_000) { repository.observeProductSets().first { it.isNotEmpty() }.single() }
                ?: error("Набор не сохранился")
            assertEquals(listOf("3", "1"), set.ingredients.map { it.quantity })
            clickVisible(text = "Жужка")
            clickVisible(text = "Добавить (2)")
            val rows = repository.awaitItems("ингредиенты Жужки") { it.size == 2 }
            assertTrue(rows.all { it.sourceSetName == "Жужка" && it.sourceSetId == set.set.id })
            clickVisible(text = "Отменить")
            repository.awaitItems("отменённое добавление набора") { it.isEmpty() }
            assertEquals(set.set.id, repository.observeProductSets().first().single().set.id)
        }
    }

    @Test
    fun productSetVoiceCorrectionIsSavedOnlyOnSelectedIngredients() {
        ui.grantRuntimePermission(context.packageName, Manifest.permission.RECORD_AUDIO)
        val fake = TestSpeechSource()
        withList(0, voiceSource = fake) { repository, _ ->
            val id = repository.observeCatalog().first().resolve("Помидоры")
            assertEquals(ProductSetSaveResult.Saved, repository.saveProductSet(ProductSetDraft(
                name = "Жужка", ingredients = listOf(IngredientDraft(PurchaseDraftRow(
                    "Помидоры", "Помидоры", productId = id, note = "Очень спелые",
                ))),
            )))
            fun select() {
                val attempt = fake.attempts.size
                clickVisible(description = "Ввести голосом")
                waitUntil { fake.attempts.size == attempt + 1 }
                instrumentation.runOnMainSync { fake.attempts[attempt].events.result("Жучка") }
                clickVisible(description = "Редактировать: Жучка")
                clickVisible(text = "Жужка · набор (1)")
                bounds(text = "Очень спелые · Нет в списке")
            }
            select()
            clickVisible(text = "Снять все галочки")
            assertFalse(visibleNode("Добавить (0)", null)?.parent?.isEnabled == true)
            clickVisible(text = "Отмена")
            assertTrue(repository.observeVoiceCorrections().first().isEmpty())
            select()
            clickVisible(text = "Добавить (1)")
            repository.awaitItems("сохранённая Жужка") { it.singleOrNull()?.sourceSetName == "Жужка" }
            val correction = repository.observeVoiceCorrections().first().single()
            assertTrue(correction.isSet)
            assertEquals("жучка", correction.spellingKey)
        }
    }

    @Test
    fun productSetPreviewButtonsRemainReachableWithScaledFont(): Unit = withList(0) { repository, _ ->
        val appearance = AppearanceSettings(context)
        val old = appearance.values.first()
        try {
            val palette = InstrumentationRegistry.getArguments().getString("testPalette")
            appearance.select(if (palette == "light") Palette.Paper else Palette.Dark)
            appearance.select(ListSize.Largest)
            val name = "Жужка для большой семейной встречи"
            val id = repository.observeCatalog().first().resolve("Помидоры")
            assertEquals(ProductSetSaveResult.Saved, repository.saveProductSet(ProductSetDraft(
                name = name, ingredients = listOf(IngredientDraft(PurchaseDraftRow(
                    "Помидоры", "Помидоры", "1", "кг", id, note = "Очень спелые и мягкие, желательно одинакового размера",
                ))),
            )))
            submitPhrase(name)
            bounds(text = "Добавить (1)")
            clickVisible(description = "Редактировать: Помидоры")
            focusField("Количество")
            setEditable("2", "Количество")
            assertTrue(hasKeyboard())
            bounds(text = "Отмена")
            clickVisible(text = "Добавить (1)")
            val row = repository.awaitItems("набор с крупным шрифтом") { it.singleOrNull()?.sourceSetName == name }.single()
            assertEquals("2 кг", row.amount())
            assertTrue(row.note.orEmpty().contains("мягкие"))
        } finally {
            appearance.select(old.palette)
            appearance.select(old.size)
        }
    }

    private class TestSpeechSource : SpeechSource {
        val attempts = CopyOnWriteArrayList<Attempt>()
        override fun create(options: VoiceOptions) = Attempt()
        inner class Attempt : SpeechAttempt {
            lateinit var events: SpeechEvents
            @Volatile var closed = false
            override fun start(events: SpeechEvents) {
                this.events = events
                attempts += this
            }
            override fun stop() = Unit
            override fun close() { closed = true }
        }
    }

    private fun openEditor(item: ShoppingItem) {
        tap(bounds(description = "Редактировать: ${item.displayName}"))
        bounds(text = "Редактировать товар")
    }

    private fun openAliases(item: ShoppingItem) {
        openEditor(item)
        clickEditorSection("Другие названия товара")
        waitUntil("После раскрытия должно быть видно поле синонима") { editable("Другое название") != null }
    }

    private fun clickEditorSection(text: String, forward: Boolean = true) {
        editorControl(text, forward)
        clickVisible(text = text)
    }

    private fun clickCatalogDeletion() {
        val label = "Удалить из каталога"
        waitUntil("Действие доступно внизу редактора") {
            val button = generateSequence(visibleNode(label, null)) { it.parent }
                .firstOrNull { it.isClickable && it.isEnabled }
            if (button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return@waitUntil true
            val scroll = ui.rootInActiveWindow?.descendants()?.firstOrNull { it.isScrollable && it.isVisibleToUser }
            if (scroll?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) == true) {
                ui.waitForIdle(200, 2_000)
            }
            false
        }
    }

    private fun clickVisible(text: String? = null, description: String? = null) {
        bounds(text, description)
        ui.waitForIdle(250, 4_000)
        waitUntil("Кнопка недоступна: ${text ?: description}") {
            val button = generateSequence(visibleNode(text, description)) { it.parent }
                .firstOrNull { it.isClickable && it.isEnabled }
            button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
    }

    private fun editorControl(text: String, forward: Boolean = true): Rect {
        repeat(5) {
            ui.waitForIdle(250, 4_000)
            val scroll = ui.rootInActiveWindow?.descendants()?.firstOrNull {
                it.isScrollable && it.isVisibleToUser
            } ?: return bounds(text = text)
            val viewport = Rect().also(scroll::getBoundsInScreen)
            findBounds(text = text)?.let { area ->
                if (area.top > viewport.top && area.bottom < viewport.bottom) return area
            }
            val direction = if (forward) -1 else 1
            drag(viewport, viewport.centerY() + direction * viewport.height() / 3)
        }
        return bounds(text = text)
    }

    private fun scrollAndClickEditorField(label: String, forward: Boolean) {
        for (direction in if (forward) listOf(-1, 1) else listOf(1, -1)) {
            repeat(16) {
                ui.waitForIdle(150, 4_000)
                if (Build.VERSION.SDK_INT >= 33) ui.clearCache()
                if (editable(label)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) {
                    // Действие может быть принято ещё во время движения страницы.
                    ui.waitForIdle(350, 4000)
                    if (Build.VERSION.SDK_INT >= 33) ui.clearCache()
                    if (editable(label)?.isFocused == true) return
                    return@repeat
                }
                val scroll = ui.rootInActiveWindow?.descendants()?.firstOrNull {
                    it.isScrollable && it.isVisibleToUser
                } ?: return@repeat
                val action = if (direction < 0) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                if (!scroll.performAction(action)) return@repeat
                ui.waitForIdle(450, 4000)
            }
        }
        waitUntil("После прокрутки должно быть доступно поле $label") {
            editable(label)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
    }

    private fun aliasChip(name: String): Rect {
        var chip: AccessibilityNodeInfo? = null
        waitUntil("Чип синонима недоступен: $name") {
            chip = ui.rootInActiveWindow?.descendants()?.firstOrNull {
                it.isVisibleToUser && it.isClickable && !it.isEditable &&
                    (it.text?.toString()?.startsWith(name) == true ||
                        it.descendants().any { child -> child.text?.toString() == name })
            }
            chip != null
        }
        return Rect().also(requireNotNull(chip)::getBoundsInScreen)
    }

    private fun focusField(label: String, scrollForward: Boolean? = null) {
        val info = ui.serviceInfo
        ui.serviceInfo = info.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        if (scrollForward != null) {
            scrollAndClickEditorField(label, scrollForward)
        } else {
            ui.waitForIdle(150, 4_000)
            waitUntil("Поле ввода недоступно: $label") {
                editable(label)?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            }
        }
        ui.waitForIdle(250, 4_000)
        // При появлении IME координаты поля меняются, старый центр может попасть на «Сохранить».
        waitUntil("Поле $label должно получить фокус с открытой клавиатурой") {
            val field = editable(label) ?: return@waitUntil false
            if (field.isFocused && hasKeyboard()) return@waitUntil true
            field.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            ui.waitForIdle(200, 2000)
            false
        }
        ui.waitForIdle(250, 4_000)
    }

    private fun assertAboveKeyboard(area: Rect) {
        val keyboard = ui.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        val keyboardBounds = Rect().also(requireNotNull(keyboard)::getBoundsInScreen)
        assertTrue("Элемент $area должен быть виден над клавиатурой $keyboardBounds",
            !area.isEmpty && area.bottom <= keyboardBounds.top)
    }

    private fun assertFocusedEditorFieldAboveKeyboard(label: String) {
        waitUntil("Поле «$label» должно остаться в видимой области редактора") {
            val field = editable(label)?.takeIf { it.isFocused } ?: return@waitUntil false
            val area = Rect().also(field::getBoundsInScreen)
            area.height() >= 44 * context.resources.displayMetrics.density
        }
        assertAboveKeyboard(Rect().also(requireNotNull(editable(label))::getBoundsInScreen))
    }

    private fun assertEditorActionsAboveKeyboard() {
        assertAboveKeyboard(bounds(text = "Сохранить"))
        assertAboveKeyboard(bounds(text = "Отмена"))
        assertAboveKeyboard(bounds(description = "Удалить товар"))
    }

    private fun hasKeyboard() = ui.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

    private fun hideKeyboard() {
        AutoCloseInputStream(ui.executeShellCommand("input keyevent KEYCODE_BACK")).use { it.readBytes() }
        waitUntil("Клавиатура должна закрыться") { !hasKeyboard() }
    }

    private fun editable(label: String? = null): AccessibilityNodeInfo? =
        appRoot()?.descendants()?.firstOrNull {
            it.isEditable && it.isVisibleToUser && (label == null ||
                it.text?.toString() == label ||
                (Build.VERSION.SDK_INT >= 26 && it.hintText?.toString() == label) ||
                (it.viewIdResourceName != null && it.viewIdResourceName == editorTags[label]) ||
                it.descendants().any { child -> child.text?.toString() == label })
        }

    private fun isFieldEmpty(label: String): Boolean {
        val field = editable(label) ?: return false
        val value = field.text?.toString().orEmpty()
        return value.isEmpty() || value == label
    }

    private fun setEditable(value: String, label: String? = null) {
        val focused = label != null && editable(label)?.isFocused == true
        if (focused) {
            // Вставляем Unicode через сфокусированное поле, как при обычном вводе.
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            var previousClip: ClipData? = null
            instrumentation.runOnMainSync {
                previousClip = clipboard.primaryClip
                clipboard.setPrimaryClip(ClipData.newPlainText("", value))
            }
            try {
                waitUntil("Сфокусированное поле должно очиститься перед вставкой") {
                    val length = ui.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.text?.length ?: 0
                    if (length == 0) return@waitUntil true
                    val delete = List(length + 1) { "KEYCODE_DEL" }.joinToString(" ")
                    AutoCloseInputStream(ui.executeShellCommand("input keyevent KEYCODE_MOVE_END $delete"))
                        .use { it.readBytes() }
                    false
                }
                AutoCloseInputStream(ui.executeShellCommand("input keyevent KEYCODE_PASTE")).use { it.readBytes() }
                waitUntil("Сфокусированное поле должно содержать введённый текст") {
                    ui.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.text?.toString() == value
                }
            } finally {
                instrumentation.runOnMainSync {
                    previousClip?.let(clipboard::setPrimaryClip)
                        ?: if (Build.VERSION.SDK_INT >= 28) clipboard.clearPrimaryClip() else Unit
                }
            }
            return
        }
        waitUntil("Поле «${label.orEmpty()}» должно содержать введённый текст") {
            val field = editable(label) ?: return@waitUntil false
            val current = field.text?.toString()
            if (current == value || label != null && current == "$value, $label") return@waitUntil true
            val accepted = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            })
            label == null && accepted
        }
    }

    private fun <T> withList(
        count: Int,
        databaseName: String? = null,
        purchasedCount: Int = 0,
        voiceSource: SpeechSource? = null,
        familyProvider: AuthProvider? = null,
        familyCatalog: Boolean = false,
        test: suspend (ShoppingListRepository, List<ShoppingItem>) -> T,
    ): T = runBlocking {
        val name = databaseName ?: "test-ui-${UUID.randomUUID()}.db"
        val database = ShoppingListDatabase.open(context, name)
        val repository = ShoppingListRepository(database)
        val model = ShoppingListViewModel(repository, SavedStateHandle(), VoiceSettings(context).diagnostics)
        var activity: MainActivity? = null
        try {
            val items = (count - 1 downTo 0).map { index ->
                (repository.addItem("Товар ${index.toString().padStart(2, '0')}") as ItemWriteResult.Saved).item
            }.reversed()
            for (item in items.takeLast(purchasedCount)) assertTrue(repository.setPurchased(item.id, true))
            if (familyCatalog) {
                val profile = com.vishnya.listochek.data.sync.Profile("uid", "family", "member", UUID.randomUUID().toString(),
                    ready = true, catalogCursor = 0)
                database.syncStore().insert(profile)
                database.syncScope = { profile.scope }
                val first = items.first()
                repository.editItem(first.id, first.displayName, "", "", "",
                    CatalogEdits(addedAliases = listOf("Наш перекус")))
            }
            ui.serviceInfo = ui.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            if (voiceSource != null) MainActivity.speechSourceOverride = { voiceSource }
            val launched = instrumentation.startActivitySync(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as MainActivity
            activity = launched
            instrumentation.runOnMainSync {
                launched.setContent {
                    if (familyProvider == null) launched.ListochekContent(model)
                    else launched.ListochekContent(model, provider = { familyProvider }, families = {
                        object : com.vishnya.listochek.family.FamilyRepository {
                            override suspend fun execute(
                                uid: String,
                                action: com.vishnya.listochek.family.FamilyAction,
                                current: com.vishnya.listochek.family.Family?,
                            ) = com.vishnya.listochek.family.FamilyResult(com.vishnya.listochek.family.FamilyState.Empty(""))
                        }
                    })
                }
            }
            ui.waitForIdle(250, 4_000)
            bounds(text = when {
                count == 0 -> "Список покупок пока пуст."
                purchasedCount == count -> "Все товары куплены."
                else -> items.first().displayName
            })
            test(repository, items)
        } finally {
            instrumentation.runOnMainSync {
                activity?.finish()
                model.viewModelScope.cancel()
            }
            instrumentation.waitForIdleSync()
            database.close()
            if (databaseName == null) context.deleteDatabase(name)
            if (voiceSource != null) MainActivity.speechSourceOverride = null
        }
    }

    private suspend fun ShoppingListRepository.awaitItems(
        action: String,
        predicate: (List<ShoppingItem>) -> Boolean,
    ): List<ShoppingItem> =
        withTimeoutOrNull(5_000) { observeItems().first(predicate) }
            ?: throw AssertionError("$action: ${observeItems().first()}")

    private fun handleOf(item: ShoppingItem) = "Изменить порядок: ${item.displayName}"

    private fun bounds(text: String? = null, description: String? = null): Rect {
        var result: Rect? = null
        waitUntil("Элемент не найден: ${text ?: description}") {
            result = findBounds(text, description)
            result != null
        }
        return requireNotNull(result)
    }

    private fun exists(text: String? = null, description: String? = null) =
        findBounds(text, description) != null

    private fun findBounds(text: String? = null, description: String? = null): Rect? =
        visibleNode(text, description)?.let { node -> Rect().also(node::getBoundsInScreen) }

    private fun appRoot(): AccessibilityNodeInfo? {
        val active = ui.rootInActiveWindow
        if (active?.packageName == context.packageName) return active
        return ui.windows.asSequence().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }.mapNotNull { it.root }.firstOrNull { it.packageName == context.packageName }
    }

    private fun visibleNode(text: String?, description: String?): AccessibilityNodeInfo? =
        appRoot()?.descendants()?.firstOrNull { node ->
            node.isVisibleToUser && (if (text != null) node.text?.toString() == text
            else node.contentDescription?.toString() == description)
        }

    private fun AccessibilityNodeInfo.descendants(): Sequence<AccessibilityNodeInfo> = sequence {
        yield(this@descendants)
        for (index in 0 until childCount) {
            getChild(index)?.let { yieldAll(it.descendants()) }
        }
    }

    private fun waitUntil(message: String = "Условие не выполнено", check: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (check()) return
            SystemClock.sleep(40)
            if (Build.VERSION.SDK_INT >= 33) ui.clearCache()
        }
        if (check()) return
        val nodes = ui.rootInActiveWindow?.descendants()?.mapNotNull { node ->
            val label = node.text?.toString() ?: node.contentDescription?.toString() ?: return@mapNotNull null
            "$label: visible=${node.isVisibleToUser}, clickable=${node.isClickable}, editable=${node.isEditable}"
        }?.joinToString("\n")
        throw AssertionError("$message\n$nodes")
    }

    private fun tap(area: Rect) = gesture(area, area.centerY())
    private fun hold(area: Rect) = gesture(area, area.centerY(), holdMs = 700)
    private fun drag(area: Rect, targetY: Int, edgeHoldMs: Long = 100) =
        gesture(area, targetY, steps = 20, holdMs = edgeHoldMs)

    private fun gesture(area: Rect, targetY: Int, steps: Int = 0, holdMs: Long = 0, pressMs: Long = 0) {
        val start = SystemClock.uptimeMillis()
        val x = area.centerX().toFloat()
        val y = area.centerY().toFloat()
        fun send(action: Int, position: Float) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, position, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try {
                assertTrue(ui.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN, y)
        if (pressMs > 0) SystemClock.sleep(pressMs)
        for (step in 1..steps) {
            SystemClock.sleep(16)
            send(MotionEvent.ACTION_MOVE, y + (targetY - y) * step / steps)
        }
        SystemClock.sleep(holdMs)
        send(MotionEvent.ACTION_UP, targetY.toFloat())
    }
}
