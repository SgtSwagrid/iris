package com.alecdorrington.iris
package query

import cats.Monad
import cats.syntax.all.*
import com.alecdorrington.iris.prompt.*
import io.circe.{Decoder, DecodingFailure, Json, JsonObject}
import io.circe.parser.parse
import io.circe.syntax.*

/**
  * Calls of tools asked for together, as the model writes them in one call of
  * the tool [[Action.tool]] gives: run with no request to the model between
  * them, in turn or at once, a later call able to use an earlier one's result.
  */
enum Action:

  /**
    * One call of a tool.
    *
    * @param tool
    *   The name of the tool.
    *
    * @param arguments
    *   The arguments, as the tool takes them. A string in them that is `$` and
    *   the name an earlier call gave its result is replaced by that result.
    *
    * @param as
    *   The name the call gives its result, for later calls to use, or `None`.
    */
  case Call
    (
      tool: String,
      arguments: Json,
      as: Option[String] = None,
    )

  /**
    * Actions run in turn, each able to use the results named before it.
    *
    * @param actions
    *   The actions, in the order they run.
    */
  case Sequential(actions: List[Action])

  /**
    * Actions run at once, none able to use a result another of them names.
    *
    * @param actions
    *   The actions, in the order their results are given.
    */
  case Parallel(actions: List[Action])

