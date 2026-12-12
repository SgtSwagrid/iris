<div align="center">

  <h1>🌈 Iris</h1>
  <p>A provider-agnostic <a href="https://www.scala-lang.org/">Scala</a> client for large language models.</p>

  <span>
    <a href="https://github.com/SgtSwagrid/iris/actions/workflows/build-integrity.yml"><img src="https://github.com/SgtSwagrid/iris/actions/workflows/build-integrity.yml/badge.svg" alt="Build status" /></a>
    <a href="https://search.maven.org/artifact/com.alecdorrington/iris-providers_3"><img src="https://img.shields.io/maven-central/v/com.alecdorrington/iris-providers_3.svg" alt="Maven Central" /></a>
    <a href="https://alecdorrington.com/iris"><img src="https://img.shields.io/badge/docs-latest-blue.svg" alt="Documentation" /></a>
  </span>

</div>

> [!WARNING]
> Iris is still a prototype. Anything could be broken or change between minor versions.

One small interface for sending prompts and conversations to a large language model,
with adapters for [Anthropic](https://platform.claude.com/docs/en/api/messages),
[OpenAI](https://platform.openai.com/docs/api-reference/chat) and
[Google Gemini](https://aistudio.google.com/api-reference/generate-content), so that switching provider is a matter of configuration.
It is built on [Cats Effect](https://typelevel.org/cats-effect/), [sttp](https://sttp.softwaremill.com/) and [Circe](https://circe.io/circe/).

Named for [Iris](https://en.wikipedia.org/wiki/Iris_(mythology)), messenger of the gods,
who carried their words to mortals along the rainbow.

## ⬇️ Installation

The following applies for [Scala 3](https://www.scala-lang.org/) projects built with [sbt 2](https://www.scala-sbt.org/).
Add the library to your `build.sbt` file, with the desired version number (e.g. [latest](../../releases/latest)):

```scala
libraryDependencies += "com.alecdorrington" %% "iris-providers" % "{version}"
```

That brings every provider. A host using only some depends on theirs instead, each bringing the rest of Iris
with it:

| Artifact         | Holds                                                                      |
|------------------|----------------------------------------------------------------------------|
| `iris-core`      | The prompt layer, queries, workflows, conversations, usage and schemas    |
| `iris-http`      | The api layer, and what every provider shares over HTTP                   |
| `iris-anthropic` | `Anthropic` and its models, `AnthropicModel`                              |
| `iris-openai`    | `OpenAi` and its models, `OpenAiModel`                                    |
| `iris-gemini`    | `Gemini` and its models, `GeminiModel`                                    |
| `iris-providers` | All three, and `Providers`, which chooses one at runtime                  |

A library that is handed a prompt service by its host needs only `iris-core`.

## 🚀 Usage

Iris is two layers of service, each public, the upper made from the lower, and over them queries: steps
asking the model for a value of a type, which are put together into [workflows](#workflows).

| Layer                                                                 | One request means                                | Made by                           |
|-----------------------------------------------------------------------|--------------------------------------------------|-----------------------------------|
| [`api`](providers/http/src/main/scala/com/alecdorrington/iris/api/Api.scala)             | one exchange with a provider, in its own JSON    | `provider.api`, an `ApiService`   |
| [`prompt`](core/src/main/scala/com/alecdorrington/iris/prompt/Prompt.scala)       | one exchange of text with the model              | `model.prompt`, a `PromptService` |
| [`query`](core/src/main/scala/com/alecdorrington/iris/query/QueryWorkflow.scala) | one value of a type, with tools run until it comes | `prompt.query[A]`, a `QueryWorkflow` |

Each service is built with its layer's settings (`ApiConfig`, `PromptConfig`), every one defaulted, and each
request may set its own for one call. A query is set by its own methods (`withTools`, `withMaxAttempts`,
`withContext` and the rest), each giving a copy of it, and its `run` takes text, a conversation or a
`PromptRequest`, as a prompt's `send` does.

Each is a package of its own (`com.alecdorrington.iris.prompt`, `.query`, `.workflow`, `.api`), beside
the vocabulary they share (`Conversation`, `Message`, `Usage`) in `com.alecdorrington.iris`, and each provider
another (`.anthropic`, `.openai`, `.gemini`). A stack is built from its model, one step at a time:

```scala
import com.alecdorrington.iris.anthropic.AnthropicModel
import com.alecdorrington.iris.query.*

AnthropicModel.ClaudeSonnet5_5.prompt[IO]().use: prompt =>
  prompt.query[Review].withTools(dictionary).run("Review this essay: ...")
```

`model.prompt[IO]()` makes the model's prompt service, with an API service and HTTP client of its own,
held in a cats-effect `Resource`; its key is the provider's own variable's (`ANTHROPIC_API_KEY`), unless
`ApiConfig(key = Some(...))` gives one. `Providers.from()` reads the model, how its API is reached and its
settings from the environment (see [Configuration](#%EF%B8%8F-configuration)), giving `None` where none is
configured.

Each provider's models are its own, as [`AnthropicModel`](providers/anthropic/src/main/scala/com/alecdorrington/iris/anthropic/AnthropicModel.scala),
every one a `ProviderModel` of its [`Provider`](providers/http/src/main/scala/com/alecdorrington/iris/api/Provider.scala)
(`Anthropic`, `OpenAi` or `Gemini`). A model Iris does not list yet is named by its provider's, as
`AnthropicModel.of("claude-...")`, which gives `None` for a blank name, and the listed constant for a name Iris
lists. A model's `name` is its provider's and its own, as `anthropic:claude-opus-5-5`, which
`Providers.model` reads back. Several models of one provider may share a connection: make its API service
once, `Anthropic.api[IO]()`, and each model's prompt service over it, `model.prompt(api, PromptConfig())`.

### Prompting

The prompt layer is a plain exchange of text: a conversation in, the model's next message out, as a
[`PromptResponse`](core/src/main/scala/com/alecdorrington/iris/prompt/Prompt.scala) with its `text`, why the model stopped (`stopReason`),
its token `usage`, its `cost` and the `toolCalls` it made.

```scala
prompt.send("Hello!").map(_.text)
```

A [`PromptRequest`](core/src/main/scala/com/alecdorrington/iris/prompt/Prompt.scala) may set the token limit, temperature, top-p, stop
sequences, effort and the tools offered for one request, each otherwise its service's
[`PromptConfig`](core/src/main/scala/com/alecdorrington/iris/prompt/Prompt.scala):

```scala
prompt.send(PromptRequest(conversation, maxTokens = Some(1024), temperature = Some(0.2)))
AnthropicModel.ClaudeOpus5_5.prompt[IO](config = PromptConfig(maxTokens = 4096))
```

A response's `Usage` is alike for every provider, and no count includes another, so that each can be priced
alone: tokens read afresh, read from the cache and written to it, audio read afresh and from the cache, and
the response's visible and thinking tokens. A count the provider does not report, or never charges for
apart, is `0`. `inputTokens`, `cachedTokens` and `outputTokens` total them, and usages add up with `+`.

> [!NOTE]
> Anthropic's newer models, the default `ClaudeSonnet5_5` among them, no longer accept sampling
> parameters and reject a request which carries them. Iris omits `temperature` and top-p for those
> models, and for any Anthropic model it does not list, rather than let the request fail. OpenAI
> says to leave both out of a request to GPT-6.2 Astra or Sol, so Iris omits them for those, and
> for any OpenAI model it does not list. Both still apply to Gemini, and to Anthropic's and
> OpenAI's older models.

A model that thinks before it answers can be told how much to think with an
[`Effort`](core/src/main/scala/com/alecdorrington/iris/prompt/Effort.scala), from `Low` to `Max`. Less thought is quicker and
cheaper, and leaves more of the token limit for the answer, where a hard request can otherwise be thought
about until none is left. It is sent as Anthropic's `effort`, OpenAI's `reasoning_effort` and a Gemini
thinking budget; a model that cannot be told refuses the request.

### Conversations

Conversations are stateless: nothing is remembered between calls, and the full history
travels with every request as a [`Conversation`](core/src/main/scala/com/alecdorrington/iris/Conversation.scala).
To go on with a conversation, append what the model said and the user's next words, then send it again:

```scala
val conversation = Conversation().withInstructions("You are terse.").userSays("Name a colour.")
for
  first  <- prompt.send(conversation)
  second <- prompt.send(conversation.modelSays(first).userSays("And another."))
yield second.text
```

### Typed answers

A query, `prompt.query[A]`, asks for a value of any type, `String` included, alike for every type: a
[`QueryResponse`](core/src/main/scala/com/alecdorrington/iris/query/Query.scala) holding its `value`, read and validated against the
type's schema, and its `attempts`, an effect giving every `PromptResponse` it took, the last the one the
value was read from; `usage` and `cost` total them. The attempts are an effect as a value may be given
before the last ends (see [Streaming](#streaming)); for most types it has ended already. Every case class,
sealed trait and enum whose fields have one has a [`Schema`](core/src/main/scala/com/alecdorrington/iris/query/Schema.scala), derived wherever it is
needed, and the model is told the [JSON Schema](https://json-schema.org) its response must conform to, which is read
back as that type:

```scala
enum Mood:
  case Pleased, Indifferent, Annoyed

case class Review(summary: String, mood: Mood, score: Int, quotes: List[String] = Nil)

prompt.query[Review].run(s"Review this essay: $essay")       // IO[QueryResponse[IO, Review]]
prompt.query[Review].value.run(s"Review this essay: $essay") // IO[Review]
```

`derives Schema` derives a type's schema once, beside it, rather than wherever it is needed, and where a
field's type has none, says which. A type with a circe `Encoder` of its own has no schema derived for it,
as its `Encoder` already says how it is written, and is said to the model as that writes it; `derives Schema`
derives one anyway. Circe's `Json` has none, as it would tell the model nothing; nor does a type nested so
deeply that deriving it goes beyond the compiler's limit of inlines, which `-Xmax-inlines` raises.

A response that cannot be read, as one that is not JSON or leaves a field out, is answered with every reason
it could not be, and the model is asked again, three times in all unless `withMaxAttempts` says otherwise,
as in `prompt.query[Review].withMaxAttempts(5).run(conversation)`. JSON is read from the whole reply, or else from its last code
fence, though the model is asked for JSON alone; JSON amid prose with no fence is asked for again. The model
is told what was wrong as circe says it. A reply asking for a tool the query does not [run](#tools) is asked
again too. A reply
that asking again could not help fails at once: one cut off at the token limit, which is never read, as what
parses may be cut short, one the provider stopped, as on a refusal, and one saying nothing. A conversation in which
the user says nothing fails with `PromptError.Unsendable` before any request. The last unreadable response fails
with `QueryError.Unreadable`, which keeps every reply asked for, usage included, and what the model was told was
wrong with the last, which may repeat what it said; both are kept out of its message, so that it may be
logged. Each attempt is a prompt of its own, so middleware on the prompt service (see
[Middleware](#middleware)) sees every one too.

Strings, numbers, Booleans, options, lists, vectors, sequences, sets and maps keyed by strings have schemas
already. A case class, or a named tuple, is an object of its fields, of which one that is optional or has a
default may be left out, and is read as `None` or its default. A sealed trait or enum whose cases have no
fields is written as the name of one, as `"Pleased"`, and any other as an object holding one case under its
name, as `{"Circle":{"radius":1.5}}`, as an `Either` holds its value under `Left` or `Right`, and a union, as
`Int | String`, holds its value under the name of its alternative, as `{"Int":1}`. A value is written as the
alternative its class tells, so `List[Int] | List[String]` has none. A literal type is its value, and a union
of literal types alone, as `"low" | "high"`, one of them. A tuple is an array of its elements, and an
fs2 `Stream` a handle, a name under which a query delivers its values as the model gives them (see
[Streaming](#streaming)). A recursive type, such as a tree, refers to itself by name, each type told
apart by its full name and type arguments. Any other type converts to and from one that has a schema, and
may refuse what it is given, as the model is then told. Say what it keeps to with `described`, so that the
model knows before it answers; the words stay beside whatever else describes the type, its `@prompt` or
that of a field of it:

```scala
case class Score(value: Int)

given Schema[Score] = Schema[Int]
  .emap(n => Either.cond(n >= 1 && n <= 10, Score(n), s"$n is not from 1 to 10"))(_.value)
  .described("A whole number from 1 to 10.")
```

In JavaScript, numbers in a reply are read as doubles, so a `Long`, `BigInt` or `BigDecimal` beyond 2^53
loses its precision there.

The schema describes each type to the model in the words of its `@prompt`: a type, each case of a sealed
trait or enum, and each field, whose words are followed by those of the field's type, so that the model reads
both.

```scala
@prompt("A review of an essay, for its author.")
case class Review(
  summary: String,
  mood: Mood,
  @prompt("Out of ten, where five is passable.")
  score: Score,
) derives Schema

@prompt("How the essay left its reader.")
enum Mood:
  @prompt("Glad to have read it.")
  case Pleased
  case Indifferent, Annoyed
```

Nothing else describes a type: a comment says nothing to the model, so one may be written, or changed,
for its readers alone. The words are a constant, as a literal or a `final val` is, and are read wherever
the type was compiled, in another module too. Several `@prompt`s on one type or field are paragraphs, in
order, and a type converted to with `imap` or `emap` is described by its own.

`String` is asked for as every type is: the model is told the schema `{"type":"string"}` and replies with a
JSON string, which is read back as any other answer.

What goes in is alike everywhere: `Conversation.userSays`, a conversation's `userSays` and `modelSays`, and a
query's `run`, each
take any values with a [`Content`](core/src/main/scala/com/alecdorrington/iris/query/Content.scala), of any kinds together, as parts of one message in
reading order. Text is said as it is, a part as itself, and any other value as JSON, as its `Schema` writes it,
or else, where it has none, as its circe `Encoder` does:

```scala
prompt.query[Review].run(Conversation.userSays(essay).withInstructions("Review the essay you are given."))
prompt.query[Review].run(Conversation.userSays("Review this draft.", draft, MessagePart.CacheBreakpoint, "Be brief.")) // draft: Draft
prompt.query[Review].run(conversation.modelSays(review).userSays("Now make it kinder."))
prompt.query[Review].run(draft) // the draft alone, as JSON
```

A value holding an fs2 `Stream`, as an answer may, has a schema but cannot be said, as its stream
would have to be run: saying it throws. Say a list of the stream's elements instead.

A type of your own is said as a given `Content` of its own says it, as text, ahead of any `Schema` or `Encoder`:

```scala
given Content[Money] = money => MessagePart.Text(s"${money.amount} USD")
```

Each message is one of its owner's, and holds only the parts that owner writes: the user's (`Message.User`)
text, media and breakpoints, the model's (`Message.Model`) text, tool calls and breakpoints, and the tools'
(`Message.Tool`) results and breakpoints, so that a tool call in a user's message cannot be built. Append
the tools' results with `conversation.toolSays(results*)`.

A list of parts is given as `conversation.userSays(parts*)`, and a list of other values as `conversation.userSays(values.map(MessagePart.of)*)`.

The schema is asked for in words, at the close of the user's last message, rather than through any
provider's own structured output, so it works alike everywhere, and a cached prefix is sent as it was.


### Costs

Each `PromptResponse` also says what it `cost`, in US dollars, as a
[`Usd`](core/src/main/scala/com/alecdorrington/iris/Usd.scala): each response priced as it came, at the
[`Rates`](core/src/main/scala/com/alecdorrington/iris/Rates.scala) Iris lists for its model, and a query's
`cost` totals every response it took, as its `usage` does. Rates are per million tokens, one for each of
`Usage`'s counts, as the provider charges on its standard tier, and a model charging more for a long prompt
has rates `above` a number of prompt tokens, which then apply to the whole request. A price change the
provider has announced is listed from midnight UTC on its day (Iris's assumption, as Google names no time
zone), so each response is priced at the rates in force when it arrives.

A model Iris does not list has no rates, and its cost is `None`, unless its `PromptConfig` gives rates of its
own, which also stand in for those listed, as for a proxy charging its own prices, or a discount:

```scala
model.prompt[IO](config = PromptConfig(rates = Some(Rates.of(Usd(BigDecimal(3)), Usd(BigDecimal(15))))))
```

`model.rates(at)` gives the rates Iris lists ahead of any request, as for estimating one.
No provider publishes its prices through its API, so Iris lists them as they stood at its release:
a later change it could not know of needs a newer Iris or rates of your own.

Every provider prices in US dollars, so Iris converts no currency: a host billed in another
converts at its own rate, which whoever bills it sets. Nor does a cost count tax, credits or a
discount of your own.

### Metering

`prompt.metered(meter)` runs a function on what each request spent, as its response ends: its `Usage`
and its `cost`, `None` where Iris knows no rates for the model. It runs once for each prompt, so for every
attempt of a query and every round of its tools, on that response before it is read, and once for warming
the cache. A request that fails with no response is not metered, nor a stream stopped before its end,
which reports no usage. A meter that fails fails its request, and the meters of requests sent at once may
run at once, so a meter adding to a total of its own keeps it safe:

```scala
prompt.metered((_, cost) => cost.traverse_(spent => total.update(_ + spent)))
```

### Budgets

A [`Budget`](core/src/main/scala/com/alecdorrington/iris/prompt/Budget.scala) limits what requests may cost together, in US
dollars, as for a session: every prompt service it limits spends from it, whatever its model or provider.
A request is refused with `PromptError.OverBudget` once as much as the limit has been spent, before
anything is sent, and is charged what its response cost when it ends. Every attempt of a query is charged,
every round of its tools, and warming, as `metered` meters them, so a budget bounds a tool loop by what it
spends, where a query's `withMaxIterations` only counts its rounds.

```scala
for
  budget <- Budget[IO](Usd(BigDecimal(5)))
  answer <- prompt.limitedBy(budget).query[String].run(conversation)
  left   <- budget.remaining
yield (answer, left)
```

A response's cost is known only once it ends, so requests already sent when the limit is reached are
charged in full, and may take the spending past it: by as many requests as are in flight at once. A stream
running then goes on to its end, and one stopped before its end is charged nothing, though the provider may
charge for what it wrote. What is spent never resets: a budget for each day, or each month, is a new
`Budget` for each.

A budget needs prices: a response with no cost, from a model Iris does not list whose `PromptConfig` gives
no rates, fails its request with `PromptError.Unpriced`. By then the provider has charged for it and the
response is lost, as is every later one from that model, so give such a model `rates` before limiting it.

### Pictures and documents

A message is a list of [`MessagePart`](core/src/main/scala/com/alecdorrington/iris/Conversation.scala)s, so text may travel beside
the media it refers to. A message of text alone is still sent as plain text, so nothing
changes for a conversation which carries none.

Text parts in a row are sent as paragraphs of their own, a blank line apart, since every
provider would otherwise run them together: `MessagePart.Text("BOOK 1: notes.txt")` followed by
`MessagePart.Text("Chapter one.")` would reach the model as `BOOK 1: notes.txtChapter one.`. Only
breakpoints may lie between them; a picture, a document or a tool call between two texts
already keeps them apart, and they are sent as they are.

```scala
import com.alecdorrington.iris.{MediaType, MessagePart}

conversation.userSays("What is in this picture?", MessagePart.Media(MediaType.Png, bytes)) // or its Base64, as a String
```

Media is of a [`MediaType`](core/src/main/scala/com/alecdorrington/iris/MediaType.scala): `Png`, `Jpeg`, `Gif`,
`Webp` or `Pdf`, or any other, such as `audio/mp3`, named by `MediaType.of`. Each provider is sent only what
it takes, and anything else fails with `PromptError.Unsupported` before any request, rather than being dropped
or sent as something it is not:

| Provider  | Takes                                                                      |
|-----------|----------------------------------------------------------------------------|
| Anthropic | `Png`, `Jpeg`, `Gif` (its first frame) and `Webp` pictures, and `Pdf`       |
| OpenAI    | `Png`, `Jpeg`, `Gif` (not animated) and `Webp` pictures                     |
| Gemini    | anything, which it judges itself: it lists no `Gif`, but audio and video    |


### Streaming

`prompt.stream` gives a response as it is written: a
[`PromptEvent`](core/src/main/scala/com/alecdorrington/iris/prompt/Prompt.scala) `Written` for more of its text, or of a tool call's arguments
(each call arrives whole), and one `Ended` at last, carrying the whole `PromptResponse`, the provider's report
rather than anything the model wrote. `send` is `stream` gathered: every response travels as it is written, so
a long one never runs into a provider's limit on waiting for a whole one. A service made by
`model.prompt[IO]()` streams as the response arrives; one made over a backend of your own does where that
backend is an sttp `StreamBackend` for fs2, and otherwise delivers every event at once, as the response
ends.

```scala
prompt.stream("Tell me a story.").evalMap {
  case PromptEvent.Written(PromptEvent.Part.Text, text) => IO.print(text)
  case PromptEvent.Written(_, _)                        => IO.unit
  case PromptEvent.Ended(response)                      => IO.println(s"\n(${response.stopReason})")
}.compile.drain
```

Nothing is sent until the stream is run, and a failure reaches it as it would anywhere else. A stream that
is cancelled, dropped before its end (as by `take`), or times out closes its connection at once on a service
made by `model.prompt[IO]()`, so the provider stops writing, and charging for, the rest. Over a backend of
your own, it closes as that backend does: sttp's own leave the connection open while the response is written.

A value is streamed too, wherever its type says so: any [fs2 `Stream`](https://fs2.io) within it, wherever
it lies, within a list, a map or another stream too. A query then gives the value as soon as everything in it
but its streams is given, and each stream delivers its elements as the model gives them, which suits showing
a long answer a piece at a time. Only streams are ever partial: every other value is read whole before it is
given. A type holding no stream is asked with one whole request, and answered once its response ends.

```scala
import fs2.Stream

case class Word(text: String, translation: String)
case class Page(title: String, words: Stream[IO, Word])

prompt.query[Page].run(s"Translate: $text").flatMap { answer =>
  answer.value.words.evalMap(show).compile.drain *> answer.usage
}
```

Such a value is given through two tools of Iris's own, which the model must be able to call, and is told
its schema as theirs. Each call of
`emit` names a stream and gives its next elements, each whole JSON, read as any JSON is: first `root`, whose
one element is the value, or whose elements are the value's own where it is itself a stream, as
`Stream[IO, Word]`. Where an element holds a stream, the model writes a handle in its place, a string of
`$` and a name of its choosing, as `{"title":"Hi","words":"$words"}`, and then emits that stream's elements
to that name, as `emit("words", [{"text":"a","translation":"b"}])`; the names never reach you. A stream
takes elements only once the element holding its handle has been emitted, so a value is given outermost
first. Each call reaches its stream as soon as the model has written it whole, so the model decides how
finely an answer streams: an element a call, or several. A stream ends as soon as the model calls `done`
with its name, so a stream within another may be read to its end before the next is. In the response
giving the last element of all, the model calls `done` naming no stream, and that response ends every
stream still going, with no request after it, as does one that leaves none going; a model that does
neither stops in a response of its own, a request later. So a value may take several requests, each of
them among its `attempts`, and a stream the model never says is done ends when the last response does.

An emission that cannot be taken is answered with why, and the model emits it again, with any after it in
its response, which are not read, so that elements keep their order: an element that cannot be read, a
stream no handle has named yet, or one that has ended, or a name two handles share. One refused
`maxAttempts` times in a row fails the value, as does a model that gives no answer through `emit` in as many
responses; one that says nothing at all fails at once. A response cut off at the token limit, or stopped
by the provider, fails too, after the elements it gave. What fails once the value is given fails its
streams, after the elements they delivered already, and its `attempts`, with `QueryError.Unreadable`, or
as the request failed, as on a timeout. A value that is itself a stream is given before anything is sent,
so every failure of its requests reaches it there.

The responses go on being read in a fiber of their own once the value is given, to the last, even where
nothing reads its streams, so their tokens are spent, unless `answer.cancel` stops them, closing the
connection as a dropped stream does: the value's streams, and its `attempts`, then fail with an
`IllegalStateException`. A stream may be read as often as you like, each time from its first element,
keeping every element as long as it is held. A query needs `Async`, to read in a fiber. Tools for you to
run, in a `PromptRequest`'s `tools`, cannot be offered beside a value holding a stream, which, given
already, could not end at their calls, nor can tools named `emit` or `done`; a call of any other tool is
told that there is none.

### Tools

A query runs tools: give it tools with what running each does (`withTools`), and it offers them to the model,
runs any it asks for, tells it their outputs, and asks it to go on, as often as it asks, before giving the
value. What a tool does, and whether it may, is yours to decide in `run`. A tool's arguments are a type with
a `Schema`, which describes them to the model and reads them back; arguments that cannot be read, or are no
JSON, are answered with why, for the model to call it again. A `run` that fails fails the request with its
error, the model not told, so turn any failure the model should hear of into output instead. Each round
goes on from the conversation the last one ended with, and has its own `maxAttempts` attempts. A query runs
tools for as long as the model asks for them, unless `withMaxIterations` caps the rounds: in the last, a call
is answered as an unreadable reply is and asked again, so the value still comes, and a value holding a
stream, given through `emit`, fails. Each round is a request, so bound what a query may spend with a [budget](#budgets) either way.
A call of a tool the query was not given is asked again too. To run tools yourself, offer them in
`PromptRequest.tools` and read the prompt layer's `PromptResponse.toolCalls`.

```scala
import com.alecdorrington.iris.query.RunnableTool

case class Lookup(word: String)

val dictionary = RunnableTool.of[IO, Lookup]("dictionary", "Looks up a word.")(lookup =>
  IO(definitions(lookup.word)))

prompt.query[Review].withTools(dictionary).run(conversation)
```

The `QueryResponse` gives its `value` and its `attempts`, every response the rounds took, oldest first. Its
`conversation` is the conversation as the model saw it last, its instructions included, which a query of the
same type goes on from without being told them again.

A value holding a stream is given through `emit`, with tools as without (see [Streaming](#streaming)), and
the model may call your tools between its elements: each tool is run once the response asking for it ends,
and the streams go on in the next. `done` is not taken in a response that also asks for another tool, and
the value goes on. A failing `run` ends its streams with its error. Taking only some of a stream's elements
does not stop the model writing the rest, nor the tools it asks for running: `answer.cancel` does.

Every call the model asks for costs a request to tell it the result, so a chain of calls costs one each.
`Action.tool` gives tools as one more tool, `actions`, through which the model asks for several of their calls
together: a `Call` of one tool, a `Sequential` of actions run in turn, or a `Parallel` of actions run at once,
nested as it likes. Iris runs them with no request between, and tells the model every result together, in the
shape of what it asked for. A call may name its result with `as`, and a later call use it: a string in its
arguments that is `$` and that name is replaced by the result, once the call naming it has run.

```scala
prompt.query[Review].withTools(dictionary, thesaurus, Action.tool(dictionary, thesaurus)).run(conversation)
```

An action naming a tool it was not given, or giving two results one name, is told to the model with nothing
run. Offer `actions` beside the tools themselves, as above, or alone.

Each round sends the whole conversation again, the rounds before it included, so each request after a round
closes with a `MessagePart.CacheBreakpoint` of the query's own: it reads every earlier round from the cache
and writes only its own, where the provider caches only what it is told to (Anthropic). The newest end alone
is marked, after your own breakpoints, and where yours already mark the four blocks Anthropic allows, the
rounds are left unmarked rather than crowd one of yours out. A write costs a quarter more than reading
afresh, so end what every request shares, such as the instructions and any documents, with a breakpoint of
your own, so that only the rounds are ever written.

Or offer the model tools for you to run yourself, in a `PromptRequest`'s `tools`, and read the calls it
asks for from the prompt layer's response, its `toolCalls`, as a query never ends at a call but asks again:
append the response and each tool's result, and ask on.

```scala
val weather = Tool("weather", "Looks up the weather.", schema)

for
  asked  <- prompt.send(PromptRequest(conversation, tools = List(weather)))
  call    = asked.toolCalls.head
  result  = MessagePart.ToolResult(call.id, "weather", lookUp(call))
  answer <- prompt.query[String].run(conversation.modelSays(asked).toolSays(result))
yield answer.value
```

Append the response itself, with `conversation.modelSays(response)`, so that each call goes back as it came:
its `id` is the provider's, by which its result is matched (where Gemini gives a call none, the tool's name
stands in), and Gemini's thinking models need back the thought signature a call carries, its `signature`, to
go on with their reasoning. A response which asked for a tool has `StopReason.ToolCall`, on every provider:
Gemini reports no such reason of its own, so the asking is what says so.

### Counting tokens

A model's `counter` asks its provider what a request would cost to send, so a conversation can be checked
against a budget or a context window before a response is spent finding out. Counting is no exchange of text,
so it is a service of its own, over the provider's API service; OpenAI offers no such endpoint, so its
models have none.

```scala
Anthropic.api[IO]().use: api =>
  model.counter(api).traverse(_.countTokens("How long is a piece of string?"))
```

### Caching

When many requests begin alike, as when one document is asked several questions, put what they share first
and end it with a `MessagePart.CacheBreakpoint`, so that the provider can keep what it made of the prefix
rather than read it afresh every time. `Usage.cachedTokens` says how much of a prompt was read from the cache,
and `cacheWriteTokens` how much was written to it, where the provider charges for writing it (Anthropic, and
OpenAI from GPT-5.6).

```scala
val asking = (question: String) =>
  Conversation().withInstructions("Answer from the document.")
    .userSays(document, MessagePart.CacheBreakpoint, question)

for
  _       <- prompt.warmCache(asking(""))
  answers <- questions.parTraverse(question => prompt.query[String].run(asking(question)))
yield answers.map(_.value)
```

Requests sent at once cannot read what none of them has written yet, so `warmCache` writes the prefix first:
everything up to the last breakpoint, asking for as little response as the provider allows. A provider
answers only a conversation which ends with the user (or the tools) saying something, so a prefix which does
not, as when the last breakpoint opens a message to cache only what came before it, is followed by the least
a user can say.

Anthropic caches only what it is told to, and a breakpoint marks the block before it, at most four blocks in
one conversation (breakpoints in a row mark one), but breakpoints closing a conversation, as a query puts
after each round of tools, mark its last block only where the others leave room. OpenAI and Gemini cache long
prefixes of their own accord and are sent nothing. Each provider keeps a cache per model, and caches nothing
shorter than its own minimum.

### Errors

Each layer fails with errors of its own. The api layer's
[`ApiError`](providers/http/src/main/scala/com/alecdorrington/iris/api/Api.scala) is a provider's refusal or failure: `RateLimited` (`429`) or
`Overloaded` (`503`, or Anthropic's `529`) for a request it refused for now and went on refusing (below),
carrying the wait it asked for, if any, `Transient` for one it failed for now (`408`, `409`, `500`, `502`,
`504`) and went on failing, `Unsuccessful` for any other unsuccessful response, carrying its status and body,
`Malformed` for a response that could not be understood, `Misconfigured` for a base URL that is no URL or no
key, and `TimedOut` for a request no answer came to within `ApiConfig.timeout`, such as one whose response
took too long to write or stalled partway. A service made by `model.prompt[IO]()` gives each response that
long whole, from sending the request to reading it; a stream gives each next part that long. One over a
backend of your own times requests out as that backend does.

The prompt layer's `PromptError` is a request refused before it is sent: `Unsendable` for a conversation
the provider would refuse, `Unsupported` for what it cannot do, as media it does not take, and `OverBudget`
and `Unpriced` for a [budget](#budgets)'s refusals. The query layer's `QueryError.Unreadable` is for a query
whose every response was not the value asked for, or whose response, once its value was given, could not be
read to its end. Response bodies may contain provider detail you would rather not show to your own users, so
consider logging them rather than passing them on.

### Rate limits

Providers limit how many requests, and how many tokens, an account may send a minute, and refuse the excess
for now, as they do when too busy to answer. An API service made by `model.prompt[IO]()` or
`provider.api[IO]()`, or over a backend of your own that can stream, sends a request it refused so again
once the wait the provider asked for is over: its `retry-after` (OpenAI's `retry-after-ms` first), else the
reset of the limit spent (`anthropic-ratelimit-*-reset`, `x-ratelimit-reset-*`), or Gemini's `RetryInfo`,
and up to a second more at random, so that requests refused together do not all come back at once. Where the
provider asks for no wait, it waits a second, then twice as long after each refusal, less up to half at
random. It gives up after four tries, or before a wait that would take more than a minute in all, failing
with `RateLimited` or `Overloaded`, which carries the wait the provider last asked for, if any, for your
users. A request the provider failed for now, as the providers' own SDKs retry it (a timeout, `408`, a
conflict, `409`, or a failure of its own, `500`, `502` or `504`), is sent again alike, and given as
`Transient`. The provider's `x-should-retry` header, which its SDKs heed, outweighs both: `true` sends again
a request it failed in any way, and `false` none.

```scala
case ApiError.RateLimited(provider, wait, _) =>
  s"$provider is limiting requests. Try again ${ wait.fold("soon")(wait => s"in ${ wait.toSeconds } s") }."
case ApiError.Overloaded(provider, _, _) => s"$provider is busy. Try again soon."
```

`ApiConfig` says how many times to send a request again (`maxRetries`, after the first, so `0` sends each once), how
long to wait where the provider names no wait (`backoff`), and how long to wait in all (`patience`):

```scala
model.prompt[IO](api = ApiConfig(maxRetries = 5, backoff = 2.seconds, patience = 5.minutes))
```

Nothing else is sent again, as waiting cannot change it: a refused key, a request the provider cannot take,
a response cut off at the token limit, or a refusal saying the account's quota, credit, monthly spend or
day's requests are used up (Anthropic's `enforced_spend_limit_reached`, OpenAI's `insufficient_quota` and the
like, or a Gemini quota of a day, as its free tier's). Waiting is cancelled with its request. A request is
sent again only while none of its response has come, so a stream refused once its response has begun, as
Anthropic may refuse one with an `overloaded_error` event, fails with `Overloaded` after what it streamed.
A service over a backend that cannot stream, whose effect need not be able to wait, sends each request once.

### Middleware

Iris does no throttling or logging of its own, and retries only what a provider refused for now (above), so
that each host wraps whichever layer it means in exactly the policy it wants. A middleware is a function from
a service to another of its layer, and the prompt and api services have one method to write, `stream`, so a
lambda is one. The prompt layer is where nearly every policy goes, as every request that spends passes
through it, a query's every attempt and every round of its tools included:

```scala
def logged(prompt: PromptService[IO]): PromptService[IO] = request =>
  prompt.stream(request).evalTap {
    case PromptEvent.Ended(response) => IO.println(response.usage)
    case _                           => IO.unit
  }

Semaphore[IO](16).map(permits => (request => Stream.resource(permits.permit) >> prompt.stream(request)): PromptService[IO])
```

`send` and `warmCache` are `stream` gathered, so a middleware on `stream` sees them too. A request warming the cache says
so (`request.warming`), for a middleware that treats it apart, as by charging it nothing. A service answering
each request whole, as a cache or a test's fake does, is `PromptService.of`, which gives its response as the
events `stream` would (`response.events`), so that it reads alike whether streamed, sent or queried:

```scala
val fake = PromptService.of[IO](request => IO.pure(PromptResponse("\"Hi\"")))
```

### Workflows

A [`Workflow`](core/src/main/scala/com/alecdorrington/iris/workflow/Workflow.scala) is a step from a value of one
type to a value of another, with effects: a query, or any function of yours, made by `Workflow.of`. Workflows
are put together into pipelines, which are workflows too, and run as one step is:

```scala
import com.alecdorrington.iris.query.*

case class Outline(title: String, sections: List[String])

val outline = prompt.query[Outline]
  .withContext(Conversation().withInstructions("Outline an essay on the topic you are given."))
  .withInput[String]
  .value

val draft = prompt.query[String]
  .withContext(Conversation().withInstructions("Write the essay you are given the outline of."))
  .withInput[Outline]
  .value

outline.andThen(draft).run("the tides") // IO[String]
```

A query is a workflow from a `PromptRequest` to a `QueryResponse`. Its `value` gives the value alone, its
`withInput[A]` takes a value of your own type instead, said as one message of the user's (as JSON, where it
is no text), and its `withContext` opens every request the same way: each input is said after the context's
conversation, and takes its instructions and settings wherever it has none of its own.

A workflow keeps nothing between runs and records nothing of what it did: a later step is handed the output of
the one before it and nothing else, so each request above opens a conversation of its own, and the model
writing the draft never sees what the outline was asked. A chat is the one step that passes its conversation
on, which `withHistory` makes of a query: it takes the conversation so far beside the input, and gives the
conversation gone on beside the value, for the next turn.

```scala
val chat = prompt.query[String]
  .withContext(Conversation().withInstructions("You are a patient tutor."))
  .withInput[String]
  .withHistory

for
  (first, greeting) <- chat.run(Conversation() -> "Hello!")
  (second, answer)  <- chat.run(first -> "What is a monad?")
yield answer
```

| Method                              | Gives                                                                   |
|-------------------------------------|-------------------------------------------------------------------------|
| `map`, `contramap`                  | the workflow with its output, or its input, changed                     |
| `andThen`                           | this workflow, then another on its output                               |
| `flatMap`                           | this workflow, then one chosen from its output, on the same input       |
| `zip`, `parZip`                     | this workflow and another on one input, in turn or at once              |
| `each`, `parEach`                   | this workflow on every input of a list, in turn or at once              |
| `eachStreamed`, `parEachStreamed`   | this workflow on every input of a stream, as each arrives               |
| `Workflow.sequential`               | workflows of one type chained, each output the next one's input         |
| `Workflow.parallel`                 | workflows on one input, at once                                         |
| `Workflow.loop`                     | a workflow run again on its own state until it gives an output          |

Those named `par` run at once and the others in turn; all keep their outputs in the order of their inputs.
A stage may work on what an earlier one is still writing: where a query's value is a stream (see
[Streaming](#streaming)), `eachStreamed` runs the next stage on each element as the model gives it, and
`parEachStreamed` on several at once, while the rest are still to come:

```scala
val sections = prompt.query[Stream[IO, String]]
  .withContext(Conversation().withInstructions("Name the sections of an essay on the topic you are given."))
  .withInput[String]
  .value

val written = prompt.query[String]
  .withContext(Conversation().withInstructions("Write the section of the essay you are given the name of."))
  .withInput[String]
  .value

sections.andThen(written.parEachStreamed(4)).run("the tides") // IO[Stream[IO, String]]
```

Each element is a request of its own there, so bound what a pipeline may spend with a [budget](#budgets) on
the prompt service its steps are made from, as [metering](#metering) and every other policy go on that layer
too: a workflow has no middleware of its own.

### Upgrading from 0.9

The query and agent services are one step of a [workflow](#workflows) in 0.10, a `QueryWorkflow`, made as
`prompt.query[A]` and set by its own methods where a service had a configuration and each request its own
settings. The prompt and api layers are as they were.

| 0.9                                                              | 0.10                                                             |
|------------------------------------------------------------------|------------------------------------------------------------------|
| `prompt.query.send[A](request)`                                  | `prompt.query[A].run(request)`                                   |
| `prompt.agent(tools*).send[A](request)`                          | `prompt.query[A].withTools(tools*).run(request)`                 |
| `QueryConfig(maxAttempts)`, `QueryRequest(prompt, maxAttempts)`  | `.withMaxAttempts(most)`                                         |
| `QueryRequest(prompt, instructions = Some(words))`               | `.withSchemaPrompt(words)`                                       |
| `AgentConfig(tools, maxIterations)`, `AgentRequest`'s own        | `.withTools(tools*)`, `.withMaxIterations(most)`                 |
| `AgentResponse`, its `responses`                                 | `QueryResponse`, its `attempts`                                  |
| `QueryService`, `AgentService` as a parameter's type             | `QueryWorkflow[F, PromptRequest, A]`, or `Workflow[F, A, B]`     |
| `import com.alecdorrington.iris.agent.*`                         | `import com.alecdorrington.iris.query.*`                         |

- A query's type is given where it is made, `prompt.query[A]`, not where it is run, so one query asks for one
  type. Making one costs nothing, so make another for another type or other settings.
- `AgentResponse.iterations`, the responses of each round apart, is gone: `QueryResponse.attempts` lists
  every response in order, a round's attempts together.
- `RunnableTool` is in `com.alecdorrington.iris.query`, and the package `agent` is gone.
- `QueryError.Unreadable.responses` holds every response of every round of tools, as a value holding a stream
  already gave them, where a value holding none failed with its last round's alone.

### Upgrading from 0.8

A value holding an fs2 `Stream` is given through tools in 0.9, where it was read from one response's JSON as
that was written (see [Streaming](#streaming)):

- The model gives such a value through two tools of Iris's own, `emit` and `done`, with or without tools of
  yours, so it must be able to call tools, and the value may take several requests. Tools for you to run,
  in a `PromptRequest`'s `tools`, are refused beside it, as are tools named `emit` or `done`.
- A stream may lie anywhere in a value, within a list or a map too, where those were read whole. A stream
  ends when the model says it is done, or else when the value's last response does, where each ended as
  its array closed.
- Elements reach a stream as each call of `emit` arrives, and an agent's too, where those came as each
  response ended. An element that cannot be read is told to the model and emitted again, in a query as in
  an agent.
- A value that is itself a stream is given before anything is sent, so `send` no longer fails where its
  request does: its stream, and its `attempts`, do.
- A stream's schema is a string, its handle, where it was an array's, and `Schema[A].decoder` no longer
  reads a stream from an array: only a query gives one. The model is told the schema of such a value as
  the `emit` tool's `elements`, not in the words closing your message.

A type is described to the model by `@prompt` in 0.9, where its Scaladoc was (see
[Typed answers](#typed-answers)):

- Write a type's, a case's or a converted type's description as `@prompt("…")` on it, and a field's on the
  field, where its class's `@param` tag was. A comment is no longer read, so a type described only by one is
  sent undescribed, with no error.
- The words reach the model as they are written, where a comment's code examples were left out and its links
  written as their labels.
- A type is described wherever it was compiled, so `-Xread-docs` is no longer needed, nor does `-Xdrop-docs`
  leave types undescribed, and Iris no longer depends on Cadmus.

### Upgrading from 0.5

`ModelClient` is four layers in 0.6, each a service of its own (see [Usage](#-usage)): most of what a
client did is a prompt service's, and `ask` is a query's `send`, or an agent's where it ran tools:

| 0.5                                                   | 0.6                                                                  |
|-------------------------------------------------------|----------------------------------------------------------------------|
| `ModelClient.resource[F](ModelConfig(model, key, n))` | `model.prompt[F](ApiConfig(key = Some(key)), PromptConfig(maxTokens = n))` |
| `ModelClient.fromEnv[F]`                              | `Providers.from().traverse(found => found.model.prompt[F](found.api, found.config))` |
| `ModelClient(config, backend)`                        | `model.prompt(model.provider.api(apiConfig, backend), promptConfig)` |
| `client.ask[A](conversation, options, attempts)`      | `prompt.query.send[A](QueryRequest(PromptRequest(conversation, ...), Some(attempts)))` |
| `client.ask[A](conversation, tools = tools)`          | `prompt.agent(tools*).send[A](conversation)`                         |
| `ValidatedResponse`, its `responses`                  | `QueryResponse`, its `attempts` (an agent's `AgentResponse.responses`) |
| `client.stream(request)`, `Delta`                     | `prompt.stream(request)`, `PromptEvent`                              |
| `ModelRequest(conversation, ModelRequest.Options(...))` | `PromptRequest(conversation, ...)`, its settings flat              |
| `ModelResponse`                                       | `PromptResponse`                                                     |
| `client.countTokens(request)`                         | `model.counter(api).map(_.countTokens(request))`                     |
| `client.warmCache(request)`, `client.metered(meter)`  | `prompt.warmCache(request)`, `prompt.metered(meter)`                 |
| `budget.limits(client)`                               | `prompt.limitedBy(budget)`                                           |
| `ModelClient.Forwarding`, `mapK`                      | a function from one `PromptService` to another (see [Middleware](#middleware)) |
| `ModelConfig`                                         | the model, `ApiConfig` (key, base URL, timeout, retries) and `PromptConfig` (token limit, sampling, effort, rates) |
| `ModelConfig.fromEnv`, `ModelConfig.from`             | `Providers.from()`, `Providers.from(lookup)`, giving the model, `api` and `config` |
| `ModelConfig.apiKeyVariables`, `optionalVariables`    | `Providers.variables`                                                |
| `"iris"`, `import com.alecdorrington.iris.*`          | `"iris-providers"` (or one provider's), and the layers' packages too  |
| `Model.ClaudeSonnet5_5`, `Model.of(provider, id)`     | `AnthropicModel.ClaudeSonnet5_5`, `AnthropicModel.of(id)` (likewise `OpenAiModel`, `GeminiModel`) |
| `Model`, `Model.parse`, `Model.listed`                | `ProviderModel`, `Providers.model`, each provider's `listed`        |
| `ModelProvider.Anthropic`, `ModelProvider.parse`      | `Anthropic` (a `Provider`), `Providers.provider`                     |
| `Rates.listed(model, at)`                             | `model.rates(at)`                                                    |
| `Retries(attempts, backoff, patience)`, `Retries.none` | `ApiConfig(maxRetries = ..., backoff = ..., patience = ...)`, `maxRetries = 0` |
| `ModelError`                                          | `ApiError`, `PromptError`, `QueryError` (`UnreadableResponse` is `QueryError.Unreadable`) |
| `Chat`, a request's `chat`                            | `Conversation`, its `conversation`                                   |

- A message is one case for each of its owners, holding only the parts that owner writes:
  `Message.User` (text, media and breakpoints), `Message.Model` (text, tool calls and breakpoints) and
  `Message.Tool` (tool results and breakpoints). `Role` and `Message(role, parts)` are gone: match on the
  case. The tools' results are a message of their own, appended with `conversation.toolSays(results*)`,
  where they were the user's; each provider sends them as its API takes them.
- `MessagePart.ToolCall.arguments` is the text the model wrote, a `String`, where it was circe's `Json`:
  parse it where you read it. A `RunnableTool`'s `run` takes it as written, and a tool made by
  `RunnableTool.of` tells the model when it is no JSON. A streamed call whose arguments are no JSON is
  passed on as written, where it failed the reply as `Malformed`.
- A `Content` writes a value as text (`MessagePart.Text`), and a part goes into a message as itself,
  where its message holds its kind: a type's own content may no longer write it as media.
- A service made by `model.prompt[F]()` or over a backend that can stream waits out a provider's
  refusals for now, as [Rate limits](#rate-limits) says. Give its `ApiConfig` `maxRetries = 0` to have
  each refusal at once, as before.
- A refusal for now is `ApiError.RateLimited` (`429`) or `ApiError.Overloaded` (`503`, `529`), and a
  failure for now `ApiError.Transient` (`408`, `409`, `500`, `502`, `504`), which carry the wait asked
  for and the HTTP status, where each was `Unsuccessful`, which no longer has a `retryAfter`. A
  `QueryError.Unreadable` says why the model stopped writing its last response (`stopReason`).
- A streamed response that Anthropic refuses partway, with an `error` event, fails with that error,
  where it was read as one that ended without saying so.
- Every prompt streams on the wire, `send` gathering it, and `PromptRequest.streamed` is gone. A service
  over a backend that cannot stream reads a response's events at once. A response whose events end before
  it says it is over fails as `ApiError.Malformed`; counting tokens with OpenAI is no longer offered at all, where it failed with `Unsupported`.
- `warmCache` asks for no tokens of response, which each provider raises to the least it allows.
- A query always ends with a value: `QueryResponse.value` is an `A`, where it was an `Option`, and a
  response asking for a tool is answered as an unreadable one is and asked again, where it ended the query
  with `None`. Read calls you run yourself from the prompt layer's `PromptResponse.toolCalls`.
- The agent is made from the prompt service, `prompt.agent(tools*)`, beside the query rather than above it,
  and its `value` is an `A` too: a call of a tool it was not given, or of any in the last round allowed by
  `maxIterations`, is asked again rather than ending it with `None`. `AgentConfig.maxAttempts` is the most
  prompts each round sends for its value.
- Each round of an agent's tools is a query of its own, with its own `maxAttempts` attempts, where an
  ask's attempts were shared by its rounds. The agent's own `maxIterations` caps how many rounds it runs. A stream given through `emit` gets its elements as each
  response ends, where each came as its call did.

### Upgrading from 0.4

Names are plainer in 0.5, and the roles in a chat are the user and the model. Most changes are renames,
which find and replace makes:

| 0.4                                               | 0.5                                                         |
|---------------------------------------------------|-------------------------------------------------------------|
| `LlmClient`, `LlmConfig`, `LlmError`, `LlmProvider` | `ModelClient`, `ModelConfig`, `ModelError`, `ModelProvider` |
| `LlmModel`                                        | `Model`                                                     |
| `LlmStreamer`                                     | `ModelClient`, as every client streams                      |
| `ReplyOptions`                                    | `ModelRequest.Options`                                      |
| `Answer[A]`, as `ask` gives it                    | `ValidatedResponse[F, A]`                                   |
| `Answer[Nothing]`, a reply as the provider gave it | `ModelResponse`                                            |
| `Part`                                            | `MessagePart`                                               |
| `message.content`                                 | `message.parts`                                             |
| `message.uncached`                                | `message.withoutBreakpoints`                                |
| `Role.Assistant`                                  | `Role.Model`                                                |
| `Chat.of(...)`                                    | `Chat.userSays(...)`                                        |
| `chat.user(...)`, `chat.assistant(...)`           | `chat.userSays(...)`, `chat.modelSays(...)`                 |
| `chat.withSystem(text)`, `chat.system`, `Chat(system = …)` | `chat.withInstructions(text)`, `chat.instructions`, `Chat(instructions = …)` |
| `chat.cacheable`                                  | `chat.cachePrefix`                                          |
| `client.count(chat, options)`                     | `client.countTokens(ModelRequest(chat, options))`           |
| `client.warm(chat, options)`                      | `client.warmCache(ModelRequest(chat, options))`             |
| `streamer.stream(chat, options)`                  | `client.stream(ModelRequest(chat, options))`                |
| `LlmProvider.key`                                 | `ModelProvider.id`                                          |
| `LlmError.Unreadable(attempts, detail, answers)`  | `ModelError.UnreadableResponse(detail, responses)`; `attempts` is `responses.size` |

- `send`, `stream`, `countTokens` and `warmCache` take one `ModelRequest`, a chat and its options, where they
  took the two apart; `ask` still takes them apart. A wrapper overrides `send(request: ModelRequest)` and passes
  the request on with `super.send(request)`.
- `ask` gives a `ValidatedResponse[F, A]`: its `value` as before, its `responses`, an effect giving every
  `ModelResponse` the ask took (each with its `text`, `stopReason`, `usage`, `cost` and `toolCalls`), and
  `cancel`, which stops a streamed response. `answer.usage` is now an effect totalling every response's, as
  `answer.cost` is. Read `answer.responses.map(_.size)` where you read `answer.attempts`, and the last
  response's fields where you read the answer's `text`, `stopReason` or `toolCalls`. Append the last
  response to a chat, `chat.modelSays(responses.last)`, where you appended the answer.
- `send` and `warmCache` give a `ModelResponse`, one response as the provider gave it, which has no
  `attempts`; `ModelError.UnreadableResponse` keeps every one, as `responses`.
- `Role.code` is gone: each provider names a role as its own API does.
- `ask` needs `Async`, as it reads a streamed response in a fiber of its own, so a client in `SyncIO` can
  no longer ask.
- `ModelResponse.usage` and `Delta.End.usage` are a `Usage`, never `None`: a count the provider did not
  report is `0`. Read `usage` where you matched `Some(usage)`.
- `Usage` is made of seven counts, named as you make one (`Usage(uncachedTokens = 10, visibleTokens = 2)`).
  `inputTokens`, `cachedTokens` and `outputTokens` are now totals of them, meaning what they did.
- `outputTokens` now counts Gemini's thinking, which it left out, and streams from Anthropic and
  OpenAI now count their usage, so totals may be higher than before.
- `Chat.userSays`, a chat's `userSays` and `modelSays` and `Message` take values of any kinds together, so
  `chat.user(Part.of("Review this."), Part.of(draft))` is now `chat.userSays("Review this.", draft)`. A
  spliced list must be of parts: where you spliced other values, write
  `chat.userSays(values.map(MessagePart.of)*)`.
- `MessagePart.Media` takes a `MediaType`, where `Part.Media` took a string: write
  `MessagePart.Media(MediaType.Png, data)`, or `MediaType.of(name)` for a name read at runtime, which is
  `None` where the name is no media type. It also takes the content's bytes, encoding them itself.
  Anthropic now refuses media other than pictures and PDFs before sending it, where its API refused it.
- `LlmStreamer` is gone, as every client streams: `LlmStreamer.resource`, `fromEnv` and `apply` are
  `ModelClient.resource`, `fromEnv` and `apply`. `ModelClient(config, backend)` over an sttp
  `StreamBackend` for fs2 streams too; over any other backend, a stream delivers its response whole, once
  it ends.
- `Delta` has a new case, `ToolCall`, which a match over every case must take.
- `MessagePart.ToolCall` has a fourth field, `signature`, Gemini's thought signature, so a match takes
  `MessagePart.ToolCall(id, tool, arguments, _)`. A Gemini call's `id` is Gemini's own where it gives one,
  no longer always the tool's name.
- A class implementing `ModelClient` itself, rather than through `ModelClient.Forwarding`, may implement
  `stream`, which unless it does delivers each response whole, through `send`. A wrapper that sees every
  request overrides it as it does `send`.
- A `ModelResponse` has a `cost`, an `Option[Usd]`, after `usage`, and `Delta.End` has one too, last.
- `ModelClient.apply` needs a `Clock` of its effect, which prices each response as it comes, as `IO` and
  `SyncIO` have.
- `ModelError` has two new cases, `OverBudget` and `Unpriced`, which a match over every case must take.

### Upgrading from 0.3

- `Structured` is now `Schema`: `derives Schema`, `Schema[A]` and `Schema.of`, and a schema's JSON is
  `Schema[A].json`, where it was `.schema`. A `derives` clause is no longer needed.
- A field with a default is no longer required: a reply may leave it out, and it is read as its default.
- A field's `@param` no longer replaces its type's description, but comes before it.

### Upgrading from 0.2

- `client.send(chat, options)` is `client.ask[String](chat, options)`, an `Answer` whose `value` is the text,
  beside the stop reason, usage and tool calls 0.2's `Reply` had. The model is now told to reply
  with a JSON string, as for any type, which changes what a reply is:
  - `.text` is the JSON the model wrote, quoted and escaped; read `.value` for the text itself.
  - A reply cut off at the token limit, stopped by the provider, as on a refusal, or blank now fails with
    `LlmError.Unreadable`, where `send` gave it. Code that looked at a returned `StopReason.MaxTokens` matches
    `Unreadable(_, _, answers)` and looks at `answers.last.stopReason`.
  - A reply of prose, or text unquoted (`Paris`), is not JSON, so is asked for again, three requests in all
    unless `attempts` says otherwise, each seen by a wrapper.
  - A prompt asking for JSON of its own asks for that type instead, rather than for `String`, whose schema
    would contradict the prompt.
  - Stop sequences match the JSON the model writes, as *Tuning and metadata* says.
- 0.2's `Reply` is now `Answer`, and generic: name it as `Answer[?]`, or `Answer[Nothing]` for a reply as the provider
  gave it, and match it by its six fields, `value` and `attempts` the last.
- `Prompt(text)` is `Chat.of(text)`, and `Prompt(text, Some(system))` is `Chat.of(text).withSystem(system)`.
  `ask`, `count` and `stream` take that chat where they took a prompt. A chat in which the user says nothing
  is refused.
- A wrapper extends `LlmClient.Forwarding` and passes a request on with `super.send`, where it called the
  wrapped client's `send`, whose replies are now `Answer[Nothing]`; one holding another client asks it.
- A reply asking for a tool is an `Answer` with no `value` and its `toolCalls`.
- `LlmError` has a new case, `Unreadable`, which a match over every case must take.

## ⚙️ Configuration

`Providers.from()` reads these environment variables, giving the model, how its API is reached
(`ApiConfig`) and its settings (`PromptConfig`) together, and `Providers.variables` names them all:

```scala
Providers.from().traverse(found => found.model.prompt[IO](found.api, found.config))
```


| Variable            | Meaning                                     | Default                        |
|---------------------|---------------------------------------------|--------------------------------|
| `LLM_PROVIDER`      | `anthropic`, `openai` or `gemini`           | `LLM_MODEL`'s, else by key    |
| `ANTHROPIC_API_KEY` | API key for Anthropic                       | -                              |
| `OPENAI_API_KEY`    | API key for OpenAI                          | -                              |
| `GEMINI_API_KEY`    | API key for Gemini (or `GOOGLE_API_KEY`)    | -                              |
| `LLM_MODEL`         | Model to use, by its API name (see below)   | Provider-specific default      |
| `LLM_MAX_TOKENS`    | Maximum number of tokens in each response   | `8192`, or the host's default  |
| `LLM_BASE_URL`      | Overrides the provider's API origin         | The provider's own origin      |
| `LLM_TIMEOUT`       | Seconds to wait for a response              | `300`                          |

With no key set, `from` yields `None`. So does a variable which is set but cannot be used:
an unrecognised `LLM_PROVIDER`, rather than falling back to whichever key exists, an `LLM_MODEL`
that names no model Iris lists or one which another provider serves, and an `LLM_MAX_TOKENS`
which is not a positive whole number, rather than quietly reverting to the default and hiding the
mistake. A model Iris does not list is named after its provider and a colon, as
`LLM_MODEL=anthropic:claude-...`, so that a mistyped name is still caught. A Gemini model may
also be written as Gemini's API lists it, as `gemini:models/gemini-...`.

To read several configurations from one environment, as one per kind of request, pass `from` a lookup of
your own, which it reads every variable above through, the key included:

```scala
val fast = (name: String) => sys.env.get(s"${name}_FAST").orElse(sys.env.get(name))
Providers.from(fast)
```

A host whose responses run longer than most passes its own default for an unset `LLM_MAX_TOKENS`, as in
`Providers.from(defaultMaxTokens = 16_000)`.

## 🌐 In the browser

In JavaScript, a service made by `model.prompt[IO]()` sends requests through the
[Fetch API](https://developer.mozilla.org/docs/Web/API/Fetch_API), and everything else is as on the JVM.
There is no environment to read, so `Providers.from()` yields `None`: give `ApiConfig` a key yourself, or
pass `from` a lookup of wherever your page keeps its settings.

A request made from a page carries the page's origin, which Anthropic refuses unless told otherwise, so in
JavaScript every request to Anthropic says that it may come from a browser
(`anthropic-dangerous-direct-browser-access`). Whoever can run the page can read its API key: send requests
from a browser only with a key of the user's own, as a browser extension may, never with yours.

## 🤝 Contributing

Issues and pull requests are very welcome; for anything large, please open an issue first.

## 👁️ See also

- [Hecate](https://github.com/SgtSwagrid/hecate), a sibling, for user accounts, sessions, groups and permissions.
- [Eunomia](https://github.com/SgtSwagrid/eunomia), a sibling, for filtering, ordering and paging lists.
- [Dike](https://github.com/SgtSwagrid/dike), a sibling, for ranking by pairwise comparison, with a model as the judge.
- [qr4s](https://github.com/SgtSwagrid/qr4s), a sibling, for generating QR codes, on the JVM and in the browser.
- This library was made using [Scala Library Template](https://github.com/SgtSwagrid/scala-library-template).
