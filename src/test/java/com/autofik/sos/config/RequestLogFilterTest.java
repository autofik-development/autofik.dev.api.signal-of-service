package com.autofik.sos.config;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.FilterChain;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.util.ContentCachingRequestWrapper;

class RequestLogFilterTest {

  private static MockHttpServletRequest post(String uri, String contentType) {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", uri);
    request.setContentType(contentType);
    request.setContent("{\"a\":1}".getBytes(StandardCharsets.UTF_8));
    return request;
  }

  /** Chain that reads the body (as the controller would) and answers with the given status. */
  private static FilterChain answering(int status) {
    return (req, res) -> {
      req.getInputStream().readAllBytes();
      ((MockHttpServletResponse) res).setStatus(status);
    };
  }

  @Test
  void skipsActuatorRootAndHealthOnly() {
    RequestLogFilter filter = new RequestLogFilter(false);

    assertThat(filter.shouldNotFilter(new MockHttpServletRequest("GET", "/actuator/prometheus")))
        .isTrue();
    assertThat(filter.shouldNotFilter(new MockHttpServletRequest("GET", "/"))).isTrue();
    assertThat(filter.shouldNotFilter(new MockHttpServletRequest("GET", "/healthy"))).isTrue();
    assertThat(filter.shouldNotFilter(new MockHttpServletRequest("GET", "/api/v1/sos"))).isFalse();
  }

  @Test
  void bodyFlagOn_wrapsJsonBody_andPassesStatusThrough() throws Exception {
    RequestLogFilter filter = new RequestLogFilter(true);
    MockHttpServletRequest request = post("/api/v1/sos", "application/json");
    request.setQueryString("page=1");
    MockHttpServletResponse response = new MockHttpServletResponse();
    boolean[] wrapped = {false};

    filter.doFilter(
        request,
        response,
        (req, res) -> {
          wrapped[0] = req instanceof ContentCachingRequestWrapper;
          answering(400).doFilter(req, res);
        });

    assertThat(wrapped[0]).isTrue();
    assertThat(response.getStatus()).isEqualTo(400);
  }

  @Test
  void bodyFlagOn_successfulRequest_isNotBodyLogged() throws Exception {
    MockHttpServletResponse response = new MockHttpServletResponse();

    new RequestLogFilter(true)
        .doFilter(post("/api/v1/sos", "application/json"), response, answering(201));

    assertThat(response.getStatus()).isEqualTo(201);
  }

  @Test
  void bodyFlagOn_multipart_isNeverWrapped() throws Exception {
    boolean[] wrapped = {true};

    new RequestLogFilter(true)
        .doFilter(
            post("/api/v1/sos/1/media", "multipart/form-data; boundary=x"),
            new MockHttpServletResponse(),
            (req, res) -> {
              wrapped[0] = req instanceof ContentCachingRequestWrapper;
              ((MockHttpServletResponse) res).setStatus(400);
            });

    assertThat(wrapped[0]).isFalse();
  }

  @Test
  void bodyFlagOn_withoutContentType_isWrapped() throws Exception {
    boolean[] wrapped = {false};

    new RequestLogFilter(true)
        .doFilter(
            new MockHttpServletRequest("GET", "/api/v1/sos"),
            new MockHttpServletResponse(),
            (req, res) -> wrapped[0] = req instanceof ContentCachingRequestWrapper);

    assertThat(wrapped[0]).isTrue();
  }

  @Test
  void bodyFlagOff_neverWraps_evenOn4xx() throws Exception {
    boolean[] wrapped = {true};
    MockHttpServletResponse response = new MockHttpServletResponse();

    new RequestLogFilter(false)
        .doFilter(
            post("/api/v1/sos", "application/json"),
            response,
            (req, res) -> {
              wrapped[0] = req instanceof ContentCachingRequestWrapper;
              answering(400).doFilter(req, res);
            });

    assertThat(wrapped[0]).isFalse();
    assertThat(response.getStatus()).isEqualTo(400);
  }
}
