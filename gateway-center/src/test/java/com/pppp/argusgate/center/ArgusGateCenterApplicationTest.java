package com.pppp.argusgate.center;

import com.pppp.argusgate.center.testing.CenterTestConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(CenterTestConfiguration.class)
class ArgusGateCenterApplicationTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void contextLoads() {
        assertThat(context.getBean(ArgusGateCenterApplication.class)).isNotNull();
    }
}