object Action:

  /** The name of the tool through which the model asks for an action. */
  val name: String = "actions"

  /**
    * Gives tools as one more tool, through which the model asks for several of
    * their calls together, as an [[Action]]: Iris runs them with no request to
    * the model between them, in turn or at once as the model says, and tells it
    * every result together, in the shape of the action, a call's result a
    * string and a `Sequential`'s or a `Parallel`'s a list. An action naming a
    * tool not among these, or giving two results one name, is told to the model
    * with nothing run. Give a query this tool beside the tools themselves, or
    * in place of them.
    *
    * {{{
    * prompt.query[Review].withTools(dictionary, Action.tool(dictionary, thesaurus))
    * }}}
    *
    * @tparam F
    *   The effect type.
    *
    * @param tools
    *   The tools an action may call.
    *
    * @return
    *   A tool running the actions the model asks for.
    */
  def tool[F[_] : Monad : cats.Parallel]
    (tools: RunnableTool[F]*)
    : RunnableTool[F] =
    val box = Toolbox(tools.toList)
    RunnableTool(
      Tool(
        name,
        description,
        parameters(tools.toList.map(_.tool)),
      ),
      arguments =>
        read(arguments)
          .flatTap(checked(box.names, Set.empty, _))
          .fold(
            why => s"The action could not be run:\n$why".pure[F],
            ran(box, _, Map.empty).map(_._1.noSpaces),
          ),
    )

  private val description: String =
    "Runs several calls of other tools together, with no reply from you " +
      "between them. An action is a `Call`, one call of a tool with the " +
      "arguments that tool takes; a `Sequential`, actions run in turn; or a " +
      "`Parallel`, actions run at once. A call may name its result with " +
      "`as`, and a later call may use it: a string in its arguments that is " +
      "`$` and that name, as \"$name\", is replaced by the result. A name is " +
      "given once its call has run, so never to the actions run at once " +
      "beside it. The result is in the shape of the action: a string for a " +
      "call, and a list, in order, for a `Sequential` or a `Parallel`."

  /** The action in a call's arguments, or why they hold none. */
  private def read(arguments: String): Either[String, Action] = parse(arguments)
    .leftMap(_ => "Its arguments are not JSON.")
    .flatMap(ValueReader.decoded(reading.at("action"), _))

  private val reading: Decoder[Action] = Decoder.instance(cursor =>
    cursor.keys.map(_.toList) match
      case Some(List("Call")) => cursor.downField("Call").as(using calling)
      case Some(List("Sequential")) =>
        grouped(cursor, "Sequential").map(Sequential(_))
      case Some(List("Parallel")) =>
        grouped(cursor, "Parallel").map(Parallel(_))
      case _ => Left(DecodingFailure(
          "An action is an object holding one of `Call`, `Sequential` and " +
            "`Parallel`.",
          cursor.history,
        )),
  )

  private val calling: Decoder[Action] =
    Decoder.forProduct3("tool", "arguments", "as")(
      (
        tool: String,
        arguments: JsonObject,
        as: Option[String],
      ) =>
        Call(
          tool,
          Json.fromJsonObject(arguments),
          as,
        ),
    )

  private def grouped
    (cursor: io.circe.HCursor, label: String)
    : Decoder.Result[List[Action]] = cursor
    .downField(label)
    .downField("actions")
    .as(using Decoder.decodeList(using reading))

  /**
    * The names an action's calls give their results, beside those `named`
    * already, or why it cannot be run: a tool not among those `known`, or a
    * name given twice.
    */
  private def checked
    (
      known: Set[String],
      named: Set[String],
      action: Action,
    )
    : Either[String, Set[String]] = action match
    case Call(tool, _, _) if !known(tool) =>
      Left(s"There is no tool named `$tool` for an action to call.")
    case Call(_, _, as)      => as.filter(named).map(twice).toLeft(named ++ as)
    case Sequential(actions) => actions.foldLeftM(named)(checked(known, _, _))
    case Parallel(actions)   => actions
        .traverse(checked(known, named, _).map(_ -- named))
        .flatMap(added =>
          val names = added.flatMap(_.toList)
          names
            .diff(names.distinct)
            .headOption
            .map(twice)
            .toLeft(named ++ names),
        )

  private def twice(name: String): String =
    s"Two calls give their results the name `$name`."

  /**
    * Runs an action, giving its results in its shape, and the results named
    * once it has run, beside those `named` before it.
    */
  private def ran[F[_] : Monad : cats.Parallel]
    (
      box: Toolbox[F],
      action: Action,
      named: Map[String, String],
    )
    : F[(Json, Map[String, String])] = action match
    case Call(tool, arguments, as) => box
        .run(MessagePart.ToolCall(
          "",
          tool,
          filled(arguments, named).noSpaces,
        ))
        .map(result =>
          Json.fromString(result.output) ->
            (named ++ as.map(_ -> result.output)),
        )
    case Sequential(actions) => actions
        .foldLeftM(Vector.empty[Json] -> named):
          case ((results, named), action) => ran(box, action, named).map(
              (result, named) => (results :+ result) -> named,
            )
        .map((results, named) => Json.fromValues(results) -> named)
    case Parallel(actions) => actions
        .parTraverse(ran(box, _, named))
        .map(all =>
          Json.fromValues(all.map(_._1)) -> all.foldLeft(named)(_ ++ _._2),
        )

  /** Arguments with each string naming a result replaced by that result. */
  private def filled
    (
      arguments: Json,
      named: Map[String, String],
    )
    : Json = arguments.fold(
    arguments,
    _ => arguments,
    _ => arguments,
    text =>
      Option
        .when(text.startsWith("$"))(text.drop(1))
        .flatMap(named.get)
        .fold(arguments)(Json.fromString),
    values => Json.fromValues(values.map(filled(_, named))),
    fields => Json.fromJsonObject(fields.mapValues(filled(_, named))),
  )

  /**
    * The schema of the tool's arguments, an action: a `Call` of each tool, its
    * arguments that tool's own parameters, or a group of actions. Each tool's
    * definitions are kept apart under its name, as two tools may each define a
    * type of one name.
    */
  private def parameters(tools: List[Tool]): Json = closed(
    List("action" -> pointing("Action")),
    List("action"),
  ).deepMerge(Json.obj(
    "$defs" -> Json.fromFields(
      ("Action" -> Json.obj(
        "anyOf" ->
          (tools.map(call) ++ List(
            group("Sequential", "Actions run in turn."),
            group("Parallel", "Actions run at once."),
          )).asJson,
      )) :: tools.flatMap(definitions),
    ),
  ))

  /** A call of one tool, its arguments as the tool's parameters say. */
  private def call(tool: Tool): Json = tagged(
    "Call",
    closed(
      List(
        "tool" -> Json.obj(
          "type" -> "string".asJson,
          "enum" -> List(tool.name).asJson,
        ),
        "arguments" -> scoped(
          tool,
          tool.parameters.mapObject(_.remove("$defs")),
        ),
        "as" -> Json.obj(
          "type"        -> "string".asJson,
          "description" ->
            "A name for the result, for later calls to use.".asJson,
        ),
      ),
      List("tool", "arguments"),
    ),
  )

  private def group(label: String, description: String): Json = tagged(
    label,
    closed(
      List(
        "actions" -> Json.obj(
          "type"        -> "array".asJson,
          "items"       -> pointing("Action"),
          "description" -> description.asJson,
        ),
      ),
      List("actions"),
    ),
  )

  /** A tool's definitions, each under the tool's name and its own. */
  private def definitions(tool: Tool): List[(String, Json)] = tool
    .parameters
    .hcursor
    .downField("$defs")
    .as[JsonObject]
    .toOption
    .toList
    .flatMap(_.toList)
    .map((name, schema) => s"${ tool.name }.$name" -> scoped(tool, schema))

  /** A tool's schema with each reference to its definitions under its name. */
  private def scoped(tool: Tool, schema: Json): Json = schema.fold(
    schema,
    _ => schema,
    _ => schema,
    _ => schema,
    values => Json.fromValues(values.map(scoped(tool, _))),
    fields =>
      Json.fromFields(
        fields
          .toList
          .map:
            case ("$ref", target) => "$ref" ->
                target
                  .asString
                  .filter(_.startsWith(local))
                  .fold(target)(to =>
                    Json.fromString(
                      s"$local${ tool.name }.${ to.drop(local.length) }",
                    ),
                  )
            case (name, value) => name -> scoped(tool, value),
      ),
  )

  private val local: String = "#/$defs/"

  private def pointing(name: String): Json =
    Json.obj("$ref" -> s"$local$name".asJson)

  /** An object holding a case under its name, as Iris tags every case. */
  private def tagged(label: String, schema: Json): Json =
    closed(List(label -> schema), List(label))

  /** An object of exactly the given properties. */
  private def closed
    (
      properties: List[(String, Json)],
      required: List[String],
    )
    : Json = Json.obj(
    "type"                 -> "object".asJson,
    "properties"           -> Json.obj(properties*),
    "required"             -> required.asJson,
    "additionalProperties" -> false.asJson,
  )
