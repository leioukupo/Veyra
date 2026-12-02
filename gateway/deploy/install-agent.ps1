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
    Say "left $Prefix and the codex directory in place -- delete the agent files"
    Say "  (agent.py / agent.config / agent.id ...) to purge the identity"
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

# ------------------------------------------------------ run at every logon
Step "service"
if ($NoTask) {
    Say "skipped (-NoTask); start it manually:"
    Say ("  & '{0}' '{1}' --config '{2}'" -f $py, (Join-Path $Dest "agent.py"), $cfgPath)
    return
}
$action  = New-ScheduledTaskAction -Execute $py `
          -Argument "agent.py --config `"$cfgPath`"" -WorkingDirectory $Dest
# the agent must run as the user that owns the codex login, so this is a logon
# task (not a boot/SYSTEM one): SYSTEM would get an empty ~/.codex
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries `
           -DontStopIfGoingOnBatteries -StartWhenAvailable -MultipleInstances IgnoreNew `
           -RestartCount 999 -RestartInterval (New-TimeSpan -Minutes 1) `
           -ExecutionTimeLimit (New-TimeSpan -Seconds 0)
Register-ScheduledTask -TaskName $TaskName -Action $action -Trigger $trigger `
    -Settings $settings -Description "Veyra codex agent: dials the hub, edits $((Get-Location).Path)" -Force | Out-Null
Start-ScheduledTask -TaskName $TaskName
Start-Sleep -Seconds 4
$info = Get-ScheduledTask -TaskName $TaskName | Get-ScheduledTaskInfo
Say "task $TaskName  LastTaskResult=$($info.LastTaskResult)  State=$((Get-ScheduledTask -TaskName $TaskName).State)"
Say "logs: the task writes nothing to disk; run it in a console once to watch:"
Say ("  & '{0}' '{1}' --config '{2}'" -f $py, (Join-Path $Dest "agent.py"), $cfgPath)
Say "then confirm on the hub:  $Hub/api/agents?token=<PEN_TOKEN>"
