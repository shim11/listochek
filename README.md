# Листочек

Нативное Android-приложение для семейного списка покупок. На этапе «Фундамент» приложение открывает локальный список из Room. На чистой установке видны заголовок «Листочек» и сообщение «Список покупок пока пуст.». Пользовательский ввод начнётся на этапе №2 после его согласования.

## Сборка и запуск

Нужны Android SDK Platform 36, Android SDK Platform-Tools и JDK 17–23. На рабочем компьютере используем JDK 23.0.2. В Android Studio укажите этот JDK в настройке Gradle JDK. SDK можно указать через `ANDROID_HOME` или в локальном `local.properties`, который создаёт Android Studio.

Выполните команды из корневого каталога в PowerShell.

```powershell
$env:ANDROID_HOME = 'D:\Android\Sdk'
.\gradlew.bat assembleDebug testDebugUnitTest lintDebug
```

APK создаётся в `app/build/outputs/apk/debug/app-debug.apk`. Запустите эмулятор или подключите Android-устройство с отладкой по USB. Выполните следующие команды с одним доступным устройством.

```powershell
$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
& $adb install -r '.\app\build\outputs\apk\debug\app-debug.apk'
& $adb shell am start -W -n com.vishnya.listochek/.ui.MainActivity
.\gradlew.bat connectedDebugAndroidTest
```

На чистой установке проверьте русский текст пустого списка. Переключите системную тему, поверните устройство и снова откройте приложение после принудительной остановки. Для проверки без сети можно включить авиарежим.

## Архитектура

- `ui` содержит Activity, экран Compose и ViewModel. ViewModel публикует состояние через `StateFlow`, экран читает его с учётом жизненного цикла.
- `data` содержит модель позиции и Repository. Repository выдаёт `Flow` с текущими данными и выполняет запись через DAO. Это граница доступа к данным для приложения и будущих интеграций.
- `data/local` содержит таблицу, DAO и базу Room. `ListochekApplication` создаёт один экземпляр базы при первом обращении к Repository. Repository передаётся в ViewModel через конструктор.
- Русские строки интерфейса находятся в `app/src/main/res/values/strings.xml`. Позже переводы можно добавить в каталоги `values-…`. Названия товаров хранятся как пользовательские данные.

## Журнал решений

- **2026-12-08. Платформа.** Один модуль `app`. `applicationId` и `namespace` имеют значение `com.vishnya.listochek`. `minSdk = 23`, `compileSdk = 36`, `targetSdk = 36`. Java и Kotlin компилируются с целевым байткодом JVM 17.
- **2026-12-08. Сборка.** Gradle Wrapper 8.13 с проверкой SHA-256. Версии плагинов и библиотек закреплены в `gradle/libs.versions.toml`. Версии библиотек Compose определяет BOM.
- **2026-12-08. Данные.** База `listochek.db` версии 1 хранит название и UUID позиции. UUID создаётся до первой записи и повторно читается из Room. Семейная синхронизация сможет адресовать ту же позицию по её ID. Сетевой режим будет спроектирован на этапе «Семья».
- **2026-12-08. Миграции.** Room экспортирует версионные схемы в `app/schemas`. В Git включаются все версии схемы. Если схема меняется, повышается версия БД и добавляется явная миграция с проверкой сохранности данных. Destructive migration не используется.
- **2026-12-08. Резервное копирование.** Android Auto Backup отключён. На Android 12 и новее правила явно исключают базу из облачного копирования и переноса между устройствами. Для ручной проверки используйте остановку и повторный запуск. Удаление приложения удалит локальную БД.

## Проверка Room между процессами

Обычный инструментальный тест записывает позицию через Repository, наблюдает обновление `Flow`, закрывает файл БД и открывает его заново. Дополнительная проверка запускает запись и чтение в разных процессах и сравнивает UUID. Для неё установите оба APK командой `.\gradlew.bat installDebug installDebugAndroidTest`.

```powershell
$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
$runId = [guid]::NewGuid().ToString()
$runner = 'com.vishnya.listochek.test/androidx.test.runner.AndroidJUnitRunner'
$test = 'com.vishnya.listochek.data.RoomPersistenceTest#verifyAcrossProcesses'

$write = & $adb shell am instrument -w -r -e class $test `
    -e persistenceStep write -e persistenceRun $runId $runner
$write
$writeOutput = $write -join "`n"
if ($writeOutput -notmatch 'OK \(1 test\)') { throw 'Тест записи завершился с ошибкой.' }
$itemId = [regex]::Match($writeOutput, 'writtenItemId=(\S+)').Groups[1].Value
$writerPid = [regex]::Match($writeOutput, 'writerPid=(\d+)').Groups[1].Value
if (-not $itemId -or -not $writerPid) { throw 'Тест записи не вернул UUID позиции или PID.' }

& $adb shell am force-stop com.vishnya.listochek
& $adb shell am instrument -w -r -e class $test `
    -e persistenceStep read -e persistenceRun $runId `
    -e writtenItemId $itemId -e writerPid $writerPid $runner
```

Ожидаемый итог записи и чтения — `OK (1 test)` у каждого запуска. Проверка использует отдельный файл БД и удаляет его после чтения. Отчёты обычных тестов находятся в `app/build/reports/tests/testDebugUnitTest` и `app/build/reports/androidTests/connected/debug`.
