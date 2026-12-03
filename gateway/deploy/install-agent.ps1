<#
Install the Veyra codex AGENT on Windows (PowerShell 5.1+, no admin required).

The agent only dials OUT to the hub, so this box needs no inbound port, no
open firewall hole and no SSH from the pen. Everything it needs is fetched from
the hub itself, and every file is verified against the hub's sha256 manifest.

    # one line, run from the repo you want codex to edit:
    iwr https://hub.example.com/install-agent.ps1 -UseBasicParsing -OutFile install-agent.ps1
    .\install-agent.ps1 -Token <AGENT_TOKEN>

    # explicit hub / name, letting the script install codex via npm:
    .\install-agent.ps1 -Hub https://hub.example.com -Token <T> -Name win-box -InstallCodex

There is no -Workdir on purpose: codex edits the directory you ran this from, and the
agent's own files go **next to the codex binary it found** (-Prefix overrides that).

Checks afterwards:  Get-ScheduledTask VeyraAgent | Get-ScheduledTaskInfo
                    <hub>/api/agents?token=<PEN_TOKEN>   (or the pen's web page)
Uninstall:          .\install-agent.ps1 -Uninstall
#>
param(
    [string]$Hub      = "https://hub.example.com",
    [string]$Token    = "",
    [string]$Name     = $env:COMPUTERNAME,
    [string]$CodexBin = "",
    # fallback / override install directory: by default the agent lands next to codex
    [string]$Prefix   = "",
    [string]$TaskName = "VeyraAgent",
    [switch]$NoTask,
    [switch]$InstallCodex,
    [switch]$Uninstall
)

$ErrorActionPreference = "Stop"
# the fallback install directory (used when codex's own directory is not writable):
# LOCALAPPDATA on Windows, and something sane if this is being dry-run elsewhere
if (-not $Prefix) {
    $appData = if ($env:LOCALAPPDATA) { $env:LOCALAPPDATA }
               elseif ($env:APPDATA) { $env:APPDATA }
               else { (Get-Location).Path }
    $Prefix = Join-Path $appData "VeyraAgent"
}
# PS 5.1 can still be on TLS 1.0 by default; the hub is TLS-only. Tls13 does not
# exist on older .NET, so ask for it only when the enum is there.
$sp = [Net.SecurityProtocolType]::Tls12
if ([Enum]::GetNames([Net.SecurityProtocolType]) -contains "Tls13") {
    $sp = $sp -bor [Net.SecurityProtocolType]::Tls13
}
[Net.ServicePointManager]::SecurityProtocol = $sp

function Say($m)  { Write-Host "  $m" -ForegroundColor Gray }
function Step($m) { Write-Host ""; Write-Host "== $m" -ForegroundColor Cyan }
function Write-Text($path, $text) {
    # no BOM: agent.config is parsed line by line, and a BOM would corrupt key names
    [IO.File]::WriteAllText($path, $text, (New-Object Text.UTF8Encoding($false)))
}

# ----------------------------------------------------------------- uninstall
if ($Uninstall) {
    Step "uninstall"
    Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue | ForEach-Object {
        Stop-ScheduledTask -TaskName $_.TaskName -ErrorAction SilentlyContinue
        Unregister-ScheduledTask -TaskName $_.TaskName -Confirm:$false
        Say "removed scheduled task $($_.TaskName)"
    }
    $loopKill = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
                  Where-Object { ($_.Name -eq 'python.exe' -and $_.CommandLine -like '*agent.py*') -or
                                 ($_.Name -eq 'cmd.exe' -and $_.CommandLine -like '*agent-loop.cmd*') -or
                                 ($_.Name -eq 'wscript.exe' -and $_.CommandLine -like '*agent-hidden.vbs*') })
    foreach ($pr in $loopKill) { Stop-Process -Id $pr.ProcessId -Force -ErrorAction SilentlyContinue }
    if ($loopKill.Count) { Say "stopped $($loopKill.Count) agent/supervisor process(es)" }
    Say "left the agent files in place (agent.py / agent.config / agent.id / agent.log /"
    Say "  agent.pid / agent-loop.cmd / agent-hidden.vbs);"
    Say "  delete them to purge this machine's hub identity"
    return
}

