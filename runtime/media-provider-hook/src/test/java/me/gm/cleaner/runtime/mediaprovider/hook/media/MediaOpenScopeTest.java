package me.gm.cleaner.runtime.mediaprovider.hook.media;

import org.junit.Test;

import java.io.FileNotFoundException;
import java.util.concurrent.FutureTask;

import static org.junit.Assert.*;

public class MediaOpenScopeTest {
    private final MediaOpenScope scope = new MediaOpenScope();
    private final Object provider = new Object();
    private final Object uri = new String("content://media/item");
    private final int uid = 10234;

    private boolean matches() {
        return scope.matches(provider, uri, uid, true, true);
    }

    @Test public void bothModeAndSystemWriteFlagAreRequired() {
        for (String mode : new String[]{"w", "wt", "wa", "rw", "rwt"}) {
            scope.enter(mode, provider, uri, uid, mode);
            assertTrue(mode, matches());
            assertFalse(scope.matches(provider, uri, uid, false, true));
            scope.leave(mode);
            assertFalse(matches());
        }
        for (String mode : new String[]{"r", "unknown", "", null}) {
            scope.enter(this, provider, uri, uid, mode);
            assertFalse(matches());
            scope.leave(this);
        }
    }

    @Test public void unrelatedAccessOrCleanupDoesNotInheritWrite() {
        assertFalse(matches());
        scope.enter(this, provider, uri, uid, "rw");
        assertFalse(scope.matches(new Object(), uri, uid, true, true));
        assertFalse(scope.matches(provider, new String(uri.toString()), uid, true, true));
        assertFalse(scope.matches(provider, uri, uid + 1, true, true));
        assertFalse(scope.matches(provider, uri, uid, true, false));
        scope.leave(this);
        assertFalse(matches());
    }

    @Test public void nestedReadMasksWriteAndExceptionRestoresOuterFrame() {
        Object child = new Object();
        scope.enter(this, provider, uri, uid, "wt");
        try {
            scope.enter(child, provider, uri, uid, "r");
            try {
                assertFalse(matches());
                throw new FileNotFoundException("host");
            } finally {
                scope.leave(child);
            }
        } catch (FileNotFoundException expected) {
            assertTrue(matches());
        } finally {
            scope.leave(this);
        }
        assertFalse(matches());
    }

    @Test public void nestedWriteDoesNotGrantWriteScopeToOuterRead() {
        Object child = new Object();
        scope.enter(this, provider, uri, uid, "r");
        scope.enter(child, provider, uri, uid, "wa");
        assertTrue(matches());
        scope.leave(child);
        assertFalse(matches());
        scope.leave(this);
    }

    @Test public void mismatchedExitClearsStaleFrames() {
        scope.enter(this, provider, uri, uid, "rw");
        scope.enter(new Object(), provider, uri, uid, "rw");
        scope.leave(this);
        assertFalse(matches());
    }

    @Test public void concurrentThreadsHaveIndependentStacks() throws Exception {
        scope.enter(this, provider, uri, uid, "rw");
        FutureTask<Boolean> task = new FutureTask<>(() -> {
            assertFalse(matches());
            scope.enter(this, provider, uri, uid, "wt");
            assertTrue(matches());
            scope.leave(this);
            return matches();
        });
        new Thread(task).start();
        assertFalse(task.get());
        assertTrue(matches());
        scope.leave(this);
    }
}
