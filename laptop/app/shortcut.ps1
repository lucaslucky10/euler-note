# The shortcuts of 오일러 노트 (desktop and Start menu), and its entries on PDF / HWP files in Explorer:  powershell -File shortcut.ps1
$exe = Join-Path $PSScriptRoot 'EulerNote.exe'
$w = New-Object -ComObject WScript.Shell
foreach ($d in [Environment]::GetFolderPath('Desktop'), [Environment]::GetFolderPath('Programs')) {
  $l = $w.CreateShortcut((Join-Path $d '오일러 노트.lnk'))
  $l.TargetPath = $exe; $l.WorkingDirectory = $PSScriptRoot; $l.IconLocation = "$exe,0"; $l.Description = '오일러 노트'
  $l.Save(); "$d\오일러 노트.lnk"
}

# right click on a PDF, HWP or HWPX: in the window here, or on the tablet too
function Set-Entry($key, $text, $command) {
  New-Item -Path "$key\command" -Force | Out-Null
  Set-Item -Path $key -Value $text; Set-ItemProperty -Path $key -Name Icon -Value "$exe,0"
  Set-Item -Path "$key\command" -Value $command; "$key"
}
foreach ($e in '.pdf', '.hwp', '.hwpx') {
  $b = "HKCU:\Software\Classes\SystemFileAssociations\$e\shell"
  Set-Entry "$b\EulerNote" '오일러 노트로 열기' "`"$exe`" `"%1`""
  Set-Entry "$b\EulerNoteTablet" '태블릿에서 열기 (오일러 노트)' "`"$exe`" --tablet `"%1`""
}
# "Open with": the entry is there already (EulerNote.PDF), it only has to start the new app
$p = 'HKCU:\Software\Classes\EulerNote.PDF'
if (Test-Path $p) {
  Set-Item "$p\shell\open\command" "`"$exe`" `"%1`""; Set-ItemProperty "$p\shell\open" Icon "$exe,0"
  Set-Item "$p\DefaultIcon" "$exe,0"; if (Test-Path "$p\Application") { Set-ItemProperty "$p\Application" ApplicationIcon "$exe,0" }; $p
}
