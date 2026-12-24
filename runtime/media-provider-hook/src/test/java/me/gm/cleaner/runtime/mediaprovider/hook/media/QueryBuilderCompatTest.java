package me.gm.cleaner.runtime.mediaprovider.hook.media;

import android.net.Uri;
import android.os.Bundle;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.Test;
import static org.junit.Assert.*;

public class QueryBuilderCompatTest {
    static class Old {
        private Object getQueryBuilder(int a, int b, Uri uri, Bundle args, Consumer<String> c) {
            return "old";
        }
    }
    static class New extends Old {
        boolean fail;
        private Object getQueryBuilder(int a, int b, Uri uri, Bundle args,
                                       Consumer<String> c, Optional<?> value) {
            if (fail) throw new IllegalStateException();
            return value;
        }
    }
    static class Unknown {
        private Object getQueryBuilder(int a, int b, Uri uri, Bundle args, Object c) {
            return null;
        }
    }

    private Object query(Object provider) throws Throwable {
        return QueryBuilderCompat.invoke(QueryBuilderCompat.resolve(provider.getClass()),
                provider, 0, 1, null, null, ignored -> {});
    }

    @Test public void exactSignatures() throws Throwable {
        assertEquals("old", query(new Old()));
        assertEquals(Optional.empty(), query(new New()));
        assertNull(QueryBuilderCompat.resolve(Unknown.class));
    }

    @Test public void providerFailureDoesNotRetryOldSignature() {
        New provider = new New();
        provider.fail = true;
        assertThrows(IllegalStateException.class, () -> query(provider));
    }
}
