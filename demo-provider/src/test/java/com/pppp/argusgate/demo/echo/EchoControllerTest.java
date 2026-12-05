package com.pppp.argusgate.demo.echo;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(EchoController.class)
class EchoControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void echoesGetPathMultiValueQueryAndForwardedHeaders() throws Exception {
        mockMvc.perform(get("/echo/hello")
                        .queryParam("name", "argus", "gate")
                        .queryParam("message", "你好 gateway")
                        .header("X-Trace-Id", "trace-002")
                        .header("X-Forwarded-For", "192.0.2.1, 198.51.100.2"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.method").value("GET"))
                .andExpect(jsonPath("$.path").value("/echo/hello"))
                .andExpect(jsonPath("$.query.name[0]").value("argus"))
                .andExpect(jsonPath("$.query.name[1]").value("gate"))
                .andExpect(jsonPath("$.query.message[0]").value("你好 gateway"))
                .andExpect(jsonPath("$.body").value(""))
                .andExpect(jsonPath("$.traceId").value("trace-002"))
                .andExpect(jsonPath("$.forwardedFor").value("192.0.2.1, 198.51.100.2"));
    }

    @Test
    void echoesGatewayIdentityWithoutEchoingCredentialHeader() throws Exception {
        mockMvc.perform(get("/echo").header("X-Gateway-Api-Key-Id", "test-id")
                        .header("X-Gateway-Owner", "test-owner").header("X-API-Key", "test-only-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.apiKeyId").value("test-id"))
                .andExpect(jsonPath("$.owner").value("test-owner"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("test-only-secret"))));
    }

    @Test
    void echoesPostJsonBodyWithoutReformatting() throws Exception {
        String body = "{\n  \"message\": \"你好\", \"count\": 2\n}";

        mockMvc.perform(post("/echo")
                        .queryParam("tag", "first", "second")
                        .contentType(MediaType.APPLICATION_JSON)
                        .characterEncoding("UTF-8")
                        .content(body)
                        .header("X-Trace-Id", "post-trace")
                        .header("X-Forwarded-For", "203.0.113.3"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.method").value("POST"))
                .andExpect(jsonPath("$.path").value("/echo"))
                .andExpect(jsonPath("$.query.tag[0]").value("first"))
                .andExpect(jsonPath("$.query.tag[1]").value("second"))
                .andExpect(jsonPath("$.body").value(body))
                .andExpect(jsonPath("$.traceId").value("post-trace"))
                .andExpect(jsonPath("$.forwardedFor").value("203.0.113.3"));
    }

    @Test
    void acceptsGetAtEchoRootWithoutBodyOrHeaders() throws Exception {
        mockMvc.perform(get("/echo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.method").value("GET"))
                .andExpect(jsonPath("$.path").value("/echo"))
                .andExpect(jsonPath("$.query").isEmpty())
                .andExpect(jsonPath("$.body").value(""))
                .andExpect(jsonPath("$.traceId").value(nullValue()))
                .andExpect(jsonPath("$.forwardedFor").value(nullValue()));
    }

    @Test
    void acceptsPostAtNestedPathWithoutBodyOrHeaders() throws Exception {
        mockMvc.perform(post("/echo/hello/world"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.method").value("POST"))
                .andExpect(jsonPath("$.path").value("/echo/hello/world"))
                .andExpect(jsonPath("$.query").isEmpty())
                .andExpect(jsonPath("$.body").value(""))
                .andExpect(jsonPath("$.traceId").value(nullValue()))
                .andExpect(jsonPath("$.forwardedFor").value(nullValue()));
    }
}
