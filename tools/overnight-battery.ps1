<#
日刻 / DayTally 整夜拔线待机功耗测试固定脚本
用法：
  1) 拔线前（手机仍连着 USB）：pwsh -NoProfile -File tools\overnight-battery.ps1 -Action Prepare
     脚本会重置 BatteryStats、清 logcat、关闭常亮并息屏；之后请直接拔线，不要再亮屏/使用手机。
  2) 次日早上插回 USB 后立即：pwsh -NoProfile -File tools\overnight-battery.ps1 -Action Collect
     脚本会保存原始 dump，解析整机掉电、日刻 UID 估算耗电、CPU、守护/进程存活、断流重连日志并生成汇总。

可选参数：
  -Serial f2cf833f       只处理单台（默认处理所有在线 adb 设备）
  -DataRoot <dir>        起始标记与采集结果保存目录（默认 C:\windows软件编译\overnight-battery）
  -AdbPath <path>        adb 路径（默认 C:\windows-build\android-sdk\platform-tools\adb.exe）
#>
[CmdletBinding()]
param(
    [ValidateSet('Prepare', 'Collect')]
    [string]$Action = 'Collect',
    [string]$Serial = '',
    [string]$AdbPath = 'C:\windows-build\android-sdk\platform-tools\adb.exe',
    [string]$DataRoot = 'C:\windows软件编译\overnight-battery'
)

$ErrorActionPreference = 'Stop'
$PackageName = 'com.beike.daytally'
$IntervalHack = 100.0

if (-not (Test-Path -LiteralPath $AdbPath)) {
    $cmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($cmd) { $AdbPath = $cmd.Source } else { throw "找不到 adb：$AdbPath" }
}
$script:Adb = $AdbPath
if (-not (Test-Path -LiteralPath $DataRoot)) {
    New-Item -ItemType Directory -Path $DataRoot -Force | Out-Null
}

function Write-Utf8File {
    param([string]$Path, [string]$Text)
    [System.IO.File]::WriteAllText($Path, $Text, [System.Text.UTF8Encoding]::new($false))
}

function Invoke-AdbText {
    param(
        [string]$Device,
        [string]$Command,
        [switch]$AllowError
    )
    $out = & $script:Adb -s $Device shell $Command 2>&1 | Out-String
    $code = $LASTEXITCODE
    if ($code -ne 0 -and -not $AllowError) {
        throw "adb -s $Device shell [$Command] 失败(exit=$code): $($out.Trim())"
    }
    return $out.TrimEnd("`r", "`n")
}

function Get-DeviceSerials {
    $raw = & $script:Adb devices 2>&1 | Out-String
    $list = @()
    foreach ($line in ($raw -split "`r?`n")) {
        if ($line -match '^(\S+)\s+device$') { $list += $Matches[1] }
    }
    if ($Serial) {
        $list = @($list | Where-Object { $_ -eq $Serial })
        if ($list.Count -eq 0) { throw "设备 $Serial 不在线（adb devices 未找到）" }
    }
    if ($list.Count -eq 0) { throw '没有在线 adb 设备' }
    return $list
}

function Get-RegexValue {
    param([string]$Text, [string]$Pattern, [int]$Group = 1, [string]$Default = '')
    $m = [regex]::Match($Text, $Pattern, [System.Text.RegularExpressions.RegexOptions]::Multiline)
    if ($m.Success) { return $m.Groups[$Group].Value.Trim() }
    return $Default
}

function ConvertTo-Double {
    param([string]$Text, [double]$Default = 0.0)
    $v = 0.0
    if ([double]::TryParse($Text.Trim(), [System.Globalization.NumberStyles]::Float, [System.Globalization.CultureInfo]::InvariantCulture, [ref]$v)) {
        return $v
    }
    return $Default
}

function ConvertTo-Seconds {
    param([string]$Text)
    $total = 0.0
    foreach ($m in [regex]::Matches($Text, '(\d+)(ms|h|m|s)')) {
        $n = [double]$m.Groups[1].Value
        switch ($m.Groups[2].Value) {
            'h' { $total += $n * 3600 }
            'm' { $total += $n * 60 }
            's' { $total += $n }
            'ms' { $total += $n / 1000.0 }
        }
    }
    return $total
}

function Format-Seconds {
    param([double]$Seconds)
    if ($Seconds -lt 0) { $Seconds = 0 }
    $span = [TimeSpan]::FromSeconds([double]$Seconds)
    if ($span.TotalHours -ge 1) { return ('{0}h {1}m {2}s' -f [int]$span.TotalHours, $span.Minutes, $span.Seconds) }
    if ($span.TotalMinutes -ge 1) { return ('{0}m {1}s' -f $span.Minutes, $span.Seconds) }
    return ('{0}s' -f [math]::Round($span.TotalSeconds, 1))
}