# ------------------------------------------------------------------ python
Step "python"
$py = $null
foreach ($cand in @("python", "python3")) {
    $g = Get-Command $cand -ErrorAction SilentlyContinue
    if ($g -and $g.Source -notmatch "WindowsApps") { $py = $g.Source; break }
}
if (-not $py) {
    $py = Get-ChildItem "$env:LOCALAPPDATA\Programs\Python\Python3*\python.exe" `
         -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName -First 1
}
if (-not $py) {
    if (Get-Command winget -ErrorAction SilentlyContinue) {
        Say "no python found -- installing with winget"
        winget install -e --id Python.Python.3.12 --accept-package-agreements `
              --accept-source-agreements --silent
        $py = Get-ChildItem "$env:LOCALAPPDATA\Programs\Python\Python3*\python.exe" `
             -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName -First 1
    }
    if (-not $py) { throw "python 3.8+ is required (install it, then re-run)" }
}
$ver = & $py -c "import sys;print('%d.%d' % sys.version_info[:2])"
Say "python $ver  $py"
& $py -c "import websockets" 2>$null | Out-Null
if ($LASTEXITCODE -ne 0) {
    Say "installing websockets (>=10,<11)"
    & $py -m ensurepip --upgrade 2>$null | Out-Null
    & $py -m pip install --quiet --user "websockets>=10,<11"
    if ($LASTEXITCODE -ne 0) { throw "pip install websockets failed" }
} else {
    Say "websockets already present"
}

# ------------------------------------------------- the agent bundle from hub
# Files are fetched into a staging directory: the codex probe needs agent.py, and
# only the probe says which directory the agent should end up living in.
Step "agent bundle from $Hub"
$tmp = if ($env:TEMP) { $env:TEMP } elseif ($env:TMPDIR) { $env:TMPDIR } else { "/tmp" }
$Stage = Join-Path $tmp ("veyra-agent-stage-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $Stage | Out-Null
$PrefixAsked = $PSBoundParameters.ContainsKey("Prefix")
$Dest = $Prefix
$Hub = $Hub.TrimEnd('/')
$manifest = (Invoke-WebRequest "$Hub/agent/manifest.json" -UseBasicParsing).Content | ConvertFrom-Json
Say "hub bundle $($manifest.bundle)  (protocol $($manifest.protocol))"
# NOTE the loop variable is not called $name: PowerShell names are
# case-insensitive, so $name would silently overwrite the -Name parameter.
foreach ($fname in @($manifest.files.PSObject.Properties.Name)) {
    $meta = $manifest.files.$fname
    if ($fname -eq "agent.config") { continue }
    if ($fname -match '\.(sh|ps1)$') { continue }   # installers are not runtime files
    if ($fname -match '\.service$') { continue }    # systemd unit: not used on Windows
    if (-not $meta.sha256) { continue }
    $to = Join-Path $Stage $fname
    Invoke-WebRequest "$Hub/agent/$fname" -UseBasicParsing -OutFile $to
    $got = (Get-FileHash -Algorithm SHA256 $to).Hash.ToLower()
    if ($got -ne $meta.sha256) { Remove-Item $to -Force; throw "checksum mismatch for $fname" }
    Say ("ok  {0,-16} {1,7} bytes  {2}" -f $fname, $meta.bytes, $got.Substring(0,12))
}

# ------------------------------------------------------------------ codex
Step "codex"
function Resolve-Codex($explicit) {
    $tried = @()
    if ($explicit) { $tried += $explicit }
    foreach ($n in @("codex.exe", "codex")) {
        $g = Get-Command $n -ErrorAction SilentlyContinue
        if ($g) { $tried += $g.Source }
    }
    $roots = @("$env:APPDATA\npm\node_modules\@openai", "$env:LOCALAPPDATA\Programs",
               "$env:LOCALAPPDATA\codex", "$env:USERPROFILE\.vscode\extensions")
    foreach ($r in $roots) {
        if (Test-Path $r) {
            $hits = Get-ChildItem -Path $r -Filter codex.exe -Recurse -ErrorAction SilentlyContinue |
                    Select-Object -ExpandProperty FullName
            if ($hits) { $tried += ($hits | Select-Object -Last 1) }
        }
    }
    foreach ($t in $tried) {
        if ($t -and (Test-Path $t) -and $t -notmatch '\.(cmd|bat)$') { return $t }
    }
    return $null
}
# Ask agent.py first: --probe is the same discovery logic the agent itself uses
# (PATH, npm globals, the VS Code extension build), so an existing codex is
# reused and never installed twice.
$codex = ""
$pcmd = @((Join-Path $Stage "agent.py"), "--probe")
if ($CodexBin) { $pcmd += @("--codex_bin", $CodexBin) }
$prev = $ErrorActionPreference; $ErrorActionPreference = "Continue"
$probeOut = (& $py @pcmd 2>$null | Out-String)
$ErrorActionPreference = $prev
if ($probeOut) {
    try {
        $pj = $probeOut | ConvertFrom-Json
        if ($pj.codex_mode -eq "ok") {
            $codex = $pj.codex_bin
            Say ("codex already installed: $($pj.codex_version)")
            Say "  $codex"
            Say "  reusing it -- this script does not install codex again"
        } elseif ($pj.codex_bin) {
            Say "codex present but unusable ($($pj.codex_mode)): $($pj.codex_bin)"
        }
    } catch { Say "probe output is not JSON -- using the PowerShell search instead" }
}
if (-not $codex) { $codex = Resolve-Codex $CodexBin }
if (-not $codex -and $InstallCodex -and (Get-Command npm -ErrorAction SilentlyContinue)) {
    Say "no codex found -- npm install -g @openai/codex"
    npm install -g "@openai/codex"
    $codex = Resolve-Codex ""
}
if (-not $codex) {
    throw "codex not found. Install it (npm install -g @openai/codex, or re-run with -InstallCodex), or pass -CodexBin C:\path\codex.exe. A codex.cmd shim will not work: an app-server must be a real .exe."
}
Say "codex $codex"
# next to codex by default -- one directory per machine, nothing to remember
$codexDir = Split-Path -Parent $codex
if ($PrefixAsked) {
    $Dest = $Prefix
} else {
    try {
        if (-not (Test-Path $codexDir)) { New-Item -ItemType Directory -Path $codexDir -ErrorAction Stop | Out-Null }
        $t = Join-Path $codexDir ".veyra-write-test"
        Set-Content -Path $t -Value "x" -ErrorAction Stop; Remove-Item $t -Force
        $Dest = $codexDir
    } catch {
        $Dest = $Prefix
        Say "cannot write to $codexDir -- installing into $Prefix instead"
    }
}
Say "agent files: $Dest $(if ($Dest -eq $codexDir) { '(same directory as codex)' })"
if ($Dest -like '*\extensions\*') {
    Say "note: that is a VS Code extension directory -- an update can remove it; re-run this"
    Say "      one-liner afterwards to reinstall"
}
if (-not (Test-Path $Dest)) { New-Item -ItemType Directory -Path $Dest | Out-Null }
Copy-Item -Path (Join-Path $Stage "*") -Destination $Dest -Force
Remove-Item $Stage -Recurse -Force

# the hub identity must survive an extension update: agent.id lives next to the
# files we just installed, i.e. inside a version-numbered directory that disappears
# keyed by the agent name, exactly like agent.py's stable_id_path(): one box can run
# two agents (two hubs / two repos) and they must not end up sharing an identity
$safeName     = ($Name -replace '[^A-Za-z0-9._-]', '_')
$stableIdDir  = Join-Path $env:USERPROFILE ".veyra-agent"
$stableIdFile = Join-Path $stableIdDir ($safeName + ".id")
if (-not (Test-Path $stableIdFile)) {
    $prev = @()
    foreach ($root in @("$env:USERPROFILE\.vscode\extensions", "$env:USERPROFILE\.vscode-server\extensions")) {
        if (Test-Path $root) {
            $prev += Get-ChildItem -Path $root -Filter agent.id -Recurse -ErrorAction SilentlyContinue |
                     Where-Object { $_.FullName -notlike "$Dest*" }
        }
    }
    $prev = $prev | Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($prev) {
        New-Item -ItemType Directory -Path $stableIdDir -Force | Out-Null
        Copy-Item $prev.FullName $stableIdFile -Force
        Say "reusing this machine's hub identity from $($prev.FullName)"
        Say "  (an agent installed next to codex moves when the extension updates)"
    } elseif (Test-Path (Join-Path $Dest "agent.id")) {
        # first run here: keep the id this directory already has
        Copy-Item (Join-Path $Dest "agent.id") $stableIdFile -Force
    }
}

if (Test-Path "$env:USERPROFILE\.codex\auth.json") {
    Say "codex auth: ~/.codex/auth.json found (the agent inherits it)"
} else {
    Say "NOTE: no ~/.codex/auth.json -- run 'codex login' once as this same user, then restart the task"
}

# ------------------------------------------------------------------ config
Step "agent.config"
$cfgText = (Invoke-WebRequest "$Hub/agent/agent.config" -UseBasicParsing).Content
$lines = @()
foreach ($line in ($cfgText -split "`n")) {
    $l = $line.TrimEnd("`r")
    switch -regex ($l) {
        '^hub='      { $l = "hub=" + ($Hub -replace '^http', 'ws'); break }
        '^token='    { $l = "token=" + $Token; break }
        '^name='     { $l = "name=" + $Name; break }
        "^workdir="  { $l = "workdir=" + (Get-Location).Path; break }
        '^codex_bin=' { $l = "codex_bin=" + $(if ($CodexBin) { $CodexBin } else { $codex }); break }
        '^id_file='   { $l = "id_file=" + $stableIdFile; break }   # outside the versioned dir
    }
    $lines += $l
}
if (-not $Token) {
    $secure = Read-Host "hub agent_token (from the hub; input hidden)" -AsSecureString
    $Token  = [Net.NetworkCredential]::new('', $secure).Password
    $lines  = $lines | ForEach-Object { if ($_ -like 'token=*') { "token=$Token" } else { $_ } }
}
$cfgPath = Join-Path $Dest "agent.config"
Write-Text $cfgPath (($lines -join "`n") + "`n")
Step "what the agent will actually use (agent.py --probe)"
& $py (Join-Path $Dest "agent.py") --probe --config "$cfgPath"
if ($LASTEXITCODE -ne 0) {
    Say "probe says something is missing -- fix it before the task will work"
}
Say "wrote $cfgPath (hub=$($Hub -replace '^http','ws') name=$Name workdir=$((Get-Location).Path))"
if ((Get-Location).Path -eq $env:USERPROFILE) {
    Say "NOTE: you ran this from your home folder, so codex will treat $env:USERPROFILE as the"
    Say "      project. cd into the repository you want edited and run the install again."
}

