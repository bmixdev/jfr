import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;

import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordedThread;
import jdk.jfr.consumer.RecordingFile;

/** Легковесный первичный анализ JFR-файлов без внешних зависимостей. */
public final class JfrTriage {
    private static final String EXECUTION_SAMPLE = "jdk.ExecutionSample";
    private static final String NATIVE_SAMPLE = "jdk.NativeMethodSample";
    private static final String FILE_READ = "jdk.FileRead";
    private static final String FILE_WRITE = "jdk.FileWrite";
    private static final String SOCKET_READ = "jdk.SocketRead";
    private static final String SOCKET_WRITE = "jdk.SocketWrite";
    private static final String ANSI_BOLD_CYAN = "\u001B[1;36m";
    private static final String ANSI_RESET = "\u001B[0m";

    private JfrTriage() {}

    public static void main(String[] args) throws Exception {
        Options options = Options.parse(args);
        Report report = analyze(options.file, options.includeNative, options.ioExcludePattern,
                options.threadIncludePattern, options.threadExcludePattern);
        print(report, options);
    }

    static Report analyze(Path file, boolean includeNative, Pattern ioExcludePattern,
                          Pattern threadIncludePattern, Pattern threadExcludePattern) throws IOException {
        Report report = new Report(file);
        try (RecordingFile recording = new RecordingFile(file)) {
            while (recording.hasMoreEvents()) {
                RecordedEvent event = recording.readEvent();
                String eventThreadName = threadName(event);
                if (!matchesThreadFilter(eventThreadName, threadIncludePattern, threadExcludePattern)) {
                    if (eventThreadName != null) report.excludedThreadNames.add(eventThreadName);
                    continue;
                }
                if (eventThreadName != null) report.includedThreadNames.add(eventThreadName);
                report.eventCounts.merge(event.getEventType().getName(), 1L, Long::sum);
                report.first = min(report.first, event.getStartTime());
                report.last = max(report.last, event.getEndTime());

                String type = event.getEventType().getName();
                if (FILE_READ.equals(type) || FILE_WRITE.equals(type)) {
                    addIo(report.fileIo, report.fileIoMethods, event, FILE_READ.equals(type) ? "чтение" : "запись",
                            stringField(event, "path", "<unknown file>"),
                            FILE_READ.equals(type) ? "bytesRead" : "bytesWritten", ioExcludePattern);
                } else if (SOCKET_READ.equals(type) || SOCKET_WRITE.equals(type)) {
                    String endpoint = stringField(event, "host", stringField(event, "address", "<unknown host>"));
                    if (event.hasField("port")) endpoint += ":" + event.getValue("port");
                    addIo(report.socketIo, report.socketIoMethods, event, SOCKET_READ.equals(type) ? "чтение" : "запись",
                            endpoint, SOCKET_READ.equals(type) ? "bytesRead" : "bytesWritten", ioExcludePattern);
                }
                if (!EXECUTION_SAMPLE.equals(type) && !(includeNative && NATIVE_SAMPLE.equals(type))) {
                    continue;
                }
                RecordedStackTrace trace = event.getStackTrace();
                if (trace == null || trace.getFrames().isEmpty()) {
                    report.samplesWithoutStack++;
                    continue;
                }
                List<String> frames = trace.getFrames().stream()
                        .map(JfrTriage::formatFrame)
                        .collect(Collectors.toList());
                String leaf = firstJavaFrame(trace.getFrames());
                if (leaf == null) {
                    report.samplesWithoutJavaFrame++;
                    continue;
                }
                report.samples++;
                MethodStats method = report.methods.computeIfAbsent(leaf, MethodStats::new);
                method.samples++;
                String stackKey = String.join("\n", frames);
                StackStats stack = method.stacks.computeIfAbsent(stackKey, ignored -> new StackStats(frames));
                stack.samples++;
            }
        }
        return report;
    }