function Get-ProcTicks {
    param([string]$Device, [string]$ProcPid)
    if (-not $ProcPid -or $ProcPid -notmatch '^\d+$') { return $null }
    $stat = Invoke-AdbText -Device $Device -Command "su -c 'cat /proc/$ProcPid/stat'" -AllowError
    $m = [regex]::Match($stat, '^\d+ \((.*)\) (\S+) (.*)$')
    if (-not $m.Success) { return $null }
    $fields = $m.Groups[3].Value.Trim() -split '\s+'
    if ($fields.Count -lt 12) { return $null }
    $utime = [int64]$fields[10]
    $stime = [int64]$fields[11]
    return [pscustomobject]@{ utime = $utime; stime = $stime; total = $utime + $stime }
}

function Get-WatchdogLog {
    param([string]$Device)
    return Invoke-AdbText -Device $Device -Command "su -c 'cat /data/local/tmp/daytally_watch.log'" -AllowError
}

function Get-DayTallyDataJson {
    param([string]$Device)
    return Invoke-AdbText -Device $Device -Command "su -c 'cat /data/data/com.beike.daytally/files/daytally.json'" -AllowError
}

function Get-BatteryUidFromUserId {
    param([int]$UserId)
    if ($UserId -ge 10000 -and $UserId -lt 20000) { return ('u0a' + ($UserId - 10000)) }
    if ($UserId -ge 100000 -and $UserId -lt 200000) { return ('u0a' + ($UserId - 100000)) }
    return 'u0a'
}

function Get-DeviceSnapshot {
    param([string]$Device)
    $battery = Invoke-AdbText -Device $Device -Command 'dumpsys battery'
    $pkg = Invoke-AdbText -Device $Device -Command "dumpsys package $PackageName"
    $phoneTimeRaw = Invoke-AdbText -Device $Device -Command "date +%s; date '+%Y-%m-%dT%H:%M:%S%z'"
    $timeLines = @($phoneTimeRaw -split "`r?`n" | Where-Object { $_.Trim() })
    $epoch = [int64]0
    if ($timeLines.Count -ge 1) { [void][int64]::TryParse($timeLines[0].Trim(), [ref]$epoch) }
    $phoneIso = if ($timeLines.Count -ge 2) { $timeLines[1].Trim() } else { '' }
    $appPid = (Invoke-AdbText -Device $Device -Command "pidof $PackageName" -AllowError).Trim()
    $wdPid = (Invoke-AdbText -Device $Device -Command 'cat /data/local/tmp/daytally_watch.lock/pid' -AllowError).Trim()
    $moduleProp = Invoke-AdbText -Device $Device -Command "su -c 'cat /data/adb/modules/daytally_watch/module.prop'" -AllowError
    $wdLog = Get-WatchdogLog -Device $Device
    $wdStartCount = ([regex]::Matches($wdLog, 'watchdog start')).Count
    $userIdText = Get-RegexValue -Text $pkg -Pattern 'userId=(\d+)' -Default '0'
    $userId = [int]$userIdText
    return [pscustomobject]@{
        serial = $Device
        model = (Invoke-AdbText -Device $Device -Command 'getprop ro.product.model').Trim()
        android = (Invoke-AdbText -Device $Device -Command 'getprop ro.build.version.release').Trim()
        version_name = Get-RegexValue -Text $pkg -Pattern 'versionName=([^\r\n]+)'
        version_code = Get-RegexValue -Text $pkg -Pattern 'versionCode=(\d+)'
        package_user_id = $userId
        battery_uid = Get-BatteryUidFromUserId -UserId $userId
        phone_epoch = $epoch
        phone_time = $phoneIso
        level = [int](Get-RegexValue -Text $battery -Pattern '^\s*level:\s*(\d+)' -Default '0')
        status = Get-RegexValue -Text $battery -Pattern '^\s*status:\s*(\d+)'
        charge_counter_uah = [int64](Get-RegexValue -Text $battery -Pattern '^\s*Charge counter:\s*(\d+)' -Default '0')
        ac_powered = Get-RegexValue -Text $battery -Pattern '^\s*AC powered:\s*(\w+)'
        usb_powered = Get-RegexValue -Text $battery -Pattern '^\s*USB powered:\s*(\w+)'
        wireless_powered = Get-RegexValue -Text $battery -Pattern '^\s*Wireless powered:\s*(\w+)'
        app_pid = $appPid
        watchdog_pid = $wdPid
        module_version = Get-RegexValue -Text $moduleProp -Pattern '^version=(.+)$'
        module_version_code = Get-RegexValue -Text $moduleProp -Pattern '^versionCode=(\d+)'
        watchdog_start_count = $wdStartCount
        app_ticks = Get-ProcTicks -Device $Device -ProcPid $appPid
        watchdog_ticks = Get-ProcTicks -Device $Device -ProcPid $wdPid
        raw_battery = $battery
        raw_module_prop = $moduleProp
    }
}

