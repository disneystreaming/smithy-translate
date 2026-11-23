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

package smithytranslate.compiler
package internals
package openapi

import io.swagger.v3.oas.models.OpenAPI
import io.swagger.v3.oas.models.media.Schema
import scala.jdk.CollectionConverters._
import Primitive._

private[openapi] final class SchemaReader(openApi: OpenAPI) {
  val is31 = Option(openApi.getOpenapi).exists(_.startsWith("3.1."))
  private val scalarTypes = Set("string", "integer", "number", "boolean")
  private val supportedDialects = Set(
    "https://spec.openapis.org/oas/3.1/dialect/base",
    "https://json-schema.org/draft/2020-12/schema"
  )

  private def types(schema: Schema[_]): Set[String] = {
    if (is31) Option(schema.getTypes).fold(Set.empty[String])(_.asScala.toSet)
    else Option(schema.getType).toSet
  }

  object StringEnum {
    def unapply(schema: Schema[_]): Option[Vector[String]] =
      if (schema == null) None
      // In 3.0 Swagger creates a generic Schema for enum: [blue, null] instead of StringSchema
      // so our 3.0 logic misses this. Using SchemaReader instead, eventually 3.0
      // should be migrated to SchemaReader.
      else if (!is31 && !SchemaReader.this.unapply(schema).contains(PString))
        CaseEnum.unapply(schema)
      else if (types(schema) == Set("string")) {
        // TODO: Currently we apply the same logic as for 3.0,
        // as a result we drop nulls and emtpy enums which is incorrect.
        Option(schema.getEnum)
          .filterNot(_.isEmpty)
          .map(
            _.asScala
              .map(value => Option(value).map(_.toString).orNull)
              .toVector
          )
      } else None
  }

  // Swagger parses 3.1 objects as JsonSchema instead of MapSchema or ObjectSchema,
  // and wraps boolean additionalProperties in a JsonSchema. 3.0 keeps the
  // class-based extractors, eventually it should be migrated to SchemaReader.
  object MapOf {
    // TODO: 3.0 makes a document when allOf, oneOf or anyOf are also present,
    // and ignores patternProperties.
    def unapply(schema: Schema[_]): Option[Schema[_]] =
      if (!is31) CaseMap.unapply(schema)
      // Values matching patternProperties don't have to match the map value.
      else if (schema.getPatternProperties != null) None
      else additionalSchema(schema).filter(_ => isObjectType(schema))
  }

  object FreeForm {
    def unapply(schema: Schema[_]): Boolean =
      if (!is31) IsFreeForm.unapply(schema)
      else
        isPlainObject(schema) && additionalBoolean(schema).getOrElse(
          additionalSchema(schema).isEmpty && types(schema) == Set("object")
        )
  }

  object ObjectStructure {
    def unapply(schema: Schema[_]): Option[Schema[_]] =
      if (!is31) CaseObject.unapply(schema)
      // TODO: 3.0 turns properties with additionalProperties: true into a
      // document and loses the members.
      else if (hasProperties(schema)) Some(schema)
      else if (
        isPlainObject(schema) && additionalBoolean(schema).contains(false)
      )
        Some(schema)
      else None
  }

  // TODO: 3.0 maps drop these keywords and read minItems and maxItems instead.
  def mapLength(schema: Schema[_]): Option[Hint.Length] = {
    val min = Option(schema.getMinProperties).map(_.toLong)
    val max = Option(schema.getMaxProperties).map(_.toLong)
    if (min.isDefined || max.isDefined) Some(Hint.Length(min, max)) else None
  }

  private def additionalBoolean(schema: Schema[_]): Option[Boolean] =
    schema.getAdditionalProperties match {
      case value: java.lang.Boolean => Some(value.booleanValue)
      case value: Schema[_]         =>
        Option(value.getBooleanSchemaValue).map(_.booleanValue)
      case _ => None
    }

  private def additionalSchema(schema: Schema[_]): Option[Schema[_]] =
    schema.getAdditionalProperties match {
      case value: Schema[_] if value.getBooleanSchemaValue == null =>
        Some(value)
      case _ => None
    }

  private def hasProperties(schema: Schema[_]): Boolean =
    Option(schema.getProperties).exists(!_.isEmpty)

  private def isObjectType(schema: Schema[_]): Boolean =
    types(schema).subsetOf(Set("object"))

  // A document or empty structure can't represent these keywords. Without this
  // check they would be silently dropped.
  // TODO: 3.0 ignores most of them, or parses them into another schema class.
  private def isPlainObject(schema: Schema[_]): Boolean =
    !hasProperties(schema) &&
      isObjectType(schema) &&
      List[Any](
        schema.get$ref,
        schema.getAllOf,
        schema.getOneOf,
        schema.getAnyOf,
        schema.getNot,
        schema.getEnum,
        schema.getConst,
        schema.getPatternProperties,
        schema.getPropertyNames,
        schema.getUnevaluatedProperties,
        schema.getIf,
        schema.getDependentSchemas,
        schema.getDependentRequired
      ).forall(_ == null)

  // TODO: Support integer enums in both versions.
  // Their enum constraints are currently ignored.
  def unapply(schema: Schema[_]): Option[Primitive] =
    if (isScalarSchema(schema)) primitive(schema) else None

  private def isScalarSchema(schema: Schema[_]): Boolean =
    schema != null &&
      types(schema).size == 1 && types(schema).exists(scalarTypes) &&
      // References and compositions belong to other conversion branches.
      schema.get$ref == null &&
      schema.getAllOf == null && schema.getOneOf == null &&
      schema.getAnyOf == null && (!is31 || schema.getNot == null)

  private def primitive(schema: Schema[_]): Option[Primitive] = {
    val format = Option(schema.getFormat)
    val xFormat = getXFormat(schema)
    def hasFormat(value: String): Boolean =
      format.contains(value) || xFormat.contains(value)

    types(schema).toList match {
      case "string" :: Nil =>
        format match {
          case Some("uuid")               => Some(PUUID)
          case Some("date")               => Some(PDate)
          case Some("date-time")          => Some(PDateTime)
          case Some("email" | "password") => Some(PString)
          case Some("byte" | "binary")    => if (is31) None else Some(PBytes)
          case Some("timestamp")          => Some(PTimestamp)
          case _                          =>
            // TODO: Revisit the PString fallback for unknown formats in the next
            // breaking release - numeric types return None instead as well.
            List(
              "local-date" -> PLocalDate,
              "local-time" -> PLocalTime,
              "local-date-time" -> PLocalDateTime,
              "offset-date-time" -> POffsetDateTime,
              "offset-time" -> POffsetTime,
              "zone-id" -> PZoneId,
              "zone-offset" -> PZoneOffset,
              "zoned-date-time" -> PZonedDateTime,
              "year-month" -> PYearMonth,
              "month-day" -> PMonthDay
            ).collectFirst {
              case (name, primitive) if hasFormat(name) =>
                primitive
            }.orElse(Some(PString))
        }
      case "integer" :: Nil =>
        if (hasFormat("year")) Some(PYear)
        else
          format match {
            case Some("int16")        => Some(PShort)
            case Some("int32") | None => Some(PInt)
            case Some("int64")        => Some(PLong)
            case _                    => None
          }
      case "number" :: Nil =>
        if (hasFormat("duration")) Some(PDuration)
        else
          format match {
            case Some("float")         => Some(PFloat)
            case Some("double") | None => Some(PDouble)
            case _                     => None
          }
      case "boolean" :: Nil => Some(PBoolean)
      case _                => None
    }
  }

  private def getXFormat(schema: Schema[_]): Option[String] =
    Option(schema.getExtensions)
      .flatMap(extensions => Option(extensions.get("x-format")))
      .map(_.toString)

  private def hasConflictingFormats(schema: Schema[_]): Boolean =
    Option(schema.getFormat).exists(format =>
      getXFormat(schema).exists(_ != format)
    )

  /** Check whether a schema is supported.
    */
  def restriction(schema: Schema[_]): Option[ToSmithyError.Restriction] = {
    // TODO: Support converting 3.0 scalar constraints such as `not` and
    // `multipleOf`, or report them as errors.
    // For now, primitive conversion ignores these constraints.
    if (isScalarSchema(schema) && hasConflictingFormats(schema))
      Some(
        ToSmithyError.Restriction(
          "Conflicting OpenAPI schema formats: format and x-format must match."
        )
      )
    else if (!is31) None
    else if (schema == null)
      Some(ToSmithyError.Restriction("Schema not supported:\nnull"))
    // OpenAPI 3.1 handling
    else {
      val declaredTypes = types(schema)
      val isScalar =
        declaredTypes.size == 1 && declaredTypes.exists(scalarTypes)
      val unsupported = unsupportedKeywords(schema)
      val refSiblings = unsupported ++ present(
        "type" -> schema.getTypes,
        "enum" -> schema.getEnum,
        "format" -> schema.getFormat,
        "minimum" -> schema.getMinimum,
        "maximum" -> schema.getMaximum,
        "minLength" -> schema.getMinLength,
        "maxLength" -> schema.getMaxLength,
        "pattern" -> schema.getPattern,
        "description" -> schema.getDescription,
        "example" -> schema.getExample,
        "externalDocs" -> schema.getExternalDocs
      )
      val contextKeywords = present(
        s"$$schema" -> schema.get$schema,
        "$id" -> schema.get$id
      ) ++ Option(openApi.getJsonSchemaDialect)
        .filterNot(supportedDialects)
        .map(_ => "jsonSchemaDialect")
        .toList
      val keywords =
        if (contextKeywords.nonEmpty) contextKeywords
        else if (declaredTypes.size > 1 || declaredTypes.contains("null"))
          List("type (null and multiple types)")
        else if (schema.get$ref != null && refSiblings.nonEmpty)
          List("$ref siblings")
        else if (isScalar) {
          val diagnosticFormat =
            if (primitive(schema).isEmpty) List("format") else Nil
          val enumRestrictions =
            if (
              declaredTypes == Set("string") &&
              StringEnum.unapply(schema).isDefined &&
              !primitive(schema).contains(PString)
            ) List("enum with format or x-format")
            else Nil
          unsupported ++ diagnosticFormat ++ enumRestrictions
        }
        // TODO: 3.0 turns this into a map and loses the members.
        else if (hasProperties(schema) && additionalSchema(schema).isDefined)
          List("properties with schema-valued additionalProperties")
        else Nil

      if (keywords.isEmpty) None
      else
        Some(
          ToSmithyError.Restriction(
            s"Unsupported OpenAPI 3.1 schema keywords: ${keywords.mkString(", ")}."
          )
        )
    }
  }

  private def present(fields: (String, Any)*): List[String] =
    fields.collect { case (name, value) if value != null => name }.toList

  private def unsupportedKeywords(schema: Schema[_]): List[String] = {
    val fields = present(
      "const" -> schema.getConst,
      "multipleOf" -> schema.getMultipleOf,
      "exclusiveMinimum" -> schema.getExclusiveMinimumValue,
      "exclusiveMaximum" -> schema.getExclusiveMaximumValue,
      "exclusiveMinimum" -> schema.getExclusiveMinimum,
      "exclusiveMaximum" -> schema.getExclusiveMaximum,
      "allOf" -> schema.getAllOf,
      "anyOf" -> schema.getAnyOf,
      "oneOf" -> schema.getOneOf,
      "not" -> schema.getNot,
      "if" -> schema.getIf,
      "then" -> schema.getThen,
      "else" -> schema.getElse,
      "contentEncoding" -> schema.getContentEncoding,
      "contentMediaType" -> schema.getContentMediaType,
      "contentSchema" -> schema.getContentSchema,
      "properties" -> schema.getProperties,
      "patternProperties" -> schema.getPatternProperties,
      "additionalProperties" -> schema.getAdditionalProperties,
      "unevaluatedProperties" -> schema.getUnevaluatedProperties,
      "propertyNames" -> schema.getPropertyNames,
      "minProperties" -> schema.getMinProperties,
      "maxProperties" -> schema.getMaxProperties,
      "required" -> schema.getRequired,
      "dependentSchemas" -> schema.getDependentSchemas,
      "dependentRequired" -> schema.getDependentRequired,
      "items" -> schema.getItems,
      "prefixItems" -> schema.getPrefixItems,
      "additionalItems" -> schema.getAdditionalItems,
      "unevaluatedItems" -> schema.getUnevaluatedItems,
      "contains" -> schema.getContains,
      "minContains" -> schema.getMinContains,
      "maxContains" -> schema.getMaxContains,
      "minItems" -> schema.getMinItems,
      "maxItems" -> schema.getMaxItems,
      "uniqueItems" -> schema.getUniqueItems,
      "default" -> schema.getDefault,
      "examples" -> schema.getExamples,
      "nullable" -> schema.getNullable,
      "readOnly" -> schema.getReadOnly,
      "writeOnly" -> schema.getWriteOnly,
      "deprecated" -> schema.getDeprecated,
      "xml" -> schema.getXml,
      "discriminator" -> schema.getDiscriminator,
      "$id" -> schema.get$id,
      s"$$schema" -> schema.get$schema,
      "$anchor" -> schema.get$anchor,
      "$dynamicAnchor" -> schema.get$dynamicAnchor,
      "$vocabulary" -> schema.get$vocabulary
    )
    // The parser stores unknown JSON Schema keywords alongside x- extensions.
    val unknown = Option(schema.getExtensions).toList.flatMap(
      _.keySet.asScala.filterNot(_.startsWith("x-")).toList.sorted
    )
    fields ++ unknown
  }
}