# ------------------------------------------------------ run at every logon
Step "service"
if ($NoTask) {
    Say "skipped (-NoTask); start it by hand, or run the supervisor for restart+log:"
    Say ("  & '{0}' '{1}' --config '{2}'" -f $py, (Join-Path $Dest "agent.py"), $cfgPath)
    Say ('  cmd /c "' + (Join-Path $Dest "agent-loop.cmd") + '"')
    return
}
# A console-less loop that logs to agent.log. Running python directly made the agent
# die with the window it was started in, and left nothing on disk to explain an
# offline box -- both are what "I have to keep this command running" really means.
$loopPath = Join-Path $Dest "agent-loop.cmd"
$logPath  = Join-Path $Dest "agent.log"
$loopText = @(
  '@echo off',
  'rem Veyra codex agent supervisor (generated by install-agent.ps1): restart + log',
  'setlocal',
  'set "DIR=%~dp0"',
  'set "LOG=%DIR%agent.log"',
  ':loop',
  'for %%A in ("%LOG%") do if %%~zA GTR 2097152 del "%LOG%"',
  '"__PY__" "%DIR%agent.py" --config "%DIR%agent.config" >> "%LOG%" 2>&1',
  'rem rc 3 = another agent holds agent.pid for this config: do not fight it',
  'if "%ERRORLEVEL%"=="3" exit /b 0',
  'rem any other exit is abnormal: wait, then come back',
  'ping -n 6 127.0.0.1 >nul',
  'goto loop'
) -join "`r`n"
Write-Text $loopPath ($loopText.Replace("__PY__", $py) + "`r`n")
Say "supervisor: $loopPath   log: $logPath"

