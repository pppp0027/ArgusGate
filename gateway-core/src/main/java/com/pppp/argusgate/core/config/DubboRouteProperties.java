package com.pppp.argusgate.core.config;

import java.util.List;

import com.pppp.argusgate.model.route.UpstreamTarget;

/** Binding for an allowlisted Dubbo method; absence of parameter-types differs from an empty list. */
public class DubboRouteProperties {
    private String service;
    private String interfaceName;
    private String method;
    private List<String> parameterTypes;
    private boolean parameterTypesPresent;
    private String group = "";
    private String version = "";
    private Boolean idempotent = false;

    public UpstreamTarget.Dubbo toTarget() {
        if (!parameterTypesPresent || parameterTypes == null) {
            throw new IllegalArgumentException("dubbo.parameter-types must be explicitly set to a string list");
        }
        if (idempotent == null) {
            throw new IllegalArgumentException("dubbo.idempotent must be a boolean");
        }
        return new UpstreamTarget.Dubbo(service, interfaceName, method, parameterTypes, group, version, idempotent);
    }

    public String getService() { return service; }
    public void setService(String service) { this.service = service; }
    public String getInterface() { return interfaceName; }
    public void setInterface(String interfaceName) { this.interfaceName = interfaceName; }
    public String getMethod() { return method; }
    public void setMethod(String method) { this.method = method; }
    public List<String> getParameterTypes() { return parameterTypes; }
    public void setParameterTypes(List<String> parameterTypes) {
        parameterTypesPresent = true;
        this.parameterTypes = parameterTypes;
    }
    public String getGroup() { return group; }
    public void setGroup(String group) { this.group = group; }
    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }
    public Boolean getIdempotent() { return idempotent; }
    public void setIdempotent(Boolean idempotent) { this.idempotent = idempotent; }
}
