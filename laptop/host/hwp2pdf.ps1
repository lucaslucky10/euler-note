# HWP / HWPX -> PDF with the Hancom word processor installed on this computer (its own instance,
# hidden; an instance the user has open is not touched). Used by host/hwpconv.py.
# usage (host/hwpconv.py): powershell -NoProfile -ExecutionPolicy Bypass -File hwp2pdf.ps1 <in.hwp> <out.pdf>
param([Parameter(Mandatory = $true)][string]$In, [Parameter(Mandatory = $true)][string]$Out)
$ErrorActionPreference = 'Stop'
$code = 1
$hwp = $null
# Hancom's window stays hidden, but it still becomes the foreground window, which would take the keyboard
# away from whatever the user is typing in. So: remember who had it, and hand it straight back.
Add-Type -Namespace St -Name Fg -MemberDefinition @"
[DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
[DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
[DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
[DllImport("user32.dll")] public static extern bool AttachThreadInput(uint a, uint b, bool on);
[DllImport("kernel32.dll")] public static extern uint GetCurrentThreadId();
"@
$fg0 = [St.Fg]::GetForegroundWindow()
function GiveBack([switch]$Any) {
    try {
        $now = [St.Fg]::GetForegroundWindow()
        if ($fg0 -eq [IntPtr]::Zero -or $now -eq $fg0) { return }
        $procId = 0
        $t = [St.Fg]::GetWindowThreadProcessId($now, [ref]$procId)
        $name = (Get-Process -Id $procId -ErrorAction SilentlyContinue).ProcessName
        if (-not $Any -and $name -ne 'Hwp') { return }   # the user went somewhere else themselves
        $me = [St.Fg]::GetCurrentThreadId()
        [void][St.Fg]::AttachThreadInput($me, $t, $true)
        [void][St.Fg]::SetForegroundWindow($fg0)
        [void][St.Fg]::AttachThreadInput($me, $t, $false)
    } catch { }
}
try {
    $hwp = New-Object -ComObject HWPFrame.HwpObject
    GiveBack
    $mods = Get-ItemProperty 'HKCU:\Software\HNC\HwpAutomation\Modules' -ErrorAction SilentlyContinue
    if ($mods) {
        foreach ($p in $mods.PSObject.Properties) {
            if ($p.Name -notlike 'PS*') { [void]$hwp.RegisterModule('FilePathCheckDLL', $p.Name); break }
        }
    }
    try { $hwp.XHwpWindows.Item(0).Visible = $false } catch { }
    try { [void]$hwp.SetMessageBoxMode(0x00020021) } catch { }   # answer its own questions (OK / No) instead of waiting
    if (-not $hwp.Open($In, '', 'forceopen:true;versionwarning:false;suspendpassword:true')) { throw 'open failed' }
    GiveBack
    $pages = $hwp.PageCount
    if (Test-Path -LiteralPath $Out) { Remove-Item -LiteralPath $Out -Force }
    [void]$hwp.SaveAs($Out, 'PDF', '')
    if (-not (Test-Path -LiteralPath $Out)) {
        # older builds: print to PDF through the action
        $act = $hwp.CreateAction('FileSaveAsPdf'); $set = $act.CreateSet(); [void]$act.GetDefault($set)
        $set.SetItem('FileName', $Out); $set.SetItem('Format', 'PDF'); [void]$act.Execute($set)
    }
    if (-not (Test-Path -LiteralPath $Out)) { throw 'no pdf written' }
    Write-Output ("OK pages=" + $pages)
    $code = 0
} catch {
    Write-Output ("ERR " + $_.Exception.Message)
} finally {
    if ($hwp) {
        try { [void]$hwp.Clear(1) } catch { }
        try { [void]$hwp.Quit() } catch { }
        try { [void][Runtime.InteropServices.Marshal]::ReleaseComObject($hwp) } catch { }
        # as it closes, Windows hands the foreground to whichever window is next, not to the one that had it
        for ($i = 0; $i -lt 12; $i++) {
            Start-Sleep -Milliseconds 40
            if ([St.Fg]::GetForegroundWindow() -ne $fg0) { GiveBack -Any; break }
        }
    }
}
exit $code
