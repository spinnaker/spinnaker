package com.netflix.spinnaker.kork.expressions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.exc.StreamConstraintsException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.netflix.spinnaker.kork.expressions.config.ExpressionProperties;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import lombok.AllArgsConstructor;
import lombok.Data;
import org.junit.jupiter.api.Test;
import org.springframework.expression.ExpressionParser;
import org.springframework.expression.ParserContext;
import org.springframework.expression.common.TemplateParserContext;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.StandardEvaluationContext;

class ExpressionTransformTest {
  private final ExpressionParser parser = new SpelExpressionParser();
  private final ParserContext parserContext = new TemplateParserContext("${", "}");

  @Test
  void evaluateCompositeExpression() {
    ExpressionProperties expressionProperties = new ExpressionProperties();

    ExpressionEvaluationSummary summary = new ExpressionEvaluationSummary();
    StandardEvaluationContext evaluationContext =
        new ExpressionsSupport(Trigger.class, expressionProperties)
            .buildEvaluationContext(new Pipeline(new Trigger(100)), true);

    String evaluated =
        new ExpressionTransform(parserContext, parser, Function.identity())
            .transformString(
                "group:artifact:${trigger['buildNumber']}", evaluationContext, summary);

    assertThat(evaluated).isEqualTo("group:artifact:100");
    assertThat(summary.getFailureCount()).isEqualTo(0);
  }

  @Test
  void resolvesAHyphenatedIdentifierAsALiteralKeyWhenSupportIsEnabled() {
    Map<String, Object> root = new HashMap<>();
    root.put("my-container-name", "nginx");
    StandardEvaluationContext evaluationContext = new StandardEvaluationContext(root);
    ExpressionEvaluationSummary summary = new ExpressionEvaluationSummary();

    String evaluated =
        new ExpressionTransform(parserContext, parser, Function.identity(), true)
            .transformString("${my-container-name}", evaluationContext, summary);

    assertThat(evaluated).isEqualTo("nginx");
    assertThat(summary.getFailureCount()).isEqualTo(0);
  }

  @Test
  void leavesAHyphenatedIdentifierUnresolvedWhenSupportIsDisabled() {
    Map<String, Object> root = new HashMap<>();
    root.put("my-container-name", "nginx");
    StandardEvaluationContext evaluationContext = new StandardEvaluationContext(root);
    ExpressionEvaluationSummary summary = new ExpressionEvaluationSummary();

    String evaluated =
        new ExpressionTransform(parserContext, parser, Function.identity())
            .transformString("${my-container-name}", evaluationContext, summary);

    assertThat(evaluated).isEqualTo("${my-container-name}");
    assertThat(summary.getFailureCount()).isEqualTo(1);
  }

  @Test
  void stillEvaluatesRealArithmeticSubtractionWhenSupportIsEnabled() {
    StandardEvaluationContext evaluationContext = new StandardEvaluationContext();
    ExpressionEvaluationSummary summary = new ExpressionEvaluationSummary();

    Object evaluated =
        new ExpressionTransform(parserContext, parser, Function.identity(), true)
            .transform("${5 - 2}", evaluationContext, summary, Collections.emptyMap());

    assertThat(evaluated).isEqualTo(3);
    assertThat(summary.getFailureCount()).isEqualTo(0);
  }

  @Test
  void reportsAnUnresolvedHyphenatedKeyAsInfoRatherThanErrorWhenSupportIsEnabled() {
    StandardEvaluationContext evaluationContext = unknownKeysAllowedContext(new HashMap<>());
    ExpressionEvaluationSummary summary = new ExpressionEvaluationSummary();

    String evaluated =
        new ExpressionTransform(parserContext, parser, Function.identity(), true)
            .transformString("${no-such-key}", evaluationContext, summary);

    // The rewritten expression is a Map#get lookup, which returns null for a missing key instead
    // of throwing - so this is reported as an unresolved (INFO) expression, same as any other
    // expression that legitimately evaluates to null, rather than as a hard evaluation ERROR.
    assertThat(evaluated).isEqualTo("${no-such-key}");
    assertThat(summary.getFailureCount()).isEqualTo(1);
  }

  @Test
  void evaluateMap() {
    Map<String, Object> input = Collections.singletonMap("key", "value");

    Map<String, Object> evaluated =
        new ExpressionTransform(parserContext, parser, Function.identity())
            .transformMap(
                input, new StandardEvaluationContext(), new ExpressionEvaluationSummary());

    assertThat(evaluated).isEqualTo(input);
  }

