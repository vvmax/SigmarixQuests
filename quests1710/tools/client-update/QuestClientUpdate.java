import java.awt.GraphicsEnvironment;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import javax.swing.JFileChooser;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import javax.swing.filechooser.FileNameExtensionFilter;

/** Offline, code-only update. No mod classes or external libraries are loaded. */
public final class QuestClientUpdate {
    private static final String TITLE = "Sigmarix Quests 0.28.4-SNAPSHOT · клиент r1";
    private static final String BASE = "quests1710-0.28.4-SNAPSHOT";
    private static final int LIMIT = 2 * 1024 * 1024;
    private static final String USAGE =
        "java -jar <installer.jar> <исходный.jar> <папка-для-результата>";
    private static final String INSTRUCTIONS =
        "Сохраните старый JAR вне клиентской папки mods и замените его полученным файлом.\n"
        + "В mods должен остаться один JAR Quests. Сам установщик туда класть не нужно.";

    private QuestClientUpdate() {}

    private static byte[] digest(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException missing) {
            throw new AssertionError(missing);
        }
    }

    private static void check(boolean valid) throws IOException {
        if (!valid) throw new IOException("Повреждены данные обновления. Загрузите установщик заново.");
    }

    // SQ01 header: input size, output size and two SHA-256 digests. Positive lengths
    // are literals, negative lengths are ranges in the installed JAR followed by an offset.
    private static byte[] apply(String name, byte[] base, byte[] hash) throws IOException {
        InputStream resource = QuestClientUpdate.class.getResourceAsStream("/" + name + ".delta");
        check(resource != null);
        try (DataInputStream data = new DataInputStream(resource)) {
            check(data.readInt() == 0x53513031);
            int before = data.readInt();
            int after = data.readInt();
            check(before > 0 && before <= LIMIT && after > 0 && after <= LIMIT);
            byte[] expected = new byte[32];
            byte[] target = new byte[32];
            data.readFully(expected);
            data.readFully(target);
            if (Arrays.equals(hash, target)) {
                throw new IOException("Этот файл уже обновлён до r1.");
            }
            if (base.length != before || !Arrays.equals(hash, expected)) return null;

            byte[] output = new byte[after];
            int position = 0;
            for (int length; (length = data.readInt()) != 0; ) {
                check(length >= position - after && length <= after - position);
                if (length > 0) {
                    data.readFully(output, position, length);
                } else {
                    int start = data.readInt();
                    check(start >= 0 && start <= before + length);
                    System.arraycopy(base, start, output, position, -length);
                }
                position += Math.abs(length);
            }
            check(position == after && data.read() == -1 && Arrays.equals(digest(output), target));
            return output;
        }
    }

    private static Path install(Path source, Path folder) throws IOException {
        Path input = source.toRealPath();
        long length = Files.size(input);
        if (!Files.isRegularFile(input) || length < 1 || length > LIMIT) {
            throw new IOException("Выберите исходный JAR Sigmarix Quests 0.28.4-SNAPSHOT.");
        }
        byte[] base = new byte[(int)length];
        try (DataInputStream in = new DataInputStream(Files.newInputStream(input))) {
            in.readFully(base);
            if (in.read() != -1) throw new IOException("Исходный файл изменился во время чтения.");
        }
        byte[] hash = digest(base);
        byte[] updated = apply("thin", base, hash);
        boolean thin = updated != null;
        if (!thin) updated = apply("full", base, hash);
        if (updated == null) {
            throw new IOException("SHA-256 не совпадает. Нужен исходный полный либо клиентский JAR "
                + "из выпуска v0.28.4-SNAPSHOT.");
        }

        Files.createDirectories(folder);
        Path dir = folder.toRealPath();
        if (Files.isSameFile(input.getParent(), dir)) {
            throw new IOException("Выберите отдельную папку, чтобы сохранить исходный JAR.");
        }
        Path target = dir.resolve(BASE + (thin ? "-client.jar" : ".jar"));
        if (Files.exists(target)) throw new IOException("Файл уже существует. Выберите другую папку.\n" + target);
        Path temporary = Files.createTempFile(dir, ".quests-update-", ".tmp");
        try {
            Files.write(temporary, updated);
            if (!Arrays.equals(updated, Files.readAllBytes(temporary))) {
                throw new IOException("Ошибка проверки записанного файла.");
            }
            // No REPLACE_EXISTING. A failed write never leaves a partial JAR in the destination.
            return Files.move(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void showWindow() {
        JOptionPane.showMessageDialog(null,
            "Закройте Minecraft. Выберите исходный JAR Sigmarix Quests 0.28.4-SNAPSHOT,\n"
            + "затем отдельную папку для результата. Полная сборка останется полной,\n"
            + "клиентская — клиентской. Установщик не меняет исходный файл.",
            TITLE, JOptionPane.INFORMATION_MESSAGE);
        JFileChooser file = new JFileChooser();
        file.setDialogTitle("Исходный JAR версии 0.28.4-SNAPSHOT");
        file.setFileFilter(new FileNameExtensionFilter("Мод Minecraft (*.jar)", "jar"));
        if (file.showOpenDialog(null) != JFileChooser.APPROVE_OPTION) return;
        JFileChooser dir = new JFileChooser();
        dir.setDialogTitle("Выберите отдельную папку для обновлённого JAR");
        dir.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (dir.showDialog(null, "Сохранить в папку") != JFileChooser.APPROVE_OPTION) return;
        try {
            Path result = install(file.getSelectedFile().toPath(), dir.getSelectedFile().toPath());
            JOptionPane.showMessageDialog(null, "Обновление готово. SHA-256 проверен.\n" + result
                + "\n\n" + INSTRUCTIONS, TITLE, JOptionPane.INFORMATION_MESSAGE);
        } catch (IOException | RuntimeException error) {
            JOptionPane.showMessageDialog(null, error.toString(), TITLE, JOptionPane.ERROR_MESSAGE);
        }
    }

    public static void main(String[] args) {
        if (args.length == 0 && !GraphicsEnvironment.isHeadless()) {
            SwingUtilities.invokeLater(QuestClientUpdate::showWindow);
        } else if (args.length == 2) {
            try {
                System.out.println(install(Paths.get(args[0]), Paths.get(args[1])));
                System.out.println(INSTRUCTIONS);
            } catch (IOException | RuntimeException error) {
                System.err.println(error);
                System.exit(1);
            }
        } else {
            System.err.println(USAGE);
            System.exit(2);
        }
    }
}
