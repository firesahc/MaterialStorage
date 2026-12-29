import android.os.Process;

import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

import me.gm.cleaner.core.common.RuntimeFileUtils;
import me.gm.cleaner.core.common.RuntimeLibUtils;
import static me.gm.cleaner.core.common.MigrationResult.*;

public final class MigrationProbe {
    private static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
    }

    private static int migrate(Path from, Path other, Path to, boolean copy) {
        return RuntimeFileUtils.INSTANCE.migrate(from.toString(),
                other == null ? null : other.toString(), to.toString(), copy);
    }

    private static void refused(int result, String name) {
        check(result == FAILED || result == CONFLICT, name + " returned " + result);
    }

    private static void contents(Path path, byte[] expected) throws Exception {
        check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                && Arrays.equals(expected, Files.readAllBytes(path)), "bad contents " + path);
    }

    private static void absent(Path path) {
        check(Files.notExists(path, LinkOption.NOFOLLOW_LINKS), "unexpected entry " + path);
    }

    private static void files(Path a, Path b, Path dst) throws Exception {
        byte[] one = {1, 2, 3};
        byte[] two = {4, 5, 6};
        refused(migrate(a, null, dst, false), "missing");
        absent(dst);
        Files.write(a, one);
        refused(RuntimeFileUtils.INSTANCE.migrate(a + String.valueOf((char) 0) + "extra",
                null, dst.toString(), false), "embedded NUL");
        refused(RuntimeFileUtils.INSTANCE.migrate(a.toString(), null,
                dst.toString() + (char) 0xd800, false), "unpaired surrogate");
        contents(a, one);
        absent(dst);
        refused(migrate(a, null, a, false), "same path");
        Files.write(b, two);
        check(migrate(a, b, dst, false) == CONFLICT, "two sources");
        contents(a, one);
        contents(b, two);
        absent(dst);
        check(migrate(a, null, b, false) == CONFLICT, "existing target");
        check(!RuntimeFileUtils.INSTANCE.move(a, b), "legacy move conflict");
        check(!RuntimeFileUtils.INSTANCE.copy(a, b), "legacy copy conflict");
        contents(a, one);
        contents(b, two);
        Files.delete(a);
        check(migrate(a, b, dst, false) == MOVED_ALTERNATE, "alternate source");
        absent(b);
        contents(dst, two);
        refused(migrate(a, b, dst, false), "repeat");
        contents(dst, two);
        Files.delete(dst);
        Files.write(a, one);
        Files.createSymbolicLink(b, a);
        refused(migrate(b, null, dst, false), "symbolic source");
        refused(migrate(a, null, b, false), "symbolic target");
        absent(dst);
        check(Files.isSymbolicLink(b), "replaced link");
        contents(a, one);
        Files.delete(b);
        boolean linked = false;
        try {
            Files.createLink(b, a);
            linked = true;
        } catch (AccessDeniedException denied) {
            System.out.println("SKIP hard link: shell access denied; checking identical path alias");
        }
        check(migrate(a, linked ? b : a, dst, false) == MOVED, "same source object");
        absent(a);
        if (linked) check(Files.isSameFile(b, dst), "changed hard link identity");
        contents(dst, one);
        check(migrate(dst, null, a, true) == COPIED, "explicit copy");
        contents(dst, one);
        contents(a, one);
        check(!Files.isSameFile(a, dst), "copy did not create an independent file");
        System.out.println("files OK");
    }

    private static void directory(Path source, Path target) throws Exception {
        byte[] data = {7, 8};
        Path child = source.resolve("entry");
        Files.createDirectory(source);
        Files.write(child, data);
        Files.createSymbolicLink(target, source);
        refused(migrate(child, null, target.resolve("new"), false), "linked parent");
        absent(source.resolve("new"));
        contents(child, data);
        Files.delete(target);
        refused(migrate(source, null, source.resolve("nested/destination"), false), "descendant");
        absent(source.resolve("nested"));
        refused(migrate(child, null, source, false), "ancestor");
        contents(child, data);
        check(migrate(source, null, target, false) == MOVED, "move directory");
        absent(source);
        contents(target.resolve("entry"), data);
        Files.createSymbolicLink(target.resolve("link"), target.resolve("entry"));
        check(migrate(target, null, source, true) == PARTIAL, "unsupported child must report partial");
        contents(target.resolve("entry"), data);
        check(Files.isSymbolicLink(target.resolve("link")), "source link lost");
        absent(source.resolve("link"));
        System.out.println("directory and partial copy OK");
    }

    private static FutureTask<Integer> contender(Path source, Path target, CountDownLatch start) {
        FutureTask<Integer> task = new FutureTask<>(() -> {
            start.await();
            return migrate(source, null, target, false);
        });
        new Thread(task).start();
        return task;
    }

    private static void race(Path a, Path b, Path dst) throws Exception {
        for (int i = 0; i < 32; i++) {
            byte[] left = {1, (byte) i};
            byte[] right = {2, (byte) i};
            Files.write(a, left);
            Files.write(b, right);
            CountDownLatch start = new CountDownLatch(1);
            FutureTask<Integer> x = contender(a, dst, start);
            FutureTask<Integer> y = contender(b, dst, start);
            start.countDown();
            int first = x.get();
            int second = y.get();
            boolean won = first == MOVED;
            check(won != (second == MOVED), "expected one winner: " + first + "," + second);
            check((won ? second : first) == CONFLICT, "race");
            Path loser = won ? b : a;
            absent(won ? a : b);
            contents(dst, won ? left : right);
            contents(loser, won ? right : left);
            Files.delete(loser);
            Files.delete(dst);
        }
        System.out.println("no-replace races OK x32");
    }

    // Opt-in: test the actual emulated volume, keeping all fixtures inside new private names.
    private static void volume(Path root) throws Exception {
        Path external = Paths.get("/storage/emulated/0/Download").resolve("." + root.getFileName());
        Path a = external.resolve("a.bin");
        Path b = external.resolve("b.bin");
        Path local = root.resolve("cross.bin");
        byte[] data = {11, 12};
        Files.createDirectory(external);
        try {
            Files.write(local, data);
            int cross = migrate(local, null, a, false);
            check(cross == RETAINED, "cross-volume result " + cross);
            contents(local, data);
            contents(a, data);

            int result = migrate(a, null, b, false);
            System.out.println("cross=" + cross + " FUSE=" + result);
            if (result == RETAINED) {
                contents(a, data);
                contents(b, data);
                check(migrate(a, null, b, false) == CONFLICT, "FUSE duplicate");
            } else {
                check(result == MOVED, "FUSE result " + result);
                absent(a);
                contents(b, data);
            }
        } finally {
            Files.deleteIfExists(local);
            Files.deleteIfExists(a);
            Files.deleteIfExists(b);
            Files.delete(external);
        }
    }

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(args[0]);
        check(Process.myUid() == 2000 && args[0].matches("/data/local/tmp/mc-migration-[a-f0-9]{24}")
                && root.equals(root.toRealPath()), "unexpected workspace or uid");
        RuntimeLibUtils.loadLibrary(root.resolve("app.apk").toString(), "storage");
        Path a = root.resolve("来源 甲📁");
        Path b = root.resolve("来源 乙");
        Path dst = root.resolve("目标");
        Path dir = root.resolve("dir");
        Path moved = root.resolve("moved");
        try {
            files(a, b, dst);
            Files.delete(a);
            Files.deleteIfExists(b);
            Files.delete(dst);
            directory(dir, moved);
            race(a, b, dst);
            if (args.length == 2 && args[1].equals("volume")) {
                for (int i = 0; i < 60; i++) volume(root);
                System.out.println("volume OK x60");
            }
        } finally {
            // 仅删除探针自建白名单内的文件，以及空目录。
            for (Path p : new Path[]{a, b, dst}) Files.deleteIfExists(p);
            for (Path p : new Path[]{dir, moved}) {
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    for (String leaf : new String[]{"entry", "link", "nested", "new"}) {
                        Files.deleteIfExists(p.resolve(leaf));
                    }
                }
                Files.deleteIfExists(p);
            }
        }
        System.out.println("MIGRATION_OK");
    }
}
