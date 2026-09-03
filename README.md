# Прототип jfr-triage

Легковесный первичный анализатор готовых JFR-файлов без внешних зависимостей.
Он группирует события `jdk.ExecutionSample` по конечному Java-методу и выводит
самые частые полные стеки для каждого горячего метода.

Анализатор также собирает статистику файлового и сетевого ввода-вывода:

- количество операций чтения и записи;
- объём переданных данных;
- суммарную и максимальную длительность;
- наиболее дорогие файлы и сетевые адреса;
- прикладные методы, вызвавшие операции ввода-вывода.
- топы стеков для I/O-методов по суммарной длительности.

Для привязки ввода-вывода к методам соответствующие JFR-события должны содержать
стеки вызовов.

## Запуск

```powershell
java "-Dfile.encoding=UTF-8" JfrTriage.java запись.jfr --top 10 --stacks 3
```

Параметры:

- `--top N` — число выводимых горячих методов и ресурсов;
- `--stacks N` — число различных полных стеков для каждого метода;
- `--native` — учитывать события `jdk.NativeMethodSample`;
- `--config файл.properties` — загрузить настройки из файла;
- `--io-exclude-prefixes регулярка` — переопределить фильтр методов ввода-вывода.
- `--thread-include-regex регулярка` — оставить только события нужных потоков;
- `--thread-exclude-regex регулярка` — исключить потоки по имени.

Имена параметров сохранены на английском, чтобы не ломать скрипты и обеспечить
совместимость команд между операционными системами.

## Фильтрация методов ввода-вывода

Запуск с файлом настроек:

```powershell
java "-Dfile.encoding=UTF-8" JfrTriage.java запись.jfr --config jfr-triage.properties
```

Значение `io.method.excludePrefixes` — регулярное выражение Java, которое
проверяется по полному имени класса:

```properties
io.method.excludePrefixes=^(java|javax|jdk|sun|com\.example\.generated)\.
```

Пустое значение отключает фильтрацию:

```properties
io.method.excludePrefixes=
```

Фильтрация по имени потока:

```properties
thread.name.includeRegex=^synthetic-
thread.name.excludeRegex=^(main|ForkJoinPool-.*)$
```

Обе настройки опциональны. Если `thread.name.includeRegex` задан, анализатор
оставляет только события подходящих потоков. Если задан `thread.name.excludeRegex`,
он исключает совпадающие потоки.

Разовое переопределение без изменения файла:

```powershell
java "-Dfile.encoding=UTF-8" JfrTriage.java запись.jfr `
  --io-exclude-prefixes "^(java|jdk|sun)\."
```

При некорректной регулярке анализатор завершится с сообщением о позиции
синтаксической ошибки.

## Проверка на синтетических данных

```powershell
javac -encoding UTF-8 SyntheticWorkload.java
java "-Dfile.encoding=UTF-8" SyntheticWorkload synthetic.jfr
java "-Dfile.encoding=UTF-8" JfrTriage.java synthetic.jfr --top 5 --stacks 2
```

Полная проверка компиляции, создания JFR, анализа CPU, файлового и сетевого
ввода-вывода, а также ожидаемых кадров стека:

```powershell
.\smoke-test.ps1
```
