param(
    [Parameter(Mandatory)][int]$TransportId,
    [string]$Adb = 'D:\Android\SDK\platform-tools\adb.exe',
    [string]$OutputDirectory = 'build/reports/stage6-v062/visual-back',
    [switch]$FullMatrix,
    [switch]$KeyboardOnly
)
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
New-Item -ItemType Directory -Force $OutputDirectory | Out-Null
$package = 'com.vishnya.listochek'

function Invoke-Adb {
    & $Adb -t $TransportId @args
    if ($LASTEXITCODE -ne 0) { throw "ADB failed: $args" }
}

function Get-Tree {
    Invoke-Adb shell uiautomator dump /sdcard/listochek-back-test.xml | Out-Null
    [xml]$tree = (Invoke-Adb shell cat /sdcard/listochek-back-test.xml)
    return $tree
}

function Find-Node([string]$Label) {
    $tree = Get-Tree
    $node = $tree.SelectNodes('//node') | Where-Object {
        $_.text -eq $Label -or $_.'content-desc' -eq $Label
    } | Select-Object -First 1
    if (!$node) { throw "Missing UI node: $Label" }
    $coords = [regex]::Matches($node.bounds, '\d+') | ForEach-Object { [int]$_.Value }
    return $coords
}

function Tap-Node([string]$Label) {
    $b = Find-Node $Label
    Invoke-Adb shell input tap ([int](($b[0]+$b[2])/2)) ([int](($b[1]+$b[3])/2)) | Out-Null
    Start-Sleep -Seconds 1
}

function Capture-Frame([string]$Name) {
    $path = Join-Path (Resolve-Path $OutputDirectory) "$Name.png"
    Invoke-Adb shell screencap -p /sdcard/listochek-back-test.png | Out-Null
    Invoke-Adb pull /sdcard/listochek-back-test.png $path | Out-Null
    return $path
}

function Compare-Title([string]$First, [string]$Second, $Bounds) {
    $a = [System.Drawing.Bitmap]::new($First)
    $b = [System.Drawing.Bitmap]::new($Second)
    try {
        $count = 0
        $different = 0
        for ($y = $Bounds[1]; $y -lt $Bounds[3]; $y += 3) {
            for ($x = $Bounds[0]; $x -lt $Bounds[2]; $x += 3) {
                $count++
                if ($a.GetPixel($x,$y).ToArgb() -ne $b.GetPixel($x,$y).ToArgb()) { $different++ }
            }
        }
        return $different / $count
    } finally {
        $a.Dispose()
        $b.Dispose()
    }
}

function Reference([string]$Label, [string]$Name) {
    $bounds = Find-Node $Label
    return @{ Bounds = $bounds; Frame = (Capture-Frame $Name) }
}

