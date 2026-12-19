# Installs Estuary's MSI on Windows and checks it the way ci/try-desktop.sh does on Linux and macOS,
# before the Windows files may go into a release. .github/workflows/release.yml runs it after
# building, from the repository's root:
#
#   ci/try-desktop.ps1 -Msi <the .msi> -Out <output folder>
#
# - The MSI installs silently, for this user, into %LOCALAPPDATA%\Estuary App.
# - Started with its MCP server on (port 47899, in a fresh %LOCALAPPDATA%\Estuary), the server must
#   answer within 3 minutes: initialize, the tools, and list_accounts, which goes through the Rust
#   core. The app must still be running a minute after it started.
# - Uninstalling must remove the app and keep the data folder (0.7.2 fixed updates and uninstalls
#   that deleted it).
# The installer's logs, the app's output and the core's log are left in the output folder. Throws
# (exit 1) if anything fails.
param(
    [Parameter(Mandatory)] [string] $Msi,
    [Parameter(Mandatory)] [string] $Out
)
$ErrorActionPreference = 'Stop'
New-Item -ItemType Directory -Force $Out | Out-Null
$Out = (Resolve-Path $Out).Path
$Msi = (Resolve-Path $Msi).Path
$port = 47899
$url = "http://127.0.0.1:$port/mcp"
$data = Join-Path $env:LOCALAPPDATA 'Estuary'
$exe = Join-Path $env:LOCALAPPDATA 'Estuary App\Estuary.exe'

function Invoke-Msiexec([string] $action, [string] $log) {
    $process = Start-Process msiexec.exe -Wait -PassThru `
        -ArgumentList @($action, "`"$Msi`"", '/qn', '/norestart', '/l*v', "`"$(Join-Path $Out $log)`"")
    if ($process.ExitCode -ne 0) { throw "msiexec $action exited with $($process.ExitCode) ($log)" }
}

Invoke-Msiexec '/i' 'install.log'
if (-not (Test-Path $exe)) { throw "Installing put no $exe" }
Write-Host "Installed: $exe"

New-Item -ItemType Directory -Force $data | Out-Null
Set-Content -NoNewline -Encoding ascii (Join-Path $data 'mcp.properties') "enabled=true`nport=$port`n"
$app = Start-Process $exe -PassThru `
    -RedirectStandardOutput (Join-Path $Out 'output.txt') -RedirectStandardError (Join-Path $Out 'errors.txt')
$started = Get-Date
$seconds = { [int]((Get-Date) - $started).TotalSeconds }

try {
    $up = $false
    while ((& $seconds) -lt 180) {
        if ($app.HasExited) { throw "Estuary exited after $(& $seconds) s (status $($app.ExitCode))" }
        try {
            $client = [Net.Sockets.TcpClient]::new()
            $client.Connect('127.0.0.1', $port)
            $client.Dispose()
            $up = $true
            break
        } catch {
            Start-Sleep -Seconds 1
        }
    }
    if (-not $up) { throw "Estuary's MCP server didn't answer within 3 minutes" }
    Write-Host "MCP server up after $(& $seconds) s"

    # The token, sealed for this Windows user (DPAPI).
    Add-Type -AssemblyName System.Security
    $sealed = [IO.File]::ReadAllBytes((Join-Path $data 'mcp-token.dpapi'))
    $token = [Text.Encoding]::UTF8.GetString(
        [Security.Cryptography.ProtectedData]::Unprotect($sealed, $null, 'CurrentUser'))
    $headers = @{ Authorization = "Bearer $token" }
    function Invoke-Mcp([string] $name, [string] $body) {
        $reply = Invoke-WebRequest -Uri $url -Method Post -Body $body -ContentType 'application/json' `
            -Headers $headers -SkipHttpErrorCheck -TimeoutSec 60
        Set-Content -Encoding utf8 (Join-Path $Out "$name.json") $reply.Content
        $reply.Content
    }
    $reply = Invoke-Mcp 'initialize' '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"release-try","version":"1"}}}'
    if ($reply -notmatch '"serverInfo"') { throw "MCP initialize didn't answer as expected (initialize.json)" }
    $reply = Invoke-Mcp 'tools' '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
    if ($reply -notmatch '"list_accounts"') { throw "MCP tools/list lacks list_accounts (tools.json)" }
    $reply = Invoke-Mcp 'accounts' '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"list_accounts","arguments":{}}}'
    if ($reply -notmatch '"isError":false') { throw "list_accounts (the Rust core) failed (accounts.json)" }
    Write-Host 'MCP answered: the app and its core work'

    while ((& $seconds) -lt 60) { Start-Sleep -Seconds 1 }
    if ($app.HasExited) { throw "Estuary exited within a minute (status $($app.ExitCode))" }
    Write-Host "Estuary is running after $(& $seconds) s"
} finally {
    if (-not $app.HasExited) { Stop-Process -Id $app.Id -Force -ErrorAction SilentlyContinue }
    $app.WaitForExit(30000) | Out-Null
    Copy-Item -Recurse -Force (Join-Path $data 'core\logs') (Join-Path $Out 'core-logs') -ErrorAction SilentlyContinue
}

Invoke-Msiexec '/x' 'uninstall.log'
if (Test-Path $exe) { throw "Uninstalling left $exe" }
if (-not (Test-Path (Join-Path $data 'mcp.properties'))) { throw "Uninstalling deleted the data folder, $data" }
Write-Host 'Uninstalled; the data folder stays'
