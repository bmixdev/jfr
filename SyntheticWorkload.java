import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.Files;
import java.time.Duration;

import jdk.jfr.Configuration;
import jdk.jfr.Recording;

/** Предсказуемая синтетическая нагрузка для создания тестовой JFR-записи. */
public final class SyntheticWorkload {
    private static volatile long sink;

    public static void main(String[] args) throws Exception {
        Path destination = Paths.get(args.length == 0 ? "synthetic.jfr" : args[0]).toAbsolutePath();
        try (Recording recording = new Recording(Configuration.getConfiguration("profile"))) {
            recording.enable("jdk.FileRead").withThreshold(Duration.ZERO).withStackTrace();
            recording.enable("jdk.FileWrite").withThreshold(Duration.ZERO).withStackTrace();
            recording.enable("jdk.SocketRead").withThreshold(Duration.ZERO).withStackTrace();
            recording.enable("jdk.SocketWrite").withThreshold(Duration.ZERO).withStackTrace();
            recording.start();
            long end = System.nanoTime() + 6_000_000_000L;
            Thread hot = new Thread(() -> hotEntry(end), "synthetic-hot");
            Thread secondary = new Thread(() -> secondaryEntry(end), "synthetic-secondary");
            hot.start();
            secondary.start();
            performFileIo(destination.resolveSibling("synthetic-io.bin"));
            performSocketIo();
            hot.join();
            secondary.join();
            recording.stop();
            recording.dump(destination);
        }
        System.out.println("JFR-запись: " + destination);
        System.out.println("Синтетическая нагрузка завершена: " + sink);
    }

    private static void performFileIo(Path file) throws Exception {
        byte[] block = new byte[64 * 1024];
        for (int i = 0; i < block.length; i++) block[i] = (byte) i;
        try (OutputStream out = Files.newOutputStream(file)) {
            for (int i = 0; i < 16; i++) out.write(block);
        }
        try (InputStream in = Files.newInputStream(file)) {
            while (in.read(block) >= 0) { /* consume */ }
        }
        Files.delete(file);
    }

    private static void performSocketIo() throws Exception {
        byte[] block = new byte[32 * 1024];
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread peer = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    InputStream in = socket.getInputStream();
                    OutputStream out = socket.getOutputStream();
                    for (int i = 0; i < 8; i++) {
                        int remaining = block.length;
                        while (remaining > 0) remaining -= in.read(block, 0, remaining);
                        out.write(block);
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, "synthetic-socket-peer");
            peer.start();
            try (Socket client = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                InputStream in = client.getInputStream();
                OutputStream out = client.getOutputStream();
                for (int i = 0; i < 8; i++) {
                    out.write(block);
                    int remaining = block.length;
                    while (remaining > 0) remaining -= in.read(block, 0, remaining);
                }
            }
            peer.join();
        }
    }

    private static void hotEntry(long end) {
        while (System.nanoTime() < end) sink ^= hotLayerOne(9000);
    }

    private static long hotLayerOne(int iterations) {
        return hotLayerTwo(iterations, 0x9e3779b97f4a7c15L);
    }

    private static long hotLayerTwo(int iterations, long value) {
        for (int i = 0; i < iterations; i++) {
            value ^= value << 13;
            value ^= value >>> 7;
            value ^= value << 17;
        }
        return value;
    }

    private static void secondaryEntry(long end) {
        while (System.nanoTime() < end) sink += secondaryLeaf(3000);
    }

    private static long secondaryLeaf(int iterations) {
        long value = 1;
        for (int i = 1; i < iterations; i++) value = value * 1664525 + 1013904223;
        return value;
    }
}
