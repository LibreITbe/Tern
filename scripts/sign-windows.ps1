# Signs one Windows file with an SSL.com eSigner cloud certificate through
# SSL.com's CodeSignTool. Tauri calls it for every file it signs (the app .exe
# and the MSI) via bundle.windows.signCommand in src-tauri/tauri.release.conf.json:
#
#   pwsh -File scripts/sign-windows.ps1 <file>
#
# Needs (release workflow; see docs/RELEASING.md):
#   CODESIGNTOOL_DIR  folder with CodeSignTool.bat (downloaded by the workflow)
#   ES_USERNAME       SSL.com account user name
#   ES_PASSWORD       SSL.com account password
#   ES_CREDENTIAL_ID  eSigner credential id (needed with more than one certificate)
#   ES_TOTP_SECRET    eSigner automation TOTP secret (the "secret code" under the QR code)
param(
    [Parameter(Mandatory = $true, Position = 0)]
    [string]$File
)

$ErrorActionPreference = "Stop"

foreach ($name in "CODESIGNTOOL_DIR", "ES_USERNAME", "ES_PASSWORD", "ES_TOTP_SECRET") {
    if (-not [Environment]::GetEnvironmentVariable($name)) {
        throw "$name is not set: can't sign $File (see docs/RELEASING.md)"
    }
}
$File = (Resolve-Path -LiteralPath $File).Path
$tool = $env:CODESIGNTOOL_DIR

# NSIS's helper plugins (DLLs unpacked by setup.exe while it runs) stay unsigned,
# like in most NSIS installers: Windows checks the signed setup.exe. eSigner's
# malware scan refuses Tauri's nsis_tauri_utils.dll ("code object is a malware",
# a false positive for Tauri's own checksum-pinned plugin) since 0.1.3.
if ($File -match "\\nsis\\[^\\]+\\Plugins\\") {
    Write-Host "NSIS plugin, not signed: $File"
    exit 0
}
# A file that already has a valid signature stays as it is (tern.exe: Tauri signs
# it once for the MSI and again for the setup.exe).
$existing = Get-AuthenticodeSignature -LiteralPath $File
if ($existing.Status -eq "Valid") {
    Write-Host "Already signed by $($existing.SignerCertificate.Subject): $File"
    exit 0
}

# NSIS hands over the uninstaller as a .tmp file, which CodeSignTool refuses
# ("Unsupported"): sign a copy named .exe and put it back.
$target = $File
$extension = [IO.Path]::GetExtension($File).ToLowerInvariant()
if ($extension -notin ".exe", ".dll", ".msi", ".sys", ".cab", ".ps1") {
    $File = Join-Path ([IO.Path]::GetTempPath()) ("tern-sign-" + [guid]::NewGuid() + ".exe")
    Copy-Item -LiteralPath $target -Destination $File
}

# Java: the one bundled with the Windows CodeSignTool, else whatever is on PATH.
# The jar is run directly rather than through CodeSignTool.bat so cmd.exe never
# re-parses the password (characters such as % ^ & would break it).
$jar = Get-ChildItem -Path (Join-Path $tool "jar") -Filter "code_sign_tool-*.jar" | Sort-Object Name | Select-Object -Last 1
if (-not $jar) { throw "CodeSignTool jar not found under $tool\jar" }
$java = Get-ChildItem -Path $tool -Recurse -Filter "java.exe" | Where-Object { $_.FullName -match "\\bin\\java\.exe$" } | Select-Object -First 1
$javaExe = if ($java) { $java.FullName } else { "java" }

# eSigner refuses a one-time code that was already used, and every signature
# uses one: wait for the next 30-second TOTP window if the previous file was
# signed in this one.
$stamp = Join-Path ([IO.Path]::GetTempPath()) "tern-esigner-window"
$window = [math]::Floor([DateTimeOffset]::UtcNow.ToUnixTimeSeconds() / 30)
if ((Test-Path $stamp) -and ([int64](Get-Content $stamp) -ge $window)) {
    $wait = 30 - ([DateTimeOffset]::UtcNow.ToUnixTimeSeconds() % 30) + 1
    Write-Host "Waiting $wait s for a fresh one-time code"
    Start-Sleep -Seconds $wait
    $window = [math]::Floor([DateTimeOffset]::UtcNow.ToUnixTimeSeconds() / 30)
}

$out = Join-Path ([IO.Path]::GetTempPath()) ("tern-signed-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $out | Out-Null

$arguments = @(
    "-jar", $jar.FullName,
    "sign",
    "-username=$env:ES_USERNAME",
    "-password=$env:ES_PASSWORD",
    "-totp_secret=$env:ES_TOTP_SECRET",
    "-input_file_path=$File",
    "-output_dir_path=$out"
)
if ($env:ES_CREDENTIAL_ID) { $arguments += "-credential_id=$env:ES_CREDENTIAL_ID" }

Write-Host "Signing $File"
# CodeSignTool finds conf\ through CODE_SIGN_TOOL_PATH (set by its .bat) or
# the working directory: provide both.
$env:CODE_SIGN_TOOL_PATH = $tool.TrimEnd("\") + "\"
Push-Location $tool
try {
    $log = & $javaExe @arguments 2>&1 | Out-String
    $code = $LASTEXITCODE
} finally {
    Pop-Location
}
Set-Content -Path $stamp -Value $window

# Don't echo secrets (GitHub masks them too, this is belt and braces).
$shown = $log
foreach ($secret in $env:ES_PASSWORD, $env:ES_TOTP_SECRET) {
    if ($secret) { $shown = $shown.Replace($secret, "***") }
}
Write-Host $shown

# CodeSignTool can exit 0 after an error, so also look at what it wrote.
$signed = Join-Path $out (Split-Path -Leaf $File)
if ($code -ne 0 -or $log -match "(?im)^\s*error" -or -not (Test-Path -LiteralPath $signed)) {
    Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue
    # Tauri shows only the error when signing fails: put CodeSignTool's own words in it.
    $tail = ($shown -split "`r?`n" | Where-Object { $_.Trim() } | Select-Object -Last 8) -join " | "
    throw "CodeSignTool could not sign $File (exit code $code): $tail"
}
# Check the signed copy while it still has its own name (a .tmp uninstaller is
# signed as .exe), then put it in place of the original.
$signature = Get-AuthenticodeSignature -LiteralPath $signed
if ($signature.Status -ne "Valid") {
    throw "Signature of $target is not valid: $($signature.Status) $($signature.StatusMessage)"
}
Move-Item -LiteralPath $signed -Destination $target -Force
Remove-Item -Recurse -Force $out
if ($File -ne $target) { Remove-Item -Force -LiteralPath $File -ErrorAction SilentlyContinue }
Write-Host "Signed by $($signature.SignerCertificate.Subject)"
