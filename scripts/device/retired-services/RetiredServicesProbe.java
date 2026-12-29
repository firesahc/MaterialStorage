import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;

import me.gm.cleaner.core.common.MigrationResult;
import me.gm.cleaner.core.common.RuntimeLibUtils;
import me.gm.cleaner.model.FileModel;
import me.gm.cleaner.model.ParceledListSlice;
import me.gm.cleaner.runtime.server.CleanerService;

public final class RetiredServicesProbe {
    private static void check(boolean passed, String reason) {
        if (!passed) throw new AssertionError(reason);
    }

    private static void checkSlot(IBinder stub, int slot, Path... paths) throws Exception {
        Parcel request = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            request.writeInterfaceToken("me.gm.cleaner.server.ICleanerService");
            for (Path path : paths) request.writeString(path == null ? null : path.toString());
            if (slot == 39) request.writeInt(0); // copy = false
            boolean retired = slot == 23 || slot == 24;
            try {
                check(stub.transact(IBinder.FIRST_CALL_TRANSACTION + slot, request, reply, 0),
                        "unhandled slot " + slot);
                reply.readException();
            } catch (UnsupportedOperationException expected) {
                if (!retired) throw expected;
                System.out.println(slot + " UnsupportedOperationException");
                return;
            }
            check(!retired, "retired factory still exposed: " + slot);
            if (slot == 25) {
                check(reply.readInt() == 1, "missing FileModel");
                FileModel file = FileModel.CREATOR.createFromParcel(reply);
                check(file.isFile && !file.isDirectory && file.path.equals(paths[0].toString()), "file");
            } else if (slot == 26) {
                check(reply.readInt() == 1, "missing directory listing");
                ParceledListSlice<?> slice = ParceledListSlice.CREATOR.createFromParcel(reply);
                FileModel entry = new FileModel(paths[0].resolve("source"));
                check(slice.isComplete() && slice.getList().equals(Collections.singletonList(entry)), "list");
            } else {
                check(reply.readInt() == (slot == 39 ? MigrationResult.MOVED_ALTERNATE : 1),
                        "unexpected result for " + slot);
            }
            check(reply.dataAvail() == 0, "unexpected trailing data for " + slot);
            System.out.println(slot + " OK");
        } finally {
            reply.recycle();
            request.recycle();
        }
    }

    private static void verify(Path root) throws Exception {
        check(Process.myUid() == 2000 && root.toString().matches("/data/local/tmp/mc-retired-[a-f0-9]{24}")
                && root.equals(root.toRealPath()), "unexpected uid or test root");
        RuntimeLibUtils.loadLibrary(root.resolve("app.apk").toString(), "storage");
        IBinder stub = new CleanerService(null, Process.myUid());
        checkSlot(stub, 23);
        checkSlot(stub, 24);
        Path dir = Files.createDirectory(root.resolve("picker"));
        Path source = dir.resolve("source"), moved = dir.resolve("moved");
        Path copy = dir.resolve("copy"), target = dir.resolve("target");
        byte[] content = {1, 2, 3};
        try {
            Files.write(source, content);
            checkSlot(stub, 25, source);
            checkSlot(stub, 26, dir);
            checkSlot(stub, 27, source, moved);
            check(Files.notExists(source) && Arrays.equals(content, Files.readAllBytes(moved)), "move");
            checkSlot(stub, 28, moved, copy);
            check(Arrays.equals(content, Files.readAllBytes(moved)) &&
                    Arrays.equals(content, Files.readAllBytes(copy)), "copy");
            checkSlot(stub, 39, source, copy, target);
            check(Files.notExists(copy) && Arrays.equals(content, Files.readAllBytes(target)), "alternate");
        } finally {
            for (Path path : new Path[]{source, moved, copy, target, dir}) Files.deleteIfExists(path);
        }
    }

    public static void main(String[] args) {
        try {
            verify(Paths.get(args[0]));
            System.out.println("STUB_OK");
        } catch (Throwable error) {
            error.printStackTrace();
            System.exit(1);
        }
    }
}
