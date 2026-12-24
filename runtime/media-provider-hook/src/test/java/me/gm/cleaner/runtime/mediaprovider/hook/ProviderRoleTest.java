package me.gm.cleaner.runtime.mediaprovider.hook;

import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class ProviderRoleTest {
    @Test public void onlyDeclaredHostRequiresBootstrap() {
        assertEquals(ProviderRole.HOST, ProviderRole.resolve("media:host", "media:host"));
        assertEquals(ProviderRole.AUXILIARY, ProviderRole.resolve("media", "media:PhotoPicker"));
        assertEquals(ProviderRole.UNKNOWN, ProviderRole.resolve(null, "media"));
        assertEquals(ProviderRole.UNKNOWN, ProviderRole.resolve("media", null));
    }
}