function Invoke-PrepareDevice {
    param([string]$Device)
    Write-Host "[$Device] 读取状态并重置 BatteryStats..."
    $snap = Get-DeviceSnapshot -Device $Device
    $stayBefore = (Invoke-AdbText -Device $Device -Command 'settings get global stay_on_while_plugged_in').Trim()
    $dataJson = Get-DayTallyDataJson -Device $Device

    # 重置全部电池统计与历史（--reset-all 同时清掉可能失真的 learned battery capacity）
    [void](Invoke-AdbText -Device $Device -Command 'dumpsys batterystats --reset-all' -AllowError)
    [void](Invoke-AdbText -Device $Device -Command 'settings put global stay_on_while_plugged_in 0' -AllowError)
    $svcOut = Invoke-AdbText -Device $Device -Command "su -c 'svc power stayon false'" -AllowError
    if ($svcOut -match 'FATAL EXCEPTION|SecurityException') {
        Write-Warning "[$Device] su svc power stayon false 输出异常: $svcOut"
    }

    # 验证重置是否生效；不到 2 秒视为 0
    $statsAfterReset = Invoke-AdbText -Device $Device -Command 'dumpsys batterystats'
    $onBatteryText = Get-RegexValue -Text $statsAfterReset -Pattern '^\s*Time on battery:\s*([^\r\n]+)'
    $onBatteryRaw = ($onBatteryText -split '\(')[0].Trim()
    if ((ConvertTo-Seconds $onBatteryRaw) -gt 2) {
        Write-Host "[$Device] shell 重置未生效，尝试 su 重置 BatteryStats..."
        [void](Invoke-AdbText -Device $Device -Command "su -c 'dumpsys batterystats --reset-all'" -AllowError)
        $statsAfterReset = Invoke-AdbText -Device $Device -Command 'dumpsys batterystats'
        $onBatteryText = Get-RegexValue -Text $statsAfterReset -Pattern '^\s*Time on battery:\s*([^\r\n]+)'
        $onBatteryRaw = ($onBatteryText -split '\(')[0].Trim()
    }
    $startClock = Get-RegexValue -Text $statsAfterReset -Pattern '^\s*Start clock time:\s*(.+)$'
    $currentlyOnBattery = Get-RegexValue -Text $statsAfterReset -Pattern '^\s*System starts:.*currently on battery:\s*(\w+)'
    $capacityEstimate = Get-RegexValue -Text $statsAfterReset -Pattern '^\s*Estimated battery capacity:\s*(\d+)\s*mAh'
    $capacityUsed = Get-RegexValue -Text $statsAfterReset -Pattern '^\s*Capacity:\s*(\d+),\s*Computed drain:'
    $learnedAfterReset = Get-RegexValue -Text $statsAfterReset -Pattern '^\s*Last learned battery capacity:\s*(\d+)\s*mAh'
    $stayAfter = (Invoke-AdbText -Device $Device -Command 'settings get global stay_on_while_plugged_in').Trim()

    $prepareTime = Get-Date
    $marker = [pscustomobject]@{
        schema = 1
        prepare_time = $prepareTime.ToString('yyyy-MM-dd HH:mm:ss zzz')
        start = $snap
        stay_on_before = $stayBefore
        stay_on_after = $stayAfter
        stats_start_clock_time = $startClock
        stats_on_battery_after_reset = $onBatteryRaw
        stats_currently_on_battery_after_reset = $currentlyOnBattery
        capacity_estimate_mah = $capacityEstimate
        capacity_used_after_reset = $capacityUsed
        learned_capacity_after_reset_mah = $learnedAfterReset
        data_json = $dataJson
    }
    $markerPath = Join-Path $DataRoot ("start-$Device.json")
    Write-Utf8File -Path $markerPath -Text ($marker | ConvertTo-Json -Depth 8 -Compress)

    # 所有准备动作完成后再清一次 logcat，避免准备阶段的 shell 报错混入过夜日志
    [void](Invoke-AdbText -Device $Device -Command 'logcat -c' -AllowError)
    # 最后息屏；之后请勿再操作手机
    [void](Invoke-AdbText -Device $Device -Command "su -c 'input keyevent KEYCODE_SLEEP'" -AllowError)
    Start-Sleep -Milliseconds 600
    $powerCheck = Invoke-AdbText -Device $Device -Command 'dumpsys power' -AllowError
    $wakefulness = Get-RegexValue -Text $powerCheck -Pattern '^\s*mWakefulness=(\w+)'

    Write-Host ("[{0}] 准备完成：电量 {1}%，版本 {2}({3})，UID {4}，AppPID {5}，守护PID {6}，模块 {7}/{8}，当前 {9}，BatteryStats 已重置（Time on battery={10}, 标称 {11}mAh / 系统 Capacity={12}mAh / learned={13}mAh, ChargeCounter={14}mAh, start={15}）" -f `
            $Device, $snap.level, $snap.version_name, $snap.version_code, $snap.battery_uid, $snap.app_pid, $snap.watchdog_pid,
        $snap.module_version, $snap.module_version_code, $wakefulness, $onBatteryRaw, $capacityEstimate, $capacityUsed, $learnedAfterReset,
        [math]::Round($snap.charge_counter_uah / 1000.0, 0), $startClock)
    if ($wakefulness -ne 'Asleep') { Write-Warning "[$Device] 息屏检查为 $wakefulness，请手动按电源键锁屏后再拔线" }
}

function Get-CollectReport {
    param(
        [string]$Device,
        [string]$CollectDir,
        [object]$StartMarker,
        [object]$Snapshot,
        [hashtable]$Raw
    )
    $start = $StartMarker.start
    $stats = $Raw.stats
    $battery = $Raw.battery
    $power = $Raw.power
    $idle = $Raw.idle
    $services = $Raw.services
    $log = $Raw.log
    $wdLog = $Raw.watchdog_log

    $capacity = [double](Get-RegexValue -Text $stats -Pattern '^\s*Estimated battery capacity:\s*(\d+)\s*mAh' -Default '0')
    if ($capacity -le 0) { $capacity = 4600 }
    $learnedCapacity = ConvertTo-Double (Get-RegexValue -Text $stats -Pattern '^\s*Last learned battery capacity:\s*(\d+)\s*mAh' -Default '0')
    $effectiveCapacity = if ($learnedCapacity -gt 0) { $learnedCapacity } else { $capacity }
    $onBatteryRaw = Get-RegexValue -Text $stats -Pattern '^\s*Time on battery:\s*([^\r\n]+)'
    $onBatterySec = ConvertTo-Seconds (($onBatteryRaw -split '\(')[0])
    $screenOffRaw = Get-RegexValue -Text $stats -Pattern '^\s*Time on battery screen off:\s*([^\r\n]+)'
    $screenOffSec = ConvertTo-Seconds (($screenOffRaw -split '\(')[0])
    $dozeRaw = Get-RegexValue -Text $stats -Pattern '^\s*Time on battery screen doze:\s*([^\r\n]+)'
    $dozeSec = ConvertTo-Seconds (($dozeRaw -split '\(')[0])
    $screenOnRaw = Get-RegexValue -Text $stats -Pattern '^\s*Screen on:\s*([^\(]+)'
    $screenOnSec = ConvertTo-Seconds $screenOnRaw
    $startClock = Get-RegexValue -Text $stats -Pattern '^\s*Start clock time:\s*(.+)$'
    $currentlyOnBattery = Get-RegexValue -Text $stats -Pattern '^\s*System starts:.*currently on battery:\s*(\w+)'

    $dischargeMah = ConvertTo-Double (Get-RegexValue -Text $stats -Pattern '^\s*Discharge:\s*([\d.]+)\s*mAh')
    $screenOffDischarge = ConvertTo-Double (Get-RegexValue -Text $stats -Pattern '^\s*Screen off discharge:\s*([\d.]+)\s*mAh')
    $screenOnDischarge = ConvertTo-Double (Get-RegexValue -Text $stats -Pattern '^\s*Screen on discharge:\s*([\d.]+)\s*mAh')
    $dozeDischarge = ConvertTo-Double (Get-RegexValue -Text $stats -Pattern '^\s*Screen doze discharge:\s*([\d.]+)\s*mAh')
    $lightDozeDischarge = ConvertTo-Double (Get-RegexValue -Text $stats -Pattern '^\s*Device light doze discharge:\s*([\d.]+)\s*mAh')
    $deepDozeDischarge = ConvertTo-Double (Get-RegexValue -Text $stats -Pattern '^\s*Device deep doze discharge:\s*([\d.]+)\s*mAh')
    $capacityLine = Get-RegexValue -Text $stats -Pattern '^\s*(Capacity:\s*\d+,\s*Computed drain:\s*[\d.]+,\s*actual drain:\s*[\d.]+)\s*$'
    $computedDrain = ConvertTo-Double (Get-RegexValue -Text $stats -Pattern '^\s*Capacity:\s*\d+,\s*Computed drain:\s*([\d.]+),\s*actual drain:\s*[\d.]+')
    $actualDrain = ConvertTo-Double (Get-RegexValue -Text $stats -Pattern '^\s*Capacity:\s*\d+,\s*Computed drain:\s*[\d.]+,\s*actual drain:\s*([\d.]+)')
    $lightIdling = Get-RegexValue -Text $stats -Pattern '^\s*Device light idling:\s*(.+)$'
    $idleModeLight = Get-RegexValue -Text $stats -Pattern '^\s*Idle mode light time:\s*(.+)$'
    $deepIdle = Get-RegexValue -Text $stats -Pattern '^\s*Idle mode deep time:\s*(.+)$'
    $partialWakelock = Get-RegexValue -Text $stats -Pattern '^\s*Total partial wakelock time:\s*([^\r\n]+)$'

    $uidKey = [string]$start.battery_uid
    $uidLineMatch = [regex]::Match($stats, ('(?m)^\s*UID\s+' + [regex]::Escape($uidKey) + '\s*:\s*([\d.]+)\s+(.*)$'))
    $uidMah = $null
    $uidBreakdown = ''
    $uidFound = $uidLineMatch.Success
    if ($uidFound) {
        $uidMah = ConvertTo-Double $uidLineMatch.Groups[1].Value
        $uidBreakdown = $uidLineMatch.Groups[2].Value.Trim()
    }

    $globalLines = @()
    $gm = [regex]::Match($stats, '(?ms)Estimated power use \(mAh\):\s*\r?\n.*?^\s*Global\s*\r?\n(.*?)(?=^\s*UID\s)')
    if ($gm.Success) {
        $globalLines = @($gm.Groups[1].Value -split "`r?`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    }

    $endLevel = [int]$Snapshot.level
    $startLevel = [int]$start.level
    $levelDrop = $startLevel - $endLevel
    $startChargeUah = 0
    if ($null -ne $start.charge_counter_uah) { $startChargeUah = [int64]$start.charge_counter_uah }
    $endChargeUah = [int64]$Snapshot.charge_counter_uah
    $chargeCounterDropMah = 0.0
    if ($startChargeUah -gt 0 -and $endChargeUah -gt 0 -and $startChargeUah -gt $endChargeUah) {
        $chargeCounterDropMah = ($startChargeUah - $endChargeUah) / 1000.0
    }
    $levelDropMah = $levelDrop * $effectiveCapacity / 100.0
    $totalMah = if ($dischargeMah -gt 0) { $dischargeMah } elseif ($chargeCounterDropMah -gt 0) { $chargeCounterDropMah } elseif ($levelDropMah -gt 0) { $levelDropMah } else { 0.0 }
    $elapsedHours = $onBatterySec / 3600.0
    $wallHours = 0.0
    if ($Snapshot.phone_epoch -gt 0 -and [int64]$start.phone_epoch -gt 0) {
        $wallHours = ($Snapshot.phone_epoch - [int64]$start.phone_epoch) / 3600.0
    }

    $daytallyMah = if ($null -ne $uidMah) { [double]$uidMah } else { 0.0 }
    $daytallyCapPct = if ($effectiveCapacity -gt 0) { $daytallyMah / $effectiveCapacity * 100.0 } else { 0.0 }
    $daytallySharePct = if ($totalMah -gt 0) { $daytallyMah / $totalMah * 100.0 } else { $null }
    $daytallyPerHour = if ($elapsedHours -gt 0) { $daytallyMah / $elapsedHours } else { 0.0 }
    $daytally8h = $daytallyPerHour * 8.0
    $wholeDropPctPerHour = if ($elapsedHours -gt 0) { $levelDrop / $elapsedHours } else { 0.0 }
    $wholeTotalCapacityPct = if ($effectiveCapacity -gt 0) { $totalMah / $effectiveCapacity * 100.0 } else { 0.0 }

    $appTicksDelta = $null
    $wdTicksDelta = $null
    if ($start.app_ticks -and $Snapshot.app_ticks) {
        $appTicksDelta = [int64]$Snapshot.app_ticks.total - [int64]$start.app_ticks.total
    }
    if ($start.watchdog_ticks -and $Snapshot.watchdog_ticks) {
        $wdTicksDelta = [int64]$Snapshot.watchdog_ticks.total - [int64]$start.watchdog_ticks.total
    }
    $appCpuSec = if ($null -ne $appTicksDelta) { $appTicksDelta / $IntervalHack } else { $null }
    $wdCpuSec = if ($null -ne $wdTicksDelta) { $wdTicksDelta / $IntervalHack } else { $null }
    $appCpuPct = if ($null -ne $appCpuSec -and $onBatterySec -gt 0) { $appCpuSec / $onBatterySec * 100.0 } else { $null }
    $wdCpuPct = if ($null -ne $wdCpuSec -and $onBatterySec -gt 0) { $wdCpuSec / $onBatterySec * 100.0 } else { $null }

    $wdStartsNow = ([regex]::Matches($wdLog, 'watchdog start')).Count
    $appPidSame = ($Snapshot.app_pid -eq [string]$start.app_pid) -and ($Snapshot.app_pid -match '^\d+$')
    $wdPidSame = ($Snapshot.watchdog_pid -eq [string]$start.watchdog_pid) -and ($Snapshot.watchdog_pid -match '^\d+$')
    $fgService = ($services -match 'SyncPushService') -and ($services -match 'isForeground=true')
    $wakefulness = Get-RegexValue -Text $power -Pattern '^\s*mWakefulness=(\w+)'
    $stayOn = Get-RegexValue -Text $power -Pattern '^\s*mStayOn=(\w+)'
    $stayOnPlugged = Get-RegexValue -Text $power -Pattern '^\s*mStayOnWhilePluggedInSetting=(\d+)'
    $idleState = Get-RegexValue -Text $idle -Pattern 'mState=(\w+)'
    $lightState = Get-RegexValue -Text $idle -Pattern 'mLightState=(\w+)'

    function CountLog([string]$Pattern) { return ([regex]::Matches($log, $Pattern)).Count }
    $logRoot = CountLog 'DayTallyRoot'
    $logFatalAny = CountLog 'FATAL EXCEPTION'
    $logFatal = 0
    $logArr = @($log -split "`r?`n")
    for ($i = 0; $i -lt $logArr.Count; $i++) {
        if ($logArr[$i] -match 'FATAL EXCEPTION') {
            $last = [Math]::Min($i + 25, $logArr.Count - 1)
            $window = ($logArr[$i..$last] -join "`n")
            if ($window -match 'com\.beike\.daytally') { $logFatal++ }
        }
    }
    $logAnr = CountLog 'ANR in com\.beike\.daytally'
    $logStreamClosed = CountLog 'stream closed'
    $logSyncFailed = CountLog 'DayTallySync:.*(?:sync )?(?:failed|error)'
    $logSyncOk = CountLog 'DayTallySync:.*\bok\b'
    $logJob = CountLog 'job_scheduler'
    $logStreamConnected = CountLog 'stream_connected'
    $logWifiReconnect = CountLog 'wifi_reconnect'
    $logFollowup = CountLog 'followup'
    $logTmpFiles = CountLog 'tmpfiles'

    $lines = [System.Collections.Generic.List[string]]::new()
    $lines.Add('================ 日刻整夜拔线待机功耗报告 ================')
    $lines.Add(('序列号: {0} | {1} / Android {2} | 日刻 {3} ({4}) | 模块 {5}/{6}' -f `
                $Device, $Snapshot.model, $Snapshot.android, $Snapshot.version_name, $Snapshot.version_code, $Snapshot.module_version, $Snapshot.module_version_code))
    $lines.Add(('准备记录: {0} | 起始电量 {1}% | UID {2} | AppPID {3} | 守护PID {4}' -f `
                $StartMarker.prepare_time, $startLevel, $uidKey, $start.app_pid, $start.watchdog_pid))
    $lines.Add(('本次采集: {0} | 当前电量 {1}%（status={2}, USB={3}, AC={4}, Wireless={5}）' -f `
                $Snapshot.phone_time, $endLevel, $Snapshot.status, $Snapshot.usb_powered, $Snapshot.ac_powered, $Snapshot.wireless_powered))
    $lines.Add(('时长: BatteryStats Time on battery = {0}（{1:N2} 小时） | 墙钟 = {2:N2} 小时 | Start clock = {3} | currently on battery = {4}' -f `
                $onBatteryRaw, $elapsedHours, $wallHours, $startClock, $currentlyOnBattery))
    $lines.Add(('屏幕: on = {0}（{1}），off = {2}（{3}），doze = {4}（{5}）' -f `
                $screenOnRaw.Trim(), (Format-Seconds $screenOnSec), $screenOffRaw, (Format-Seconds $screenOffSec), $dozeRaw, (Format-Seconds $dozeSec)))
    $lines.Add(('Doze: light idling = {0} | light time = {1} | deep idle = {2} | dumpsys mState={3} mLightState={4}' -f `
                $lightIdling, $idleModeLight, $deepIdle, $idleState, $lightState))
    $lines.Add(('电池容量: 标称 {0} mAh | 系统 learned {1} mAh | 本次占比按 {2} mAh 计算 | Charge counter: 起始 {3:N0} mAh -> 采集 {4:N0} mAh（消耗差 {5:N1} mAh，已充电回补会偏小）' -f `
                $capacity, $learnedCapacity, $effectiveCapacity, ($startChargeUah / 1000.0), ($endChargeUah / 1000.0), $chargeCounterDropMah))
    $lines.Add(('整机电量差: {0}% -> {1}% = {2} 个百分点（按有效容量 {3:N0} mAh 折算 {4:N1} mAh）' -f `
                $startLevel, $endLevel, $levelDrop, $effectiveCapacity, $levelDropMah))
    $lines.Add(('BatteryStats: Discharge={0:N1} mAh (screen off {1:N1}, screen on {2:N1}, doze {3:N1}, light doze {4:N1}, deep doze {5:N1}) | Capacity line: {6}' -f `
                $dischargeMah, $screenOffDischarge, $screenOnDischarge, $dozeDischarge, $lightDozeDischarge, $deepDozeDischarge, $capacityLine))
    $lines.Add(('用于占比的总掉电: {0:N1} mAh（{1:N1}% 有效容量；优先 BatteryStats Discharge，其次 Charge counter 消耗差，再用电量差×有效容量）' -f `
                $totalMah, $wholeTotalCapacityPct))
    $lines.Add('')
    if ($uidFound) {
        $lines.Add(('日刻 UID {0} 估算消耗: {1:N2} mAh（占有效容量 {2:N3}%，占整机本次掉电 {3}，每小时 {4:N3} mAh/h，折算 8 小时 {5:N2} mAh / {6:N3}% 容量）' -f `
                    $uidKey, $daytallyMah, $daytallyCapPct,
                    $(if ($null -ne $daytallySharePct) { ('{0:N2}%' -f $daytallySharePct) } else { 'N/A（无整机掉电）' }),
                    $daytallyPerHour, $daytally8h, ($daytally8h / $effectiveCapacity * 100.0)))
        $lines.Add(('UID 明细: {0}' -f $uidBreakdown))
    } else {
        $lines.Add(('日刻 UID {0}: 未在 BatteryStats 中找到 UID 行（可能进程被强停/统计被重置/UID 不匹配）' -f $uidKey))
    }
    $lines.Add(('CPU: App Δticks={0} ({1})，占比 {2}单核；watchdog Δticks={3} ({4})，占比 {5}单核' -f `
                $(if ($null -ne $appTicksDelta) { $appTicksDelta } else { 'N/A' }),
                $(if ($null -ne $appCpuSec) { ('{0:N2}s' -f $appCpuSec) } else { 'N/A' }),
                $(if ($null -ne $appCpuPct) { ('{0:N3}%' -f $appCpuPct) } else { 'N/A' }),
                $(if ($null -ne $wdTicksDelta) { $wdTicksDelta } else { 'N/A' }),
                $(if ($null -ne $wdCpuSec) { ('{0:N2}s' -f $wdCpuSec) } else { 'N/A' }),
                $(if ($null -ne $wdCpuPct) { ('{0:N3}%' -f $wdCpuPct) } else { 'N/A' })))
    $lines.Add(('存活: App PID {0}->{1} ({2}) | 守护 PID {3}->{4} ({5}) | watchdog start 次数 {6}->{7} | SyncPushService 前台: {8} | mWakefulness={9}, mStayOn={10}, stay_on_while_plugged_in={11}' -f `
                $start.app_pid, $Snapshot.app_pid, $(if ($appPidSame) { '未重启' } else { '已变化/不存在' }),
                $start.watchdog_pid, $Snapshot.watchdog_pid, $(if ($wdPidSame) { '未重启' } else { '已变化/不存在' }),
                $StartMarker.start.watchdog_start_count, $wdStartsNow, $fgService, $wakefulness, $stayOn, $stayOnPlugged))
    $lines.Add(('日志: DayTallyRoot={0}, FATAL EXCEPTION(日刻)={1}（任意进程={2}）, ANR={3}, stream closed={4}, sync failed={5}, sync ok={6}（job_scheduler={7}, stream_connected={8}, wifi_reconnect={9}, followup={10}, tmpfiles={11}）' -f `
                $logRoot, $logFatal, $logFatalAny, $logAnr, $logStreamClosed, $logSyncFailed, $logSyncOk, $logJob, $logStreamConnected, $logWifiReconnect, $logFollowup, $logTmpFiles))
    if ($globalLines.Count -gt 0) {
        $lines.Add('整机估算（BatteryStats Global，mAh）: ' + (($globalLines | ForEach-Object { $_ -replace '\s+', ' ' }) -join ' | '))
    }
    $lines.Add('')
    if ($onBatterySec -le 0) {
        $lines.Add('判定: BatteryStats Time on battery 为 0，本次不是有效拔线数据；请确认已拔线过夜并在插回后重新采集。')
    } else {
        $lines.Add(('判定摘要: 整晚 {0:N2} 小时，整机电量下降 {1} 个百分点（{2:N1} mAh，{3:N2}%/h）；日刻 App 估算 {4:N2} mAh（{5:N3}% 电池容量，占整机掉电 {6}），折算每小时 {7:N3} mAh/h。' -f `
                    $elapsedHours, $levelDrop, $totalMah, $wholeDropPctPerHour, $daytallyMah, $daytallyCapPct,
                    $(if ($null -ne $daytallySharePct) { ('{0:N2}%' -f $daytallySharePct) } else { 'N/A' }), $daytallyPerHour))
        if ($levelDrop -le 0 -and ($dischargeMah -gt 0 -or $chargeCounterDropMah -gt 0)) {
            $lines.Add('注意: 采集中当前电量未低于起始电量（可能已插电充入或起始为 100%），整机实际掉电请以 BatteryStats Discharge / Charge counter 消耗差与电量起始值为准。')
        }
    }
    $lines.Add('============================================================')
    $reportText = $lines -join [Environment]::NewLine

    $json = [pscustomobject]@{
        serial = $Device
        model = $Snapshot.model
        android = $Snapshot.android
        version_name = $Snapshot.version_name
        version_code = $Snapshot.version_code
        battery_uid = $uidKey
        prepare_time = $StartMarker.prepare_time
        collect_phone_time = $Snapshot.phone_time
        start_level = $startLevel
        end_level = $endLevel
        level_drop = $levelDrop
        capacity_mah = $capacity
        learned_capacity_mah = $learnedCapacity
        effective_capacity_mah = $effectiveCapacity
        charge_counter_start_uah = $startChargeUah
        charge_counter_end_uah = $endChargeUah
        charge_counter_drop_mah = $chargeCounterDropMah
        level_drop_mah = $levelDropMah
        time_on_battery_sec = $onBatterySec
        time_on_battery_raw = $onBatteryRaw
        elapsed_hours = $elapsedHours
        wall_hours = $wallHours
        screen_on_sec = $screenOnSec
        screen_off_sec = $screenOffSec
        screen_doze_sec = $dozeSec
        discharge_mah = $dischargeMah
        actual_drain_mah = $actualDrain
        computed_drain_mah = $computedDrain
        total_mah_for_share = $totalMah
        daytally_mah = $daytallyMah
        daytally_capacity_pct = $daytallyCapPct
        daytally_share_pct = $daytallySharePct
        daytally_per_hour_mah = $daytallyPerHour
        daytally_8h_mah = $daytally8h
        uid_found = $uidFound
        uid_breakdown = $uidBreakdown
        app_ticks_delta = $appTicksDelta
        watchdog_ticks_delta = $wdTicksDelta
        app_cpu_sec = $appCpuSec
        watchdog_cpu_sec = $wdCpuSec
        app_cpu_pct_single_core = $appCpuPct
        watchdog_cpu_pct_single_core = $wdCpuPct
        app_pid_same = $appPidSame
        watchdog_pid_same = $wdPidSame
        watchdog_start_count_before = $StartMarker.start.watchdog_start_count
        watchdog_start_count_after = $wdStartsNow
        foreground_service = $fgService
        wakefulness = $wakefulness
        stay_on_while_plugged_in = $stayOnPlugged
        idle_state = $idleState
        light_state = $lightState
        log_root = $logRoot
        log_fatal = $logFatal
        log_fatal_any = $logFatalAny
        log_anr = $logAnr
        log_stream_closed = $logStreamClosed
        log_sync_failed = $logSyncFailed
        log_sync_ok = $logSyncOk
        log_job_scheduler = $logJob
    }
    return [pscustomobject]@{ Text = $reportText; Data = $json }
}

function Invoke-CollectDevice {
    param([string]$Device, [string]$CollectDir)
    $markerPath = Join-Path $DataRoot ("start-$Device.json")
    if (-not (Test-Path -LiteralPath $markerPath)) {
        throw "缺少起始标记 $markerPath，请先在拔线前运行 -Action Prepare"
    }
    $marker = Get-Content -LiteralPath $markerPath -Raw -Encoding utf8 | ConvertFrom-Json
    Write-Host "[$Device] 采集 BatteryStats 与日志..."
    $snap = Get-DeviceSnapshot -Device $Device
    $battery = $snap.raw_battery
    $stats = Invoke-AdbText -Device $Device -Command 'dumpsys batterystats'
    $power = Invoke-AdbText -Device $Device -Command 'dumpsys power' -AllowError
    $idle = Invoke-AdbText -Device $Device -Command 'dumpsys deviceidle' -AllowError
    $services = Invoke-AdbText -Device $Device -Command "dumpsys activity services $PackageName" -AllowError
    $pkg = Invoke-AdbText -Device $Device -Command "dumpsys package $PackageName" -AllowError
    $log = Invoke-AdbText -Device $Device -Command 'logcat -d -v threadtime' -AllowError
    $wdLog = Get-WatchdogLog -Device $Device
    $dataJson = Get-DayTallyDataJson -Device $Device

    # 用第一次电池快照的 end level/status，避免中途充电造成额外偏差；若 snapshot 电量与 battery 重读不同取先读到的 snapshot。
    $rawMap = @{
        battery = $battery
        stats = $stats
        power = $power
        idle = $idle
        services = $services
        log = $log
        watchdog_log = $wdLog
    }
    $report = Get-CollectReport -Device $Device -CollectDir $CollectDir -StartMarker $marker -Snapshot $snap -Raw $rawMap

    $prefix = Join-Path $CollectDir $Device
    Write-Utf8File -Path ($prefix + '-battery.txt') -Text $battery
    Write-Utf8File -Path ($prefix + '-batterystats.txt') -Text $stats
    Write-Utf8File -Path ($prefix + '-power.txt') -Text $power
    Write-Utf8File -Path ($prefix + '-deviceidle.txt') -Text $idle
    Write-Utf8File -Path ($prefix + '-services.txt') -Text $services
    Write-Utf8File -Path ($prefix + '-package.txt') -Text $pkg
    Write-Utf8File -Path ($prefix + '-logcat.txt') -Text $log
    Write-Utf8File -Path ($prefix + '-watchdog-log.txt') -Text $wdLog
    Write-Utf8File -Path ($prefix + '-daytally.json') -Text $dataJson
    $filteredLog = @($log -split "`r?`n" | Where-Object { $_ -match 'daytally|DayTally|DTPERF|beike\.daytally' }) -join [Environment]::NewLine
    Write-Utf8File -Path ($prefix + '-logcat-daytally.txt') -Text $filteredLog
    Write-Utf8File -Path ($prefix + '-summary.txt') -Text $report.Text
    Write-Utf8File -Path ($prefix + '-report.json') -Text ($report.Data | ConvertTo-Json -Depth 8)
    Write-Utf8File -Path (Join-Path $DataRoot ("latest-$Device-summary.txt")) -Text $report.Text
    Write-Utf8File -Path (Join-Path $DataRoot ("latest-$Device-report.json")) -Text ($report.Data | ConvertTo-Json -Depth 8)
    Write-Host $report.Text
}

$devices = Get-DeviceSerials
if ($Action -eq 'Prepare') {
    foreach ($d in $devices) { Invoke-PrepareDevice -Device $d }
    Write-Host ''
    Write-Host '========== 拔线前提示 =========='
    Write-Host '两机/所选设备已重置统计、清日志、关闭常亮并息屏。'
    Write-Host '现在请不要再解锁或使用手机，直接拔掉 USB 线，静置过夜。'
    Write-Host '明早插回 USB 后立刻运行（或直接告诉助手“插上来了”）：'
    Write-Host ("  pwsh -NoProfile -File `"$PSCommandPath`" -Action Collect")
} else {
    $stamp = Get-Date -Format 'yyyyMMdd-HHmmss'
    $collectDir = Join-Path $DataRoot ("collect-$stamp")
    New-Item -ItemType Directory -Path $collectDir -Force | Out-Null
    foreach ($d in $devices) { Invoke-CollectDevice -Device $d -CollectDir $collectDir }
    Write-Host ''
    Write-Host ("采集完成，原始文件与汇总已保存到：$collectDir")
}