    private static void addIo(Map<String, IoStats> target, Map<String, IoMethodStats> methods,
                              RecordedEvent event, String operation, String resource, String bytesField,
                              Pattern excludePattern) {
        String key = operation + "\0" + resource;
        IoStats stats = target.computeIfAbsent(key, ignored -> new IoStats(operation, resource));
        stats.operations++;
        long bytes = event.hasField(bytesField) ? ((Number) event.getValue(bytesField)).longValue() : 0;
        stats.bytes += bytes;
        long nanos = event.getDuration().toNanos();
        stats.totalNanos += nanos;
        stats.maxNanos = Math.max(stats.maxNanos, nanos);
        String method = attributedIoMethod(event.getStackTrace(), excludePattern);
        if (method != null) {
            IoMethodStats methodStats = methods.computeIfAbsent(method, IoMethodStats::new);
            methodStats.operations++;
            methodStats.bytes += bytes;
            methodStats.totalNanos += nanos;
            methodStats.maxNanos = Math.max(methodStats.maxNanos, nanos);
            if ("чтение".equals(operation)) methodStats.reads++; else methodStats.writes++;

            RecordedStackTrace trace = event.getStackTrace();
            if (trace != null && !trace.getFrames().isEmpty()) {
                List<String> frames = trace.getFrames().stream()
                        .map(JfrTriage::formatFrame)
                        .collect(Collectors.toList());
                String stackKey = String.join("\n", frames);
                StackStats stack = methodStats.stacks.computeIfAbsent(stackKey, ignored -> new StackStats(frames));
                stack.operations++;
                stack.bytes += bytes;
                stack.totalNanos += nanos;
                stack.maxNanos = Math.max(stack.maxNanos, nanos);
            }
        }
    }

    private static boolean matchesThreadFilter(String threadName, Pattern includePattern, Pattern excludePattern) {
        if (includePattern == null && excludePattern == null) return true;
        if (threadName == null) threadName = "";
        if (includePattern != null && !includePattern.matcher(threadName).find()) return false;
        return excludePattern == null || !excludePattern.matcher(threadName).find();
    }

    private static String threadName(RecordedEvent event) {
        for (String field : new String[] {"sampledThread", "eventThread", "thread"}) {
            if (!event.hasField(field)) continue;
            Object value = event.getValue(field);
            if (value instanceof RecordedThread) {
                RecordedThread thread = (RecordedThread) value;
                String name = thread.getJavaName();
                if (name == null || name.isEmpty()) name = thread.getOSName();
                if (name != null && !name.isEmpty()) return name;
            }
        }
        return null;
    }

    private static String attributedIoMethod(RecordedStackTrace trace, Pattern excludePattern) {
        if (trace == null) return null;
        String fallback = null;
        for (RecordedFrame frame : trace.getFrames()) {
            if (!frame.isJavaFrame()) continue;
            String method = formatMethod(frame.getMethod());
            if (fallback == null) fallback = method;
            String type = frame.getMethod().getType().getName();
            boolean excluded = excludePattern != null && excludePattern.matcher(type).find();
            if (!excluded) return method;
        }
        return fallback;
    }

    private static String stringField(RecordedEvent event, String field, String fallback) {
        if (!event.hasField(field)) return fallback;
        Object value = event.getValue(field);
        return value == null || value.toString().isEmpty() ? fallback : value.toString();
    }

    private static String firstJavaFrame(List<RecordedFrame> frames) {
        for (RecordedFrame frame : frames) {
            if (frame.isJavaFrame()) return formatMethod(frame.getMethod());
        }
        return null;
    }

    private static String formatFrame(RecordedFrame frame) {
        String method = formatMethod(frame.getMethod());
        int line = frame.getLineNumber();
        return line > 0 ? method + ":" + line : method + " [" + localizeFrameType(frame.getType()) + "]";
    }

    private static String localizeFrameType(String type) {
        if ("JIT compiled".equals(type)) return "скомпилирован JIT";
        if ("Interpreted".equals(type)) return "интерпретируемый";
        if ("Native".equals(type)) return "нативный";
        if ("Inlined".equals(type)) return "встроенный";
        return type;
    }

    private static String formatMethod(RecordedMethod method) {
        return method.getType().getName() + "." + method.getName() + method.getDescriptor();
    }

    private static Instant min(Instant a, Instant b) { return a == null || b.isBefore(a) ? b : a; }
    private static Instant max(Instant a, Instant b) { return a == null || b.isAfter(a) ? b : a; }