  @Test
  void evaluateNestedMap() {
    Map<String, Object> input =
        Collections.singletonMap("key", Collections.singletonMap("inner", "value"));

    Map<String, Object> evaluated =
        new ExpressionTransform(parserContext, parser, Function.identity())
            .transformMap(
                input, new StandardEvaluationContext(), new ExpressionEvaluationSummary());

    assertThat(evaluated).isEqualTo(input);
  }

  @Test
  void evaluateMapWithNestedList() {
    Map<String, Object> input = Collections.singletonMap("key", Collections.singletonList("value"));

    Map<String, Object> evaluated =
        new ExpressionTransform(parserContext, parser, Function.identity())
            .transformMap(
                input, new StandardEvaluationContext(), new ExpressionEvaluationSummary());

    assertThat(evaluated).isEqualTo(input);
  }

  @Test
  void evaluateList() {
    List<Object> input = Collections.singletonList("value");

    List<?> evaluated =
        new ExpressionTransform(parserContext, parser, Function.identity())
            .transformList(
                input,
                new StandardEvaluationContext(),
                new ExpressionEvaluationSummary(),
                Collections.emptyMap());

    assertThat(evaluated).isEqualTo(input);
  }

  @Test
  void evaluateNestedList() {
    ExpressionEvaluationSummary summary = new ExpressionEvaluationSummary();

    List<Object> input = Collections.singletonList(Collections.singletonList("value"));

    List<?> evaluated =
        new ExpressionTransform(parserContext, parser, Function.identity())
            .transformList(input, new StandardEvaluationContext(), summary, Collections.emptyMap());

    assertThat(evaluated).isEqualTo(input);
  }

  @Test
  void evaluateListWithNestedMap() {
    List<Object> input = Collections.singletonList(Collections.singletonMap("key", "value"));

    List<?> evaluated =
        new ExpressionTransform(parserContext, parser, Function.identity())
            .transformList(
                input,
                new StandardEvaluationContext(),
                new ExpressionEvaluationSummary(),
                Collections.emptyMap());

    assertThat(evaluated).isEqualTo(input);
  }

  @Test
  void keysACompositeExpressionByItsUnresolvedSubExpressionOnly() {
    String source = largeLiteral() + "${missing}" + largeLiteral();
    ExpressionEvaluationSummary summary = new ExpressionEvaluationSummary();

    Object evaluated =
        new ExpressionTransform(parserContext, parser, Function.identity())
            .transform(
                source,
                unknownKeysAllowedContext(new HashMap<>()),
                summary,
                Collections.emptyMap());

    assertThat(evaluated).isEqualTo(source);
    assertThat(summary.getExpressionResult()).containsOnlyKeys("missing");
    assertThat(summary.wasAttempted("missing")).isTrue();
    assertThat(summary.hasFailed("missing")).isTrue();
    assertThat(summary.getExpressionResult().get("missing"))
        .singleElement()
        .satisfies(
            result ->
                assertThat(result.getDescription())
                    .hasSizeLessThanOrEqualTo(ExpressionTransform.MAX_DESCRIPTION_LENGTH)
                    .endsWith("missing not found"));
  }

  @Test
  void reportsEachUnresolvedSubExpressionOfACompositeSeparately() {
    ExpressionEvaluationSummary summary = new ExpressionEvaluationSummary();

    new ExpressionTransform(parserContext, parser, Function.identity())
        .transformString(
            "a.${ENV1}.b.${ENV2}", unknownKeysAllowedContext(new HashMap<>()), summary);

    assertThat(summary.getExpressionResult()).containsOnlyKeys("ENV1", "ENV2");
  }

  @Test
  void keysACompositeEvaluationErrorByTheFailingSubExpression() {
    Map<String, Object> root = new HashMap<>();
    root.put("present", "value");
    ExpressionEvaluationSummary summary = new ExpressionEvaluationSummary();

    new ExpressionTransform(parserContext, parser, Function.identity())
        .transformString(
            largeLiteral() + "${present}" + "${present.noSuchMethod()}",
            unknownKeysAllowedContext(root),
            summary);

    assertThat(summary.getExpressionResult()).containsOnlyKeys("present.noSuchMethod()");
    assertThat(summary.getExpressionResult().get("present.noSuchMethod()"))
        .singleElement()
        .satisfies(
            result -> {
              assertThat(result.getLevel())
                  .isEqualTo(ExpressionEvaluationSummary.Result.Level.ERROR);
              assertThat(result.getDescription())
                  .hasSizeLessThanOrEqualTo(ExpressionTransform.MAX_DESCRIPTION_LENGTH);
            });
    // The sub-expression that did evaluate is recorded as attempted but not failed, so a stale
    // error for it can be cleaned up.
    assertThat(summary.wasAttempted("present")).isTrue();
    assertThat(summary.hasFailed("present")).isFalse();
  }

