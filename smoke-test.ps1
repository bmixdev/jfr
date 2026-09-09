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
    'Интервал событий (wall-clock):',
    'агрегатно',
    'Агрегатное время / wall-clock интервал:',
    'всего(агрегат)',
    'это не доля прошедшего времени; >100% означает перекрытие операций',
    'сред.',
    'Топ стеков по агрегатной длительности:',
    'synthetic-io.bin',
    'SyntheticWorkload.performFileIo',
    '## Сетевой ввод-вывод',
    '127.0.0.1',
    'SyntheticWorkload.performSocketIo',
    'Параметры фильтрации:',
    'I/O-методы, исключить: ^(java|javax|jdk|sun)\.',
    'Потоки, включить:     не задан',
    'Потоки, исключить:    не задан',
    'Методы в стеках:      не задан'
)
foreach ($text in $required) {
    if (-not $report.Contains($text)) { throw "Не найден ожидаемый кадр стека или раздел: $text" }
}
if ($report.Contains([char]27)) { throw 'Цветной вывод включён по умолчанию' }

$filtered = java "-Dfile.encoding=UTF-8" JfrTriage $recording --top 5 --stacks 2 --thread-include-regex '^synthetic-(hot|secondary)$' | Out-String
if ($LASTEXITCODE -ne 0) { throw 'Ошибка анализа JFR-записи с фильтром потоков' }
if ($filtered.Contains('synthetic-io.bin')) { throw 'Фильтр потоков не исключил файловый ввод-вывод' }
if ($filtered.Contains('127.0.0.1')) { throw 'Фильтр потоков не исключил сетевой ввод-вывод' }
if (-not $filtered.Contains('SyntheticWorkload.hotLayerTwo')) { throw 'Фильтр потоков не оставил CPU-сэмплы' }
if (-not $filtered.Contains('Потоки, прошедшие фильтр (2):')) { throw 'Не выведено количество прошедших фильтр потоков' }
if (-not $filtered.Contains('  - synthetic-hot')) { throw 'Не выведен прошедший фильтр поток synthetic-hot' }
if (-not $filtered.Contains('  - synthetic-secondary')) { throw 'Не выведен прошедший фильтр поток synthetic-secondary' }
if (-not $filtered.Contains('Потоки, исключённые фильтром')) { throw 'Не выведен список исключённых потоков' }
if (-not $filtered.Contains('  - main')) { throw 'Не выведен исключённый поток main' }

$stackFiltered = java "-Dfile.encoding=UTF-8" JfrTriage $recording --top 2 --stacks 2 --stack-method-regex '^syntheticworkload\.' | Out-String
if ($LASTEXITCODE -ne 0) { throw 'Ошибка анализа JFR-записи с фильтром методов стека' }
if (-not $stackFiltered.Contains('SyntheticWorkload.hotLayerTwo')) { throw 'Фильтр методов стека не оставил методы приложения' }
if ($stackFiltered.Contains('java.lang.Thread.run')) { throw 'Фильтр методов стека не исключил системный метод' }

$colored = java "-Dfile.encoding=UTF-8" JfrTriage $recording --top 1 --stacks 1 --color | Out-String
if ($LASTEXITCODE -ne 0) { throw 'Ошибка анализа JFR-записи с цветным выводом' }
$colorPrefix = ([char]27) + '[1;36m## Файловый ввод-вывод'
if (-not $colored.Contains($colorPrefix)) { throw 'Заголовок файлового ввода-вывода не раскрашен' }
if (-not $colored.Contains((([char]27) + '[0m'))) { throw 'После цветного заголовка отсутствует сброс цвета' }

$report
Write-Host 'ПРОВЕРКА ПРОЙДЕНА'
Remove-Item -LiteralPath $recording
