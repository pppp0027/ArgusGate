package com.pppp.argusgate.demo.echo;

import com.pppp.argusgate.sdk.annotation.ArgusGateService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@ArgusGateService(service = "${argusgate.demo.http.service-name:demo-provider}",
        port = "${argusgate.demo.http.port:}",
        version = "${DEMO_SERVICE_VERSION:v1}")
@RestController
public class EchoController {

    @RequestMapping(path = {"/echo", "/echo/**"},
            method = {RequestMethod.GET, RequestMethod.POST},
            produces = MediaType.APPLICATION_JSON_VALUE)
    public EchoResponse echo(HttpServletRequest request, @RequestBody(required = false) String body) {
        return new EchoResponse(
                request.getMethod(),
                request.getRequestURI(),
                request.getParameterMap(),
                body == null ? "" : body,
                request.getHeader("X-Trace-Id"),
                request.getHeader("X-Forwarded-For"),
                request.getHeader("X-Gateway-Api-Key-Id"),
                request.getHeader("X-Gateway-Owner"));
    }

    public record EchoResponse(String method, String path, Map<String, String[]> query,
                               String body, String traceId, String forwardedFor, String apiKeyId, String owner) {
    }
}
