package com.pppp.argusgate.core;

import com.pppp.argusgate.core.config.GatewayConfigStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "argusgate.server.port=0",
        "argusgate.api-keys[0].key-id=local-demo",
        "argusgate.api-keys[0].owner=local",
        "argusgate.api-keys[0].key-hash=84a3441a2ab0ae44267ee4a2d80df899b645f71fec8b5d50547946fa820946cc",
        "argusgate.api-keys[0].status=ACTIVE",
        "argusgate.api-keys[0].allowed-routes[0]=demo-http"
})
class ArgusGateCoreApplicationTest {

    @Autowired
    private ApplicationContext context;

    @Test
    void contextLoads() {
        assertThat(context.getBean(ArgusGateCoreApplication.class)).isNotNull();
        var snapshot = context.getBean(GatewayConfigStore.class).current();
        assertThat(snapshot.version()).isEqualTo(1);
        assertThat(snapshot.loadedAt()).isNotNull();
        assertThat(snapshot.routeCount()).isEqualTo(1);
        assertThat(snapshot.keyCount()).isEqualTo(1);
        assertThat(snapshot.routes().match("GET", "/api/demo/echo").route().routeId()).isEqualTo("demo-http");
    }
}