# An interactive task running cmd.exe ALWAYS has a console, which is where the
# "black window pops up every five minutes" came from (the repeating trigger starts
# the loop, and the loop only ends when python dies). The action therefore runs
# wscript.exe on this launcher: window style 0 means no console at all. The guard
# matters too -- the launcher exits immediately, so without it every repeat trigger
# would happily start another agent, and two connections with one agent.id make the
# hub flip between them.
$vbsPath = Join-Path $Dest "agent-hidden.vbs"
$vbsText = @(
  "' Veyra codex agent launcher (generated by install-agent.ps1) -- start the loop",
  "' with NO console window, and do not stack a second copy of it.",
  "' agent.py also locks agent.pid, so a duplicate would exit by itself (rc 3).",
  'On Error Resume Next',
  'Set fso = CreateObject("Scripting.FileSystemObject")',
  'baseDir = fso.GetParentFolderName(WScript.ScriptFullName)',
  'cfg = baseDir & Chr(92) & "agent.config"',
  'Set wmi = GetObject("winmgmts:\\.\\root\\cimv2")',
  'If Err.Number = 0 Then',
  '    For Each pr In wmi.ExecQuery("Select * from Win32_Process")',
  '        nm = LCase(pr.Name & "")',
  '        cl = pr.CommandLine & ""',
  '        If InStr(nm, "python") > 0 And InStr(cl, cfg) > 0 Then WScript.Quit 0',
  '    Next',
  'End If',
  'Err.Clear',
  'Set sh = CreateObject("WScript.Shell")',
  'sh.CurrentDirectory = baseDir',
  'sh.Run Chr(34) & baseDir & Chr(92) & "agent-loop.cmd" & Chr(34), 0, False'
) -join "`r`n"
Write-Text $vbsPath ($vbsText + "`r`n")
Say "launcher:   $vbsPath (hidden -- no console window)"

