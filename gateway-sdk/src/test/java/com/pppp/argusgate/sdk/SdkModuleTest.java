package com.pppp.argusgate.sdk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertSame;

class SdkModuleTest {

    @Test
    void moduleClassLoads() {
        Class<?> moduleClass = assertDoesNotThrow(
                () -> Class.forName("com.pppp.argusgate.sdk.SdkModule"));
        assertSame(SdkModule.class, moduleClass);
    }
}
