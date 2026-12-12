package com.alecdorrington.iris
package prompt

import io.circe.Json

/**
  * A tool the model may ask to have run, as it is told of it: offered through
  * [[PromptRequest.tools]], for the host to run, where the model asks in
  * [[PromptResponse.toolCalls]] and the host answers with a
  * [[MessagePart.ToolResult]], or given to a query with what running it does,
  * as a [[RunnableTool]], for the query to run.
  *
  * @param name
  *   The name the model calls the tool by, unique among those offered.
  *
  * @param description
  *   The description of what the tool does, by which the model chooses it.
  *
  * @param parameters
  *   The [JSON Schema](https://json-schema.org) object describing the tool's
  *   arguments.
  */
final case class Tool
  (
    name: String,
    description: String,
    parameters: Json,
  )
