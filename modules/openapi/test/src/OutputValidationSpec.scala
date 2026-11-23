/* Copyright 2022 Disney Streaming
 *
 * Licensed under the Tomorrow Open Source Technology License, Version 1.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    https://disneystreaming.github.io/TOST-1.0.txt
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package smithytranslate.compiler.openapi

import cats.data.NonEmptyList
import scala.jdk.CollectionConverters._
import software.amazon.smithy.model.shapes.EnumShape
import software.amazon.smithy.model.shapes.ShapeId
import software.amazon.smithy.model.traits.EnumTrait
import software.amazon.smithy.model.traits.LengthTrait
import org.typelevel.ci.CIString
import TestUtils.OpenApiVersion.V3_1
import smithytranslate.compiler.ToSmithyResult.Failure
import smithytranslate.compiler.ToSmithyResult.Success
import smithytranslate.compiler.ToSmithyCompilerOptions
import smithytranslate.compiler.ToSmithyError
import smithytranslate.compiler.FileContents

final class OutputValidationSpec extends munit.FunSuite {

  private def convert(
      spec: String,
      validateOutput: Boolean,
      validateInput: Boolean = false,
      useEnumTraitSyntax: Boolean = false
  ) = OpenApiCompiler.compile(
    ToSmithyCompilerOptions(
      useVerboseNames = false,
      validateInput = validateInput,
      validateOutput = validateOutput,
      transformers = List.empty,
      useEnumTraitSyntax = useEnumTraitSyntax,
      debug = false,
      allowedRemoteBaseURLs = Set.empty,
      namespaceRemaps = Map.empty
    ),
    OpenApiCompilerInput.UnparsedSpecs(
      List(FileContents(NonEmptyList.of("input.yaml"), spec))
    )
  )

  TestUtils.allVersions.foreach { version =>
    test(s"$version output should be validated when specified") {
      val spec = s"""|openapi: '$version'
                     |info:
                     |  title: test
                     |  version: '1.0'
                     |paths:
                     |  /{test}:
                     |    get:
                     |      operationId: test
                     |      responses:
                     |        '200':
                     |          content:
                     |            application/json:
                     |              schema:
                     |                type: string
                     |""".stripMargin

      val resultExpectingSuccess = convert(spec, validateOutput = false)
      assert(resultExpectingSuccess.isInstanceOf[Success[_]])

      val resultExpectingFailure = convert(spec, validateOutput = true)
      resultExpectingFailure match {
        case Failure(ToSmithyError.SmithyValidationFailed(events), _) =>
          // Expecting a failure indicating that the "test" operation is invalid due to not having
          // an input member matching the `{test}` path segment.
          assertEquals(events.size, 1)
          assert(events.exists(_.getId() == "HttpLabelTrait"))
        case Failure(cause, _) =>
          fail(
            s"expected a SmithyValidationFailed but got a ${cause.getClass().getSimpleName()}"
          )
        case Success(_, _) =>
          fail("expected a failure")
      }
    }
  }

  TestUtils.allVersions.foreach { version =>
    List(false, true).foreach { useEnumTraitSyntax =>
      test(
        s"$version preserves colliding enum values (enum trait: $useEnumTraitSyntax)"
      ) {
        val spec = s"""|openapi: '$version'
                       |info: {title: test, version: '1.0'}
                       |paths: {}
                       |components:
                       |  schemas:
                       |    Value:
                       |      type: string
                       |      enum: [a-b, a_b, a_b_1, untouched]
                       |""".stripMargin
        convert(
          spec,
          validateOutput = true,
          validateInput = true,
          useEnumTraitSyntax = useEnumTraitSyntax
        ) match {
          case Success(errors, model) =>
            assertEquals(errors, Nil)
            if (useEnumTraitSyntax) {
              val values = model
                .expectShape(ShapeId.from("input#Value"))
                .expectTrait(classOf[EnumTrait])
                .getValues
                .asScala
                .map(_.getValue)
                .toList: @annotation.nowarn(
                "msg=class EnumTrait in package traits is deprecated"
              )
              assertEquals(values, List("a-b", "a_b", "a_b_1", "untouched"))
            } else {
              val values = model
                .expectShape(ShapeId.from("input#Value"), classOf[EnumShape])
                .getEnumValues
                .asScala
                .toMap
              assertEquals(
                values,
                Map(
                  "a_b" -> "a-b",
                  "a_b_2" -> "a_b",
                  "a_b_1" -> "a_b_1",
                  "untouched" -> "untouched"
                )
              )
            }
          case Failure(cause, _) =>
            fail("Expected successful enum conversion", cause)
        }
      }
    }
  }

  TestUtils.allVersions.foreach { version =>
    List(
      "string" -> "type: string, format: uuid, x-format: local-date",
      "integer" -> "type: integer, format: int32, x-format: year",
      "number" -> "type: number, format: double, x-format: duration",
      "unknown numeric format" -> "type: integer, format: custom, x-format: other",
      "enum" -> "type: string, format: email, x-format: password, enum: [red]"
    ).foreach { case (name, schema) =>
      test(s"$version reports conflicting formats on $name schemas") {
        val spec = s"""|openapi: '$version'
                       |info: {title: test, version: '1.0'}
                       |paths: {}
                       |components:
                       |  schemas:
                       |    Value: {$schema}
                       |""".stripMargin
        val restriction = ToSmithyError.Restriction(
          "Conflicting OpenAPI schema formats: format and x-format must match."
        )
        convert(spec, validateOutput = false, validateInput = true) match {
          case Success(errors, _) => assertEquals(errors, List(restriction))
          case Failure(cause, _)  => fail("Expected partial output", cause)
        }
        convert(spec, validateOutput = true, validateInput = true) match {
          case Failure(cause: ToSmithyError.Restriction, errors) =>
            assertEquals(cause, restriction)
            assertEquals(errors, Nil)
          case Failure(cause, _) =>
            fail("Expected a restriction failure", cause)
          case Success(_, _) => fail("Expected a restriction failure")
        }
      }
    }
  }

  List(
    (
      "multiple types",
      "type: [string, 'null']",
      "type (null and multiple types)"
    ),
    (
      "formatted enum",
      "type: string, format: date, enum: ['2026-09-17']",
      "enum with format or x-format"
    )
  ).foreach { case (name, schema, keyword) =>
    test(s"OpenAPI 3.1 $name fails when output validation is enabled") {
      val spec = s"""|openapi: '3.1.0'
                     |info:
                     |  title: test
                     |  version: '1.0'
                     |paths: {}
                     |components:
                     |  schemas:
                     |    Value: {$schema}
                     |""".stripMargin
      val restriction = ToSmithyError.Restriction(
        s"Unsupported OpenAPI 3.1 schema keywords: $keyword."
      )

      convert(spec, validateOutput = false, validateInput = true) match {
        case Success(errors, _) => assertEquals(errors, List(restriction))
        case Failure(cause, _)  => fail("Expected partial output", cause)
      }
      convert(spec, validateOutput = true, validateInput = true) match {
        case Failure(cause: ToSmithyError.Restriction, errors) =>
          assertEquals(cause, restriction)
          assertEquals(errors, Nil)
        case Failure(cause, _) => fail("Expected a restriction failure", cause)
        case Success(_, _)     => fail("Expected a restriction failure")
      }
    }
  }

  private def spec(version: TestUtils.OpenApiVersion, schemas: String*) =
    s"openapi: '$version'\ninfo: {title: t, version: '1'}\npaths: {}\ncomponents: {schemas: {${schemas.mkString(", ")}}}"
  private def validModel(version: TestUtils.OpenApiVersion, schemas: String*) =
    convert(spec(version, schemas: _*), validateOutput = true) match {
      case Success(errors, model) => assertEquals(errors, Nil); model
      case Failure(cause, _)      => fail("Expected valid output", cause)
    }
  private def restriction31(schema: String) =
    convert(spec(V3_1, schema), validateOutput = false) match {
      case Success(List(ToSmithyError.Restriction(message)), _) => message
      case other => fail(s"Expected one restriction, got $other")
    }
  private def shape(name: String) = ShapeId.from(s"input#$name")

  test("OpenAPI 3.1 converts map bounds and open objects") {
    val model = validModel(
      V3_1,
      "M: {type: object, additionalProperties: {type: string}, minProperties: 1}",
      "O: {properties: {a: {type: string}}, additionalProperties: true}"
    )
    assert(model.expectShape(shape("O")).isStructureShape)
    val length = model.expectShape(shape("M")).expectTrait(classOf[LengthTrait])
    assertEquals(length.getMin.get.longValue, 1L)
  }

  test("OpenAPI 3.1 reports objects it can't represent") {
    val open =
      restriction31("S: {properties: {a: {}}, additionalProperties: {}}")
    assert(open.startsWith("Unsupported OpenAPI 3.1 schema keywords: prop"))
    val pattern = restriction31("P: {type: object, patternProperties: {a: {}}}")
    assert(pattern.startsWith("Schema not supported"))
    val patternMap = restriction31(
      "M: {type: object, patternProperties: {a: {}}, additionalProperties: {}}"
    )
    assert(patternMap.startsWith("Schema not supported"))
  }

  TestUtils.allVersions.foreach { version =>
    test(s"$version keeps closed objects and referenced empty structures") {
      val closed = "{type: object, additionalProperties: false}"
      val model = validModel(
        version,
        s"M: {type: object, additionalProperties: $closed}",
        s"S: {type: object, properties: {value: $closed}}",
        "P: {properties: {a: {type: string}}, additionalProperties: false}"
      )
      List("MItem", "Value", "P").foreach(name =>
        assert(model.expectShape(shape(name)).isStructureShape)
      )
    }
  }

  test("empty structure removal keeps targets of retained payload wrappers") {
    import smithytranslate.compiler.internals._
    import smithytranslate.compiler.internals.postprocess.EmptyStructureToUnitTransformer
    def id(name: String) = DefId(Namespace(List("t")), Name.derived(name))
    def struct(name: String, targets: String*)(hints: Hint*) = {
      val member = MemberId(id(name), Segment.Derived(CIString("f")))
      val fields = targets.map(t => Field(member, id(t), hints.toList))
      Structure(id(name), fields.toVector, Vector.empty, Nil)
    }
    val definitions = EmptyStructureToUnitTransformer(
      IModel(
        Vector(
          struct("Holder", "Kept")(),
          struct("Kept", "Body")(Hint.Body),
          struct("Body")(),
          OperationDef(id("Op"), Some(id("Kept")), None, Vector())
        ),
        Vector.empty
      )
    ).definitions
    val kept = Vector("Holder", "Kept", "Body").map(id)
    assertEquals(definitions.collect { case s: Structure => s.id }, kept)
    val unit = DefId(Namespace(List("smithy", "api")), Name.stdLib("Unit"))
    assertEquals(
      definitions.collect { case o: OperationDef => o.input },
      Vector(Some(unit))
    )
  }

}