$wscript = Join-Path $env:SystemRoot "System32\wscript.exe"
if (-not (Test-Path $wscript)) { $wscript = "wscript.exe" }
$haveWscript = Test-Path $wscript
$actionConsole = New-ScheduledTaskAction -Execute $env:ComSpec -Argument "/c `"$loopPath`"" -WorkingDirectory $Dest
if ($haveWscript) {
    $actionHidden = New-ScheduledTaskAction -Execute $wscript -Argument "//B `"$vbsPath`"" -WorkingDirectory $Dest
} else {
    Say "no wscript.exe on this box -- using cmd.exe, so a console window WILL appear"
}

# kill agents left over from an earlier run of this install: two connections with the
# same agent.id make the hub flip between them, which looks like "online only while I
# run it by hand"
Stop-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
# kill the supervisor first: a live agent-loop.cmd would simply start a fresh python
# the moment we stop the one it owns
$supervisors = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
                 Where-Object { ($_.Name -eq 'cmd.exe' -and $_.CommandLine -like '*agent-loop.cmd*') -or
                                ($_.Name -eq 'wscript.exe' -and $_.CommandLine -like '*agent-hidden.vbs*') })
foreach ($pr in $supervisors) {
    Stop-Process -Id $pr.ProcessId -Force -ErrorAction SilentlyContinue
    Say "stopped an older supervisor ($($pr.Name) pid $($pr.ProcessId))"
}
$stale = @(Get-CimInstance Win32_Process -Filter "Name='python.exe'" -ErrorAction SilentlyContinue |
           Where-Object { $_.CommandLine -like "*agent.py*--config*$cfgPath*" })
