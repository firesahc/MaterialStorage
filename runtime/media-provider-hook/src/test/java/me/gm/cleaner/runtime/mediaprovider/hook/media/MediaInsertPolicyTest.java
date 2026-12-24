package me.gm.cleaner.runtime.mediaprovider.hook.media;

import org.junit.Test;

import static org.junit.Assert.*;

public class MediaInsertPolicyTest {
    private static final String DIR = "/storage/emulated/10/Pictures/App";

    @Test public void onlyVerifiedInsertCanReturnNull() {
        String[] args = {"com.android.providers.media.util.SQLiteQueryBuilder",
                "com.android.providers.media.DatabaseHelper", "int", "android.net.Uri",
                "android.os.Bundle", "android.content.ContentValues", "int"};
        assertTrue(MediaInsertPolicy.knownSignature("android.net.Uri", args));
        assertFalse(MediaInsertPolicy.knownSignature("long", args));
        assertFalse(MediaInsertPolicy.knownSignature("android.net.Uri", new String[0]));
        args[4] = "java.lang.Object";
        assertFalse(MediaInsertPolicy.knownSignature("android.net.Uri", args));
    }

    @Test public void explicitDataKeepsFileButPredictedNamesOnlyGuardDirectory() {
        String file = DIR + "/photo.jpg";
        assertEquals(file, MediaInsertPolicy.target(file, false, null, false));
        for (String name : new String[]{"photo.jpg", "photo (1).jpg", ".pending-123-photo.jpg"}) {
            assertEquals(DIR, MediaInsertPolicy.target(DIR + "/" + name, true, "Pictures/App/", false));
            assertEquals(DIR, MediaInsertPolicy.target(DIR + "/" + name, true, "Pictures/App", false));
        }
    }

    @Test public void inferredDirectoryRequiresTrustedDefaultOrMatchingRelativePath() {
        String file = "/storage/ABCD-1234/Pictures/photo.jpg";
        assertEquals("/storage/ABCD-1234/Pictures", MediaInsertPolicy.target(file, true, null, true));
        assertNull(MediaInsertPolicy.target(file, true, null, false));
        assertNull(MediaInsertPolicy.target(file, true, "Download/", true));
        assertNull(MediaInsertPolicy.target(file, true, "/Pictures/", true));
    }

    @Test public void ambiguousOrNonStoragePathDoesNotAuthorizeDenial() {
        for (String path : new String[]{null, "", "Pictures/a", "/data/tmp", DIR + "/",
                DIR + "/../photo.jpg", DIR + "/./photo.jpg", DIR + "/.."}) {
            assertNull(MediaInsertPolicy.target(path, false, null, true));
            assertNull(MediaInsertPolicy.target(path, true, null, true));
        }
    }
}
