package com.alecdorrington.iris
package query

import scala.annotation.ConstantAnnotation
import scala.quoted.*

/**
  * Describes a type, a case or a field to the model, in the [[Schema]] derived
  * of it: a case class, sealed trait or enum, a case of one, a field of a case
  * class, or a type a schema is converted to by [[Schema.imap]] or
  * [[Schema.emap]]. A field's words come before its type's own, so that the
  * model reads both, and several on one are paragraphs, in order:
  *
  * {{{
  * @prompt("A review of an essay, for its author.")
  * case class Review(
  *   summary: String,
  *   @prompt("Out of ten, where five is passable.")
  *   score: Int,
  * )
  * }}}
  *
  * A comment says nothing to the model: only these words do.
  *
  * @param text
  *   The words, a constant, so that a schema reads alike wherever it is
  *   derived.
  */
final class prompt(val text: String) extends ConstantAnnotation

/**
  * What [[prompt]] says of a type.
  *
  * @param description
  *   The words on the type itself.
  *
  * @param fields
  *   The words on each of its fields that has any, by the field's name.
  */
private[iris] final case class Prompts
  (
    description: Option[String],
    fields: Map[String, String],
  )

private[iris] object Prompts:

  /**
    * What [[prompt]] says of a type and of its primary constructor's fields,
    * read as the type is compiled, wherever it was.
    */
  inline def of[A]: Prompts = ${ prompts[A] }

  private def prompts[A : Type](using Quotes): Expr[Prompts] =
    import quotes.reflect.*
    val tpe    = TypeRepr.of[A].dealias
    val fields = tpe.typeSymbol.primaryConstructor.paramSymss.flatten
    // A case of no fields is a value, whose class is its enum's, or an object.
    val value = tpe.termSymbol
    val own   =
      if value.exists then words(value).orElse(words(value.moduleClass))
      else words(tpe.typeSymbol)
    val named = fields.flatMap(field => words(field).map(field.name -> _))
    '{ Prompts(${ Expr(own) }, ${ Expr(named.toMap) }) }

  /**
    * The words of a symbol's every [[prompt]], as paragraphs, in the order
    * written, which is the reverse of that the compiler lists them in.
    */
  private def words
    (using Quotes)
    (symbol: quotes.reflect.Symbol)
    : Option[String] = symbol
    .annotations
    .reverse
    .map(_.asExpr)
    .collect { case '{ new `prompt`($text) } => constant(text, symbol.name) }
    .reduceOption((first, second) => s"$first\n\n$second")

  /**
    * The words a [[prompt]] was written with. The error names what they
    * describe rather than point at them, as they may lie in a source compiled
    * earlier.
    */
  private def constant
    (text: Expr[String], described: String)
    (using Quotes)
    : String = text
    .value
    .getOrElse(
      quotes
        .reflect
        .report
        .errorAndAbort(
          s"The words of @prompt on $described are no constant, as a literal or a final val is, so its schema would not read alike wherever it is derived.",
        ),
    )
