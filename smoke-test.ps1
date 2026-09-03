$ErrorActionPreference = 'Stop'

javac -encoding UTF-8 JfrTriage.java SyntheticWorkload.java
if ($LASTEXITCODE -ne 0) { throw 'Ошибка компиляции' }

$recording = Join-Path $PSScriptRoot 'synthetic-smoke.jfr'
java "-Dfile.encoding=UTF-8" SyntheticWorkload $recording
if ($LASTEXITCODE -ne 0) { throw 'Не удалось создать синтетическую JFR-запись' }

$report = java "-Dfile.encoding=UTF-8" JfrTriage $recording --top 5 --stacks 2 --config (Join-Path $PSScriptRoot 'jfr-triage.properties') | Out-String
if ($LASTEXITCODE -ne 0) { throw 'Ошибка анализа JFR-записи' }

$required = @(
    'SyntheticWorkload.hotLayerTwo',
    'SyntheticWorkload.hotLayerOne',
    'SyntheticWorkload.hotEntry',
    'SyntheticWorkload.secondaryLeaf',
    'java.lang.Thread.run',
    '## Файловый ввод-вывод',
    'Топ стеков по суммарной длительности:',
    'synthetic-io.bin',
    'SyntheticWorkload.performFileIo',
    '## Сетевой ввод-вывод',
    '127.0.0.1',
    'SyntheticWorkload.performSocketIo'
)
foreach ($text in $required) {
    if (-not $report.Contains($text)) { throw "Не найден ожидаемый кадр стека или раздел: $text" }
}

$filtered = java "-Dfile.encoding=UTF-8" JfrTriage $recording --top 5 --stacks 2 --thread-include-regex '^synthetic-(hot|secondary)$' | Out-String
if ($LASTEXITCODE -ne 0) { throw 'Ошибка анализа JFR-записи с фильтром потоков' }
if ($filtered.Contains('synthetic-io.bin')) { throw 'Фильтр потоков не исключил файловый ввод-вывод' }
if ($filtered.Contains('127.0.0.1')) { throw 'Фильтр потоков не исключил сетевой ввод-вывод' }
if (-not $filtered.Contains('SyntheticWorkload.hotLayerTwo')) { throw 'Фильтр потоков не оставил CPU-сэмплы' }

$report
Write-Host 'ПРОВЕРКА ПРОЙДЕНА'
Remove-Item -LiteralPath $recording
