# Положить пробу временных каталогов (tools/tmpprobe) на SD-карту — Windows.
#   powershell -File tools/write_tmpprobe.ps1 E:
# Набор карт на карте не трогается. Прошлые результаты var/tmpprobe сначала
# копируются в logs/<дата>-tmpprobe/. Концы строк .sh держит .gitattributes
# (eol=lf: ksh на машине CRLF не понимает); здесь — только проверка.
# Файл сохранён в UTF-8 с BOM: иначе PowerShell 5.1 ломает кириллицу.
param([Parameter(Mandatory = $true)][string]$Drive)
$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$V = $Drive.TrimEnd('\', ':') + ':'
if (-not (Test-Path "$V\")) { throw "карта $V не найдена" }
try { [IO.File]::WriteAllText("$V\.w", 'x'); Remove-Item "$V\.w" -Force } catch { throw "карта $V не пишется (LOCK?)" }

$uv = (Get-Command uv -ErrorAction SilentlyContinue).Source
if (-not $uv) { $uv = (Get-ChildItem "$env:LOCALAPPDATA\Microsoft\WinGet\Packages\astral-sh.uv_*\uv.exe").FullName }
$encoder = Join-Path $repo 'MMI3G-Toolkit-main\builder\encoder.py'
function Invoke-Cipher([string]$mode, [string]$src, [string]$dst) {
  & $uv run --no-project --python 3.13 python -I $encoder $mode $src $dst | Out-Null
  if ($LASTEXITCODE -ne 0) { throw "encoder.py $mode упал" }
}
function Assert-Lf([string]$path) {
  if ([IO.File]::ReadAllBytes($path) -contains 13) { throw "в $path CRLF — проверьте .gitattributes и перевыпишите файл" }
}

# 1. сохранить прошлые результаты пробы
#    и трассу прошлого запуска (run.sh дописывает в .trace) — в один каталог logs
$dst = Join-Path $repo ("logs\" + (Get-Date -Format 'yyyy-MM-dd-HHmm') + '-tmpprobe')
if ((Test-Path "$V\var\tmpprobe") -or (Test-Path "$V\.trace")) { New-Item -ItemType Directory -Force $dst | Out-Null }
if (Test-Path "$V\var\tmpprobe") {
  Copy-Item "$V\var\tmpprobe\*" $dst -Recurse -Force
  Write-Host "прошлые результаты -> $dst"
  Remove-Item "$V\var\tmpprobe" -Recurse -Force
}
if (Test-Path "$V\.trace") {
  Copy-Item "$V\.trace" $dst -Force
  Write-Host "прошлая трасса -> $dst"
}
Remove-Item "$V\.started", "$V\.done", "$V\.syslog", "$V\.trace" -Force -ErrorAction SilentlyContinue

# 2. run.sh и зашифрованный copie_scr.sh (из общего entry.sh проб)
$run = Join-Path $repo 'tools\tmpprobe\run.sh'
$entry = Join-Path $repo 'tools\ndrprobe\entry.sh'
Assert-Lf $run; Assert-Lf $entry
Copy-Item $run "$V\run.sh" -Force
Invoke-Cipher encode $entry "$V\copie_scr.sh"

# 3. экран «идёт / готово» из core/ тулкита; без него проба работает, конец — .done
$core = Join-Path $repo 'MMI3G-Toolkit-main\core'
if (Test-Path "$core\bin\showScreen") {
  New-Item -ItemType Directory -Force "$V\bin", "$V\lib" | Out-Null
  Copy-Item "$core\bin\showScreen" "$V\bin\" -Force
  Copy-Item "$core\lib\running.png", "$core\lib\done.png" "$V\lib\" -Force
  Write-Host 'экран: есть'
} else { Write-Host 'экран: нет (MMI3G-Toolkit-main/core/bin/showScreen не найден)' }

# 4. сверка: copie_scr.sh на карте расшифровывается ровно в entry.sh
$chk = Join-Path $env:TEMP 'tmpprobe_check.sh'
Invoke-Cipher decode "$V\copie_scr.sh" $chk
$same = (Get-FileHash $chk).Hash -eq (Get-FileHash $entry).Hash
Remove-Item $chk
if (-not $same) { throw 'copie_scr.sh не расшифровывается в entry.sh' }
Write-Host "проба записана на $V; набор карт на месте: $(Test-Path "$V\pkgdb")"

# 5. сбросить кэш на карту. Программно не извлекаем: 02.12.2026 после Eject
#    из Shell том остался с размером 0 до переподключения, вернуть — только
#    с правами администратора. Карту вынимать руками («Безопасное извлечение»).
try { Write-VolumeCache -DriveLetter $V.TrimEnd(':') -ErrorAction Stop; Write-Host 'кэш сброшен на карту' }
catch { Write-Host 'кэш не сброшен (нужны права?) — извлекайте через «Безопасное извлечение»' }
Write-Host 'выньте карту через «Безопасное извлечение устройства»'
