/*
 * Copyright 2018 Netflix, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.netflix.spinnaker.gate.filters;

import static com.netflix.spinnaker.gate.filters.RequestLoggingFilter.REQUEST_START_TIME;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Splitter;
import com.google.common.base.Strings;
import com.netflix.spinnaker.kork.dynamicconfig.DynamicConfigService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * A request interceptor for shedding low-priority requests from Deck.
 *
 * <p>Low priority requests are identified by the X-Spinnaker-Priority request header, which must
 * also include a "low" value. If missing or given any other value, the request will be treated as
 * as normal.
 *
 * <p>Uses the dynamic config service to enable/disable the functionality, and further to optionally
 * drop low priority requests on specific request paths. A path pattern must be defined before any
 * low priority requests will be dropped.
 *
 * <p>A percentage chance config key is also available which takes a value between 0 and 100,
 * representing the percentage chance that the request will be dropped. If the value is set to "60",
 * there will be a 60% chance the request will be dropped; this value is only considered when the
 * enabled key is also set to "true".
 *
 * <p>If enabled but an internal error occurs due to configuration, the interceptor will elect to
 * drop all low priority requests.
 */
public class RequestSheddingFilter extends HttpFilter {

  static final String PRIORITY_HEADER = "X-Spinnaker-Priority";
  static final String LOW_PRIORITY = "low";

  static final String ENABLED_KEY = "requestShedding";
  static final String CHANCE_KEY = "requestShedding.chance";
  static final String PATHS_KEY = "requestShedding.paths";

  private static final Logger log = LoggerFactory.getLogger(RequestSheddingFilter.class);
  private static final Splitter splitter = Splitter.on(",").omitEmptyStrings().trimResults();
  private static final Random random = new Random();

  private final DynamicConfigService configService;
  private final MeterRegistry registry;
  private final ScheduledExecutorService executorService;

  private static final String REQUESTS_METRIC_NAME = "requestShedding.requests";
  private final Tags controllerInvocationsTags;

  private final CopyOnWriteArrayList<Pattern> pathPatterns = new CopyOnWriteArrayList<>();

  public RequestSheddingFilter(DynamicConfigService configService, MeterRegistry registry) {
    this(configService, registry, Executors.newScheduledThreadPool(1));
  }

  @VisibleForTesting
  RequestSheddingFilter(
      DynamicConfigService configService,
      MeterRegistry registry,
      ScheduledExecutorService executorService) {
    this.configService = configService;
    this.registry = registry;

    if (executorService != null) {
      this.executorService = executorService;
      this.executorService.scheduleWithFixedDelay(this::compilePatterns, 0, 30, TimeUnit.SECONDS);
    } else {
      this.executorService = null;
    }

    this.controllerInvocationsTags =
        Tags.of(
            "controller",
            "unknown",
            "method",
            "unknown",
            "status",
            "5xx",
            "statusCode",
            "503",
            "success",
            "false",
            "cause",
            "RequestSheddingFilter");
  }

  @PreDestroy
  protected void shutdown() {
    if (this.executorService != null) {
      this.executorService.shutdown();
    }
  }

  @Override
  protected void doFilter(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    if (configService.isEnabled(ENABLED_KEY, false) && isDroppable(request)) {
      if (shouldDropRequestWithChance()) {
        log.warn("Dropping low priority request: {}", request.getRequestURI());
        registry.counter(REQUESTS_METRIC_NAME, "action", "dropped").increment();

        response.setDateHeader(
            "Retry-After", Instant.now().plus(Duration.ofMinutes(1)).toEpochMilli());

        // Raising an exception here (or using response.sendError) would result in the request being
        // dispatched to `/error` and triggering an evaluation of the spring security filter chain.
        //
        // This filter is attempting to shed requests _prior_ to the spring filter chain being
        // evaluated and thus needs to more explicit around how the status and response body
        // is constructed.
        response.setStatus(SERVICE_UNAVAILABLE.value());
        response
            .getWriter()
            .write("{\"message\": \"Low priority requests are not currently being accepted\"}");

        Optional.ofNullable(MDC.get(REQUEST_START_TIME))
            .ifPresent(
                startTime -> {
                  Timer.builder("controller.invocations")
                      .tags(controllerInvocationsTags)
                      .publishPercentileHistogram()
                      .register(registry)
                      .record(
                          System.currentTimeMillis() - Long.parseLong(startTime),
                          TimeUnit.MILLISECONDS);
                });

        return;
      }
      log.debug("Dice roll prevented low priority request shedding: {}", request.getRequestURI());
      registry.counter(REQUESTS_METRIC_NAME, "action", "allowed").increment();
    }

    chain.doFilter(request, response);
  }

  private boolean isDroppable(HttpServletRequest request) {
    String uri = request.getRequestURI();

    if (request.getMethod().equalsIgnoreCase("OPTIONS")) {
      return false;
    }

    if ("/error".equals(uri)) {
      // we want our error handler to service the errors correctly
      return false;
    }

    // until `deck` propagates a `X-Spinnaker-Priority` header, treat every request as sheddable
    String priorityHeader =
        Optional.ofNullable(request.getHeader(PRIORITY_HEADER)).orElse(LOW_PRIORITY);
    return LOW_PRIORITY.equals(priorityHeader) && hasPathMatch(uri);
  }

  private boolean shouldDropRequestWithChance() {
    Integer chance = configService.getConfig(Integer.class, CHANCE_KEY, 100);
    if (chance < 0 || chance > 100) {
      log.warn("Request shedding drop chance is out of bounds: {}, assuming 100", chance);
      chance = 100;
    }
    return random.nextInt(100) <= chance;
  }

  private boolean hasPathMatch(String requestedPath) {
    if (!pathPatterns.isEmpty()) {
      for (Pattern pattern : pathPatterns) {
        if (pattern.matcher(requestedPath).matches()) {
          return true;
        }
      }
    }
    return false;
  }

  @SuppressWarnings("UnstableApiUsage")
  public void compilePatterns() {
    try {
      String pathMatchers = configService.getConfig(String.class, PATHS_KEY, "");
      if (Strings.isNullOrEmpty(pathMatchers)) {
        return;
      }

      List<String> paths = splitter.splitToList(pathMatchers);
      if (paths.isEmpty()) {
        return;
      }

      List<Pattern> newPatterns = new ArrayList<>();
      for (String path : paths) {
        try {
          newPatterns.add(Pattern.compile(path));
        } catch (PatternSyntaxException e) {
          log.error("Path pattern invalid, skipping: {}", path, e);
        }
      }

      pathPatterns.addAll(newPatterns);
      pathPatterns.removeIf(p -> !newPatterns.contains(p));
    } catch (Exception e) {
      log.error("Unable to refresh request shedding path patterns", e);
    } catch (Error e) {
      log.error("Fatal error refreshing request shedding path patterns, the refresh will stop", e);
      throw e;
    }
  }
}
