# Листочек 0.1.0 — этап №1 «Фундамент»

Отчёт восстановлен по итоговому сообщению от 8 декабря 2026 года в чате «Изучить проект и согласовать этап 1» и коммиту `0658ba9`. Результаты относятся к исходному прогону 0.1.0. `versionCode = 1`.

## Функциональность и технические решения

Создан Android-проект с одним модулем `app` на Kotlin, Compose и Material 3. При запуске приложение открывает локальный список Room. На чистой установке видны заголовок «Листочек» и сообщение «Список покупок пока пуст.». Экран получает данные через Repository, `Flow` и ViewModel. Для позиции используется постоянный UUID. Русские строки вынесены в ресурсы, версии плагинов и библиотек закреплены в Gradle Version Catalog. В APK проверены `com.vishnya.listochek`, `minSdk = 23`, `compileSdk = 36` и `targetSdk = 36`.

## Созданные файлы

- Настройки проекта, Gradle Wrapper и каталог версий — `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradlew`, `gradlew.bat`, `gradle/wrapper/`, `gradle/libs.versions.toml`, `app/build.gradle.kts`.
- Приложение, слои UI и данных — `AndroidManifest.xml`, `ListochekApplication.kt`, `MainActivity.kt`, `ShoppingListScreen.kt`, `ShoppingListViewModel.kt`, `ShoppingItem.kt`, `ShoppingListRepository.kt`, `ShoppingItemDao.kt`, `ShoppingItemEntity.kt`, `ShoppingListDatabase.kt`.
- Ресурсы и схема — `strings.xml`, две версии `themes.xml`, `backup_rules.xml`, `data_extraction_rules.xml` и экспорт Room `1.json`.
- Тесты и документация — `ShoppingListRepositoryTest.kt`, `RoomPersistenceTest.kt`, `README.md`, `ROADMAP.md`, `SPECIFICATION.md`, `.gitattributes`, `.gitignore`.

## Room и миграции

Создана первая схема Room с UUID и названием позиции. Системное резервное копирование локальной базы отключено. Для первой схемы миграция не требовалась.

## Сборка — `assembleDebug`

Успешно. APK установлен на эмулятор Small Phone с Android 16, API 36. Холодный запуск проверен без сети.

## Модульные тесты — `testDebugUnitTest`

Три теста прошли. Проверены обновление `Flow` после записи, уникальность UUID и отклонение пустого названия.

## Инструментальные тесты — `connectedDebugAndroidTest`

Команда завершилась успешно. Основной тест проверил обновление списка и чтение записи после повторного открытия Room. Дополнительно запущены запись и чтение в разных процессах. После `am force-stop` новый процесс прочитал то же название и UUID.

## Android Lint — `lintDebug`

0 ошибок, 13 предупреждений. Двенадцать относятся к версиям инструментов и зависимостей, одно — к отсутствию значка приложения.

## Ограничения проверки

Физический телефон и Android 6 не проверялись.

## APK

При исходной сборке APK находился в `D:\Android\Projects\Listochek\app\build\outputs\apk\debug\app-debug.apk`. По этому пути сейчас находится 0.2.1. Отдельная копия APK 0.1.0 в проекте не найдена.

[Открыть каталог отладочных APK](<D:/Android/Projects/Listochek/app/build/outputs/apk/debug/>)

## Сценарий ручной приёмки

1. Установить 0.1.0 и проверить русскоязычный пустой экран.
2. Включить авиарежим, отключить Wi‑Fi, принудительно остановить приложение и открыть снова.
3. Выполнить сценарий «Проверка Room между процессами» из README коммита `0658ba9`. Проверка использует отдельную тестовую базу.

## Git

После подтверждения разработчика этап принят и зафиксирован в локальном коммите `0658ba9` «Этап 1 — фундамент Listochek» в ветке `main`. На момент закрытия рабочее дерево было чистым.