  @Test
  void capsTheKeyOfAnExpressionThatFailsToParse() {
    // Exceeds SpEL's default maximum expression length, so parsing fails and the summary falls
    // back to keying the failure by the raw source.
    String body = "a".repeat(300_000);
    ExpressionEvaluationSummary summary = new ExpressionEvaluationSummary();

    new ExpressionTransform(parserContext, parser, Function.identity())
        .transformString("${" + body + "}", new StandardEvaluationContext(), summary);

    assertThat(summary.getExpressionResult()).hasSize(1);
    String key = summary.getExpressionResult().keySet().iterator().next();
    assertThat(key)
        .hasSize(ExpressionTransform.MAX_SUMMARY_KEY_LENGTH)
        .startsWith("aaaa")
        .contains("...[sha256:");
    assertThat(summary.wasAttempted(key)).isTrue();
    assertThat(summary.getExpressionResult().get(key))
        .singleElement()
        .satisfies(
            result ->
                assertThat(result.getDescription())
                    .hasSizeLessThanOrEqualTo(ExpressionTransform.MAX_DESCRIPTION_LENGTH));
  }

  @Test
  void cappedKeysForDistinctExpressionsSharingAPrefixAreDistinct() {
    String prefix = "a".repeat(ExpressionTransform.MAX_SUMMARY_KEY_LENGTH * 2);

    String first = ExpressionTransform.summaryKey(prefix + "first");
    String second = ExpressionTransform.summaryKey(prefix + "second");

    assertThat(first).hasSize(ExpressionTransform.MAX_SUMMARY_KEY_LENGTH).isNotEqualTo(second);
    assertThat(ExpressionTransform.summaryKey(first)).isEqualTo(first);
    assertThat(ExpressionTransform.summaryKey("short")).isEqualTo("short");
  }

  @Test
  void summaryOfALargeFailedCompositeRoundTripsThroughJackson() throws Exception {
    ExpressionEvaluationSummary summary = new ExpressionEvaluationSummary();

    new ExpressionTransform(parserContext, parser, Function.identity())
        .transformString(
            largeLiteral() + "${missing}", unknownKeysAllowedContext(new HashMap<>()), summary);

    String json = new ObjectMapper().writeValueAsString(summary.getExpressionResult());
    assertThat(spinnakerConstrainedMapper().readValue(json, Map.class)).containsOnlyKeys("missing");
  }

  @Test
  void legacySummaryKeysACompositeExpressionByTheWholeString() throws Exception {
    String literal = largeLiteral();
    ExpressionEvaluationSummary summary = new ExpressionEvaluationSummary();

    new ExpressionTransform(parserContext, parser, Function.identity(), false, true)
        .transformString(
            literal + "${ENV1}.${ENV2}", unknownKeysAllowedContext(new HashMap<>()), summary);

    String legacyKey = literal + "ENV1.ENV2";
    assertThat(summary.getExpressionResult()).containsOnlyKeys(legacyKey);
    assertThat(summary.wasAttempted(legacyKey)).isTrue();

    // This is the failure the default behavior avoids: the key is too long to be read back.
    String json = new ObjectMapper().writeValueAsString(summary.getExpressionResult());
    assertThatThrownBy(() -> spinnakerConstrainedMapper().readValue(json, Map.class))
        .isInstanceOf(StreamConstraintsException.class);
  }

  /** Matches how Orca builds its context: unknown keys resolve to null rather than throwing. */
  private static StandardEvaluationContext unknownKeysAllowedContext(Map<String, Object> root) {
    return new ExpressionsSupport(Trigger.class, new ExpressionProperties())
        .buildEvaluationContext(root, true);
  }

  /** A literal longer than the 200k {@code maxNameLength} Spinnaker services configure. */
  private static String largeLiteral() {
    return "x".repeat(250_000);
  }

  /** Mirrors kork-web's JacksonStreamReadConstraintsCustomizer name-length limit. */
  private static ObjectMapper spinnakerConstrainedMapper() {
    return new ObjectMapper(
        JsonFactory.builder()
            .streamReadConstraints(
                StreamReadConstraints.builder()
                    .maxNameLength(200_000)
                    .maxStringLength(50_000_000)
                    .build())
            .build());
  }

  @AllArgsConstructor
  @Data
  static class Pipeline {
    Trigger trigger;
  }

  @AllArgsConstructor
  @Data
  static class Trigger {
    int buildNumber;
  }
}