foreach ($pr in $stale) {
    Stop-Process -Id $pr.ProcessId -Force -ErrorAction SilentlyContinue
    Say "stopped an older agent process (pid $($pr.ProcessId))"
}

# The agent must run as the user that owns the codex login, so the main trigger is a
# logon one (SYSTEM would get an empty ~/.codex). A repeating trigger brings the loop
# back within 5 minutes if it is killed (IgnoreNew keeps it to one instance), and
# -AtStartup -- NOT -AtBoot, which is not a parameter of New-ScheduledTaskTrigger --
# makes it come up before anyone logs in. Keep that last one optional: a box whose
# task-scheduler module rejects it must still finish the install, not lose the task.
$trigLogon = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
$trigEvery = New-ScheduledTaskTrigger -Once -At (Get-Date) `
             -RepetitionInterval (New-TimeSpan -Minutes 5) `
             -RepetitionDuration (New-TimeSpan -Days 3900)
$triggers = @($trigLogon, $trigEvery)
try {
    $triggers += New-ScheduledTaskTrigger -AtStartup
} catch {
    Say "boot trigger unavailable ($($_.Exception.Message)) -- logon + 5 min repeat only"
}
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries `
           -DontStopIfGoingOnBatteries -StartWhenAvailable -MultipleInstances IgnoreNew `
           -RestartCount 999 -RestartInterval (New-TimeSpan -Minutes 1) `
           -ExecutionTimeLimit (New-TimeSpan -Seconds 0)
# "Run whether or not the user is logged on", without storing a password, is an S4U
# PRINCIPAL -- not an option of Register-ScheduledTask. That cmdlet has no -LogonType, so
# writing one aborts the registration with "找不到与参数名称 'LogonType' 匹配的参数" and
# leaves no task at all (2026-12-02, on the user's box: the agent only ran while a console
# stayed open). The logon type comes from New-ScheduledTaskPrincipal and is handed over
# with -Principal; the process then has no console, so closing a window cannot take it
# down, and the startup trigger can run it before anyone logs in.
$desc = "Veyra codex agent: dials the hub, edits $((Get-Location).Path)"
$principal = $null
try {
    $principal = New-ScheduledTaskPrincipal -UserId "$env:USERDOMAIN\$env:USERNAME" `
                                            -LogonType S4U -RunLevel Limited
} catch {
    Say "no New-ScheduledTaskPrincipal on this box ($($_.Exception.Message)) -- interactive task only"
}

