$ErrorActionPreference = 'Stop'
$program = Join-Path $PSScriptRoot 'launcher-link.exe'
$driver = Join-Path $PSScriptRoot 'winfsp-2.2.26323.msi'
if (!(Test-Path -LiteralPath $program -PathType Leaf)) { throw 'launcher-link.exe is missing' }
$keys = 'HKLM:\SOFTWARE\WOW6432Node\WinFsp', 'HKLM:\SOFTWARE\WinFsp'
$installed = $keys | Where-Object {
    $path = (Get-ItemProperty -LiteralPath $_ -ErrorAction SilentlyContinue).InstallDir
    $path -and (Test-Path -LiteralPath (Join-Path $path 'bin\winfsp-x64.dll'))
}
if (!$installed) {
    if ((Get-FileHash -LiteralPath $driver).Hash -ne '36CE01F9EEDBBE6842B7FB4BEDC79D7D4F71983E8ACEB6877B46A07B331C7E19' -or
        (Get-AuthenticodeSignature -LiteralPath $driver).Status -ne 'Valid') {
        throw 'The bundled WinFsp MSI failed verification'
    }
    $process = Start-Process -FilePath (Join-Path $env:WINDIR 'System32\msiexec.exe') -Verb RunAs -Wait -PassThru `
        -ArgumentList @('/i', ('"' + $driver + '"'), '/passive', '/norestart')
    if ($process.ExitCode -notin 0, 3010) { throw "WinFsp installer exited with $($process.ExitCode)" }
}
$directory = Join-Path $env:LOCALAPPDATA 'Programs\LauncherLink'
$null = New-Item -ItemType Directory -Path $directory -Force
$target = Join-Path $directory 'launcher-link.exe'
Copy-Item -LiteralPath $program -Destination $target
$shell = New-Object -ComObject WScript.Shell
$shortcut = $shell.CreateShortcut((Join-Path ([Environment]::GetFolderPath('Programs')) 'Launcher Link.lnk'))
$shortcut.TargetPath = $target
$shortcut.Arguments = 'tray'
$shortcut.Save()
Start-Process -FilePath $target -ArgumentList 'tray' -WindowStyle Hidden
