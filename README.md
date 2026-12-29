# Pushing on decision trees

Nearly ten years ago I came across a blog post from Slack engineering called [*Reducing Slack's memory footprint*](https://slack.engineering/reducing-slacks-memory-footprint/). It contained the famous flowchart showing how Slack decides whether to send the user a notification or not.

[![Slack's original notification flowchart. Follow the Yes arrow from Channel muted to the question about subscribed threads.](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)

At the time, Scala and recursion schemes were all the rage, and I thought this particular problem could be solved by `unfold`ing a tree from a "seed" (Slack's state/config) and then `fold`ing it into a decision - send or suppress the notification.

Nearly a decade since, nobody writes code anymore and Scala is on life support. But recently I stumbled upon the Slack flowchart again, and like a bad breakup without proper closure, I realized it was time to time travel to 2017 and finish what I'd started.

So I [built the tree](Paths.md). It worked. Then I tried adding a rule.

Say I want to suppress notifications while the user is in Do Not Disturb, unless there's an override. Why do I have to know *how I got to* the DnD question to write that rule? Look at the top of the chart. I can get there from an unmuted channel **or** from a muted channel if I'm subscribed to the thread. Do I really have to say it twice?

I think I had the seed wrong.

Let's give the job of authoring the rules to [Decisions4s](https://business4s.org/decisions4s/docs/). It can already evaluate them, which leaves me with an awkward question: **what, exactly, do I need recursion schemes for?**

I'll assume some familiarity with Scala 3 and Cats. Two talks are responsible for most of the trouble below: Rob Norris's [Pure Functional Database Programming with Fixpoint Types](https://www.youtube.com/watch?v=rBmx9NsNSXM) and Zainab Ali's [Exploring Decision Trees with Matryoshka](https://www.youtube.com/watch?v=TrPlVnoLxTI). I used AI to help develop the examples and write this article. [Run the comparison](#running-it) or follow along in [Slack.scala](src/Slack.scala).

## Act I. Let someone else solve the problem

### Six walks through the chart

Start with an ordinary message: unmuted channel, no DnD, no broadcast mention, outside a thread, channel preference *Everything*. Change only the facts in the middle column. Stop at the big green or red circle; we'll leave mobile delivery timing alone.

| Example | Change from the ordinary message | Notify? |
|---|---|---|
| Muted | Mute the channel | No |
| Busy | Turn on DnD, without an override | No |
| Broadcast | Send an `@channel` message and suppress channel mentions | No |
| Ordinary | Nothing | Yes |
| Inherit | Set the channel to *Default* and the device's global preference to *Never* | No |
| Exception | Mute the channel, reply in a subscribed thread, enable `threads_everything`, turn on DnD **and** override it | Yes |

Try following that last one with your finger. Slack asks about the thread twice! And overriding DnD doesn't mean *send*. It means *keep going*.

These are examples to check our work against. We're going to write rules that cover many more inputs, while deliberately leaving parts of the original chart unspecified.

### One record, several jobs

The first question has a `Boolean` answer. The next one is a conjunction: is this a thread message **and** am I subscribed? Further down we need to tell an unsubscribed thread from an ordinary message. Three cases will do.

```scala
enum ThreadStatus:
  case NotAThread, Subscribed, Unsubscribed
enum ChannelPreference:
  case Nothing, Everything, Mentions, Default
enum GlobalPreference:
  case All, Mentions, DMs, HighlightWords, Never
```

Decisions4s asks us to wrap each field in a type constructor `F[_]`. This is called *higher-kinded data* (HKD). Here's the entire input and output vocabulary for our slice:

```scala
case class Facts[F[_]](
    muted: F[Boolean],
    thread: F[ThreadStatus],
    dnd: F[Boolean],
    overrideDnD: F[Boolean],
    broadcast: F[Boolean],
    suppressBroadcasts: F[Boolean],
    threadsEverything: F[Boolean],
    channel: F[ChannelPreference],
    global: F[GlobalPreference]
) derives HKD

case class Notification[F[_]](send: F[Boolean]) derives HKD
```

What's the type of `thread`? Depends on what you're doing:

| Record | `thread` | What we have |
|---|---|---|
| `Facts[Id]` | `ThreadStatus` | An answer (`Id[A]` is just `A`) |
| `Facts[UnaryTest]` | `UnaryTest[ThreadStatus]` | A condition on an answer |
| `Facts[IO]` | `IO[ThreadStatus]` | A way to obtain an answer |

No need to maintain a parallel record of predicates. `derives HKD` also gives us a way to fill every column with a wildcard, regardless of its type:

```scala
val any = HKD[Facts].pure[UnaryTest]([A] => () => it.catchAll[A])
val send = Notification[OutputValue](true)
val suppress = Notification[OutputValue](false)
```

`OutputValue` lets Decisions4s describe output expressions. We'll stick to literals. For enum literals we use the [`LiteralShow` instance](src/Tables.scala) that prints their names.

### Writing the rule I wanted to write

```scala
val doNotDisturb = Rule[Facts, Notification](
  any.copy(dnd = it.isTrue, overrideDnD = it.isFalse), suppress)
```

That's it. Look, Ma, no `muted`!

The exception at the top of the chart fits in a single cell too. Negating a test saves us from writing separate rows for `NotAThread` and `Unsubscribed`.

```scala
val mutedChannel = Rule[Facts, Notification](
  any.copy(muted = it.isTrue, thread = !it.equalsTo(ThreadStatus.Subscribed)), suppress)

val subscribedThread = Rule[Facts, Notification](
  any.copy(thread = it.equalsTo(ThreadStatus.Subscribed), threadsEverything = it.isTrue,
    channel = !it.equalsTo(ChannelPreference.Nothing)), send)
```

Here are [all six rows](src/Slack.scala) with the wildcard columns left out. Conditions in the same row must all hold.

| Rule | Conditions | Output |
|---|---|---|
| `mutedChannel` | Muted, thread ≠ Subscribed | Suppress |
| `doNotDisturb` | DnD, no override | Suppress |
| `suppressedBroadcast` | Broadcast, suppress broadcasts | Suppress |
| `subscribedThread` | Subscribed, `threadsEverything`, channel ≠ Nothing | Send |
| `everything` | NotAThread, channel = Everything | Send |
| `globallyDisabled` | NotAThread, channel = Default, global = Never | Suppress |

Hang on. A muted ordinary message in an *Everything* channel matches rows one **and** five. Good! I'd rather say which rule wins once than copy all the reasons for suppressing notifications into every rule that sends one.

```scala
val restrictions = List(mutedChannel, doNotDisturb, suppressedBroadcast)
val threads = List(subscribedThread)
val preferences = List(everything, globallyDisabled)

val table = DecisionTable[Facts, Notification, HitPolicy.First](
  restrictions ++ threads ++ preferences, "Notify", HitPolicy.First)
```

`First` gives the earlier row priority. `Single` would report an error on that overlap. An ordinary message in a *Mentions* channel matches nothing in this slice. We want `None` there, distinct from `Some(Notification(false))`.

What if a workspace decides to silence *all* broadcasts, including ones the user hasn't opted out of?

```scala
val noBroadcasts = Rule[Facts, Notification](any.copy(broadcast = it.isTrue), suppress)
val revised = table.copy(rules = (restrictions :+ noBroadcasts) ++ threads ++ preferences)
```

Put it after `everything` and it's too late. **Rule order is a business decision. Question order is an implementation decision.** Adding a rule over existing facts leaves the old rows alone. A genuinely new fact still needs a field and a way to supply it.

## Act II. How much did we ask for?

```scala
val ordinary = Facts[Id](false, ThreadStatus.NotAThread, false, false, false, false,
  false, ChannelPreference.Everything, GlobalPreference.All)

table.evaluateFirst(ordinary).output.map(_.send)  // Some(true)
```

We're done. Unless, of course, checking a thread subscription requires a trip to a database. By the time we hand over `ordinary`, we've already paid for all nine answers.

Decisions4s has thought of this too. The [Cats Effect module](https://repo.maven.apache.org/maven2/org/business4s/decisions4s-cats-effect_3/0.2.1/) gives us `evaluateFirstF`:

```scala
import decisions4s.cats.effect.*

def native(facts: Facts[IO]): IO[Option[Notification[Id]]] =
  table.evaluateFirstF(facts).map(_.output)
```

In 0.2.1, `MemoizingEvaluator` skips wildcard cells, caches each lookup for this evaluation and stops evaluating rows at the first hit. But it sequences **all the non-wildcard cells in a visited row** before deciding whether that row matched.

Take our ordinary message. The first row reads `muted` and `thread`. The second reads `dnd` and `overrideDnD`. Why ask for an override when I'm not in DnD? The same thing happens to `suppressBroadcasts` on a message with no broadcast. And why read `threadsEverything` when we already know this isn't a thread?

| Row visited | New lookups by Decisions4s | New questions if we stop as soon as a test fails |
|---|---|---|
| Muted | `muted`, `thread` | `muted` |
| DnD | `dnd`, `overrideDnD` | `dnd` |
| Broadcast | `broadcast`, `suppressBroadcasts` | `broadcast` |
| Subscribed thread | `threadsEverything`, `channel` | `thread` |
| Everything | Already cached | `channel` |
| Total | 8 | 5 |

We could write a short-circuiting loop. In the interest of finally getting some closure, let's see what happens if we unfold the table instead.

## Act III. What survives an answer?

### A question is a field selector

We need to pick `thread` out of a row and out of the input. The first gives us a test, the second an action. They'd better agree on the type of the answer.

```scala
// Inside Schema[I], where I[_[_]] is the input record
final class Question[A] private[Schema] (field: HKD.FieldUtils[I, A]):
  def extract[F[_]](facts: I[F]): F[A] = field.extract(facts)
```

[Schema.scala](src/Schema.scala) uses `HKD.construct` to make one selector per field. We get a fourth use of our record, `Facts[Question]`, and a `Vector[Question[?]]` in declaration order. Each selector keeps its answer type even when the vector hides it.

```scala
val schema = new Schema[Facts]
val q = schema.questions.thread
q.extract(any)       // UnaryTest[ThreadStatus]
q.extract(ordinary)  // ThreadStatus
```

Now read that last line backwards. Fix `ordinary` and let the caller supply *any* `Question[A]`. We can return an `A`. Fix a `Facts[IO]` instead and we return `IO[A]`. Cats has a name for a function polymorphic in `A` like this: a natural transformation, `Question ~> F`.

### The seed

If `muted` is false, discard the first row. The other five don't care. If it's true, keep **all six**: we can't suppress yet, since it might be a subscribed thread. Either way we can forget the `muted` column forever.

That's the whole algorithm. Keep the rows compatible with the answers so far, in their original order, and the columns we haven't asked about. In [FirstPolicy.scala](src/FirstPolicy.scala), `I` and `O` are arbitrary HKD input and output records:

```scala
private case class Row(tests: I[UnaryTest], rule: Rule[I, O])
private case class State(rows: List[Row], remaining: Vector[Question[?]])
private val initial = State(table.rules.toList.map(r => Row(r.matching, r)), schema.all)
```

We keep the original rule for its output. Its tests can be prepared once because we're using pure, field-local predicates. Decisions4s also lets expressions refer to `wholeInput`. Our experiment rejects that access and assumes constant outputs. A predicate that secretly needs another column would invalidate the very argument we just made for forgetting columns.

### Pushing on the return type

One step can finish with `Option[O[Value]]`, or ask a question whose answer determines the next state. Let's leave a hole `R` where that state goes:

```scala
enum DecisionF[Q[_], A, R]:
  case Done(result: A)
  case Ask[Q[_], A, R, X](question: Q[X], next: X => R) extends DecisionF[Q, A, R]
```

How would we `map` a function `f: R => B` over `Ask`? Leave the question alone and replace `next` with `next.andThen(f)`. We don't need a `Functor[Q]`. In fact, what would mapping `ThreadStatus => Int` over the *question* about thread status even mean?

Cats already has that pair of a `Q[X]` and an `X => R`, with `X` hidden. It's `Coyoneda[Q, R]`. And a choice between two things is `Either`. So we can throw away the enum we just wrote.

```scala
type Result = Option[O[Value]]
type Layer[R] = Either[Result, Coyoneda[Question, R]]

private given Functor[Layer] =
  Functor[[R] =>> Either[Result, R]].compose[[R] =>> Coyoneda[Question, R]]
```

Fill the hole with `State`. We have `State => Layer[State]`, a coalgebra. Here's the complete step using [Droste](https://github.com/higherkindness/droste):

```scala
private val step = Coalgebra[Layer, State] { state =>
  state.rows match
    case Nil => Left(None)
    case first :: _ =>
      state.remaining.find(q => q.extract(first.tests) != UnaryTest.CatchAll) match
        case None => Left(Some(first.rule.evaluateOutput()))
        case Some(q) =>
          def branch[X](key: Question[X]) = Coyoneda(key) { answer =>
            State(
              state.rows.filter(r => key.extract(r.tests).evaluate(answer)),
              state.remaining.filterNot(_ == key)
            )
          }
          Right(branch(q))
}
```

Two different `None`s are lurking here. No rows left? No decision. No tests left **in the first row**? That row wins. A later row might already have all its conditions satisfied, but it has to wait its turn.

The little `branch` method gives the unknown answer type a name, `X`, so we can feed an answer to every test in that column without a cast. Filtering preserves priority. Every `Right` removes one column, so we'll stop after at most nine questions. We never enumerate the possible answers.

## Act IV. Can I have my hylomorphism now?

An anamorphism (`ana`) repeats the step, putting another tree in every hole. A catamorphism (`cata`) goes the other way: given a layer whose children have already become results, produce one result. For an effectful lookup, the result we want in the hole is itself an action, `F[Result]`.

```scala
def run[F[_]: Monad](ask: Question ~> F): F[Result] =
  val interpret = Algebra[Layer, F[Result]] {
    case Left(result) => Monad[F].pure(result)
    case Right(node)  => Monad[F].flatMap(ask(node.fi))(node.k)
  }
  scheme.hylo(interpret, step).apply(initial)
```

The names `fi` and `k` are Cats' names for the question and its continuation. For some hidden `X`, `ask(node.fi)` gives us `F[X]` and `node.k` takes an `X` to `F[Result]`. That's precisely `flatMap`.

`hylo` fuses the unfold and fold. Droste maps the recursive call over `Layer`. Remember how we implemented `map`? It composes a function with the continuation. **No child state is computed until we supply an answer.** A strict vector of all the children would tell quite a different story.

```scala
val policy = new FirstPolicy(table)
val read = policy.schema.reader[Id](ordinary)
policy.run(read)  // Some(Notification(true))
```

The path that came out was `muted → dnd → broadcast → thread → channel`. Five lookups. We didn't write that path anywhere.

### One more push

Look at the type of `run` again. Give me an interpretation of each question in *any* monad and I'll give you a result in that monad. What if I don't have any answers yet?

```scala
// Inside FirstPolicy
lazy val program: Free[Question, Result] = run(Free.liftK[Question])
```

`Free.liftK` answers a request for an `X` by suspending the question in `Free[Question, X]`. Our existing `flatMap` attaches the continuation. That's how we get from a tagless-final `run` to a value we can keep and interpret later. No second tree builder.

```scala
def compare(facts: Facts[IO]) =
  val ask = policy.schema.reader(facts)
  val native = table.evaluateFirstF(facts).map(_.output)
  val direct = policy.run(ask)
  val replay = policy.program.foldMap(ask)
  (native, direct, replay)
```

All three are `IO` actions. Reusing `program` reuses the description, never a previous user's answers. And `Free` is optional: if all you need is today's decision, `run` already does the job.

## Act V. What did Haskell make us delete?

I tried the same exercise in [Haskell](haskell/README.md#start-with-rules). Here's the type of a perfectly ordinary record selector:

```haskell
thread :: forall f. Facts f -> f Thread
```

There's our `extract`. Package a selector with a continuation and derive `Functor`. The `free` package supplies `FreeF`, the one-layer view of `Free`. The entire algebra becomes:

```haskell
interpretFirst :: Monad m => d m -> FreeF (Ask d) a (m a) -> m a
interpretFirst _ (Pure a) = pure a
interpretFirst facts (Free (Ask get next)) = get facts >>= next
```

That last line convinced me to replace `flatten(node.foldMap(ask))` in Scala with the direct `flatMap` above. Haskell also lets us spell out the intermediate program and check the fusion equation literally:

```haskell
let seed = (fields, rules)
    program = firstProgram seed  -- firstProgram = ana firstStep
    replay = cata (interpretFirst facts) program
    direct = hylo (interpretFirst facts) firstStep seed
```

There's a trade-off. Scala derives the field list; the Haskell example supplies it by hand. Haskell uses its own small decision table, not the JVM library. Both versions use the same field order and the same six rules.

## Was it worth it?

Six booleans, three thread states, four channel preferences and five global preferences give us 64 × 3 × 4 × 5 = 3,840 inputs. We can afford to try them all. [The Scala checks](src/Slack.scala) use `evaluateFirst` as the reference, then count lookups **inside** the `IO` actions. Constructing an action doesn't count as running it.

| Evaluator | Send | Suppress | No rule | Lookups |
|---|---:|---:|---:|---:|
| Decisions4s `evaluateFirstF` | 360 | 2,418 | 1,062 | 20,600 |
| Droste `hylo` | 360 | 2,418 | 1,062 | 15,090 |
| Cats `Free.foldMap` | 360 | 2,418 | 1,062 | 15,090 |

The two Scala alternatives agree on every decision and on the exact sequence of questions, with no repeats. The [Haskell checks](haskell/src/SlackRules.hs) compare the fused and unfolded versions with a separate first-match scan. The two languages also gave identical paths and decisions when I compared their logs input by input.

That's **26.7% fewer lookups** on an equally weighted set of inputs. It says nothing about how often Slack users mute channels, the cost of each lookup, or elapsed time. Filtering the remaining rows costs work too. A short-circuiting loop could save the same reads. The savings come from *when we stop asking*, not from `hylo` or `Free`.

If I already had all the facts, wanted per-cell diagnostics, or needed expressions involving several fields, I'd use Decisions4s directly. And if a skipped lookup can fail or perform a write, the two evaluators can have observably different effects. We're comparing decisions for stable, successful reads.

What I wanted ten years ago was a way to change a notification rule without chasing arrows around a diagram. Decisions4s gave me that before I wrote a line of recursion. What the recursion schemes bought me was a way to change **how I ask the questions** without touching those rules. I can even get the arrows back.

## Running it

From the repository root with [Scala CLI](https://scala-cli.virtuslab.org/):

```sh
scala-cli run .                  # compare evaluators and run the path checks
scala-cli run . -- --tables      # render the ordered and disjoint tables
scala-cli run . -- --deep        # also stress the finite-branch machinery at depth 10,000
scala-cli run . -- --bonus       # guessing game checks, Titanic, edits and Sudoku
scala-cli run . -- --play        # play the guessing game
```

The depth test is for the companion's trampolined schemes, not a stack-safety claim about Droste's `hylo` with `Id`. See [the Haskell port](haskell/README.md) for Cabal commands.

For the reverse trip, [Starting with paths](Paths.md) takes five disjoint paths and exports a `Single` table. Its [offline explorer](docs/index.html) and figures use that smaller policy. [One more thing](bonus/README.md) continues with `Cofree`, incremental edits, Akinator, Titanic and Sudoku.