function Assert-Frame([hashtable]$Expected, [string]$Scenario) {
    $deadline = [DateTime]::UtcNow.AddSeconds(8)
    do {
        Start-Sleep -Milliseconds 500
        $after = Capture-Frame "$Scenario-after"
        $difference = Compare-Title $Expected.Frame $after $Expected.Bounds
        if ($difference -lt 0.01) {
            Write-Output "PASS: $Scenario (title difference $difference)"
            return
        }
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "FAIL: $Scenario (title difference $difference)"
}

function Back-To([hashtable]$Expected, [string]$Scenario) {
    Invoke-Adb shell input keyevent KEYCODE_BACK | Out-Null
    Assert-Frame $Expected $Scenario
}

function Open-Section([string]$Label) {
    Tap-Node 'Действия со списком'
    Tap-Node $Label
}

Invoke-Adb shell am force-stop $package | Out-Null
Invoke-Adb shell am start -n "$package/.ui.MainActivity" | Out-Null
Start-Sleep -Seconds 2
$main = Reference 'Листочек' 'main'
Open-Section 'История покупок'
# From this point until the visual assertion, avoid accessibility queries:
# they can invalidate stale Compose frames.
Start-Sleep -Seconds 1
$history = Capture-Frame 'history'
if ((Compare-Title $main.Frame $history $main.Bounds) -lt 0.03) { throw 'History did not become visible' }
if ($KeyboardOnly) {
    $historyRef = Reference 'История покупок' 'history-reference'
    Tap-Node 'Поиск по названию'
    Start-Sleep -Seconds 1
    if (!(Invoke-Adb shell dumpsys input_method | Select-String 'mInputShown=true')) { throw 'History keyboard did not open' }
    Back-To $historyRef 'history-hide-keyboard'
    Back-To $main 'history-after-keyboard'
    return
}
Back-To $main '01-history-no-keyboard'

if (!$FullMatrix) { return }

Open-Section 'История покупок'
$historyRef = Reference 'История покупок' 'history-reference'
Tap-Node 'Поиск по названию'
Start-Sleep -Seconds 1
$ime = Invoke-Adb shell dumpsys input_method | Select-String 'mInputShown=true'
if (!$ime) { throw 'History keyboard did not open' }
Back-To $historyRef '02-history-hide-keyboard'
if (Invoke-Adb shell dumpsys input_method | Select-String 'mInputShown=true') { throw 'Keyboard remained visible' }
Back-To $main '02-history-after-keyboard'
Open-Section 'История покупок'
$historyRef = Reference 'История покупок' 'period-history-reference'
Tap-Node 'Действия со списком'
Tap-Node 'Очистить за период'
Find-Node 'Очистить историю за период' | Out-Null
$null = Capture-Frame 'period-dialog'
Back-To $historyRef '03-period-dialog-close'
Back-To $main '03-history-after-period'

Open-Section 'Оформление'
$null = Capture-Frame 'appearance-before'
Back-To $main '04-appearance'
Open-Section 'Голосовой ввод'
$null = Capture-Frame 'voice-before'
Back-To $main '05-voice-settings'

Open-Section 'Наборы продуктов'
$sets = Reference 'Наборы продуктов' 'sets-reference'
Tap-Node 'Создать набор'
Find-Node 'Название набора' | Out-Null
$null = Capture-Frame 'set-editor-before'
Back-To $sets '06-set-editor-clean'
Tap-Node 'Создать набор'
Tap-Node 'Название набора'
Invoke-Adb shell input text BackTest | Out-Null
Start-Sleep -Seconds 1
if (!(Invoke-Adb shell dumpsys input_method | Select-String 'mInputShown=true')) { throw 'Set editor keyboard did not open' }
Invoke-Adb shell input keyevent KEYCODE_BACK | Out-Null
Start-Sleep -Seconds 1
$dirty = Reference 'Создать набор' 'dirty-set-reference'
Invoke-Adb shell input keyevent KEYCODE_BACK | Out-Null
Start-Sleep -Seconds 1
$null = Capture-Frame '07-dirty-set-confirmation'
Find-Node 'Не сохранять' | Out-Null
Back-To $dirty '07-dirty-set-cancel-confirmation'
Invoke-Adb shell input keyevent KEYCODE_BACK | Out-Null
Start-Sleep -Seconds 1
Tap-Node 'Не сохранять'
Assert-Frame $sets '07-dirty-set-discard'
Back-To $main '08-sets-list'

$tree = Get-Tree
$edit = $tree.SelectNodes('//node') | Where-Object { $_.'content-desc' -like 'Редактировать: *' } | Select-Object -First 1
if (!$edit) { throw 'Item-editor scenario requires an existing shopping-list item' }
Tap-Node $edit.'content-desc'
$null = Capture-Frame 'item-editor-before'
Back-To $main '09-item-editor'

foreach ($section in 'История покупок','Оформление','Голосовой ввод','Наборы продуктов','История покупок') {
    Open-Section $section
    $null = Capture-Frame "10-sequential-$section-before"
    Back-To $main "10-sequential-$section"
}
Write-Output 'PASS: all ten navigation scenarios'