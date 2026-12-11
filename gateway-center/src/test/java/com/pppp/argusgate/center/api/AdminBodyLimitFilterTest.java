package com.pppp.argusgate.center.api;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class AdminBodyLimitFilterTest {

    private final AdminBodyLimitFilter filter =
            new AdminBodyLimitFilter(new CenterJson(new ObjectMapper()));

    @Test
    void rejectsChunkedBodyWithoutContentLength() throws Exception {
        byte[] oversized = new byte[AdminBodyLimitFilter.MAX_BODY_BYTES + 1];
        MockHttpServletRequest request = requestWith(oversized);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean invoked = new AtomicBoolean();

        filter.doFilter(request, response, (req, res) -> invoked.set(true));

        assertThat(invoked).isFalse();
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("PAYLOAD_TOO_LARGE");
    }

    @Test
    void replaysAcceptedBody() throws Exception {
        byte[] body = "{\"changeReason\":\"a\"}".getBytes(StandardCharsets.UTF_8);
        MockHttpServletRequest request = requestWith(body);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<byte[]> observed = new AtomicReference<>();

        filter.doFilter(request, response, (req, res) -> observed.set(req.getInputStream().readAllBytes()));

        assertThat(observed.get()).isEqualTo(body);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    private static MockHttpServletRequest requestWith(byte[] body) {
        return new MockHttpServletRequest("POST", "/api/v1/config-versions") {
            @Override
            public long getContentLengthLong() {
                return -1;
            }

            @Override
            public ServletInputStream getInputStream() {
                ByteArrayInputStream input = new ByteArrayInputStream(body);
                return new ServletInputStream() {
                    @Override
                    public boolean isFinished() {
                        return input.available() == 0;
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setReadListener(ReadListener listener) {
                    }

                    @Override
                    public int read() {
                        return input.read();
                    }

                    @Override
                    public int read(byte[] target, int offset, int length) {
                        return input.read(target, offset, length);
                    }
                };
            }
        };
    }
}