    private static void print(Report report, Options options) {
        System.out.println("# Первичный анализ JFR");
        System.out.println();
        System.out.println("Файл: " + report.file.toAbsolutePath());
        System.out.println("Параметры фильтрации:");
        System.out.println("  I/O-методы, исключить: " + formatPattern(options.ioExcludePattern));
        System.out.println("  Потоки, включить:     " + formatPattern(options.threadIncludePattern));
        System.out.println("  Потоки, исключить:    " + formatPattern(options.threadExcludePattern));
        System.out.println("  Методы в стеках:      " + formatPattern(options.stackMethodPattern));
        printThreadNames("Потоки, прошедшие фильтр", report.includedThreadNames);
        printThreadNames("Потоки, исключённые фильтром", report.excludedThreadNames);
        long wallClockNanos = 0;
        if (report.first != null && report.last != null) {
            wallClockNanos = Duration.between(report.first, report.last).toNanos();
            System.out.println("Интервал событий (wall-clock): " + formatDuration(Duration.ofNanos(wallClockNanos)));
        }
        System.out.println("Примечание: время I/O ниже агрегировано по операциям и потокам; оно может "
                + "превышать wall-clock-интервал из-за параллельных операций.");
        System.out.println("CPU-сэмплов с Java-кадрами: " + report.samples);
        System.out.println("Сэмплов без стека или Java-кадра: "
                + (report.samplesWithoutStack + report.samplesWithoutJavaFrame));
        printIo("Файловый ввод-вывод", report.fileIo, report.fileIoMethods, options.topMethods,
                options.topStacks, options.stackMethodPattern, options.colorOutput, wallClockNanos);
        printIo("Сетевой ввод-вывод", report.socketIo, report.socketIoMethods, options.topMethods,
                options.topStacks, options.stackMethodPattern, options.colorOutput, wallClockNanos);
        if (report.samples == 0) {
            System.out.println();
            System.out.println("В записи нет событий ExecutionSample с Java-кадрами.");
            return;
        }

        List<MethodStats> top = report.methods.values().stream()
                .sorted(Comparator.comparingLong((MethodStats m) -> m.samples).reversed()
                        .thenComparing(m -> m.method))
                .limit(options.topMethods)
                .collect(Collectors.toList());
        for (int i = 0; i < top.size(); i++) {
            MethodStats method = top.get(i);
            System.out.println();
            System.out.printf("## %d. %s — %d сэмплов (%.1f%%)%n", i + 1, method.method,
                    method.samples, percent(method.samples, report.samples));
            List<StackStats> stacks = method.stacks.values().stream()
                    .sorted(Comparator.comparingLong((StackStats s) -> s.samples).reversed())
                    .limit(options.topStacks)
                    .collect(Collectors.toList());
            for (int s = 0; s < stacks.size(); s++) {
                StackStats stack = stacks.get(s);
                System.out.printf("%nСтек %d — %d сэмплов (%.1f%% метода)%n", s + 1,
                        stack.samples, percent(stack.samples, method.samples));
                printFrames(stack.frames, "  ", options.stackMethodPattern);
            }
            long hidden = method.stacks.values().stream().mapToLong(s -> s.samples).sum()
                    - stacks.stream().mapToLong(s -> s.samples).sum();
            if (hidden > 0) System.out.println("  ... ещё " + hidden + " сэмплов в других стеках");
        }
    }

