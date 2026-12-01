# Signs one file with the FabricLink code-signing certificate (self-signed for
# now; see docs). Used by the Tauri bundler (signCommand) and the release
# workflow. Needs FL_SIGN_PFX (path) and FL_SIGN_PFX_PASSWORD; without them
# the file is left unsigned (local builds).
param([Parameter(Mandatory)][string]$Path)
$ErrorActionPreference = 'Stop'
if (-not $env:FL_SIGN_PFX) { Write-Host "FL_SIGN_PFX not set; not signing $Path"; exit 0 }
$signtool = Get-ChildItem "${env:ProgramFiles(x86)}\Windows Kits\10\bin\*\x64\signtool.exe" |
  Sort-Object FullName -Descending | Select-Object -First 1
if (-not $signtool) { throw "signtool.exe not found" }
& $signtool.FullName sign /fd SHA256 /f $env:FL_SIGN_PFX /p $env:FL_SIGN_PFX_PASSWORD `
  /tr http://timestamp.digicert.com /td SHA256 /d FabricLink $Path
if ($LASTEXITCODE -ne 0) { throw "signtool failed ($LASTEXITCODE) for $Path" }
