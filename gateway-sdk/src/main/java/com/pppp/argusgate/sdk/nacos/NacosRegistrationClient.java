package com.pppp.argusgate.sdk.nacos;

import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.pppp.argusgate.sdk.registration.RegistrationClient;
import com.pppp.argusgate.sdk.registration.ServiceEndpoint;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;

/** Converts endpoint batches to Nacos calls and isolates failures while removing individual instances. */
public final class NacosRegistrationClient implements RegistrationClient {
    private static final Logger log = LoggerFactory.getLogger(NacosRegistrationClient.class);
    private final NamingService naming;

    public NacosRegistrationClient(NamingService naming) {
        this.naming = naming;
    }

    @Override
    public void register(List<ServiceEndpoint> endpoints) throws Exception {
        ServiceEndpoint first = endpoints.get(0);
        naming.batchRegisterInstance(first.service(), first.group(), endpoints.stream()
                .map(NacosRegistrationClient::instance).toList());
    }

    @Override
    public void deregister(List<ServiceEndpoint> endpoints) {
        for (int index = endpoints.size() - 1; index >= 0; index--) {
            ServiceEndpoint endpoint = endpoints.get(index);
            try {
                // Nacos 3.3.0 handles BatchInstanceRedoData here, retaining the other ports.
                naming.deregisterInstance(endpoint.service(), endpoint.group(), instance(endpoint));
                log.info("ArgusGate SDK deregistered service={} protocol={} port={}",
                        endpoint.service(), endpoint.protocol(), endpoint.port());
            } catch (Exception ignored) {
                log.warn("ArgusGate SDK deregistration failed service={} protocol={} port={}",
                        endpoint.service(), endpoint.protocol(), endpoint.port());
            }
        }
    }

    @Override
    public void close() throws Exception {
        naming.shutDown();
    }

    private static Instance instance(ServiceEndpoint endpoint) {
        Instance instance = new Instance();
        instance.setIp(endpoint.ip());
        instance.setPort(endpoint.port());
        instance.setWeight(endpoint.weight());
        instance.setEphemeral(true);
        instance.setEnabled(true);
        instance.setHealthy(true);
        instance.setMetadata(new LinkedHashMap<>(endpoint.metadata()));
        return instance;
    }
}
