package me.gm.cleaner.test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** 在本地目录模拟文件可见性，无需 adb 或挂载权限。 */
public final class MountCaseTest {
    private static final String ID = "0123456789abcdef0123456789abcdef";
    private static final String MARKER = "mc-" + ID + ".txt";
    private static final String WRITE = "mc-write-" + ID + ".txt";

    private static void rejects(Path root, String mode) throws Exception {
        try {
            new MountCase(mode, ID).exercise(root);
            throw new AssertionError("不应通过 " + mode);
        } catch (IOException expected) {
            // 由相邻的正例检验夹具可用。
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory(Paths.get(args[0]), "fixture-");
        Path visible = root.resolve("Visible"), backing = root.resolve("Backing");
        new MountCase("Seed", ID).exercise(root);
        rejects(root, "Seed");
        rejects(root, "Verify");
        Files.move(visible.resolve(MARKER), root.resolve("original"));
        Files.copy(backing.resolve(MARKER), visible.resolve(MARKER));
        Files.move(visible.resolve("Keep/" + MARKER), root.resolve("original-keep"));
        Files.copy(backing.resolve("Keep/" + MARKER), visible.resolve("Keep/" + MARKER));
        rejects(root, "Verify");
        Files.delete(visible.resolve("Keep/" + MARKER));
        Files.move(root.resolve("original-keep"), visible.resolve("Keep/" + MARKER));
        new MountCase("Verify", ID).exercise(root);
        // 普通复制无法将写入传到 Backing，必须失败。
        rejects(root, "Write");
        Files.delete(visible.resolve(MARKER));
        Files.move(root.resolve("original"), visible.resolve(MARKER));
        Files.copy(visible.resolve(WRITE), backing.resolve(WRITE));
        rejects(root, "Audit");
        Files.delete(visible.resolve(WRITE));
        new MountCase("Audit", ID).exercise(root);
        Files.copy(visible.resolve("Keep/" + WRITE), backing.resolve("Keep/" + WRITE));
        rejects(root, "Audit");
    }
}
