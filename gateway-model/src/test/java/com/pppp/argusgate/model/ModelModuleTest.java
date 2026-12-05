package com.pppp.argusgate.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertSame;

class ModelModuleTest {

    @Test
    void moduleClassLoads() {
        Class<?> moduleClass = assertDoesNotThrow(
                () -> Class.forName("com.pppp.argusgate.model.ModelModule"));
        assertSame(ModelModule.class, moduleClass);
    }
}
