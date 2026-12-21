# CLAUDE.md

Iris's core (`iris-core`): the `prompt` layer, queries, workflows, conversations, usage, money and
schemas, with no provider, no HTTP and no code of one platform's. The repository's [CLAUDE.md](../CLAUDE.md) describes the whole, and
what every module shares.

- A query, `prompt.query[A : Schema]` (a `QueryWorkflow`), reads every type one way, `String` included, and always gives a
  `QueryResponse[F, A]`: its `value`, an `A` (a response calling a tool is asked again, as an unreadable one is),
  and `attempts`, every response the query took, the last the one the value was read from. Tool calls count only under `ToolCall`,
  `Completed` or `StopSequence` (`ValueReader.calledTools`), never under a refusal or the token limit. Never read one type differently from another, as
  0.2's `Answer` type class once did, nor give some types a different result: the user wants every ask
  uniform. The provider's own response is a `PromptResponse`, which a prompt's `send` and `warmCache` give. A query is built on
  its prompt service alone, provider-agnostic, passing `ValueReader.asked` its `send` as a function: the schema is asked for in words closing the
  last user message (never the system message, so a cached prefix is sent alike), not through a provider's
  native structured output. It stays after every breakpoint of the host's, so is never cached with the host's
  prefix (only within an ask, by a round's, above), by the user's choice on the
  evidence of a live measurement (2026-10-28, Claude Haiku, Sonnet and Opus 5.5, 144 asks over pieces of 100 to
  2,800 tokens). Moved before the varying content, at the last breakpoint, it was followed as reliably (every
  ask read at the first attempt either way) and saved about 600 input tokens a request, some 3–5% of a long
  review's cost, but it would lose a continuing conversation's cached prefix (the schema is not kept in its
  history), make `warmCache` take the type, and shifted Haiku's reviews somewhat. Revisit only on new evidence.
  An unreadable reply is answered with every decoding failure (decoders accumulate)
  and asked again, `attempts` requests in all, then `QueryError.Unreadable`, carrying every response. A reply asking
  for a tool, by its stop reason or its calls (OpenAI says `stop` for a forced call), is given at once with no
  answer. One stopped at `MaxTokens` or an `Other` reason, or blank, fails at once, before any reading, as what
  parses of a cut reply may be cut (`4` of `42`): an identical conversation is never resent. A stop sequence is read, and
  asked again if it can't be, the model told so, as only Anthropic reports one and others would read it as
  complete. A conversation `Conversation.unanswerable` refuses (no messages, a silent one, or none of the user's) is sent
  uninstructed, so `JsonHttp.refuseUnanswerable` refuses it with the provider's name before any request; a conversation
  ending with the model's message gets the schema prompt in a user message after it, so the model answers afresh
  (the user chose this over continuing a prefill). `QueryResponse.usage` totals every response's. `UnreadableResponse`'s message carries neither the responses nor `detail`, which is what
  the model was told, circe's own failures, which quote the reply's values, so hosts may log it. JSON is read
  from the whole reply, then its last fence, and nowhere else (the user chose this over finding JSON amid prose),
  so a fence inside a JSON string is never taken.
- A `Message` is one case per owner (`Message.User`, `Message.Model`, `Message.Tool`; the user chose this over a
  `Role` beside any parts), each holding only that owner's parts: `UserPart` (text, media), `ModelPart` (text, tool
  calls) and `ToolPart` (tool results), sealed traits the part case classes extend, `CacheBreakpoint` all three. What
  every owner's message does alike goes through `Message.edited`, a polymorphic function over its parts given the
  breakpoint, the one part every owner writes. The tools' results are their own message (`toolSays`), never the
  user's: Anthropic and Gemini have no role for them, so a tool message and any user message after it are sent as
  one user turn, results first (`JsonHttp.turns`, which runs messages of one role in a row together before
  `Message.separated`), and OpenAI sends one `tool` message per result. Gemini's count keeps its system message a
  user content of its own, as before. A tool call's `arguments` are the text the model wrote, never parsed by a
  provider reading a reply (a streamed call's fragments are joined, `{}` where none came): what reads them, as
  `RunnableTool.of` and emit do, tells the model when they are no JSON. Anthropic and Gemini take them as an
  object, so refuse a call whose arguments are none before any request (`JsonHttp.refuseUnreadableArguments`).
- What goes in is a `Content[A]` everywhere: `String` as text, a value with a `Schema` as its
  JSON, else an `Encoder`'s JSON, and a type's own given `Content` ahead of all (being monomorphic), each written as
  text (`MessagePart.Text`); a part goes in as itself where its message holds its kind, and nowhere else. `NotGiven`s
  keep the givens apart, `Schema` winning (a derived one too), so a value is said as the schema the model is told
  describes it. `Conversation.userSays` and a conversation's `userSays`/`modelSays` take `into[UserPart]*` and `into[ModelPart]*` (Scala 3.9's
  `scala.Conversion.into`), so values of any kinds mix in one call, each converted by `UserPart.fromContent` or `ModelPart.fromContent`, an
  `inline given` summoning its `Content` with `summonInline`: an `into` parameter needs no
  `scala.language.implicitConversions` where it is called, which a plain `Conversion` would (a feature warning,
  fatal in CI), and the inline summon reports `Content`'s own `@implicitNotFound` at the argument, where a
  `using` clause would leave a bare type mismatch. A spliced list must already be of parts (`values.map(MessagePart.of)*`).
  `fromContent` lies in `UserPart`'s and `ModelPart`'s implicit scope, as it must for a caller's `into` call to find it, so it converts
  wherever one is expected: `val p: UserPart = "text"` compiles with a feature warning (an error under `WERROR`)
  where it was a type mismatch. Only `into` parameters take a value unwarned.
  No type text may be (`NotGiven[String <:< A]`) is said as JSON: `List("a", 1.5).map(MessagePart.of)` infers
  `String | Double`, which has a schema, and must still be refused. A single-turn prompt is `Conversation.userSays(content*)`, the
  companion's beside the instance's, never an overload of `Conversation.apply`, which would capture `Conversation(messages)` (the
  case class's own `apply` needs the default `instructions`, so loses). `Content`'s givens for a schema and an encoder
  refuse parts (`NotGiven[A <:< MessagePart]`), so that a part of another owner's kind, as a tool call given to
  `userSays`, is refused rather than said as JSON.
- Media types are `MediaType` cases, as models are `Model` cases: `MediaType.Listed` (the pictures and PDFs
  more than one provider takes) and `MediaType.Other`, made only by `MediaType.of` (lower case, parameters
  dropped), so that a listed name is always its listed case. Anthropic and OpenAI each list the media they take
  (`media`) and refuse any other with `PromptError.Unsupported` through `JsonHttp.refuseUnsupportedMedia`; Gemini takes many
  more (audio, video) and is sent any, judging for itself. OpenAI's chat completions also take PDFs as `file`
  parts, which Iris does not send yet (unverified: whether `file_data` needs a `data:` prefix and a
  `filename`).
- `Schema` is one type class of schema, encoder and decoder, so the three cannot disagree; never derive one
  from a circe codec, which says nothing of its JSON (the user chose a compile error over an any-JSON schema).
  Each schema holds its `parts` and an `outline`, its own JSON given how to write each part, from which `rendered`
  finds recurring types for `$defs`; there is no enum of shapes (the user chose this). Any case class, sealed
  trait or enum is derived wherever it is needed, by `DerivedSchemas`' `derivedSchema`, but never over a circe
  `Encoder` of its own (`NotGiven[Encoder[A]]`), which says how it is written already, so `Content` says it as
  that writes it (review found auto-derivation sending `NonEmptyList` as head and tail); `derives Schema` derives
  one anyway. Any union or literal type is given by `alternativeSchema` (the `Alternatives` macro); a trait `Schema` extends, so every given of `Schema`'s
  own outranks them by inheritance, as does a type's own given in its companion by being monomorphic. Both are
  `transparent inline`, as is everything they expand (`derived`, `summoned`, `Alternatives.of`): only a
  transparent expansion fails during implicit search, so that a type with a field of no schema has none
  (`NotGiven` holds, and `Content` falls back to its `Encoder`), where a non-transparent one would claim every type
  and fail later. Fields and cases are summoned by `summonAll`, a compiler intrinsic, in one inline level: each
  nested expansion counts towards `-Xmax-inlines` (32), so a recursive helper per field reached it at about eight
  nested types. `derived` ties recursion with a local `given Schema[A] = self` (marked `@unused`, which
  `-Wunused` flags where nothing recurs), so a recursive type needs no `derives`, and fields are summoned lazily
  so that it can be made before the fields referring to it; it renders a recursive type into `$defs`. Defaults
  come from the companion's public `$lessinit$greater$default$N` getters (`Defaults`; a private constructor's
  are skipped, as they cannot be called where a type is derived), which make a field optional and are read
  where it is left out, but are never shown in the schema, which must be the same on every ask to be cached
  (a default may be `UUID.randomUUID()`); an optional field is left out only where reading it back gives the
  same. A union is tagged, as a sealed trait is, under each alternative's name (short unless two clash, a
  literal's its value), as reading untagged JSON as the first alternative that reads it took a `Cat` for a
  `Dog`; only a union of literals alone is untagged, its values being distinct. Its alternatives must have
  distinct erased classes, as a value is written as the first whose runtime test it passes. Circe's `Json`
  has no schema, by the user's choice that the model is never told nothing. Constraints (minimum, pattern)
  stay in `@prompt`'s words and `described` (the user chose this over annotations of their own or Iron for
  now). A type is told apart
  by its `TypeName`, its full name with its type arguments applied, never by identity (a generic recursive
  type's given is a `def`, so it would never meet itself) nor by simple name (two `User`s, or `Tree[Int]` beside
  `Tree[String]`, would share a definition). A generic type is derived once for every argument, so the `TypeName`
  macro names its arguments at runtime from their own `Schema` instances. Definitions are shown by short
  name, in full only where two short names clash, in parentheses (`Tree(Int)`), which a `$ref` may hold. Cases of a sealed trait are
  externally tagged (`{"Circle":{...}}`), or just their names where none has fields. Descriptions come from
  `@prompt` alone (`query/prompt.scala`), never a comment: the user's choice (2026-12-06), so that no comment
  defines behaviour, where Scaladoc was read through Cadmus, which core no longer depends on. `Prompts.of`, a
  macro of Iris's own, reads a type's annotations, kept in TASTy, so a type is described wherever it was
  compiled, with no `-Xread-docs`: a class's or opaque type's from its symbol, a case of no fields from its
  value or object (never its class, which is its enum's), and a field's from the primary constructor's
  parameter, which `record` aligns with the `Mirror`'s labels. The words must be a constant (`Expr.value`; Scala
  3.9 does not hold a `ConstantAnnotation` to that itself), a compile error naming what they describe
  otherwise, and several on one symbol are paragraphs in the order written, the reverse of the compiler's list
  (tested across modules by `ElsewhereSuite`). A field's words always come before its type's own description,
  never in place of it (the user wants the model to read both), joined as paragraphs, then any `described`
  words. The annotation is lower case, as the user wrote it, and lies in `query`, as the root package holds the
  package `prompt`. A `@prompt` is always written on a line of its own (the user's style, 2026-12-06), above the type,
  case or field it describes, in sources, README and Scaladoc alike; Scalafmt runs two in a row together, so
  those are kept apart with `// format: off`. `imap`/`emap` are inline so as to read the target type's. Test derivation from
  outside the package (`SchemaSuite` is in `com.alecdorrington.example`), as inline code reaches private
  helpers only through accessors.
- A value holding an `fs2.Stream` (`Schema.gradual`) is given through tools, never read from JSON still being
  written: the user's design (2026-12-06), so that Iris parses only whole JSON, with circe, and `PartialParser`,
  `LiveReader`, `Arrival` and the placeholders they threaded through every decoder are gone. `Emitter.read`
  offers `emit`, taking a stream's name and a list of its next elements (the user's signature, where the
  agent's earlier `emit` took one element a call), and `done`, and reads each call as it arrives
  (`PromptEvent.Part.Call`, from `ProviderEvent.ToolCall`, each once whole, Anthropic's and OpenAI's argument
  fragments gathered by a `PartialToolCall`, so elements reach their stream within a response, not at its end). Every
  answer begins as the stream `root`, never a special case (the user's): its elements are the answer's own where
  the answer is a stream (`Schema.streamed`, kept by `imap` and `emap`, so a wrapper of a stream is one), read by
  decoding the handle `"$root"`, and otherwise `root` takes the answer alone, the value its first element
  (`Emitter.answer`). A stream within an element is a handle the model writes in its place, `"$name"`, a name of
  its choosing that never reaches the caller, and later calls emit to that name (given with or without the `$`,
  which is stripped). So a stream may lie anywhere, within a list, a map or another stream, and recursive
  types need nothing more. Emission is breadth first (the user's rule): a name takes elements only once an
  element holding its handle was taken (`Progress.named`, name to elements' schema), and one emitted to earlier
  is refused (`Emitter.unnamed`), as is a handle naming a stream as another does, `root` among them
  (`Emitter.renamed`). A schema's decoder is built from what gives a handle's stream, by its name
  (`Schema.Streams`, `reading(streams)`, its parts' likewise), and only a stream's calls it; the public `decoder` is given none
  (`Schema.unopened`), so reads no stream. Circe's decoders give a value alone, so the names an element's
  handles give, each with its elements' schema, are found by a second, pure walk of its JSON
  (`Schema.handles`), each schema saying where its parts' values lie in its own (`Schema.Part.values`): the
  user asked for this in place of a `mutable.Map` filled by the decoder's callback (2026-12-06), if it cost no
  speed. It costs none, as the walk runs only for an element whose schema holds a stream and enters only the
  parts that do, so a stream's plain elements are never walked. Its price is that the walk and the decoder
  must agree on where values lie: where a tagged union's JSON holds two cases, the walk finds the handles of
  both and the decoder reads the first, which only registers a name whose stream nobody holds. A new `Schema`
  combinator must give its parts' `values`, which `LiveValueSuite` checks for each kind (a handle the walk
  missed would have its elements refused). Threading the names through every decoder's result instead (a
  writer) was weighed and left, as it allocates on every node of every value read, streamed or not. An
  element is decoded when its call arrives, by the decoder a whole reply's
  would be, and one that cannot be read is told back (`Emitter.refused`, with its index, those before it in the
  call taken), the reply's later emits refused unread (`Emitter.skipped`) so that elements keep their order,
  up to `maxAttempts` refusals in a row, with tools run or not. A response calling no tool before anything is
  taken is asked again, told to use `emit` (`ValueReader.corrected`), its attempts within one round; once
  elements have come, it ends the value, as the model stopping does. JSON written as text is no longer read for
  such a type, nor is there an empty-array special case: an empty stream is `done` alone. A response cut off or
  stopped still feeds the elements of its whole calls before the value fails, and a failure carries every
  round's responses. A stream ends alone once `done` names it (`Emitted.closed`; the user asked for a stop per
  stream, 2026-12-06, given as an optional `stream` of `done` rather than a third tool and a third reserved
  name), so that nested streams may be read each to its end in turn, and takes no more (`Emitter.over`); a
  stream that ended before its answer failed ends as it was given. Every other ends when the value does
  (`Emitted.end`), which is at a settled response (`Turn.settled`: nothing refused, no tool to run) calling
  `done` with no name, or leaving no stream going (`Progress.named` empty), as nothing more could then be
  emitted. An answer that is no stream is `root`'s one element, after which `root` has ended, so a second is
  refused as any emission to an ended stream is. The streams' elements and ends are one `SignallingRef`
  of an immutable `Emitted` (`Emissions`; never a `Channel`, which serves one reader), so a stream reads alike
  however often. The model is told the schema once, as `emit`'s `elements` (the user asked that it not be sent twice,
  2026-12-06): any of the answer's streams' elements (`Schema.any`, `$defs` hoisted), each under a `title`, its
  type's short name, and a stream within one a string described as the handle of a stream of that title, so
  that only standard keywords say which schema a stream's elements keep to. The prompt (`Emitter.prompt`) holds
  no schema, only `root`'s title and how to emit, and of handles only where the answer has any. The tool keeps
  the schema, not the prompt, as Gemini refuses an array with no `items`, or an `items` with no type (its
  documented errors, found by search, unmeasured), so `elements` could not be left untyped for it. A type met
  again only through a stream is not within its own JSON, so is not defined in `$defs` for that
  (`Schema.recurring`). Two element types sharing a short name share a title, which is left as it is.
  Unverified against a live model: the prompt and tools were tested only against scripted replies (no API key
  where they were written), so measure before relying on them, Gemini's `anyOf` items above all. A value that is itself a stream is given before
  any request, so its request's failure reaches its stream, not `send`. The encoder of a stream still throws (a
  stream cannot be said without being run), and `F` must be the client's (the cast is unchecked).
- A `Workflow[F, A, B]` (`workflow/Workflow.scala`) is a trait of one abstract method, `run`, so a lambda is one,
  as a `PromptService` is. Its input is contravariant and its output invariant, as `F` has no variance for a
  covariant output to pass through. `run` takes `into[A]`, which converts at the call site for a type parameter
  as for a named type (`WorkflowSuite` runs a workflow of a `PromptRequest` on text). Every combinator is one
  line over `F`, delegating to cats or fs2 (`traverse`, `parTraverse`, `tailRecM`, `evalMap`, `parEvalMap`), and
  is a method: there are no cats instances and no symbolic aliases, by the choice that each has one spelling,
  and no combinator for what the prompt layer already does (metering, budgets, sending again). A `par` prefix
  always means at once. `sequential` folds over `stages.toList`: cats' `foldLeftM` over the `Seq` a spliced
  list arrives as took 11 seconds for 100,000 stages, and takes none over a `List`.
