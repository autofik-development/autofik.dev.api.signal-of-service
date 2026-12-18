package com.autofik.sos.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

/**
 * One access-log line per API request, to tell a bad client call from a server fault: method, path,
 * query, status, duration, and the headers that decide whether a request is accepted (Content-Type,
 * Content-Length, User-Agent, whether the gateway identity headers arrived). Header values that
 * carry identity are logged as present/absent only.
 *
 * <p>The body is logged, truncated, only for 4xx responses and only when {@code
 * sos.log.request-body=true} (env {@code SOS_LOG_REQUEST_BODY}). It holds GPS and contact data, so
 * leave it off except while chasing a client bug, and switch it off again afterwards.
 *
 * <p>Runs right after {@link RequestIdFilter}, so every line carries the trace id and a rejection
 * by a security filter is logged too.
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 3)
public class RequestLogFilter extends OncePerRequestFilter {

  private static final int BODY_LIMIT = 2048;

  private final boolean logBody;

  public RequestLogFilter(@Value("${sos.log.request-body:false}") boolean logBody) {
    this.logBody = logBody;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    String uri = request.getRequestURI();
    return uri.startsWith("/actuator") || uri.equals("/") || uri.startsWith("/health");
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    boolean multipart =
        request.getContentType() != null && request.getContentType().startsWith("multipart/");
    HttpServletRequest req =
        logBody && !multipart ? new ContentCachingRequestWrapper(request, BODY_LIMIT) : request;
    long start = System.nanoTime();
    try {
      chain.doFilter(req, response);
    } finally {
      long ms = (System.nanoTime() - start) / 1_000_000;
      int status = response.getStatus();
      log.info(
          "{} {}{} -> {} {}ms ct={} len={} ua={} user-ctx={} mechanic-ctx={}",
          request.getMethod(),
          request.getRequestURI(),
          request.getQueryString() == null ? "" : "?" + request.getQueryString(),
          status,
          ms,
          request.getContentType(),
          request.getContentLengthLong(),
          request.getHeader("User-Agent"),
          request.getHeader("user-context") != null,
          request.getHeader("mechanic-context") != null);
      if (status >= 400 && req instanceof ContentCachingRequestWrapper cached) {
        String body = new String(cached.getContentAsByteArray(), StandardCharsets.UTF_8);
        log.warn(
            "{} {} rejected {}, request body: {}",
            request.getMethod(),
            request.getRequestURI(),
            status,
            body);
      }
    }
  }
}
