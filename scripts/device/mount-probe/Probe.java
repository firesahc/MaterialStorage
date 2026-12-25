package me.gm.cleaner.test;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;
import android.os.Environment;
import android.os.Process;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.StandardOpenOption;

/** 固定测试目录。仅接收模式与随机标识，不接受外部路径。 */
public final class Probe extends Instrumentation {
    private String mode, run;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        mode = args.getString("mode", "");
        run = args.getString("run", "");
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        result.putString("mode", mode);
        result.putString("run", run);
        result.putInt("uid", Process.myUid());
        result.putInt("pid", Process.myPid());
        int code = Activity.RESULT_CANCELED;
        MountCase test = new MountCase(mode, run);
        try {
            if (!run.matches("[a-f0-9]{32}") || !Environment.isExternalStorageManager())
                throw new IOException("需要有效的测试 ID 和所有文件访问权限");
            Path root = Environment.getExternalStorageDirectory().toPath().resolve("MCTest");
            result.putString("root", root.toString());
            test.exercise(root);
            result.putString("result", "completed");
            code = Activity.RESULT_OK;
        } catch (Exception error) {
            result.putString("result", "failed");
            result.putString("step", test.step);
            result.putString("error", error.toString());
        }
        finish(code, result);
    }

}

final class MountCase {
    private final String mode, run;
    String step = "identity";

    MountCase(String mode, String run) {
        this.mode = mode;
        this.run = run;
    }

    void exercise(Path root) throws IOException {
        boolean seed = mode.equals("Seed"), audit = mode.equals("Audit");
        if (!seed && !audit && !mode.equals("Verify") && !mode.equals("Write"))
            throw new IOException("未知模式");
        Path visible = root.resolve("Visible"), backing = root.resolve("Backing");
        Path keep = visible.resolve("Keep"), shadow = backing.resolve("Keep");
        for (Path dir : new Path[]{root, visible, backing, keep, shadow}) {
            step = "directory " + dir;
            if (seed && Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) Files.createDirectory(dir);
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("目录不可用");
        }
        String marker = "mc-" + run + ".txt", write = "mc-write-" + run + ".txt";
        if (seed) {
            create(visible.resolve(marker), "visible");
            create(backing.resolve(marker), "backing");
            create(keep.resolve(marker), "keep");
            create(shadow.resolve(marker), "shadow");
        }
        expect(visible.resolve(marker), seed || audit ? "visible" : "backing");
        expect(backing.resolve(marker), "backing");
        expect(keep.resolve(marker), "keep");
        expect(shadow.resolve(marker), "shadow");
        if (mode.equals("Write")) {
            create(visible.resolve(write), "mapped-write");
            create(keep.resolve(write), "keep-write");
            expect(visible.resolve(write), "mapped-write");
        }
        if (mode.equals("Write") || audit) {
            expect(backing.resolve(write), "mapped-write");
            expect(keep.resolve(write), "keep-write");
            absent(shadow.resolve(write));
            if (audit) absent(visible.resolve(write));
        }
    }

    private void create(Path path, String label) throws IOException {
        step = "create " + path;
        Files.write(path, (label + "-" + run).getBytes(StandardCharsets.UTF_8),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }

    private void expect(Path path, String label) throws IOException {
        step = "expect " + label + " at " + path;
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("缺少常规文件");
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            for (byte b : (label + "-" + run).getBytes(StandardCharsets.UTF_8))
                if (input.read() != (b & 255)) throw new IOException("标记不符");
            if (input.read() != -1) throw new IOException("标记长度不符");
        }
    }

    private void absent(Path path) throws IOException {
        step = "absent " + path;
        try {
            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            throw new IOException("非预期的写入落点");
        } catch (NoSuchFileException expected) {
            // 只有明确缺失才通过，权限和 I/O 失败不能被视作缺失。
        }
    }
}