    private static void printIo(String title, Map<String, IoStats> data,
                                Map<String, IoMethodStats> methods, int top, int topStacks,
                                Pattern stackMethodPattern, boolean colorOutput, long wallClockNanos) {
        System.out.println();
        String heading = "## " + title;
        System.out.println(colorOutput ? ANSI_BOLD_CYAN + heading + ANSI_RESET : heading);
        if (data.isEmpty()) {
            System.out.println("Подходящие события не записаны.");
            return;
        }
        long operations = data.values().stream().mapToLong(s -> s.operations).sum();
        long bytes = data.values().stream().mapToLong(s -> s.bytes).sum();
        long nanos = data.values().stream().mapToLong(s -> s.totalNanos).sum();
        System.out.printf("Итого: %d операций, %s, агрегатно %.3f мс, сред. %.3f мс%n",
                operations, formatBytes(bytes), nanos / 1_000_000.0, averageMillis(nanos, operations));
        if (wallClockNanos > 0) {
            System.out.printf("  Агрегатное время / wall-clock интервал: %.1f%% "
                    + "(это не доля прошедшего времени; >100%% означает перекрытие операций)%n",
                    percent(nanos, wallClockNanos));
        }
        System.out.println("  Для строк ниже 'всего' = агрегат длительностей операций, не wall-clock время.");
        System.out.println("Ресурсы по агрегатной длительности:");
        data.values().stream()
                .sorted(Comparator.comparingLong((IoStats s) -> s.totalNanos).reversed())
                .limit(top)
                .forEach(s -> System.out.printf(
                         "  %-7s %8d оп.  %10s  всего(агрегат) %9.3f мс  сред. %8.3f мс  макс. %8.3f мс  %s%n",
                        s.operation, s.operations, formatBytes(s.bytes), s.totalNanos / 1_000_000.0,
                        averageMillis(s.totalNanos, s.operations), s.maxNanos / 1_000_000.0, s.resource));
        System.out.println("Вызывающие методы по агрегатной длительности:");
        if (methods.isEmpty()) {
            System.out.println("  Для этих событий стеки не записаны.");
        } else {
            List<IoMethodStats> topMethods = methods.values().stream()
                    .sorted(Comparator.comparingLong((IoMethodStats s) -> s.totalNanos).reversed())
                    .limit(top)
                    .collect(Collectors.toList());
            for (IoMethodStats s : topMethods) {
                System.out.printf(
                         "  %8d оп. (чт.:%d зап.:%d)  %10s  всего(агрегат) %9.3f мс  сред. %8.3f мс  макс. %8.3f мс  %s%n",
                        s.operations, s.reads, s.writes, formatBytes(s.bytes),
                        s.totalNanos / 1_000_000.0, averageMillis(s.totalNanos, s.operations),
                        s.maxNanos / 1_000_000.0, s.method);
                List<StackStats> stacks = s.stacks.values().stream()
                        .sorted(Comparator.comparingLong((StackStats st) -> st.totalNanos).reversed())
                        .limit(topStacks)
                        .collect(Collectors.toList());
                if (stacks.isEmpty()) {
                    System.out.println("    Для этого метода стеки не записаны.");
                    continue;
                }
                System.out.println("    Топ стеков по агрегатной длительности:");
                for (int i = 0; i < stacks.size(); i++) {
                    StackStats stack = stacks.get(i);
                    System.out.printf(
                             "      %d. %8d оп.  %10s  всего(агрегат) %9.3f мс  сред. %8.3f мс  макс. %8.3f мс%n",
                            i + 1, stack.operations, formatBytes(stack.bytes),
                            stack.totalNanos / 1_000_000.0,
                            averageMillis(stack.totalNanos, stack.operations), stack.maxNanos / 1_000_000.0);
                    printFrames(stack.frames, "        ", stackMethodPattern);
                }
                long hiddenStacks = s.stacks.values().stream().mapToLong(st -> st.totalNanos).sum()
                        - stacks.stream().mapToLong(st -> st.totalNanos).sum();
                if (hiddenStacks > 0) {
                    System.out.println("    ... ещё " + String.format("%.3f", hiddenStacks / 1_000_000.0)
                            + " мс в других стеках");
                }
            }
        }
    }

    private static void printFrames(List<String> frames, String indent, Pattern methodPattern) {
        int printed = 0;
        for (String frame : frames) {
            if (methodPattern != null && !methodPattern.matcher(frameMethod(frame)).find()) continue;
            System.out.printf("%s%2d  %s%n", indent, printed++, frame);
        }
        if (printed == 0) System.out.println(indent + "Нет методов, соответствующих фильтру.");
    }

