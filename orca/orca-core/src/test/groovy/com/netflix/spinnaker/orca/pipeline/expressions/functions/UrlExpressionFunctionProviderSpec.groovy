/*
 * Copyright 2020 Adevinta, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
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

package com.netflix.spinnaker.orca.pipeline.expressions.functions

import com.netflix.spinnaker.kork.expressions.SpelHelperFunctionException
import org.yaml.snakeyaml.constructor.ConstructorException
import spock.lang.Specification
import spock.lang.Unroll

class UrlExpressionFunctionProviderSpec extends Specification {

  @Unroll
  def "should read yaml"() {
    expect:
    UrlExpressionFunctionProvider.readYaml(currentYaml) == expectedYaml

    where:
    currentYaml               || expectedYaml
    "a: 1\nb: 2\n"            || [a: 1, b: 2]
    "---\na: 1\nb: 2\n"       || [a: 1, b: 2]
  }

  def "should raise exception on multi-doc yaml"() {
    when:
    UrlExpressionFunctionProvider.readYaml("a: 1\nb: 2\n---\nc: 3\n")

    then:
      thrown(SpelHelperFunctionException)
  }

  @Unroll
  def "should read multi-doc yaml"() {
    expect:
    UrlExpressionFunctionProvider.readAllYaml(currentYaml) == expectedYaml

    where:
    currentYaml               || expectedYaml
    "a: 1\nb: 2\n"            || [[a: 1, b: 2]]
    "---\na: 1\nb: 2\n"       || [[a: 1, b: 2]]
    "a: 1\nb: 2\n---\nc: 3\n" || [[a: 1, b: 2],[c: 3]]
  }

  def "should restrict yaml tag usage"() {
    when:
    UrlExpressionFunctionProvider.readAllYaml("!!java.io.FileInputStream [/dev/null]")

    then:
    SpelHelperFunctionException e1 = thrown()
    e1.cause.message.startsWith('Global tag is not allowed: tag:yaml.org,2002:java.io.FileInputStream')

    when:
    UrlExpressionFunctionProvider.readYaml("!!java.io.FileInputStream [/dev/null]")

    then:
    SpelHelperFunctionException e2 = thrown()
    e2.cause.message.startsWith('Global tag is not allowed: tag:yaml.org,2002:java.io.FileInputStream')
  }

  @Unroll
  def "should merge lists without duplicates: #desc"() {
    when:
    def merged = UrlExpressionFunctionProvider.mergeList(lists) as List

    then: "the order of the merged list is not specified"
    merged.size() == expected.size()
    merged as Set == expected as Set

    where:
    desc                       | lists                                                   || expected
    "null input"               | null                                                    || []
    "empty input"              | []                                                      || []
    "single list"              | [["deployment a", "service b"]]                         || ["deployment a", "service b"]
    "two lists"                | [["deployment a"], ["service b", "configMap c"]]        || ["deployment a", "service b", "configMap c"]
    "null list"                | [null, ["deployment a", "service b"]]                   || ["deployment a", "service b"]
    "empty list"               | [[], ["deployment a"]]                                  || ["deployment a"]
    "only empty lists"         | [[], []]                                                || []
    "null and empty lists"     | [["deployment a"], null, [], ["service b", "secret d"]] || ["deployment a", "service b", "secret d"]
    "duplicates between lists" | [["deployment a", "service b"], ["service b", "configMap c"], ["deployment a", "secret d"]] || ["deployment a", "service b", "configMap c", "secret d"]
  }

  def "should register mergeList as an expression function"() {
    expect:
    new UrlExpressionFunctionProvider(null, null).functions.functionsDefinitions*.name.contains("mergeList")
  }
}