function AgentProcs {
    @(Get-CimInstance Win32_Process -Filter "Name='python.exe'" -ErrorAction SilentlyContinue |
      Where-Object { $_.CommandLine -like "*agent.py*--config*$cfgPath*" })
}
function Kill-AgentTree {
    # supervisors first: a live agent-loop.cmd starts a fresh python the moment the one it
    # owns is stopped -- and both the launcher's guard and agent.py's agent.pid lock would
    # then refuse the replacement, leaving the box with nothing running at all
    $left = @(Get-CimInstance Win32_Process -ErrorAction SilentlyContinue |
              Where-Object { ($_.Name -eq 'cmd.exe' -and $_.CommandLine -like '*agent-loop.cmd*') -or
                             ($_.Name -eq 'wscript.exe' -and $_.CommandLine -like '*agent-hidden.vbs*') -or
                             ($_.Name -eq 'python.exe' -and $_.CommandLine -like "*agent.py*--config*$cfgPath*") })
    foreach ($pr in $left) { Stop-Process -Id $pr.ProcessId -Force -ErrorAction SilentlyContinue }
    if ($left.Count) { Start-Sleep -Seconds 2 }
}
# Do NOT decide "is the agent up?" by scanning processes. Unelevated, Win32_Process
# reports a NULL CommandLine for a process Task Scheduler started in another session, so a
# running S4U agent counted as zero -- this script then downgraded a working window-less
# task to an interactive (console window) one, while Register -Force stopped the agent
# that had already paired (2026-12-03). These two signals are readable from any session:
# the supervisor appends to agent.log, and agent.py writes agent.pid.
$pidFile = Join-Path $Dest "agent.pid"
function AgentIsUp {
    $p = 0
    if ((Test-Path $pidFile) -and
        [int]::TryParse(((Get-Content $pidFile -First 1 -ErrorAction SilentlyContinue) + "").Trim(),
                        [ref]$p)) {
        if (Get-Process -Id $p -ErrorAction SilentlyContinue) { return $true }
    }
    if ((Test-Path $logPath) -and (Get-Item $logPath).LastWriteTime -ge $script:mark) {
        return $true
    }
    return $false
}
function Wait-Agent([string]$phase) {
    $script:mark = Get-Date
    Start-ScheduledTask -TaskName $TaskName
    for ($t = 1; $t -le 10; $t++) {
        Start-Sleep -Seconds 2
        if ((AgentProcs).Count -gt 0 -or (AgentIsUp)) {
            Say "$($phase): the agent is up (checked after $($t * 2) s)"
            return $true
        }
    }
    return $false
}
# Try the forms nicest-first and stop at the first one that demonstrably runs: S4U +
# hidden launcher, interactive + hidden launcher, S4U + cmd.exe, interactive + cmd.exe.
# A box that refuses S4U (no "log on as a batch job"), or blocks wscript, still ends up
# online -- an agent in a visible window beats an offline machine.
$attempts = @()
if ($haveWscript) {
    if ($principal) { $attempts += ,@("S4U", $actionHidden, "hidden launcher") }
    $attempts += ,@("Interactive", $actionHidden, "hidden launcher")
}
if ($principal) { $attempts += ,@("S4U", $actionConsole, "cmd.exe") }
$attempts += ,@("Interactive", $actionConsole, "cmd.exe")
$logonType = "Interactive"; $actionKind = "cmd.exe"; $started = $false
foreach ($att in $attempts) {
    $logonType = $att[0]; $actionKind = $att[2]
    Kill-AgentTree
    try {
        if ($logonType -eq "S4U") {
            Register-ScheduledTask -TaskName $TaskName -Action $att[1] `
                -Trigger $triggers -Settings $settings -Principal $principal `
                -Description $desc -Force | Out-Null
        } else {
            # the plain form (no -User, no -Principal) is the one that has always
            # registered here: current user, only while logged on
            Register-ScheduledTask -TaskName $TaskName -Action $att[1] `
                -Trigger @($trigLogon, $trigEvery) -Settings $settings `
                -Description $desc -Force | Out-Null
        }
    } catch {
        Say "  $($logonType)/$($actionKind) could not be registered ($($_.Exception.Message)) -- next form"
        continue
    }
    $started = Wait-Agent "$($logonType)/$($actionKind)"
    if ($started) { break }
    $i = Get-ScheduledTask -TaskName $TaskName | Get-ScheduledTaskInfo
    Say "  nothing came up with $($logonType)/$($actionKind) (LastTaskResult=$($i.LastTaskResult)) -- trying the next form"
}
$info = Get-ScheduledTask -TaskName $TaskName | Get-ScheduledTaskInfo
$live = AgentProcs
if ($live.Count -eq 0 -and $started) {
    Say "(the agent runs in another logon session: its command line is not readable here,"
    Say " which is normal for an S4U task -- agent.pid / agent.log show it is alive)"
}
if (-not $started) {
    Say "WARNING: none of the task forms brought the agent up. Read $logPath, or run the"
    Say '  loop once by hand to see the error:  cmd /c "' + $loopPath + '"'
}
Say "task $TaskName  State=$((Get-ScheduledTask -TaskName $TaskName).State)  LastTaskResult=$($info.LastTaskResult)  agent processes: $($live.Count)"
if ($live.Count -eq 0) {
    Say "no agent process yet: 267009 means it IS running; 0x80070569 = logon failure;"
    Say "0x41309 = the task is waiting for a trigger. Read the log tail below before re-running."
}
$recent = ""
if (Test-Path $logPath) {
    $recent = (Get-Content $logPath -Tail 12) -join " "
    Say "tail of $logPath :"
    Get-Content $logPath -Tail 6 | ForEach-Object { Say "  $_" }
} else {
    Say "no $logPath yet -- check it a minute later (the loop writes it as soon as python runs)"
}
if ($recent -match "paired with hub, agent_id ([0-9a-f]{8})") {
    Say "the agent PAIRED with the hub as agent_id $($matches[1]) -- it is in the fleet now"
}
if ($recent -like "*not approved yet*") {
    $aid = [regex]::Match($recent, "agent_id ([0-9a-f]{8})").Groups[1].Value
    Say ""
    Say "the hub has NOT approved this machine yet -- approve it and it connects by itself"
    Say "  (the agent retries every 12 s):"
    Say "  * on the pen: Codex page -> tap the yellow 待批准 chip"
    Say "  * or in a browser: $Hub/  (log in with the pen token)"
    if ($aid) { Say "  * or: start-agent curl -> $Hub/api/pin?agent_id=$aid&token=<PEN_TOKEN>" }
}
Say "watch:  Get-ScheduledTask $TaskName | Get-ScheduledTaskInfo    ·    notepad `"$logPath`""
Say "stop:   Stop-ScheduledTask $TaskName   (the loop restarts python, so also kill it:"
Say '        Get-CimInstance Win32_Process | ? { ($_.Name -eq ''python.exe'' -and $_.CommandLine -like ''*agent.py*'') -or ($_.Name -eq ''cmd.exe'' -and $_.CommandLine -like ''*agent-loop.cmd*'') -or ($_.Name -eq ''wscript.exe'' -and $_.CommandLine -like ''*agent-hidden.vbs*'') } | % { Stop-Process -Id $_.ProcessId -Force }'
Say '        (or just: .\install-agent.ps1 -Uninstall  -- task gone + processes killed)'
if ($logonType -eq "S4U") {
    Say "logon:  S4U + $($actionKind) -- no console window (closing a cmd window cannot stop"
    Say "        it) and AtStartup means it is up before anyone logs in; codex still reads"
    Say "        $env:USERPROFILE\.codex"
} elseif ($actionKind -eq "hidden launcher") {
    Say "logon:  interactive + hidden launcher -- no console window, but it starts when you"
    Say "        log in (this box would not take an S4U task: 'log on as a batch job')"
} else {
    Say "logon:  interactive + cmd.exe: this box took neither an S4U task nor wscript, so a"
    Say "        console window WILL appear. Online beats that, but an admin-run service"
    Say "        (or granting 'log on as a batch job') is the nicer fix."
}
Say "then confirm on the hub:  $Hub/api/agents?token=<PEN_TOKEN>"