    private static String frameMethod(String frame) {
        int lineNumber = frame.lastIndexOf(':');
        if (lineNumber >= 0) return frame.substring(0, lineNumber);
        int frameType = frame.lastIndexOf(" [");
        return frameType >= 0 ? frame.substring(0, frameType) : frame;
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " Б";
        if (bytes < 1024L * 1024) return String.format("%.1f КиБ", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format("%.1f МиБ", bytes / (1024.0 * 1024));
        return String.format("%.1f ГиБ", bytes / (1024.0 * 1024 * 1024));
    }

    private static double averageMillis(long totalNanos, long operations) {
        return operations == 0 ? 0 : totalNanos / 1_000_000.0 / operations;
    }

    private static String formatPattern(Pattern pattern) {
        return pattern == null ? "не задан" : pattern.pattern();
    }

    private static void printThreadNames(String title, Set<String> threadNames) {
        System.out.println(title + " (" + threadNames.size() + "):");
        if (threadNames.isEmpty()) {
            System.out.println("  нет");
            return;
        }
        for (String threadName : threadNames) System.out.println("  - " + threadName);
    }

    private static double percent(long part, long total) { return total == 0 ? 0 : part * 100.0 / total; }
    private static String formatDuration(Duration d) {
        return String.format("%.3f s", d.toNanos() / 1_000_000_000.0);
    }

    static final class Report {
        final Path file;
        final Map<String, Long> eventCounts = new LinkedHashMap<>();
        final Map<String, MethodStats> methods = new HashMap<>();
        final Map<String, IoStats> fileIo = new HashMap<>();
        final Map<String, IoStats> socketIo = new HashMap<>();
        final Map<String, IoMethodStats> fileIoMethods = new HashMap<>();
        final Map<String, IoMethodStats> socketIoMethods = new HashMap<>();
        final Set<String> includedThreadNames = new TreeSet<>();
        final Set<String> excludedThreadNames = new TreeSet<>();
        Instant first;
        Instant last;
        long samples;
        long samplesWithoutStack;
        long samplesWithoutJavaFrame;
        Report(Path file) { this.file = file; }
    }

    static final class IoMethodStats {
        final String method;
        final Map<String, StackStats> stacks = new HashMap<>();
        long operations;
        long reads;
        long writes;
        long bytes;
        long totalNanos;
        long maxNanos;
        IoMethodStats(String method) { this.method = method; }
    }

    static final class IoStats {
        final String operation;
        final String resource;
        long operations;
        long bytes;
        long totalNanos;
        long maxNanos;
        IoStats(String operation, String resource) {
            this.operation = operation;
            this.resource = resource;
        }
    }

    static final class MethodStats {
        final String method;
        final Map<String, StackStats> stacks = new HashMap<>();
        long samples;
        MethodStats(String method) { this.method = method; }
    }

    static final class StackStats {
        final List<String> frames;
        long samples;
        long operations;
        long bytes;
        long totalNanos;
        long maxNanos;
        StackStats(List<String> frames) { this.frames = new ArrayList<>(frames); }
    }

    static final class Options {
        final Path file;
        final int topMethods;
        final int topStacks;
        final boolean includeNative;
        final Pattern ioExcludePattern;
        final Pattern threadIncludePattern;
        final Pattern threadExcludePattern;
        final Pattern stackMethodPattern;
        final boolean colorOutput;
        Options(Path file, int topMethods, int topStacks, boolean includeNative,
                Pattern ioExcludePattern, Pattern threadIncludePattern, Pattern threadExcludePattern,
                Pattern stackMethodPattern, boolean colorOutput) {
            this.file = file;
            this.topMethods = topMethods;
            this.topStacks = topStacks;
            this.includeNative = includeNative;
            this.ioExcludePattern = ioExcludePattern;
            this.threadIncludePattern = threadIncludePattern;
            this.threadExcludePattern = threadExcludePattern;
            this.stackMethodPattern = stackMethodPattern;
            this.colorOutput = colorOutput;
        }
        static Options parse(String[] args) {
            if (args.length == 0) usage("Не указан JFR-файл");
            Path file = Paths.get(args[0]);
            int top = 10;
            int stacks = 3;
            boolean nativeSamples = false;
            Path config = null;
            String prefixOverride = null;
            String threadIncludeOverride = null;
            String threadExcludeOverride = null;
            String stackMethodOverride = null;
            Boolean colorOverride = null;
            for (int i = 1; i < args.length; i++) {
                switch (args[i]) {
                    case "--top": top = positive(args, ++i, "--top"); break;
                    case "--stacks": stacks = positive(args, ++i, "--stacks"); break;
                    case "--native": nativeSamples = true; break;
                    case "--config":
                        if (++i >= args.length) usage("Не указано значение для --config");
                        config = Paths.get(args[i]);
                        break;
                    case "--io-exclude-prefixes":
                        if (++i >= args.length) usage("Не указано значение для --io-exclude-prefixes");
                        prefixOverride = args[i];
                        break;
                    case "--thread-include-regex":
                        if (++i >= args.length) usage("Не указано значение для --thread-include-regex");
                        threadIncludeOverride = args[i];
                        break;
                    case "--thread-exclude-regex":
                        if (++i >= args.length) usage("Не указано значение для --thread-exclude-regex");
                        threadExcludeOverride = args[i];
                        break;
                    case "--stack-method-regex":
                        if (++i >= args.length) usage("Не указано значение для --stack-method-regex");
                        stackMethodOverride = args[i];
                        break;
                    case "--color": colorOverride = true; break;
                    case "--no-color": colorOverride = false; break;
                    default: usage("Неизвестный параметр: " + args[i]);
                }
            }
            String configuredPattern = "^(java|javax|jdk|sun)\\.";
            String configuredThreadInclude = null;
            String configuredThreadExclude = null;
            String configuredStackMethod = null;
            boolean configuredColor = false;
            if (config != null) {
                Properties properties = new Properties();
                try (java.io.Reader reader = Files.newBufferedReader(config)) {
                    properties.load(reader);
                } catch (IOException e) {
                    throw new IllegalArgumentException("Не удалось прочитать настройки " + config + ": " + e.getMessage(), e);
                }
                configuredPattern = properties.getProperty("io.method.excludePrefixes", configuredPattern);
                configuredThreadInclude = properties.getProperty("thread.name.includeRegex");
                configuredThreadExclude = properties.getProperty("thread.name.excludeRegex");
                configuredStackMethod = properties.getProperty("stack.method.includeRegex");
                configuredColor = booleanProperty(properties, "output.color", configuredColor);
            }
            if (prefixOverride != null) configuredPattern = prefixOverride;
            if (threadIncludeOverride != null) configuredThreadInclude = threadIncludeOverride;
            if (threadExcludeOverride != null) configuredThreadExclude = threadExcludeOverride;
            if (stackMethodOverride != null) configuredStackMethod = stackMethodOverride;
            if (colorOverride != null) configuredColor = colorOverride;
            return new Options(file, top, stacks, nativeSamples, compilePattern(configuredPattern, "io.method.excludePrefixes"),
                    compilePattern(configuredThreadInclude, "thread.name.includeRegex"),
                    compilePattern(configuredThreadExclude, "thread.name.excludeRegex"),
                    compilePattern(configuredStackMethod, "stack.method.includeRegex"), configuredColor);
        }
        private static boolean booleanProperty(Properties properties, String name, boolean defaultValue) {
            String value = properties.getProperty(name);
            if (value == null || value.trim().isEmpty()) return defaultValue;
            if ("true".equalsIgnoreCase(value.trim())) return true;
            if ("false".equalsIgnoreCase(value.trim())) return false;
            throw new IllegalArgumentException(name + " должен иметь значение true или false");
        }
        private static Pattern compilePattern(String value, String name) {
            if (value == null || value.trim().isEmpty()) return null;
            try {
                return Pattern.compile(value.trim(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
            } catch (PatternSyntaxException e) {
                throw new IllegalArgumentException("Некорректная регулярка " + name + ": "
                        + e.getDescription() + ", позиция " + e.getIndex(), e);
            }
        }
        private static int positive(String[] args, int index, String option) {
            if (index >= args.length) usage("Не указано значение для " + option);
            try {
                int value = Integer.parseInt(args[index]);
                if (value <= 0) throw new NumberFormatException();
                return value;
            } catch (NumberFormatException e) {
                usage(option + " должен быть положительным целым числом");
                return 0;
            }
        }
        private static void usage(String error) {
            System.err.println(error);
            System.err.println("Использование: java JfrTriage.java <запись.jfr> [--top N] [--stacks N] [--native]");
            System.err.println("              [--config файл.properties] [--io-exclude-prefixes регулярка]");
            System.err.println("              [--thread-include-regex регулярка] [--thread-exclude-regex регулярка]");
            System.err.println("              [--stack-method-regex регулярка] [--color | --no-color]");
            System.exit(2);
        }
    }
}
