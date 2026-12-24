package me.gm.cleaner.runtime.mediaprovider.hook.media;

import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;

import org.junit.Test;

import java.io.File;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

public class MediaOpenContractTest {
    private static class Standard {
        private ParcelFileDescriptor openFileAndEnforcePathPermissionsHelper(
                Uri uri, int match, String mode, CancellationSignal signal) { return null; }
        private ParcelFileDescriptor openFileAndEnforcePathPermissionsHelper(
                Uri uri, int match, String mode, CancellationSignal signal, Bundle opts) { return null; }
        private void checkAccess(Uri uri, Bundle extras, File file, boolean write) {}
    }

    private static class WrongReturn {
        private int openFileAndEnforcePathPermissionsHelper(
                Uri uri, int match, String mode, CancellationSignal signal, Bundle opts) { return 0; }
        private void checkAccess(Uri uri, Bundle extras, File file, boolean write) {}
    }

    private static class UnknownAccess {
        private ParcelFileDescriptor openFileAndEnforcePathPermissionsHelper(
                Uri uri, int match, String mode, CancellationSignal signal, Bundle opts) { return null; }
        private void checkAccess(Uri uri, Bundle extras, File file, int flags) {}
    }

    @Test public void resolvesConfirmedPairs() throws Exception {
        assertEquals(4, new MediaOpenHook.Contract(Standard.class, 30).open.getParameterCount());
        for (int sdk = 31; sdk <= 36; sdk++) {
            MediaOpenHook.Contract contract = new MediaOpenHook.Contract(Standard.class, sdk);
            assertEquals(5, contract.open.getParameterCount());
            assertEquals(void.class, contract.access.getReturnType());
        }
    }

    @Test public void rejectsPartialOrIncompatiblePairs() {
        for (Class<?> type : new Class<?>[]{WrongReturn.class, UnknownAccess.class, Object.class}) {
            assertThrows(NoSuchMethodException.class, () -> new MediaOpenHook.Contract(type, 35));
        }
    }
}
