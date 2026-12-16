/*
 * Copyright 2017 Netflix, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License")
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.spinnaker.kork.expressions;

import static java.lang.String.format;
import static java.util.Collections.emptySet;
import static java.util.stream.Collectors.toSet;
import static org.apache.commons.lang3.StringUtils.abbreviate;

import com.google.common.hash.Hashing;
import com.netflix.spinnaker.kork.annotations.VisibleForTesting;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.expression.EvaluationContext;
import org.springframework.expression.Expression;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.ParserContext;
import org.springframework.expression.common.CompositeStringExpression;
import org.springframework.expression.common.LiteralExpression;

public class ExpressionTransform {
  private final Logger logger = LoggerFactory.getLogger(ExpressionTransform.class);

  /**
   * Upper bound on an evaluation summary key. Keys become JSON field names when the stage context
   * is persisted, so they must stay well below Jackson's {@code maxNameLength}.
   */
  static final int MAX_SUMMARY_KEY_LENGTH = 1024;

  /** Upper bound on the source/field portion embedded in an evaluation summary description. */
  static final int MAX_DESCRIPTION_SOURCE_LENGTH = 256;

  /** Upper bound on an evaluation summary description. */
  static final int MAX_DESCRIPTION_LENGTH = 4096;

  private static final String TRUNCATED = "...[truncated]";

  private final ParserContext parserContext;
  private final ExpressionParser parser;
  private final Function<String, String> stringExpressionPreprocessor;
  private final Collection<Class<?>> typesToStringify;
  private final boolean dashedIdentifierSupportEnabled;
  private final boolean legacyEvaluationSummary;

  public ExpressionTransform(
      ParserContext parserContext,
      ExpressionParser parser,
      Function<String, String> stringExpressionPreprocessor,
      Class<?>... typesToStringify) {
    this(parserContext, parser, stringExpressionPreprocessor, false, typesToStringify);
  }

  /**
   * @param dashedIdentifierSupportEnabled when {@code true}, a {@code ${...}} expression that fails
   *     to evaluate because its entire body is a hyphen-joined bareword (e.g. {@code
   *     ${my-container-name}}) is retried as a literal key lookup instead of being reported as a
   *     failure. See {@link DashedIdentifierResolver}.
   */
  public ExpressionTransform(
      ParserContext parserContext,
      ExpressionParser parser,
      Function<String, String> stringExpressionPreprocessor,
      boolean dashedIdentifierSupportEnabled,
      Class<?>... typesToStringify) {
    this(
        parserContext,
        parser,
        stringExpressionPreprocessor,
        dashedIdentifierSupportEnabled,
        false,
        typesToStringify);
  }

  /**
   * @param legacyEvaluationSummary when {@code true}, failures are recorded in the {@link
   *     ExpressionEvaluationSummary} keyed by the whole (uncapped) expression string, as they were
   *     before summaries were capped. Scheduled for removal in 2027.1.0.
   */
  // TODO: remove the legacyEvaluationSummary parameter in 2027.1.0.
  public ExpressionTransform(
      ParserContext parserContext,
      ExpressionParser parser,
      Function<String, String> stringExpressionPreprocessor,
      boolean dashedIdentifierSupportEnabled,
      boolean legacyEvaluationSummary,
      Class<?>... typesToStringify) {
    this.parserContext = parserContext;
    this.parser = parser;
    this.stringExpressionPreprocessor = stringExpressionPreprocessor;
    this.typesToStringify = Arrays.asList(typesToStringify);
    this.dashedIdentifierSupportEnabled = dashedIdentifierSupportEnabled;
    this.legacyEvaluationSummary = legacyEvaluationSummary;
  }

  private static Stream<?> flatten(Object o) {
    if (o instanceof Map) {
      Map map = (Map) o;
      List<Object> tokens = new ArrayList<>();
      tokens.addAll(map.keySet());
      tokens.addAll(map.values());
      return tokens.stream().flatMap(ExpressionTransform::flatten);
    }

    return Stream.of(o);
  }

  /** Finds the original exception in the exception hierarchy */
  private static Throwable unwrapOriginalException(Throwable e) {
    if (e == null || e.getCause() == null) return e;
    return unwrapOriginalException(e.getCause());
  }

  /**
   * Helper to escape a simple expression string Used to extract a simple expression when parsing
   * fails
   *
   * @param expression Expression to escape
   * @return escaped expression string
   */
  public static String escapeSimpleExpression(String expression) {
    String escaped = null;
    Matcher matcher = Pattern.compile("\\$\\{(.*)}").matcher(expression);
    if (matcher.matches()) {
      escaped = matcher.group(1).trim();
    }

    return escaped != null ? escaped : expression.replaceAll("\\$", "");
  }

  /**
   * Traverses and attempts to evaluate expressions Failures can either be INFO (for a simple
   * unresolved expression) or ERROR when an exception is thrown
   *
   * @param source Source object to apply SpEL transformations to
   * @param evaluationContext Context used during evaluation of source object
   * @param summary Summary of evaluation after all transformations are applied
   * @return the transformed source object
   */
  public Map<String, Object> transformMap(
      Map<String, Object> source,
      EvaluationContext evaluationContext,
      ExpressionEvaluationSummary summary) {
    Map<String, Object> result = new HashMap<>();
    Map<String, Object> copy = Collections.unmodifiableMap(source);
    source.forEach(
        (key, value) -> {
          if (value instanceof Map) {
            result.put(
                transform(key, evaluationContext, summary, copy).toString(),
                transformMap((Map) value, evaluationContext, summary));
          } else if (value instanceof List) {
            result.put(
                transform(key, evaluationContext, summary, copy).toString(),
                transformList((List) value, evaluationContext, summary, copy));
          } else {
            result.put(
                transform(key, evaluationContext, summary, copy).toString(),
                transform(value, evaluationContext, summary, copy));
          }
        });

    return result;
  }

  public List transformList(
      List source,
      EvaluationContext evaluationContext,
      ExpressionEvaluationSummary summary,
      Map<String, Object> additionalContext) {
    List<Object> result = new ArrayList<>();
    for (Object obj : source) {
      if (obj instanceof Map) {
        result.add(transformMap((Map<String, Object>) obj, evaluationContext, summary));
      } else if (obj instanceof List) {
        result.add(transformList((List) obj, evaluationContext, summary, additionalContext));
      } else {
        result.add(transform(obj, evaluationContext, summary, additionalContext));
      }
    }

    return result;
  }

  public String transformString(
      String source, EvaluationContext evaluationContext, ExpressionEvaluationSummary summary) {
    return (String) transform(source, evaluationContext, summary, Collections.emptyMap());
  }

  @VisibleForTesting
  public Object transform(
      Object source,
      EvaluationContext evaluationContext,
      ExpressionEvaluationSummary summary,
      Map<String, Object> additionalContext) {
    boolean hasUnresolvedExpressions = false;
    if (isExpression(source)) {
      String preprocessed = stringExpressionPreprocessor.apply(source.toString());
      Object result = null;
      String escapedExpressionString = null;
      Expression parsedExpression = null;
      Expression currentSubExpression = null;
      List<String> unresolvedSubExpressions = new ArrayList<>();
      Throwable exception = null;
      try {
        Expression exp = parser.parseExpression(preprocessed, parserContext);
        parsedExpression = exp;
        escapedExpressionString = escapeExpression(exp);
        if (exp instanceof CompositeStringExpression) {
          StringBuilder sb = new StringBuilder();
          Expression[] expressions = ((CompositeStringExpression) exp).getExpressions();
          for (Expression e : expressions) {
            currentSubExpression = e;
            String value = e.getValue(evaluationContext, String.class);
            if (value == null) {
              value = String.format("${%s}", e.getExpressionString());
              hasUnresolvedExpressions = true;
              unresolvedSubExpressions.add(e.getExpressionString());
            }
            sb.append(value);
          }
          currentSubExpression = null;

          result = sb.toString();
        } else {
          result = exp.getValue(evaluationContext);
        }
      } catch (Exception e) {
        Optional<String> rewritten =
            dashedIdentifierSupportEnabled
                ? DashedIdentifierResolver.rewriteHyphenatedBareword(preprocessed)
                : Optional.empty();
        if (rewritten.isPresent()) {
          try {
            Expression retryExpression = parser.parseExpression(rewritten.get(), parserContext);
            parsedExpression = retryExpression;
            currentSubExpression = null;
            escapedExpressionString = escapeExpression(retryExpression);
            result = retryExpression.getValue(evaluationContext);
          } catch (Exception retryException) {
            logger.info("Failed to evaluate {}, returning raw value {}", source, e.getMessage());
            exception = e;
          }
        } else {
          logger.info("Failed to evaluate {}, returning raw value {}", source, e.getMessage());
          exception = e;
        }
      } finally {
        Set keys = getKeys(source, additionalContext);
        Object fields = !keys.isEmpty() ? keys : preprocessed;
        escapedExpressionString =
            escapedExpressionString != null
                ? escapedExpressionString
                : escapeSimpleExpression(source.toString());
        if (legacyEvaluationSummary) {
          addLegacySummaryEntries(
              summary,
              escapedExpressionString,
              fields,
              exception,
              result,
              hasUnresolvedExpressions);
        } else {
          addSummaryEntries(
              summary,
              parsedExpression,
              escapedExpressionString,
              fields,
              exception,
              currentSubExpression,
              unresolvedSubExpressions,
              result);
        }

        if (exception != null || result == null) {
          result = source;
        }

        summary.incrementTotalEvaluated();
      }

      if (typesToStringify.contains(result.getClass())) {
        result = result.toString();
      }

      return result;
    }

    return source;
  }

  /**
   * Records summary entries for one evaluated source string. Composite expressions are reported per
   * failing {@code ${...}} sub-expression rather than by the whole string, and keys and
   * descriptions are capped so a failure on a large string cannot bloat the summary.
   */
  private void addSummaryEntries(
      ExpressionEvaluationSummary summary,
      Expression parsedExpression,
      String escapedExpressionString,
      Object fields,
      Throwable exception,
      Expression failingSubExpression,
      List<String> unresolvedSubExpressions,
      Object result) {
    if (parsedExpression instanceof CompositeStringExpression) {
      for (Expression e : ((CompositeStringExpression) parsedExpression).getExpressions()) {
        if (!(e instanceof LiteralExpression)) {
          summary.appendAttempted(summaryKey(e.getExpressionString()));
        }
      }
    } else {
      summary.appendAttempted(summaryKey(escapedExpressionString));
    }

    String errorDescription =
        format(
            "Failed to evaluate %s ",
            abbreviate(String.valueOf(fields), TRUNCATED, MAX_DESCRIPTION_SOURCE_LENGTH));
    if (exception != null) {
      String failedExpression =
          failingSubExpression != null
              ? failingSubExpression.getExpressionString()
              : escapedExpressionString;
      Throwable originalException = unwrapOriginalException(exception);
      summary.add(
          summaryKey(failedExpression),
          ExpressionEvaluationSummary.Result.Level.ERROR,
          abbreviate(
              (errorDescription + exceptionMessage(exception, originalException))
                  .replaceAll("\\$", ""),
              TRUNCATED,
              MAX_DESCRIPTION_LENGTH),
          Optional.ofNullable(originalException).map(Object::getClass).orElse(null));
    } else if (!unresolvedSubExpressions.isEmpty()) {
      for (String unresolved : unresolvedSubExpressions) {
        summary.add(
            summaryKey(unresolved),
            ExpressionEvaluationSummary.Result.Level.INFO,
            abbreviate(
                format(
                    "%s: %s not found",
                    errorDescription,
                    abbreviate(unresolved, TRUNCATED, MAX_DESCRIPTION_SOURCE_LENGTH)),
                TRUNCATED,
                MAX_DESCRIPTION_LENGTH),
            null);
      }
    } else if (result == null) {
      summary.add(
          summaryKey(escapedExpressionString),
          ExpressionEvaluationSummary.Result.Level.INFO,
          abbreviate(
              format(
                  "%s: %s not found",
                  errorDescription,
                  abbreviate(escapedExpressionString, TRUNCATED, MAX_DESCRIPTION_SOURCE_LENGTH)),
              TRUNCATED,
              MAX_DESCRIPTION_LENGTH),
          null);
    }
  }

  /** Records summary entries exactly as they were recorded before summaries were capped. */
  // TODO: remove in 2027.1.0 along with ExpressionProperties#legacyEvaluationSummary.
  private void addLegacySummaryEntries(
      ExpressionEvaluationSummary summary,
      String escapedExpressionString,
      Object fields,
      Throwable exception,
      Object result,
      boolean hasUnresolvedExpressions) {
    String errorDescription = format("Failed to evaluate %s ", fields);
    if (exception != null) {
      Throwable originalException = unwrapOriginalException(exception);
      errorDescription += exceptionMessage(exception, originalException);

      summary.add(
          escapedExpressionString,
          ExpressionEvaluationSummary.Result.Level.ERROR,
          errorDescription.replaceAll("\\$", ""),
          Optional.ofNullable(originalException).map(Object::getClass).orElse(null));
    } else if (result == null || hasUnresolvedExpressions) {
      summary.add(
          escapedExpressionString,
          ExpressionEvaluationSummary.Result.Level.INFO,
          format("%s: %s not found", errorDescription, escapedExpressionString),
          null);
    }

    summary.appendAttempted(escapedExpressionString);
  }

  private static String exceptionMessage(Throwable exception, Throwable originalException) {
    if (originalException == null
        || originalException.getMessage() == null
        || originalException.getMessage().contains(exception.getMessage())) {
      return exception.getMessage();
    }
    return originalException.getMessage() + " - " + exception.getMessage();
  }

  /**
   * Caps a summary key at {@link #MAX_SUMMARY_KEY_LENGTH}. Over-long keys keep a readable prefix
   * and gain a hash of the full value, so distinct expressions sharing a prefix still map to
   * distinct keys. Idempotent: a key already within the limit is returned unchanged.
   */
  @VisibleForTesting
  static String summaryKey(String expression) {
    if (expression == null || expression.length() <= MAX_SUMMARY_KEY_LENGTH) {
      return expression;
    }

    String hash = Hashing.sha256().hashString(expression, StandardCharsets.UTF_8).toString();
    return abbreviate(
        expression, "...[sha256:" + hash.substring(0, 16) + "]", MAX_SUMMARY_KEY_LENGTH);
  }

  private boolean isExpression(Object obj) {
    return (obj instanceof String && obj.toString().contains(parserContext.getExpressionPrefix()));
  }

  /** finds parent keys by value in a nested map */
  private Set<String> getKeys(Object value, final Map<String, Object> map) {
    if (map == null || map.isEmpty()) {
      return emptySet();
    }

    return map.entrySet().stream()
        .filter(
            it ->
                flatten(it.getValue()).collect(toSet()).stream()
                    .flatMap(Stream::of)
                    .collect(toSet())
                    .contains(value))
        .map(Map.Entry::getKey)
        .collect(toSet());
  }

  /** Helper to escape an expression: stripping ${ } */
  private String escapeExpression(Expression expression) {
    if (expression instanceof CompositeStringExpression) {
      StringBuilder sb = new StringBuilder();
      for (Expression e : ((CompositeStringExpression) expression).getExpressions()) {
        sb.append(e.getExpressionString());
      }

      return sb.toString();
    }

    return expression.getExpressionString();
  }
}
