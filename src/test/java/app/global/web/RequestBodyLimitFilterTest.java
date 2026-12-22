package app.global.web;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Pins the request body limit for declared and streamed (chunked) bodies. */
class RequestBodyLimitFilterTest {

    private final RequestBodyLimitFilter filter = new RequestBodyLimitFilter(16);

    /** A declared length over the limit is refused with 413 before the chain runs. */
    @Test
    void declaredOversizeBodyIsRefused() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/app/users/signup");
        request.setContent(new byte[17]);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentAsString()).contains("\"statusCode\":413");
        assertThat(chain.getRequest()).isNull();
    }

    /** A body with no declared length is cut off while it is read. */
    @Test
    void streamedOversizeBodyFailsWhileReading() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/app/books/add") {
            @Override
            public long getContentLengthLong() {
                return -1; // chunked: no declared length
            }
        };
        request.setContent("x".repeat(40).getBytes(StandardCharsets.UTF_8));
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThatThrownBy(() -> chain.getRequest().getInputStream().readAllBytes())
                .isInstanceOf(RequestBodyTooLargeException.class);
    }

    /** A body within the limit passes through unchanged. */
    @Test
    void smallBodyPassesThrough() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/app/auth/login");
        request.setContent("{\"a\":1}".getBytes(StandardCharsets.UTF_8));
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest().getInputStream().readAllBytes()).hasSize(7);
    }
}
