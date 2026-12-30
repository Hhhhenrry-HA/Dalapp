# Fixed native handoff. No executable path, installer name or command text
# is accepted from the WebView. Keep the verified file read-locked during MSI.
$ErrorActionPreference = 'Stop'
$installed = $false
try {
    $package = [IO.File]::Open($env:DALAPP_PACKAGE, 'Open', 'Read', 'Read')
    try {
        $windowProcess = Get-Process -Id $env:DALAPP_PARENT -ErrorAction SilentlyContinue
        if ($windowProcess -and !$windowProcess.WaitForExit(60000)) { throw 'waiting' }
        $receipt = Get-FileHash -InputStream $package -Algorithm SHA256
        if ($receipt.Hash -ne $env:DALAPP_EXPECTED) { throw 'digest' }
        $quoted = [char]34 + $env:DALAPP_PACKAGE + [char]34
        $msi = Join-Path $env:SystemRoot 'System32\msiexec.exe'
        $result = Start-Process -FilePath $msi -ArgumentList '/i',$quoted,'/passive','/norestart','DALAPPUPDATE=1' -WindowStyle Hidden -PassThru -Wait
        $installed = $result.ExitCode -in 0,3010
    } finally {
        $package.Dispose()
    }
} finally {
    try { Start-Process -FilePath $env:DALAPP_WINDOW }
    catch { $installed = $false }
    if (!$installed) {
        Add-Type -AssemblyName PresentationFramework
        [void][System.Windows.MessageBox]::Show($env:DALAPP_FAILURE, 'Dalapp')
    }
}
