# Runs one harness script in the "eh-harness" test instance (a copy of the play instance, made
# for automated runs so they never touch the play instance's game, saves or settings) and collects the results.
#   pwsh tools\run.ps1 -Label smoke -Script smoke [-NoInstall] [-TimeoutSec 270]
# Never touches the other Prism instances. options.txt is restored (or removed if there was none) afterwards.
# Environment: PRISM_INSTANCES (default %APPDATA%\PrismLauncher\instances), PRISM_EXE (default
# %LOCALAPPDATA%\Programs\PrismLauncher\prismlauncher.exe), EH_JDK (a JDK folder for jcmd thread dumps; else jcmd on PATH).
param(
	[Parameter(Mandatory)] [string]$Label,
	[string]$Script = "smoke",
	[switch]$NoInstall,
	[int]$TimeoutSec = 270,
	[int]$Width = 1904,
	[int]$Height = 1000,
	# the test window's spot (default: a second 1920x1080 monitor at x 2560): opened there, never focused (the PC may be in use)
	[int]$WindowX = 2568,
	[int]$WindowY = 40,
	[string]$Instance = "eh-harness",
	# extra options.txt lines (key:value), applied last, e.g. "exclusiveFullscreen:false" "fullscreen:true"
	[string[]]$Options = @(),
	# keep the harness test world and its LOD data for a following run (session round trips)
	[switch]$KeepWorld,
	# run_bg.sh already holds the harness lock
	[switch]$LockHeld
)
$ErrorActionPreference = "Stop"
$PrismInstances = if ($env:PRISM_INSTANCES) { $env:PRISM_INSTANCES } else { Join-Path $env:APPDATA 'PrismLauncher\instances' }
$inst = Join-Path $PrismInstances $Instance
$mc = Join-Path $inst "minecraft"
$prism = if ($env:PRISM_EXE) { $env:PRISM_EXE } else { Join-Path $env:LOCALAPPDATA 'Programs\PrismLauncher\prismlauncher.exe' }
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$proj = Split-Path -Parent $here
$resultsRoot = Join-Path $proj "results"
$harnessDir = Join-Path $mc "eh-harness"

Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public static class EhWin {
	[DllImport("user32.dll")] public static extern bool SetWindowPos(IntPtr h, IntPtr after, int x, int y, int cx, int cy, uint flags);
	public static bool SendToBack(IntPtr h) { return SetWindowPos(h, new IntPtr(1), 0, 0, 0, 0, 0x0001 | 0x0002 | 0x0010); }
	public static bool ParkAt(IntPtr h, int x, int y) { return SetWindowPos(h, new IntPtr(1), x, y, 0, 0, 0x0001 | 0x0010); }
	public delegate bool EnumProc(IntPtr h, IntPtr l);
	[DllImport("user32.dll")] public static extern bool EnumWindows(EnumProc cb, IntPtr l);
	[DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
	[DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern int GetWindowText(IntPtr h, System.Text.StringBuilder s, int n);
	[DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
	[DllImport("user32.dll")] public static extern bool PostMessage(IntPtr h, uint m, IntPtr w, IntPtr l);
	public static System.Collections.Generic.List<IntPtr> TopWindowsOf(uint pid) {
		var list = new System.Collections.Generic.List<IntPtr>();
		EnumWindows((h, l) => { uint p; GetWindowThreadProcessId(h, out p); if (p == pid && IsWindowVisible(h)) list.Add(h); return true; }, IntPtr.Zero);
		return list;
	}
	public static string TitleOf(IntPtr h) { var sb = new System.Text.StringBuilder(256); GetWindowText(h, sb, 256); return sb.ToString(); }
}
"@ -ErrorAction SilentlyContinue

function Get-GameProcess {
	$cim = @(Get-CimInstance Win32_Process -Filter "Name='javaw.exe' OR Name='java.exe'" -ErrorAction SilentlyContinue)
	foreach ($c in $cim) {
		if ($c.CommandLine -and $c.CommandLine.Contains($Instance)) { return [pscustomobject]@{ ProcessId = $c.ProcessId } }
	}
	return $null
}

function Close-PrismDialogs {
	foreach ($pp in @(Get-Process prismlauncher -ErrorAction SilentlyContinue)) {
		foreach ($h in [EhWin]::TopWindowsOf([uint32]$pp.Id)) {
			if ([EhWin]::TitleOf($h) -like "Player name*") { [void][EhWin]::PostMessage($h, 0x0010, [IntPtr]::Zero, [IntPtr]::Zero) }
		}
	}
}

# one run at a time (several agents share the instance; a second run clobbered the first one's mods, options and
# backups): results/.harness.lock, a directory (created atomically), stale after 330 s (a killed run)
$lock = Join-Path $resultsRoot ".harness.lock"
if (-not $LockHeld) {
	if ((Test-Path $lock) -and ((Get-Date) - (Get-Item $lock).LastWriteTime).TotalSeconds -gt 330) { Remove-Item $lock -Recurse -Force -ErrorAction SilentlyContinue }
	try { New-Item -ItemType Directory $lock -ErrorAction Stop | Out-Null } catch { throw "harness busy: another run holds $lock - try again in a minute" }
}
try {
if (Get-GameProcess) { throw "the instance is already running; close it first" }

# 1. install the freshly built jar
if (-not $NoInstall) {
	$jar = Get-ChildItem (Join-Path $proj "mod\build\libs") -Filter "extremehorizons-*.jar" | Where-Object { $_.Name -notmatch "sources" } | Sort-Object LastWriteTime -Descending | Select-Object -First 1
	Get-ChildItem (Join-Path $mc "mods") -Filter "extremehorizons-*.jar" | Remove-Item -Force
	Copy-Item $jar.FullName (Join-Path $mc "mods\$($jar.Name)")
}

# 2. harness script
$scriptFile = Join-Path $here "scripts\$Script.txt"
if (-not (Test-Path $scriptFile)) { throw "no script $scriptFile" }
if (Test-Path $harnessDir) { Remove-Item $harnessDir -Recurse -Force }
New-Item -ItemType Directory -Force $harnessDir | Out-Null
Copy-Item $scriptFile (Join-Path $harnessDir "script.txt")
Set-Content -Path (Join-Path $harnessDir "window.txt") -Value "$WindowX $WindowY" -Encoding ascii

# 3. options.txt: windowed at -Width x -Height, no onboarding, no pause on focus loss
$optFile = Join-Path $mc "options.txt"
$optBackup = Join-Path $env:TEMP "eh-options-backup.txt"
$hadOptions = Test-Path $optFile
if ($hadOptions) { Copy-Item $optFile $optBackup -Force }
$opts = @()
if ($hadOptions) { $opts = Get-Content $optBackup | Where-Object { $_ -notmatch '^(fullscreen|overrideWidth|overrideHeight|onboardAccessibility|pauseOnLostFocus|tutorialStep|joinedFirstServer|skipMultiplayerWarning|maxFps|enableVsync|inactivityFpsLimit):' } }
$opts += "fullscreen:false", "overrideWidth:$Width", "overrideHeight:$Height", "onboardAccessibility:false", "pauseOnLostFocus:false", "tutorialStep:none", "joinedFirstServer:true", "skipMultiplayerWarning:true", "maxFps:260", "enableVsync:false", "inactivityFpsLimit:minimized"
$opts += $Options
Set-Content -Path $optFile -Value $opts -Encoding utf8NoBOM

# iris.properties: the harness may switch shaderpacks; put it back afterwards
$irisCfg = Join-Path $mc "config\iris.properties"
$irisBackup = Join-Path $env:TEMP "eh-iris-backup.properties"
$hadIris = Test-Path $irisCfg
if ($hadIris) { Copy-Item $irisCfg $irisBackup -Force }
# the instance's own Extreme Horizons settings: harness "set" commands write them
$ehCfg = Join-Path $mc "config\extremehorizons.properties"
$ehBackup = Join-Path $env:TEMP "eh-config-backup.properties"
$hadEh = Test-Path $ehCfg
if ($hadEh) { Copy-Item $ehCfg $ehBackup -Force; Remove-Item $ehCfg -Force }  # runs use the defaults

$started = Get-Date
$stamp = Get-Date -Format "MMdd-HHmmss"
$dest = Join-Path $resultsRoot "$stamp-$Label"
try {
	Start-Process -FilePath $prism -ArgumentList @("--launch", "`"$Instance`"")
	$deadline = (Get-Date).AddSeconds(90)
	$offlineAt = (Get-Date).AddSeconds(30)
	while (-not (Get-GameProcess)) {
		Close-PrismDialogs
		if ($offlineAt -and (Get-Date) -gt $offlineAt) {
			# the launcher's online login can hang for minutes (Xbox profile request timing out, 2026-11-13): the
			# harness launcher (this instance's only) is ended and the game started offline - the runs are singleplayer
			$offlineAt = $null
			Get-CimInstance Win32_Process -Filter "Name='prismlauncher.exe'" | Where-Object { $_.CommandLine -like "*--launch*$Instance*" } |
				ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
			Start-Sleep -Seconds 1
			Start-Process -FilePath $prism -ArgumentList @("--launch", "`"$Instance`"", "--offline", "EHTest")
		}
		if ((Get-Date) -gt $deadline) { throw "game did not start" }
		Start-Sleep -Seconds 2
	}
	$gp = Get-GameProcess
	Write-Host "game pid $($gp.ProcessId) started; running '$Script' as '$Label'"
	$deadline = $started.AddSeconds($TimeoutSec)
	$parked = $false
	$doneFile = Join-Path $harnessDir "out\DONE"
	# watchdog: when the game log stops moving for 30 s, keep a thread dump (a frozen game explains itself)
	$gameLog = Join-Path $mc "logs\latest.log"
	$jcmd = if ($env:EH_JDK) { Join-Path $env:EH_JDK "bin\jcmd.exe" } else { (Get-Command jcmd -ErrorAction SilentlyContinue | Select-Object -First 1).Source }
	$lastLen = -1; $lastChange = Get-Date; $dumps = 0
	function Save-ThreadDump($why) {
		if ($jcmd -and (Test-Path $jcmd)) {
			$f = Join-Path $harnessDir "out\threads-$script:dumps-$why.txt"
			New-Item -ItemType Directory -Force (Split-Path $f) | Out-Null
			& $jcmd $gp.ProcessId Thread.print -l 2>&1 | Out-File -FilePath $f -Encoding utf8
			$script:dumps++
			Write-Host "thread dump ($why) -> $f"
		}
	}
	while (-not (Test-Path $doneFile)) {
		if (-not $parked) {
			$p = Get-Process -Id $gp.ProcessId -ErrorAction SilentlyContinue
			if ($p -and $p.MainWindowHandle -ne [IntPtr]::Zero -and $p.MainWindowTitle -like "Minecraft*") { $parked = [EhWin]::ParkAt($p.MainWindowHandle, $WindowX - 8, $WindowY - 31) }
		}
		# liveness by pid (a WMI query can come back empty under load; one empty answer used to end the run and the
		# exit loop below then killed the still-running game 40 s later)
		if (-not (Get-Process -Id $gp.ProcessId -ErrorAction SilentlyContinue)) {
			Start-Sleep -Seconds 2
			if (-not (Get-Process -Id $gp.ProcessId -ErrorAction SilentlyContinue) -and -not (Test-Path $doneFile)) { Write-Host "game exited without DONE at $(Get-Date -Format HH:mm:ss)"; break }
		}
		$len = if (Test-Path $gameLog) { (Get-Item $gameLog).Length } else { 0 }
		if ($len -ne $lastLen) { $lastLen = $len; $lastChange = Get-Date }
		# no output for 2 min: thread dump. A dump pauses the game 1-2 s, so the wait is longer than any perf step (<= 60 s):
		# 30 s put a fake 1.6 s freeze into every 60 s measurement
		elseif (((Get-Date) - $lastChange).TotalSeconds -gt 120 -and $dumps -lt 4) { Save-ThreadDump "stall"; $lastChange = Get-Date }
		if ((Get-Date) -gt $deadline) { Save-ThreadDump "timeout"; Write-Host "timeout: killing game"; Stop-Process -Id $gp.ProcessId -Force -ErrorAction SilentlyContinue; break }
		Start-Sleep -Seconds 2
	}
	$exitDeadline = (Get-Date).AddSeconds(40)
	while (Get-Process -Id $gp.ProcessId -ErrorAction SilentlyContinue) {
		if ((Get-Date) -gt $exitDeadline) { Write-Host "game still running 40 s after the end: killing it"; Stop-Process -Id $gp.ProcessId -Force; break }
		Start-Sleep -Seconds 1
	}
}
finally {
	New-Item -ItemType Directory -Force $dest | Out-Null
	if (Test-Path (Join-Path $harnessDir "out")) { Copy-Item (Join-Path $harnessDir "out\*") $dest -Recurse -Force }
	if (Test-Path (Join-Path $mc "logs\latest.log")) { Copy-Item (Join-Path $mc "logs\latest.log") (Join-Path $dest "latest.log") -Force }
	$crash = Get-ChildItem (Join-Path $mc "crash-reports") -ErrorAction SilentlyContinue | Where-Object { $_.LastWriteTime -gt $started }
	foreach ($c in $crash) { Copy-Item $c.FullName $dest -Force }
	Get-ChildItem $inst -Filter "hs_err*.log" -ErrorAction SilentlyContinue | Where-Object { $_.LastWriteTime -gt $started } | ForEach-Object { Copy-Item $_.FullName $dest -Force }
	Get-ChildItem $mc -Filter "hs_err*.log" -ErrorAction SilentlyContinue | Where-Object { $_.LastWriteTime -gt $started } | ForEach-Object { Copy-Item $_.FullName $dest -Force }
	if (Test-Path $harnessDir) { Remove-Item $harnessDir -Recurse -Force -ErrorAction SilentlyContinue }
	Close-PrismDialogs
	$waitUntil = (Get-Date).AddSeconds(30)
	while ((Get-GameProcess) -and (Get-Date) -lt $waitUntil) { Start-Sleep -Seconds 1 }
	if ($hadOptions) { Copy-Item $optBackup $optFile -Force } else { Remove-Item $optFile -ErrorAction SilentlyContinue }
	if ($hadIris) { Copy-Item $irisBackup $irisCfg -Force } elseif (Test-Path $irisCfg) { Remove-Item $irisCfg -ErrorAction SilentlyContinue }
	if ($hadEh) { Copy-Item $ehBackup $ehCfg -Force } elseif (Test-Path $ehCfg) { Remove-Item $ehCfg -ErrorAction SilentlyContinue }
	# the harness test world and its LOD data are ours: do not leave them in the instance's saves
	if (-not $KeepWorld) { Remove-Item (Join-Path $mc "saves\eh-test") -Recurse -Force -ErrorAction SilentlyContinue }
	if (-not $KeepWorld) { Remove-Item (Join-Path $mc "extremehorizons\sp_eh-test") -Recurse -Force -ErrorAction SilentlyContinue }
	Write-Host "results: $dest"
	if (Test-Path (Join-Path $dest "results.txt")) { Get-Content (Join-Path $dest "results.txt") }
	if (Test-Path (Join-Path $dest "log.txt")) { Get-Content (Join-Path $dest "log.txt") | Select-Object -Last 15 }
}
}
finally {
	if (-not $LockHeld) { Remove-Item $lock -Recurse -Force -ErrorAction SilentlyContinue }
}
$global:LASTEXITCODE = 0
