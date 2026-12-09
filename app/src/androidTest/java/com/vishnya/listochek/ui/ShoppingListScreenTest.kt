package com.vishnya.listochek.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Rect
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vishnya.listochek.data.ItemWriteResult
import com.vishnya.listochek.data.ShoppingItem
import com.vishnya.listochek.data.ShoppingListRepository
import com.vishnya.listochek.data.local.ShoppingListDatabase
import java.util.UUID
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShoppingListScreenTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val ui = instrumentation.uiAutomation
    private val context = instrumentation.targetContext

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
        assertFalse(exists(text = "Куплено (1)"))

        tap(bounds(text = second.displayName))
        repository.awaitItems("отметка покупки") { rows -> rows.any { it.id == second.id && it.isPurchased } }
        tap(bounds(text = "Куплено (1)"))
        val purchased = bounds(text = second.displayName)
        assertFalse(exists(description = handleOf(second)))
        tap(purchased)
        repository.awaitItems("возврат купленного товара") { rows -> rows.none { it.isPurchased } }

        bounds(description = handleOf(second))
        ui.waitForIdle(300, 4_000)
        hold(bounds(text = second.displayName))
        bounds(text = "Редактировать товар")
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
        tap(bounds(text = "Сведения о товаре"))
        bounds(text = "Автор — вы")
        tap(bounds(text = "Сведения о товаре"))
        waitUntil("Сведения должны свернуться") { !exists(text = "Автор — вы") }

        val quantity = bounds(text = "Кол-во")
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

    private fun <T> withList(
        count: Int,
        databaseName: String? = null,
        test: suspend (ShoppingListRepository, List<ShoppingItem>) -> T,
    ): T = runBlocking {
        val name = databaseName ?: "test-ui-${UUID.randomUUID()}.db"
        val database = ShoppingListDatabase.open(context, name)
        val repository = ShoppingListRepository(database)
        val model = ShoppingListViewModel(repository, SavedStateHandle())
        var activity: MainActivity? = null
        try {
            val items = (0 until count).map { index ->
                (repository.addItem("Товар ${index.toString().padStart(2, '0')}") as ItemWriteResult.Saved).item
            }
            val launched = instrumentation.startActivitySync(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ) as MainActivity
            activity = launched
            instrumentation.runOnMainSync {
                launched.setContent { MaterialTheme { ShoppingListScreen(model) } }
            }
            bounds(text = items.first().displayName)
            test(repository, items)
        } finally {
            instrumentation.runOnMainSync {
                activity?.finish()
                model.viewModelScope.cancel()
            }
            instrumentation.waitForIdleSync()
            database.close()
            if (databaseName == null) context.deleteDatabase(name)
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

    private fun findBounds(text: String? = null, description: String? = null): Rect? {
        val root = ui.rootInActiveWindow ?: return null
        return root.descendants().firstOrNull { node ->
            node.isVisibleToUser && (if (text != null) node.text?.toString() == text
            else node.contentDescription?.toString() == description)
        }?.let { node -> Rect().also(node::getBoundsInScreen) }
    }

    private fun AccessibilityNodeInfo.descendants(): Sequence<AccessibilityNodeInfo> = sequence {
        yield(this@descendants)
        for (index in 0 until childCount) {
            getChild(index)?.let { yieldAll(it.descendants()) }
        }
    }

    private fun waitUntil(message: String = "Условие не выполнено", check: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (check()) return
            SystemClock.sleep(40)
        }
        assertTrue(message, check())
    }

    private fun tap(area: Rect) = gesture(area, area.centerY())
    private fun hold(area: Rect) = gesture(area, area.centerY(), holdMs = 700)
    private fun drag(area: Rect, targetY: Int, edgeHoldMs: Long = 100) =
        gesture(area, targetY, steps = 20, holdMs = edgeHoldMs)

    private fun gesture(area: Rect, targetY: Int, steps: Int = 0, holdMs: Long = 0) {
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
        for (step in 1..steps) {
            SystemClock.sleep(16)
            send(MotionEvent.ACTION_MOVE, y + (targetY - y) * step / steps)
        }
        SystemClock.sleep(holdMs)
        send(MotionEvent.ACTION_UP, targetY.toFloat())
    }
}
