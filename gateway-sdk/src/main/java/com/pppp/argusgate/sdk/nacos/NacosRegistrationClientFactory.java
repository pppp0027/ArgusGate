package com.pppp.argusgate.sdk.nacos;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.naming.NamingService;
import com.pppp.argusgate.sdk.config.ArgusGateSdkProperties;
import com.pppp.argusgate.sdk.registration.RegistrationClient;
import com.pppp.argusgate.sdk.registration.RegistrationClientFactory;

import java.util.Properties;

/** Creates the only naming client after Ready; Nacos types stay within this infrastructure package. */
public final class NacosRegistrationClientFactory implements RegistrationClientFactory {
    @FunctionalInterface
    interface NamingServiceFactory {
        NamingService create(Properties properties) throws Exception;
    }

    private final Properties connection = new Properties();
    private final NamingServiceFactory factory;

    public NacosRegistrationClientFactory(ArgusGateSdkProperties properties) {
        this(properties, NacosFactory::createNamingService);
    }

    NacosRegistrationClientFactory(ArgusGateSdkProperties properties, NamingServiceFactory factory) {
        var nacos = properties.getNacos();
        put("serverAddr", nacos.getServerAddr());
        put("namespace", nacos.getNamespace());
        put("username", nacos.getUsername());
        put("password", nacos.getPassword());
        this.factory = factory;
    }

    private void put(String key, String value) {
        if (value != null) {
            connection.setProperty(key, value);
        }
    }

    @Override
    public RegistrationClient create() throws Exception {
        Properties copy = new Properties();
        copy.putAll(connection);
        return new NacosRegistrationClient(factory.create(copy));
    }
}
