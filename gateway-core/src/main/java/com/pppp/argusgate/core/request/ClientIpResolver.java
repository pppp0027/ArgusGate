package com.pppp.argusgate.core.request;

import java.util.List;
import java.util.Map;

import io.netty.util.NetUtil;

/** Trust starts at the socket. Only literal addresses are parsed on the event loop. */
public final class ClientIpResolver {
    private final List<Network> proxies;

    public ClientIpResolver(List<String> trustedProxies) {
        proxies = trustedProxies.stream().map(Network::parse).toList();
    }

    public String resolve(String peer, Map<String, List<String>> headers) {
        if (proxies.isEmpty() || !trusted(literal(peer))) {
            return peer;
        }
        List<String> fields = headers.getOrDefault("X-Forwarded-For", List.of());
        for (int field = fields.size() - 1; field >= 0; field--) {
            String[] hops = fields.get(field).split(",", -1);
            for (int i = hops.length - 1; i >= 0; i--) {
                byte[] hop = literal(hops[i].trim());
                if (hop == null) {
                    return peer;
                }
                if (!trusted(hop)) {
                    return NetUtil.bytesToIpAddress(hop);
                }
            }
        }
        var real = headers.getOrDefault("X-Real-IP", List.of());
        byte[] address = real.size() == 1 ? literal(real.get(0).trim()) : null;
        return address == null || trusted(address) ? peer : NetUtil.bytesToIpAddress(address);
    }

    private boolean trusted(byte[] address) {
        return address != null && proxies.stream().anyMatch(network -> network.contains(address));
    }

    private static byte[] literal(String value) {
        if (value.indexOf('%') >= 0 || value.startsWith("[")) {
            return null;
        }
        return NetUtil.createByteArrayFromIpAddressString(value);
    }

    private record Network(byte[] address, int prefix) {
        static Network parse(String value) {
            String[] parts = value.trim().split("/", -1);
            byte[] address = literal(parts[0]);
            if (address == null || parts.length > 2) {
                throw new IllegalArgumentException("trusted-proxies requires literal addresses or CIDRs");
            }
            int prefix = parts.length == 1 ? address.length * 8 : Integer.parseInt(parts[1]);
            if (prefix < 0 || prefix > address.length * 8) {
                throw new IllegalArgumentException("invalid trusted-proxies prefix length");
            }
            return new Network(address, prefix);
        }

        boolean contains(byte[] candidate) {
            if (address.length != candidate.length) {
                return false;
            }
            for (int i = 0; i < prefix; i += 8) {
                int mask = 0xff << Math.max(0, i + 8 - prefix);
                if ((address[i / 8] & mask) != (candidate[i / 8] & mask)) {
                    return false;
                }
            }
            return true;
        }
    }
}
