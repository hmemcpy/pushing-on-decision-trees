# Pushing on decision trees

Nearly ten years ago I ran into a diagram showing everything Slack has to check before deciding whether to send me a notification. I remember staring at it and thinking - well, this looks an awful lot like a decision tree!

Which, having watched Zainab Ali's talk on decision trees, got me thinking. Given some initial state or configuration, we should be able to *unfold* it into a tree. And given a message and my notification settings, we should be able to *fold* that tree into an answer.

In other words, an `ana` followed by a `cata`. And if all we care about is the final yes or no, we should be able to fuse both passes into a single `hylo`.

There, I've saved you the trouble of reading the rest of this README :)

That idea sat in the back of my head for years, except I'd never actually worked out how to get from Slack's diagram to a `hylo` - until now. I wanted to sit down, model Slack's notifications in Scala, and see if a `hylo` actually falls out of it. Along the way, the same machinery ended up running an Akinator-style guessing game with pure scripted tests, incrementally assembling a policy from individual paths with structural sharing, and pruning a Titanic survival classifier.

One more thing. Having gone to all this trouble to build a tree, I'd like to be able to get rid of it. We'll end up with a tagless final version of the Slack policy that I can run directly. Can I still get the tree back?

### Before we start

I'm assuming you're reasonably comfortable with Scala 3 and Cats. This whole walkthrough leans heavily on ideas from two excellent talks - you don't need to stop and watch them first, though they're well worth your time if you want to go deeper:

* Rob Norris, [Pure Functional Database Programming with Fixpoint Types](https://www.youtube.com/watch?v=rBmx9NsNSXM)
* Zainab Ali, [Exploring Decision Trees with Matryoshka](https://www.youtube.com/watch?v=TrPlVnoLxTI)

Rob calls the technique we'll be using "pushing types". Write the simplest, most specific implementation you can. Then tweak one requirement, notice which part of the code starts fighting you, and abstract over the piece that changed. Every so often, step back and look closely at the type you just ended up with. Odds are, you'll recognize it.

We'll be redefining types as we go.

[Slack](#should-i-get-a-notification) · [Expressions](#can-i-have-my-expression-back) · [Tagless final](#do-we-have-to-build-the-tree) · [HKD](#can-we-derive-the-questions) · [Decisions4s](#what-were-those-dashes-in-the-table) · [Akinator](#is-your-character-a-musician) · [Inspecting the tree](#where-are-the-children) · [Back to Slack](#one-more-path) · [Titanic](#will-it-float) · [Running the examples](#running-the-examples)

## Should I get a notification?

Here's the diagram that started it all. I originally spotted it, of all places, in an article called [*Reducing Slack's memory footprint*](https://slack.engineering/reducing-slacks-memory-footprint/).

[![Slack’s flowchart for deciding whether to notify a user about a message, including muted channels, thread subscriptions, Do Not Disturb and notification preferences](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)

Let's carve out a manageable slice of this flowchart. Follow the arrows for a top-level message in a channel where I only want mentions: if the channel isn't muted and I'm not in Do Not Disturb, I get a notification when it's a direct message or when the message mentions me.

Ignoring the thread and device checks, here are five paths we'll start with:

| Muted | DnD | Override | Channel preference | Direct message | Mentioned | Notify? |
|---|---|---|---|---|---|---|
| No | No | – | Mentions | Yes | – | Yes |
| No | No | – | Mentions | No | Yes | Yes |
| No | No | – | Everything | – | – | Yes |
| Yes | – | – | – | – | – | No |
| No | Yes | No | – | – | – | No |

By the time Slack has to decide, all the facts about a message and its recipient are already known. For our slice, they fit into a plain case class.

```scala
enum Preference:
  case Everything, Mentions

case class Facts(
    preference: Preference = Preference.Everything,
    muted: Boolean = false,
    dnd: Boolean = false,
    overrideDnD: Boolean = false,
    directMessage: Boolean = false,
    mention: Boolean = false
)
```

Let's fill in the two cases outside our five-row table with their natural behavior - a DnD override still falls through to channel preferences, and a mentions-only channel drops a non-DM message that doesn't mention me.

```scala
def available(f: Facts): Boolean =
  !f.muted && (!f.dnd || f.overrideDnD)

def relevant(f: Facts): Boolean =
  f.preference == Preference.Everything || f.directMessage || f.mention

def notifyUser(f: Facts): Boolean =
  available(f) && relevant(f)
```

There. That was considerably less work than I anticipated. Where's my tree, though?

### Can I have my expression back?

Suppose I'd like to draw the diagram from my code. I can call `available` with as many combinations of facts as I like, but all I'm ever going to get back is `true` or `false`. I'd quite like to get my hands on the expression that produced it.

What went into `available`? Three variables, two negations, an `&&` and an `||`. Throw in the two Boolean literals for good measure and we have ourselves a little language.

```scala
enum Expr:
  case Lit(value: Boolean)
  case Var(name: String)
  case Not(a: Expr)
  case And(a: Expr, b: Expr)
  case Or(a: Expr, b: Expr)

import Expr.*

val available = And(Not(Var("muted")), Or(Not(Var("dnd")), Var("overrideDnD")))
```

Great. Now how do I get my `Boolean` back? Well, somebody has to tell me what the variables mean. Let's pass in a function that does just that.

```scala
def evaluate(e: Expr, env: String => Boolean): Boolean = e match
  case Lit(b)    => b
  case Var(name) => env(name)
  case Not(a)    => !evaluate(a, env)
  case And(a, b) => evaluate(a, env) && evaluate(b, env)
  case Or(a, b)  => evaluate(a, env) || evaluate(b, env)
```

Hang on a minute. I've seen this code before!

In his excellent talk [*The Interpreter Pattern Revisited*](https://www.youtube.com/watch?v=hmX2s3pe_qk), Rúnar Bjarnason digs up the Interpreter pattern from the Gang of Four book and implements almost this exact language. Remember the `Context` you had to pass to `interpret`? All that's left of it here is `env`.

There's a particularly nice bit in Rúnar's talk. Suppose I'd like to use `available` and `relevant` as variables in a larger expression and substitute their definitions later.

```scala
val notifications = And(Var("available"), Var("relevant"))

def replace(e: Expr, env: String => Expr): Expr = e match
  case Lit(b)    => Lit(b)
  case Var(name) => env(name)
  case Not(a)    => Not(replace(a, env))
  case And(a, b) => And(replace(a, env), replace(b, env))
  case Or(a, b)  => Or(replace(a, env), replace(b, env))
```

Why on earth am I using strings? Here comes Rob's trick. Abstract over the thing that changes. Let `Expr[V]` have variables of type `V`. I can even replace the names in my original expression with variables of a *different* type.

```scala
// Signature after abstracting over the variables
def replace[A, B](e: Expr[A])(env: A => Expr[B]): Expr[B]
```

Does the type of `env` ring a bell? Rename `replace` to `flatMap`. What's `pure`? It's `Var`! Now take `Var` out of the language and abstract over the recursive occurrences of `Expr` in the remaining constructors.

```scala
enum BoolAlg[+R]:
  case Lit(value: Boolean)
  case Not(a: R)
  case And(a: R, b: R)
  case Or(a: R, b: R)

type Expr[V] = Free[BoolAlg, V]
```

That's where Rúnar takes us. At each step we're either looking at a variable (`Free.pure`), or at one layer of Boolean operations whose children are expressions (`Free.roll`). To get that layer back, Cats gives us `resume`. We need a `Functor[BoolAlg]` for that - it just maps over the operands. Try substituting for a variable in `Lit(false)`. There isn't one! That's why the literal lives in `BoolAlg` and the variable goes in `pure`.

### It's the wrong tree!

I wanted to draw Slack's flowchart. Let's draw just the `available` bit, next to the expression I actually got.

```text
             And                         Muted?
            /   \                       /      \
          Not    Or                   yes       no
           |    /  \                   |         |
         Muted Not  Override         false      DnD?
                |                             /      \
               DnD                          no       yes
                                             |        |
                                            true   Override?
                                                   /       \
                                                 no        yes
                                                  |         |
                                                false      true
```

Look at `Muted`. It was a leaf on the left. On the right it's the root! And what happened to `And`?

Well, `a && b` is just `if a then b else false`. Similarly, `a || b` is `if a then true else b`. The operators tell me *where to go next* once I've answered a question. If the channel is muted, I won't even bother checking DnD.

For a yes/no question I could store two subtrees, one for each answer. Or, equivalently, a function `Boolean => Tree`. Except one of our questions, "What are the user's notification preferences for this channel?", returns a `Preference`. Let's call each question a `Fact[A]`, where `A` is the type of answer we expect back.

```scala
enum Fact[A]:
  case Muted          extends Fact[Boolean]
  case InDnD          extends Fact[Boolean]
  case DnDOverride    extends Fact[Boolean]
  case Channel        extends Fact[Preference]
  case DirectMessage  extends Fact[Boolean]
  case Mention        extends Fact[Boolean]

import Fact.*

enum Tree:
  case Leaf(outcome: Boolean)
  case Node[X](question: Fact[X], next: X => Tree) extends Tree
```

I can now write `Node(Muted, muted => ...)`. Except I'm rather fond of the fact that I could write `available && relevant`. How do I compose two of these trees?

At a `false` leaf of `available` I'm done. At a `true` leaf I'd like to carry on with `relevant`. I need a function `Boolean => Tree`. And there's another reason to abstract over that `Boolean`. What if I want a tree that simply asks `Channel` and returns the answer? I'll need a `Preference` at the leaf. While we're at it, what's Slack-specific about the questions?

```scala
enum Tree[Q[_], A]:
  case Node[Q[_], A, X](question: Q[X], next: X => Tree[Q, A]) extends Tree[Q, A]
  case Leaf(value: A)

import Tree.*

def ask[Q[_], A](q: Q[A]): Tree[Q, A] = Node(q, a => Leaf(a))

extension [Q[_], A](tree: Tree[Q, A])
  def flatMap[B](f: A => Tree[Q, B]): Tree[Q, B] = tree match
    case Leaf(a)       => f(a)
    case Node(q, next) => Node(q, x => next(x).flatMap(f))
```

There's that signature again! Rúnar replaced *variables* with expressions. We replace *outcomes* with decisions. And `Node(q, next)` is just `ask(q).flatMap(next)`. We can use Cats' `Free` again, this time with `Free.liftF(q)` for `ask(q)` and `Free.pure(a)` for `Leaf(a)`.

```scala
type Program[A] = Free[Fact, A]
```

### Can we interpret one tree into the other?

We already have an interpreter. Go back to `evaluate`. What's changed? Looking up a variable now gives me a *program* returning a `Boolean`. For `Muted` I'll just take the answer as is. For `Channel` I need to ask whether the answer was `Everything`.

```scala
case class Test[A](question: Fact[A], accepts: A => Boolean)

val muted = Test(Muted, identity)
val everything = Test(Channel, _ == Preference.Everything)

type E = Expr[Test[?]]
```

Let's give `Var`, `And`, `Or` and `Not` some slightly more convenient syntax. Each variable is a test, and each operator adds a layer of `BoolAlg`.

```scala
import BoolAlg.*

def atom[A](t: Test[A]): E = Free.pure(t)

extension (a: E)
  def unary_! : E = Free.roll[BoolAlg, Test[?]](Not(a))
  def &&(b: E): E = Free.roll[BoolAlg, Test[?]](And(a, b))
  def ||(b: E): E = Free.roll[BoolAlg, Test[?]](Or(a, b))

val available = !atom(muted) && (!atom(Test(InDnD, identity)) || atom(Test(DnDOverride, identity)))
val relevant = atom(everything) || atom(Test(DirectMessage, identity)) || atom(Test(Mention, identity))
val notifications = available && relevant
```

Now the fun bit. Remember the `if` in `a && b`? Cats calls its monadic equivalent `ifM`. It takes the two alternatives by name. That's exactly what we want!

```scala
def compile(expr: E): Program[Boolean] =
  def test[A](t: Test[A]): Program[Boolean] =
    Free.liftF[Fact, A](t.question).map(t.accepts)

  def go(e: E): Program[Boolean] = e.resume match
    case Right(t)       => test(t)
    case Left(Lit(b))   => Free.pure(b)
    case Left(Not(a))   => go(a).map(!_)
    case Left(And(a,b)) => go(a).ifM(go(b), Free.pure(false))
    case Left(Or(a,b))  => go(a).ifM(Free.pure(true), go(b))

  go(expr)

val slackProgram = compile(notifications)
```

Follow the `And` in `available`. If `Muted` returns `true`, `Not` turns it into `false` and `ifM` takes the `Free.pure(false)` branch. Neither `InDnD` nor `Channel` gets asked. There's the right-hand tree, and I didn't have to wire up a single `Node` by hand.

To run it I need the equivalent of `env` for *any* `Fact[A]`. In Cats that's a natural transformation, `Fact ~> Id`.

```scala
def reader(f: Facts): Fact ~> Id =
  new (Fact ~> Id):
    def apply[A](q: Fact[A]): A = q match
      case Muted         => f.muted
      case InDnD         => f.dnd
      case DnDOverride   => f.overrideDnD
      case Channel       => f.preference
      case DirectMessage => f.directMessage
      case Mention       => f.mention

val readFacts = reader(Facts(dnd = true))
val notifyMe: Boolean = slackProgram.foldMap(readFacts) // false
```

### Why didn't I get a notification?

Okay, `false` answers *whether* I got a notification. What anyone debugging a silent Slack channel actually wants to know is *why* Slack landed on `false`.

I could go back to `compile` and thread a log through every recursive call. Wait - who actually answers every question in our program? `readFacts` does! Instead of changing the tree or writing a new runner, what if our interpreter keeps a log of every question it answers?

Enter `cats.data.Writer`:

```scala
import cats.data.Writer

final case class Step[Q[_], X](question: Q[X], answer: X)

type Trace[Q[_]] = [A] =>> Writer[Vector[Step[Q, ?]], A]

def explain[Q[_]](ask: Q ~> Id): Q ~> Trace[Q] =
  new (Q ~> Trace[Q]):
    def apply[A](q: Q[A]): Trace[Q][A] =
      val answer = ask(q)
      Writer(Vector[Step[Q, ?]](Step(q, answer)), answer)
```

Each `Step` pairs a question with an answer of the matching type. The `=>>` is Scala 3's type-lambda arrow. Fixing `Q` locks in the log type of the `Writer` while leaving the answer type `A` open.

```scala
val (steps, sent) = slackProgram.foldMap(explain(readFacts)).run
// (Vector(Step(Muted,false), Step(InDnD,true), Step(DnDOverride,false)), false)
```

Aha. DnD was on and nobody overrode it. Notice that `Channel` never even shows up in the trace - we stopped before we ever needed to check it.

Pause and look at what just happened. Previously, `foldMap(readFacts)` gave us a bare `Boolean`. Now, swapping in `Fact ~> Trace[Fact]` gives us the questions and answers along the way, and we didn't touch a single line of `notifications`. `foldMap` doesn't care - it will happily interpret `Free[Q, A]` using `Q ~> F` for *any* `Monad[F]`.

## Do we have to build the tree?

We've gone to a fair amount of trouble to describe a decision just so we can take it apart again. I'd like to keep the option of inspecting it. I'd also quite like to avoid allocating two lots of syntax every time somebody sends me a message.

Alexander Konovalov [does something rather neat towards the end of his talk](https://www.youtube.com/watch?v=q_xPKaAcWtI&t=3750s). Let's write down what it takes to run `slackProgram`.

```scala
def policy[F[_]: Monad](ask: Fact ~> F): F[Boolean] =
  slackProgram.foldMap(ask)
```

That's the tagless final signature! Admittedly I've cheated somewhat. There's still a `slackProgram` sitting right there. Can I get rid of it?

Go back to `compile`. The only two things tying the *result* to `Free` were `Free.liftF` and `Free.pure`. I have `ask` for the former and `Monad[F].pure` for the latter. In other words, `interpret(expr)(ask)` is the same recursion as `compile`, with `test(t)` now returning `ask(t.question).map(t.accepts)` and each `Free.pure(b)` replaced by `b.pure[F]`. I can pick `F` later, and `interpret(expr)(Free.liftK[Fact])` gives me back `compile(expr)`.

I can go one better and give the operators themselves the interpretation we just wrote for `And`, `Or` and `Not`.

```scala
extension [F[_]: Monad](a: F[Boolean])
  def unary_! : F[Boolean] = a.map(!_)
  def &&(b: => F[Boolean]): F[Boolean] = a.ifM(b, false.pure[F])
  def ||(b: => F[Boolean]): F[Boolean] = a.ifM(true.pure[F], b)

def policy[F[_]: Monad](ask: Fact ~> F): F[Boolean] =
  def available = !ask(Muted) && (!ask(InDnD) || ask(DnDOverride))
  def relevant = ask(Channel).map(_ == Preference.Everything) ||
    ask(DirectMessage) || ask(Mention)

  available && relevant
```

I made `relevant` a `def` for the same reason the right operands are by name. If I'm muted there's no point even calling `ask(Channel)`. These are short-circuiting operations, so swapping the arguments of `&&` can change which questions get asked.

```scala
val sent = policy(readFacts)
val explained = policy(explain(readFacts))
val recovered: Free[Fact, Boolean] = policy(Free.liftK[Fact])
```

So I can go from the initial encoding to the final one and back. And if all I want is the `Boolean` I can skip both trees.

### Haven't I written this type before?

I actually added `DirectMessage` while writing this README. I added a `Boolean` to `Facts`. Then I added a `Fact[Boolean]` to `Fact`. Then I had to explain to `reader` that the answer to `DirectMessage` was, oddly enough, `directMessage`.

Put the types next to each other.

```scala
// the answer          the question              asking it
// Boolean             Fact[Boolean]             F[Boolean]
// Preference          Fact[Preference]          F[Preference]
```

What if I abstract over that first column too? `Boolean` is just `Id[Boolean]`, after all.

```scala
case class Facts[F[_]](
    preference: F[Preference],
    muted: F[Boolean],
    dnd: F[Boolean],
    overrideDnD: F[Boolean],
    directMessage: F[Boolean],
    mention: F[Boolean]
)
```

This is called *higher-kinded data* (HKD). `Facts[Id]` is the original case class. `Facts[Fact]` is a record of questions! And given a `Fact ~> F`, I can fill in each field with the result of asking its question. Going the other way, given a `Facts[F]` I can look up any field and get back an `F[A]`.

```scala
def fields[F[_]](ask: Fact ~> F): Facts[F] =
  Facts(ask(Channel), ask(Muted), ask(InDnD), ask(DnDOverride),
        ask(DirectMessage), ask(Mention))
```

Which is all very nice, except I've now written down `DirectMessage` a *fourth* time.

### Can we derive the questions?

What exactly is `Channel`? Give it a `Facts[F]` and it'll pick out the `F[Preference]`. That's a typed field selector. As it happens, [Decisions4s](https://business4s.org/decisions4s/docs/) already knows how to derive these selectors. Add `derives HKD` to `Facts` and we get to do this.

```scala
import decisions4s.HKD

type Fact[A] = HKD.FieldUtils[Facts, A]

val q: Facts[Fact] =
  HKD[Facts].construct[Fact]([A] => (field: Fact[A]) => field)

def reader[F[_]](facts: Facts[F]): Fact ~> F =
  new (Fact ~> F):
    def apply[A](question: Fact[A]): F[A] = question.extract(facts)

def fields[F[_]](ask: Fact ~> F): Facts[F] =
  HKD[Facts].construct[F]([A] => (field: Fact[A]) => ask(field.extract(q)))
```

Why `field.extract(q)`? `construct` hands me fresh selectors each time. Later I'll compare two questions when joining paths, so I want the same `q.muted` every time. The Scala version puts these operations on a `Schema[D]` and wraps each selector in a `schema.Question[A]` so I can't mix questions from two different schemas. We'll use it again on the Titanic.

And now, finally, here's the policy.

```scala
def policy[F[_]: Monad](ask: Facts[F]): F[Boolean] =
  def available = !ask.muted && (!ask.dnd || ask.overrideDnD)
  def relevant = ask.preference.map(_ == Preference.Everything) ||
    ask.directMessage || ask.mention
  available && relevant

val facts = Facts[Id](Preference.Mentions, false, true, false, false, true)
val readFacts = reader(facts)
val (steps, sent) = policy(fields(explain(readFacts))).run
val slackProgram = policy(fields(Free.liftK[Fact]))
```

Scroll back up to the first implementation of `notifyUser`. I've acquired a `map` :)

### What were those dashes in the table?

I said a dash meant I didn't care what the answer was. That's a predicate! One that always returns `true`. What if I filled the very same record with *predicates*?

Decisions4s calls a predicate on a single column a `UnaryTest`. Here's our complete policy again, this time written as a decision table. Start with a row of dashes and fill in only the columns we care about.

```scala
import decisions4s.{DecisionTable, HitPolicy, LiteralShow, OutputValue, Rule, it}
import decisions4s.exprs.UnaryTest

given LiteralShow[Preference] = _.toString
case class Out[F[_]](decision: F[Boolean]) derives HKD

val any = HKD[Facts].pure[UnaryTest]([A] => () => it.catchAll[A])
def rule(when: Facts[UnaryTest], send: Boolean) =
  Rule[Facts, Out](when, Out[OutputValue](send))

val ordered = DecisionTable[Facts, Out, HitPolicy.First](List(
  rule(any.copy(muted = it.isTrue), false),
  rule(any.copy(dnd = it.isTrue, overrideDnD = it.isFalse), false),
  rule(any.copy(preference = it.equalsTo(Preference.Everything)), true),
  rule(any.copy(directMessage = it.isTrue), true),
  rule(any.copy(mention = it.isTrue), true),
  rule(any, false)
), "Notify", HitPolicy.First)

assert(ordered.evaluateFirst(facts).output.map(_.decision) == Some(sent))
```

Order matters here. If I'm mentioned in a muted channel, two perfectly good rules disagree about whether to notify me. `First` picks the first match. Our original five rows were disjoint, and in a few cases none of them matched at all. We'll come back to those.

So far I've managed to get a decision, a trace and a decision table out of this exercise. Whatever happened to that `hylo`?

## Is your character a musician?

What actually dragged me back to that old Slack diagram came out of nowhere. I was trying to explain to my son how [Akinator](https://akinator.com/) works - you think of a character, and the genie keeps asking questions until it annoyingly nails who you had in mind.

I sat down to build a tiny version in Scala. I wasn't thinking about Slack or recursion schemes at all - I just wanted to see how the genie picks the next question.

I have no idea what the real Akinator does under the hood. In my miniature guessing game, every character has a profile assigning a probability to each "yes" answer. On each turn we pick the question with the highest expected information gain, update our probabilities with Bayes' rule, and drop that question from the pool. An "unknown" answer simply drops the question without updating probabilities. Once the leading candidate hits 95% confidence (or we run out of questions), we make a guess. Three of our six characters happen to be musicians, so the most informative opening question is about musicians (around 0.92 bits).

Here's the domain model:

```scala
enum Attribute(val prompt: String):
  case Real      extends Attribute("Is your character a real person?")
  case Musician  extends Attribute("Is your character a musician?")
  case Guitar    extends Attribute("Does your character play guitar?")
  case Male      extends Attribute("Is your character male?")
  case Metal     extends Attribute("Is your character associated with heavy metal?")
  case Scientist extends Attribute("Is your character a scientist?")

enum Answer:
  case Yes, No, Unknown

enum Character:
  case Hetfield, Mercury, Einstein, Stark, Hermione, Swift

case class Guess(character: Character, confidence: Double)
```

Given an attribute, we can prompt my son in the terminal:

```scala
def ask(attr: Attribute): IO[Answer] =
  IO.blocking(scala.io.StdIn.readLine(s"${attr.prompt} [y/n/?] ")).flatMap {
    case "y"  => IO.pure(Answer.Yes)
    case "n"  => IO.pure(Answer.No)
    case "?"  => IO.pure(Answer.Unknown)
    case null => IO.raiseError(new java.io.EOFException)
    case _    => ask(attr)
  }
```

Our `Game` state holds the current probability distribution over candidates and the attributes we haven't asked yet (leaving out the Bayesian math):

```scala
case class Profile(character: Character, likelihoods: Map[Attribute, Double])
case class Game(posterior: Distribution[Profile], remaining: Vector[Attribute])
```

`Distribution` is a small helper that keeps probabilities normalized. `Game` exposes three operations: `best: Guess`, `informationGain(attr: Attribute): Double`, and `update(attr: Attribute, a: Answer): Game`. Notice that the logic picking the best question doesn't care where the answers come from. Here's a completely direct way to play:

```scala
def playDirect(game: Game)(ask: Attribute => IO[Answer]): IO[Guess] =
  if game.best.confidence >= 0.95 then IO.pure(game.best)
  else Information.best(game.remaining)(game.informationGain) match
    case None => IO.pure(game.best)
    case Some((attr, _)) =>
      ask(attr).flatMap(a => playDirect(game.update(attr, a))(ask))
```

Right around here, the questions and answers started looking suspiciously familiar. In Slack we had a fact `q.muted` returning a `Boolean`, and `q.preference` returning a `Preference`. Here we have a question about an `Attribute` returning an `Answer`.

Wait - are we modeling a decision tree again?

We can give the guessing game's questions the exact same shape as Slack's facts, even though every question here happens to share the same `Answer` type:

```scala
enum Question[A]:
  case Observe(attribute: Attribute) extends Question[Answer]
```

In Slack, our interpreter looked up a fact (or logged it on the way). Here, my son is supplying the answers at the keyboard, so our interpreter talks to the console using the `ask` function we already wrote:

```scala
val console = new (Question ~> IO):
  def apply[X](q: Question[X]): IO[X] = q match
    case Question.Observe(attr) => ask(attr)
```

Now look at `playDirect`. The core logic is choosing the next question and updating the game; the only side effect is calling `ask`. Swap the direct `ask` call for a *description* of the question, just like we did for Slack:

```scala
def observe(attr: Attribute): Free[Question, Answer] =
  Free.liftF[Question, Answer](Question.Observe(attr))
```

Each turn either produces a new `Game` to continue with, or finishes with a `Guess`:

```scala
type Program[R] = Free[Question, R]

def step(game: Game): Program[Either[Game, Guess]] =
  if game.best.confidence >= 0.95 then Free.pure(Right(game.best))
  else Information.best(game.remaining)(game.informationGain) match
    case None => Free.pure(Right(game.best))
    case Some((attr, _)) =>
      observe(attr).map(a => Left(game.update(attr, a)))
```

We have a `Vector[Profile]` called `profiles`, one per candidate. Give every character equal weight to start, then keep stepping until we get a `Right(guess)`. Since every answer leads to a single next state and there's nothing to combine on the way back up, `Monad` already has the loop we need: `tailRecM`.

```scala
val initial = Game(Distribution.checked(profiles.map(_ -> 1.0)), Attribute.values.toVector)
val program = Free.defer[Question, Guess](Monad[Program].tailRecM(initial)(step))
val play: IO[Guess] = program.foldMap(console)
```

The exact same `foldMap`, this time targeting `IO`. `Free.defer` simply holds off evaluating the first step until an interpreter actually runs the program.

Try answering yes three times - musician, male, metal - and the genie guesses James Hetfield with 98.97% confidence. With six hand-picked characters, I too can pull off impressive things with statistics.

Now here's the real payoff of turning `playDirect` into a description. Suppose we want to test that the genie asks those exact three questions in that exact order and guesses Hetfield. Do we have to sit at the keyboard typing `y` every time? Of course not! Swap `console` for the *exact same* `explain` interpreter we built for Slack:

```scala
val yes = new (Question ~> Id):
  def apply[A](q: Question[A]): A = q match
    case Question.Observe(_) => Answer.Yes

val (transcript, guess) = program.foldMap(explain(yes)).run
val expected = Vector(Attribute.Musician, Attribute.Male, Attribute.Metal)
assert(transcript.map(_.question) == expected.map(Question.Observe(_)))
assert(guess.character == Character.Hetfield)
```

No `IO`, no mocking stdin, no waiting on a human. Just a pure value and a different interpreter.

## Where are the children?

Okay - we know the exact questions that led the genie to James Hetfield. Now what if we ask a different question: what would the genie have asked if I had answered *no* to the second question?

Here's where our current representation hits a wall. A `Writer` transcript only shows us *one* path through the tree. What we want now is to inspect *all* paths - and back in Slack, we want to assemble a tree out of the five rows we started with. To do either of those, we need to see the children waiting at each fork. Right now, `Node` hides them behind a function `X => Tree[Q, A]`, which only reveals a child *after* you supply an answer.

Let's go back to the little `Tree[Q, A]` we wrote before spotting `Free`. To inspect or unfold a tree one layer at a time, we need to describe a single layer without supplying the rest of the tree. Just like Rob does with [`ProfF`](https://github.com/tpolecat/cofree/blob/sbtb/tut/slides.html), let's pull out the recursive position as a type parameter `R`:

```scala
enum TreeF[Q[_], A, R]:
  case Node[Q[_], A, R, X](question: Q[X], next: X => R) extends TreeF[Q, A, R]
  case Leaf(value: A)

// Scala won't let me write the recursive alias:
// type Tree[Q[_], A] = TreeF[Q, A, Tree[Q, A]]

case class Tree[Q[_], A](unfix: TreeF[Q, A, Tree[Q, A]])
```

The wrapper ties the recursive knot. Wait - why hardcode `TreeF` inside that wrapper? Abstract over the layer functor `F[_]`, and there's our old friend `Fix`:

```scala
case class Fix[F[_]](unfix: F[Fix[F]])

type Tree[Q[_], A] = Fix[[R] =>> TreeF[Q, A, R]]
```

Here `[R] =>> TreeF[Q, A, R]` locks in the question and leaf types and leaves just the recursive slot `R` open.

Still, look at `TreeF.Node` - the continuation is *still* an opaque function `X => R`. Handing it an `X` gives us one `R`. What could we pass in to get *all* the children?

Up to now we've asked for one answer to a question. Let's ask for every possible answer. What's the type of that interpreter?

```scala
case class Finite[A](values: Vector[A])

given Finite[Boolean] = Finite(Vector(true, false))
given Finite[Preference] = Finite(Preference.values.toVector)

given (Fact ~> Finite) = reader(HKD.gatherGivens[Facts, Finite])
```

There goes `reader` again. `gatherGivens` fills each field with the `Finite` instance for its type. In the source I've taken this one step further. Scala 3's `Mirror.SumOf` lists the cases in declaration order and `ValueOf` gives me the value of each singleton case. So I can just write `enum Preference derives Finite`, and likewise for `Answer`. A case with arguments would need its own enumeration.

Akinator has only one kind of question, parameterized by the attribute. There's very little to be gained from introducing a record here.

```scala
given (Question ~> Finite) with
  def apply[A](q: Question[A]): Finite[A] = q match
    case Question.Observe(_) => summon[Finite[Answer]]
```

We only need this interpreter when we want to inspect the alternatives. I can happily run a `Free` program that asks for my name without first enumerating all possible strings.

Now we can turn the opaque function `X => R` into an explicit table of `(answer, child)` pairs! Each branch carries its own existential answer type `X`, and mapping over a `Branch` transforms the children while keeping the question and edge labels intact:

```scala
sealed abstract class Branch[Q[_], R] private ():
  type X
  val question: Q[X]
  val edges: Vector[(X, R)]

  def map[B](f: R => B): Branch[Q, B] =
    Branch.make(question, edges.map((a, r) => a -> f(r)))

object Branch:
  private def make[Q[_], A, R](q: Q[A], children: Vector[(A, R)]): Branch[Q, R] =
    new Branch[Q, R]:
      type X = A
      val question = q
      val edges = children

  def choices[Q[_], A, R](q: Q[A])(next: A => R)(using space: Q ~> Finite): Branch[Q, R] =
    val answers = space(q).values
    require(answers.nonEmpty && answers.distinct.size == answers.size)
    make(q, answers.map(a => a -> next(a)))

  given branchFunctor[Q[_]]: Functor[[R] =>> Branch[Q, R]] with
    def map[A, B](b: Branch[Q, A])(f: A => B): Branch[Q, B] = b.map(f)

import Branch.choices
```

Stop and look at `TreeF` now. With `Branch` in hand, a single layer is literally just an `Either` of a leaf value `A` or a `Branch[Q, R]`! And what is `Fix[[R] =>> Either[A, Branch[Q, R]]]`? We've seen that exact shape before - it's `Free` again, except this time over a functor of explicit `Branch`es instead of individual questions. Let's call a single layer `View`:

```scala
type View[Q[_], A, R] = Either[A, Branch[Q, R]]
type Tree[Q[_], A] = Free[[R] =>> Branch[Q, R], A]
type Model = Tree[Fact, Boolean]
```

`Leaf(a)` is `Free.pure(a)`, wrapping a branch of children is `Free.roll(branch)`, and `tree.resume.swap` peels off one layer as a `View`.

Now here's a fun question. Can we recover this inspectable tree directly from the `Free` programs we *already* wrote? Well, we know how to interpret a program into any monad. And what's `Tree`? A monad!

What do I have to hand to `foldMap`? A way to turn a single question into a tree returning its answer. We wrote this once before, in `ask`. This time I'll give each possible answer a branch pointing to itself. The program's own continuations take care of wiring up the rest of the tree.

```scala
def branch[Q[_]](using Q ~> Finite): Q ~> ([A] =>> Tree[Q, A]) =
  new (Q ~> ([A] =>> Tree[Q, A])):
    def apply[A](q: Q[A]): Tree[Q, A] =
      Free.liftF[[R] =>> Branch[Q, R], A](choices(q)(identity))

def tabulate[Q[_], A](program: Free[Q, A])(using Q ~> Finite): Tree[Q, A] =
  Free.defer[[R] =>> Branch[Q, R], A](program.foldMap(branch[Q]))
```

```scala
val slackTree = tabulate(slackProgram)
val gameTree  = tabulate(program)
```

Look at what that does to Akinator: `Observe(Musician)` becomes the table `Yes -> Yes`, `No -> No`, `Unknown -> Unknown`, and `program`'s continuations plug the Bayesian update into each entry. Peeling off the top layer of `gameTree` gives us the opening question and all three subtrees. In fact, the repo's checks pull all 233 paths out of `gameTree` and replay every single one against `program`, verifying both the questions asked and the final guess.

Two quick caveats. First, having finite answers doesn't guarantee a finite tree - what makes Akinator terminate is removing one question on every turn. Second, if a question's answer type is `Int` while its `Finite` interpreter only lists `0` and `1`, `foldMap` will happily accept `2`, whereas our tree evaluator `run` will catch it and return `InvalidAnswer`.

Speaking of `run`: it peels off one layer at a time, asks for the answer, and follows the matching edge. Because it accepts a `Q ~> F` just like `foldMap`, our `Writer` interpreter `explain(readFacts)` works on `slackTree` without changing a thing:

```scala
val (taken, checked) = run(slackTree)(explain(readFacts)).run
assert(taken == steps && checked == Right(sent))
```

Which begs the question, why go through `Free[Fact, Boolean]` at all if we already know we want the tree? Back in Slack, use the `Test`s built from the derived fields (`q.muted` for `Muted`, `q.preference` for `Channel` and so on). Here's what we get.

```scala
val fromExpression = interpret(notifications)(branch[Fact])
val fromPolicy     = policy(fields(branch[Fact]))
```

That's the trip from the left-hand picture to the right-hand one. The first line interprets Rúnar's syntax, the second starts with the tagless final policy. Both give us the same ten paths, including the order of the questions. We check that order because returning the right `Boolean` would be a pretty lousy test of short-circuiting.

### Unfold the tree

We just tabulated an existing program into a tree. Now let's go back to our original itch: can we unfold the exact same tree directly from Slack's flowchart?

Let's give every box in the flowchart a name (`Stage`). A single layer of our tree has type `View[Fact, Boolean, R]`, so we'll pin down the question and leaf types and leave only the recursive slot `R` open:

```scala
type L[R] = View[Fact, Boolean, R]

enum Stage:
  case Start, CheckDnD, CheckOverride, CheckChannel, CheckDirectMessage, CheckMention
  case Finish(result: Boolean)

import Stage.*
```

Given any `Stage`, what do we need to produce? One layer `L[Stage]` - either we're done (`Left(result)`), or we have a question whose answers point to the next `Stage`s. In Droste, a function `Stage => L[Stage]` is called a `Coalgebra[L, Stage]`:

```scala
val next = Coalgebra[L, Stage] {
  case Start => Right(choices(q.muted)(a => if a then Finish(false) else CheckDnD))
  case CheckDnD => Right(choices(q.dnd)(a => if a then CheckOverride else CheckChannel))
  case CheckOverride => Right(choices(q.overrideDnD)(a => if a then CheckChannel else Finish(false)))
  case CheckChannel => Right(choices(q.preference) {
    case Preference.Everything => Finish(true)
    case Preference.Mentions => CheckDirectMessage
  })
  case CheckDirectMessage => Right(choices(q.directMessage)(a => if a then Finish(true) else CheckMention))
  case CheckMention => Right(choices(q.mention)(a => Finish(a)))
  case Finish(result) => Left(result)
}
```

Calling `next(Start)` gives us `q.muted` and two next *stages*. Calling `next` recursively on each of those stages turns every `Stage` into a finished `Model`, which we wrap back up into `Free`:

```scala
def build(s: Stage): Model = next(s) match
  case Left(a)  => Free.pure(a)
  case Right(b) => Free.roll[[R] =>> Branch[Fact, R], Boolean](b.map(build))
```

### Fold the tree

Now let's walk in the opposite direction and follow the arrows back down to a decision. We want to end up with a `Boolean`. Pretend somebody has already folded all the child subtrees into `Boolean`s for us - instead of a branch of subtrees, we're handed a branch of final outcomes (`L[Boolean]`). All that's left is picking the right one. Droste calls a function `L[Boolean] => Boolean` an `Algebra[L, Boolean]`:

```scala
def select(ask: Fact ~> Id): Algebra[L, Boolean] = Algebra {
  case Left(result) => result
  case Right(b) =>
    val answer = ask(b.question)
    b.edges.find(_._1 == answer).get._2
}
```

(That `.get` is safe here because the enums are closed and `choices` builds an exhaustive table; the general evaluator handles answers outside the declared domain properly.)

Notice that the traversal itself doesn't care what type the algebra returns! We can abstract over the result type `A`: peel off one layer, recursively collapse the children, and hand the collapsed layer to the algebra:

```scala
def collapse[A](tree: Model)(alg: Algebra[L, A]): A = tree.resume.swap match
  case Left(a)  => alg(Left(a))
  case Right(b) => alg(Right(b.map(child => collapse(child)(alg))))
```

Look at where we are now. Earlier we decoupled the interpreter from `Facts` by passing in `Fact ~> Id`. Now we've pulled the recursion out of the interpreter too. Everything specific to Slack's decision lives right inside `select(readFacts)`.

### Build it, tear it down, fuse the two

Put `build` and `collapse` next to each other. Both of them just map over the children! In one direction we supply a step `Stage => L[Stage]` and a way to wrap a finished layer into a tree. In the other we supply a way to peel a layer apart and a step `L[A] => A`.

Nothing in that recursion knows about `Stage`, `L`, or `Model`. Abstract over all three, and we land on two completely general operations:

```scala
// ana  (S => F[S]) => (F[T] => T) => S => T
// cata (T => F[T]) => (F[A] => A) => T => A
```

Droste calls `F[T] => T` `Embed` and `T => F[T]` `Project`. For our `Free`-based `Model`, we already wrote both of them:

```scala
given Project[L, Model] with
  def coalgebra = Coalgebra(tree => tree.resume.swap)

given Embed[L, Model] with
  def algebra = Algebra {
    case Left(a) => Free.pure(a)
    case Right(b) => Free.roll[[R] =>> Branch[Fact, R], Boolean](b)
  }
```

Mapping over `L` means mapping over the right side of the `Either` and then over the branch's children (we'll upgrade that `Functor` to a `Traverse` in a minute when we hit `hyloM`). With `Embed` and `Project` in scope, here's the exact experiment I wanted to run ten years ago:

```scala
val tree = ana[L, Stage, Model](Start)(next)
val result = cata(tree)(select(readFacts)) // false
```

Now, what if we only care about the final `Boolean`? Right now we wrap up a layer with `Embed` only to immediately peel it back off with `Project`. Inline those two steps and they cancel right out! All that survives is the coalgebra, the algebra, and the recursion connecting them (Droste wrappers removed to keep the types readable):

```scala
def fused[F[_]: Functor, S, A](s: S)(grow: S => F[S])(join: F[A] => A): A =
  join(Functor[F].map(grow(s))(child => fused(child)(grow)(join)))
```

There's our `hylo`! We don't even have to choose a tree type anymore.

```scala
assert(hylo(Start)(next)(select(readFacts)) == result)
```

The checks test all 64 combinations of facts, verify that `ana` and `tabulate` produce the exact same set of paths, and confirm that the path logged by `Writer` matches the one selected by the facts.

### What about asking my son?

Let's see if the exact same machinery handles Akinator. In Slack the seed was a `Stage` in the flowchart; here the seed is the current `Game`. Our `step` function already told us how to pick the next question and compute the updated game for each answer:

```scala
type L[R] = View[Question, Guess, R]

val next = Coalgebra[L, Game] { game =>
  if game.best.confidence >= 0.95 then Left(game.best)
  else Information.best(game.remaining)(game.informationGain) match
    case None => Left(game.best)
    case Some((attr, _)) =>
      Right(choices(Question.Observe(attr))(a => game.update(attr, a)))
}
```

Put this next to Slack's `next`. Where `choices(q.muted)` produced two `Stage`s, `choices(Question.Observe(attr))` produces three `Game`s. One tree ends in booleans, the other in guesses. Everything else - unfolding, folding, fusing - stays completely untouched.

Now for a twist. In Slack, `select` had type `L[Boolean] => Boolean`. If we try to write the same fold for Akinator, we can't return a pure `Guess` without asking a question first - we have to return an `IO[Guess]`. What happens to our clean little `hylo` once an `IO` enters the picture?

```scala
// step  : S => M[F[S]]
// join  : F[A] => M[A]
// hyloM : S => M[A]
```

Enter `hyloM`! (Droste actually implements the pure schemes in terms of `hyloM` over `Eval` so they stay stack-safe.) Here's a detail we brushed past in `fused`: to hand the child results to `join`, we now have to turn `F[M[A]]` into `M[F[A]]`. That's why `hyloM` needs a `Traverse` instead of a plain `Functor`. The final code upgrades our `Branch` `Functor` to a `Traverse` over the vector of children (leaving labels alone), and composes it with `Either`'s `Traverse` for the whole layer:

```scala
given viewTraverse[Q[_], A]: Traverse[[R] =>> View[Q, A, R]] =
  Traverse[[R] =>> Either[A, R]].compose[[R] =>> Branch[Q, R]]
```

Wait a second - before we celebrate, trace what actually happens if we run `hyloM` in `IO` and ask the question inside the algebra! Because `hyloM` folds bottom-up, `Traverse` has to sequence *all three* child games before `join` ever gets called for the root. We'd end up asking my son all the follow-up questions before he even had a chance to answer "Is your character a musician?"!

There's a much cleaner way around this: drop back to ordinary `hylo`, and make the *result* of the fold an `IO[Guess]`.

```scala
val chooseOne = Algebra[L, IO[Guess]] {
  case Left(guess) => IO.pure(guess)
  case Right(b) => console(b.question).flatMap { a =>
    b.edges.find(_._1 == a).get._2
  }
}
```

Now `hylo(initial)(next)(chooseOne)` assembles a single `IO` action that asks the root question *first* and only runs the `IO[Guess]` on the chosen edge - the exact same execution order we got from `program.foldMap(console)`. Both versions work; keeping the `Free` program around just makes it effortless to swap in `explain(yes)` for testing or pass it to `tabulate` when we want to inspect every branch.

## One more path

Let's head back to Slack. So far we assumed we already had the entire flowchart written down. What if we *don't* - what if we only have the five rows from our table at the start, and want to build the tree directly from those paths?

Suppose I'm in Do Not Disturb, the channel isn't muted, and you override DnD. Do I get notified?

Our original Boolean expression filled in the extra branches. Given *only* those five paths? We genuinely don't know yet - nobody has written that path down!

Our original `Tree` forced every leaf to hold a `Boolean`. Good thing we already abstracted over the leaf type! Wrapping the leaf in `Option[A]` lets us distinguish the two cases cleanly: `None` means "unspecified hole", while `Some(false)` means "we explicitly decided not to notify".

```scala
type Policy[Q[_], A] = Tree[Q, Option[A]]
type Model = Policy[Fact, Boolean]
```

Remember the `steps` our `Writer` interpreter logged earlier when DnD was on? Pair those steps with `sent`, and we have one exact row of our table:

```scala
final case class Path[Q[_], A](steps: Vector[Step[Q, ?]], result: A)

val dndPath = Path(steps, sent)
// Path(Vector(Step(muted,false), Step(dnd,true), Step(overrideDnD,false)), false)
```

Look at that: the output of our tracing interpreter just became the input to a tree builder!

We already know how to unfold a tree for a single path. The seed is the list of remaining steps, wrapped in an `Option`: `Some(Nil)` means we matched every step on the path, while `None` means an answer took us off the path, so that branch ends in a hole.

```scala
type L[R] = View[Fact, Option[Boolean], R]
type Cursor = Option[List[Step[Fact, ?]]]

def follow(path: Path[Fact, Boolean]): Coalgebra[L, Cursor] =
  Coalgebra {
    case None => Left(None)
    case Some(Nil) => Left(Some(path.result))
    case Some(head :: tail) =>
      Right(choices(head.question)(a => Option.when(a == head.answer)(tail)))
  }

val onePath = ana[L, Cursor, Model](Some(dndPath.steps.toList))(follow(dndPath))
```

Even a hole gets a trace. If the channel is muted, the very first question knocks us right off the DnD path and lands on `None`:

```scala
val muted = reader(facts.copy(muted = true))
val (prefix, decision) = run(onePath)(explain(muted)).run
// (Vector(Step(muted,true)), Right(None))
```

Now what about *more* than one path? We want to start from a single uncovered leaf and insert paths one at a time. When two paths share a prefix, we should walk the existing questions until they diverge - instead of building a brand-new tree and merging every time. And if we land on an existing outcome, we need to verify that it agrees with the new path.

### How much of the diagram have I drawn?

As we add paths to a policy, we want to see how much of the flowchart is covered and how many holes are still left. We have two kinds of leaves now - covered outcomes and holes - and we already know how to fold a tree. Let's write a quick `statistics` algebra that counts questions, covered leaves, and holes:

```scala
case class Stats(questions: Int, covered: Int, missing: Int)

val statistics = Algebra[L, Stats] {
  case Left(Some(_)) => Stats(0, 1, 0)
  case Left(None)    => Stats(0, 0, 1)
  case Right(b) =>
    val xs = b.edges.map(_._2)
    Stats(1 + xs.map(_.questions).sum, xs.map(_.covered).sum, xs.map(_.missing).sum)
}

val stats = cata(onePath)(statistics) // Stats(3, 1, 3)
```

A single total at the root is nice, except when you're extending a policy you don't just want to know *how many* holes exist - you want to know *which branches* still have holes. Wait a second: on the way back up through `cata`, we *already computed* `Stats` for every subtree, and then immediately threw them away! What if we keep each node's `Stats` right next to its layer?

```scala
case class Counted(stats: Stats, children: L[Counted])

def rollCounted(layer: L[Counted]): Counted =
  Counted(statistics(layer.map(_.map(_.stats))), layer)
```

Stop and look at `Counted`. Does keeping an annotation at every node know *anything* about `Stats` or `L`? Not at all - it only needs an algebra and a `Functor` to map over the children. Abstract over both types, and we get:

```scala
case class Annotated[F[_], M](head: M, tail: F[Annotated[F, M]])
```

Compare that with `Free`: `Free` puts a value `A` only at the leaves; this puts an `M` at *every* node. Stick an `Eval` around `tail`, and we've just rediscovered Cats' `Cofree`!

```scala
def annotateLayer[F[_]: Functor, M](
    alg: Algebra[F, M]
): Algebra[F, Cofree[F, M]] =
  Algebra(layer => Cofree(alg(layer.map(_.head)), Eval.now(layer)))
```

Look at the type of `annotateLayer(statistics)`: `L[Cofree[L, Stats]] => Cofree[L, Stats]`. That's *literally* an `Embed`! And peeling a layer back apart is just `_.tail.value`, which is a `Project`:

```scala
def cachedEmbed[F[_]: Functor, M](alg: Algebra[F, M]): Embed[F, Cofree[F, M]] =
  new Embed[F, Cofree[F, M]]:
    def algebra = annotateLayer(alg)

given cachedProject[F[_], M]: Project[F, Cofree[F, M]] with
  def coalgebra = Coalgebra(_.tail.value)
```

(Just make sure to stick to the same summary algebra throughout, since the type `Cofree[L, Stats]` alone doesn't encode which algebra computed the `Stats`.)

Now let's get back to inserting paths. Suppose we add the missing DnD-override path for someone whose channel preference is `Everything`. The DnD-off subtree has nothing to do with that edit - it should stay completely untouched and shared. Adding the same path a second time shouldn't rebuild anything at all. And ideally, the exact same insertion logic should work on both plain `Free` and annotated `Cofree`, since we know how to `Project` and `Embed` both!

Think about what we actually do at the very first fork (`q.muted`). We leave the `true` branch completely alone and carry the rest of our path down the `false` branch. Once `insert` checks that the question and answer match, it marks the children like this:

```scala
val marked = b.mapWithAnswer { (a, child) =>
  (child, Option.when(Step(b.question, a) == first)(tail))
}
```

The existing child stays right where it is; next to it sits the remaining work, if any. If we hit an uncovered leaf with steps left, we grow a new fork; if we're out of steps, we drop in the outcome. If the leaf is already covered, we either keep it as-is or report a conflict. (Checking equality here assumes that equal questions share the same answer type, which holds for our enums. If you want to see how to ask the compiler for type-equality evidence instead, check out [the Haskell version](haskell/src/Decisions.hs).)

I spent a while hunting for a recursion scheme that could express this kind of selective, path-guided update. Then I stepped back and looked at the shape of an *edit* itself:

```scala
enum Edit[F[_], T, R]:
  case Keep()
  case Replace(layer: F[T])
  case Descend(children: F[(T, Option[R])])
```

**What if the thing we're unfolding is the edit?**

Look closely at those three cases. `Keep` and `Replace` have no recursive positions at all - they stop right there. `Descend` keeps every existing child next to an optional piece of remaining work. When `Traverse` walks a `Descend` layer, it visits each edge and *only* recurses into the `Some`s! Remember how `hyloM` tripped us up in Akinator by evaluating every branch? Here, recursing only into the `Some`s is *exactly* what we want `hyloM` to do.

On the way down, `R` is `(existingChild, remainingSteps)`, and any conflict aborts the edit in `EitherT[Eval, Error, A]`. On the way back up, `R` comes back as an `Option[T]`. Now the two nested `Option`s tell us three distinct things:

| Child result | What happened |
|---|---|
| `None` | We didn't visit the child. |
| `Some(None)` | We visited it and nothing changed. |
| `Some(Some(t))` | Swap in the new subtree `t`. |

Only `Some(Some(t))` forces us to rebuild the parent - and when we do, `Embed` automatically recomputes the parent's `Cofree` annotation from its children's heads! Here's how the pieces fit together inside `edit`:

```scala
type Check[A] = EitherT[Eval, E, A]
type Seed     = (T, S)
type Layer[R] = Edit[F, T, R]

// step: CoalgebraM[Check, Layer, Seed]
// join: Algebra[Layer, Option[T]]
val result = scheme.hyloM(join.lift[Check], step).apply((root, initial))
result.value.value.map(_.getOrElse(root))
```

One small subtlety to keep in mind: if you pass a modified layer into `Descend` and none of the children actually change, that layer gets discarded. Whenever you want an unconditional replacement, use `Replace`.

With `edit` in place, `compose` starts from a single uncovered leaf and folds over a list of paths using `insert`. It needs both `Project` and `Embed` because each insertion inspects the existing tree before re-wrapping the changed spine:

```scala
type Cached = Cofree[L, Stats]
given statsEmbed: Embed[L, Cached] = cachedEmbed(statistics)

val plain  = compose[Fact, Boolean, Model](paths)
val cached = compose[Fact, Boolean, Cached](paths)
```

Inserting that sixth path rebuilds three existing questions, adds a fourth, and fills one leaf - every other subtree is shared as-is between versions of the policy:

| Policy | Covered leaves | Holes | Uncovered contexts out of 64 | New annotations for the edit |
|---|---:|---:|---:|---:|
| Five paths | 5 | 2 | 10 | – |
| Add override for Everything | 6 | 2 | 6 | 5 |
| Add it again | 6 | 2 | 6 | 0 |

Why do we still have two holes after filling one? Because we replaced that hole with a new question (`q.preference`), filled in `Everything`, and left `Mentions` open.

Note that these are ordered paths: you can insert them in any order, as long as paths sharing a prefix agree on which question comes next. Also, a path that asks whether a channel is muted twice with conflicting answers is structurally representable even though it's unreachable in a fixed context - which is why the checks also verify all 64 contexts against an independent specification.

### Can I get the table back?

I started with five rows and built a tree. How do I hand those rows to Decisions4s? Fold the tree into paths. A covered leaf gives me a row with no conditions, a hole gives me no rows, and on the way back up I prepend the question and the answer written on each edge.

```scala
val rows = routes(Slack.program)   // the five-path Slack policy
val table = Slack.table(rows)
val result = table.evaluateSingle(facts).output.map(_.map(_.decision))
```

Here `facts` still has DnD on and no override, so `result` is `Right(Some(false))`.

The trick in `Slack.table` is to fill a `Facts[UnaryTest]` using `fields`. If the path answered the question, test for equality with that answer. Otherwise use `it.catchAll`. There's our dash! This translation assumes a fixed answer per field and at most one occurrence of each question on a path. We reject repeated questions and answers outside the declared domain.

I don't want rule order to hide a mistake in the exported table. With `HitPolicy.Single`, two matching rows are an error. A missing row gives me `Right(None)` and an explicit "don't notify" gives me `Right(Some(false))`. As a test, we sneak in a duplicate muted row and check that every muted input is rejected.

The table tells me *what* to decide given the facts. It doesn't tell me which question to ask first. Try swapping the DnD and muted columns. You haven't changed the table's answer, but you certainly could change my `Writer` log if you tried to reconstruct the tree that way.

## Will it float?

What started as modeling Slack's notification diagram turned into an Akinator engine, and then into an incremental tree editor. Time to stress-test it on a third domain: does Zainab's [Titanic example](https://github.com/zainab-ali/titanic) fit into the exact same machinery?

This time nobody hands us the paths upfront. We have a dataset of passengers and whether each one survived, and we want to *learn* a decision tree from those examples so it can predict outcomes for passengers it has never seen.

In Slack we had a record of facts about a message. Here we have a record of facts about a passenger. Let's try the exact same trick. For instance, `q.ticket` has three possible answers.

```scala
enum Ticket derives Finite:
  case First, Second, Third

enum Label:
  case Survived, Died

case class Passenger[F[_]](
    sex: F[Sex], age: F[Age], ticket: F[Ticket],
    family: F[Family], cabin: F[Boolean], port: F[Port]
) derives HKD

val schema: Schema[Passenger] = new Schema[Passenger]
import schema.{Question, reader, questions as q}
given (Question ~> Finite) = reader(HKD.gatherGivens[Passenger, Finite])

case class Counts(survived: Int, died: Int):
  def size = survived + died
  def majority: Label = if survived > died then Label.Survived else Label.Died
  def errors = math.min(survived, died)

case class Example(passenger: Passenger[Id], label: Label)
case class Prediction(label: Label, counts: Counts)

type Model = Tree[Question, Prediction]
type L[R] = View[Question, Prediction, R]
```

`q.ticket.extract(passenger)` gives me the ticket class. The other enums derive `Finite` just like `Ticket`. Unlike Slack, we don't know the branches ahead of time. Our seed is a `Training` state: the labeled rows left at this node, the unused feature questions, and a fallback label in case a branch ends up empty:

```scala
case class Training(rows: Vector[Example], remaining: Vector[Question[?]], fallback: Label)
```

Here's a nice surprise: the `Information.gain` function we wrote for Akinator works here *without changing a single line*. In Akinator, the joint distribution was over `(character, answer)` weighted by the current posterior; here, it's over `(survival label, observed answer)` counted straight from the rows. At every node we pick the feature with the highest information gain, partition the rows by answer, and drop that feature. A pure group - or one where no remaining feature helps - becomes a leaf.

We keep the feature questions in a vector called `questions`, with two small helpers for the counts and gain:

```scala
def counts(rows: Vector[Example]): Counts =
  val yes = rows.count(_.label == Label.Survived)
  Counts(yes, rows.size - yes)

def gain[X](rows: Vector[Example], q: Question[X]): Double =
  Information.gain(Distribution.checked(rows.map(e => (e.label, q.extract(e.passenger)) -> 1.0)))
```

Here's the part of the coalgebra that splits a node. Once we pick a feature like `q.ticket`, we generate a training subset for every possible answer (`First`, `Second`, `Third`) - even if nobody in the current sample traveled third class:

```scala
private def split[X](q: Question[X], state: Training, fallback: Label): L[Training] =
  val groups = state.rows.groupBy(e => q.extract(e.passenger))
  val next = state.remaining.filterNot(_ == q)
  Right(choices(q)(a => Training(groups.getOrElse(a, Vector.empty), next, fallback)))
```

There's `choices` again! In Slack it mapped answers to the next `Stage`; here it maps answers to smaller `Training` problems. All that's left for the coalgebra is deciding when to stop and when to split:

```scala
val strategy = Coalgebra[L, Training] { state =>
  val c = counts(state.rows)
  val end = Left(Prediction(if c.size == 0 then state.fallback else c.majority, c))
  if c.errors == 0 then end
  else Information.best(state.remaining)(q => gain(state.rows, q)) match
    case Some((q, improvement)) if improvement > 1e-12 => split(q, state, c.majority)
    case _ => end
}

val greedy = ana[L, Training, Model](Training(training, questions, counts(training).majority))(strategy)
```

To classify a passenger, we reuse the exact same single-path evaluator from Slack - just plug in `reader(passenger): Question ~> Id` instead of notification settings. Just like that, we have a classifier. On our training split, this greedy tree comes out with 89 leaves.

### A smaller tree

The catch with splitting greedily until nothing improves is overfitting: the tree starts memorizing quirks of the training data. Let's check if a smaller tree predicts unseen passengers just as well - which means pruning internal questions back into leaves while leaving the rest of the tree alone.

For each split, we can compute how many extra training errors we'd incur by collapsing the whole subtree into a single majority leaf, divided by the number of leaves we'd eliminate. That's the pruning cost per removed leaf (`alpha`). To calculate it bottom-up, each node needs its total `counts`, `leaves`, and `risk` (subtree errors). We'll also track `minAlpha` - the lowest pruning cost anywhere inside that subtree - so we can tell at a glance whether a branch is even worth entering!

```scala
case class Cost(counts: Counts, leaves: Int, risk: Int, alpha: Double, minAlpha: Double)

val summarize = Algebra[L, Cost] {
  case Left(prediction) => leafCost(prediction.counts)
  case Right(b) => forkCost(b.edges.map(_._2))
}
```

`leafCost` records one leaf and its minority count as its error count (a leaf can't be pruned further). `forkCost` sums the children's counts, leaves, and errors, calculates `alpha = (counts.errors - risk).toDouble / (leaves - 1)`, and stores `minAlpha` as the minimum of `alpha` and its children's `minAlpha`s.

Recognize this pattern? It's another bottom-up `Cofree` annotation, identical in shape to Slack's `Stats`. Annotating an existing tree is just a one-line `cata` using `annotateLayer`:

```scala
def annotate[F[_]: Traverse, T, M](tree: T)(alg: Algebra[F, M])
    (using Project[F, T]): Cofree[F, M] =
  cata(tree)(annotateLayer(alg))
```

We could train a plain `Model` and then run `annotate` over it. Better yet: if we want costs every time we train a tree for pruning, the only thing changing in the unfold is how each layer gets wrapped up. Abstract `train` over its `Embed[L, T]` instead of writing a second training function:

```scala
def train[T](rows: Vector[Example], features: Vector[Question[?]] = questions)
    (using Embed[L, T]): T =
  require(rows.nonEmpty)
  ana[L, Training, T](Training(rows, features, counts(rows).majority))(strategy)

type Annotated = Cofree[L, Cost]
given costEmbed: Embed[L, Annotated] = cachedEmbed(summarize)

val twoPass = annotate[L, Model, Cost](train[Model](training))(summarize)
val fused   = train[Annotated](training)
```

`twoPass` builds the tree and then folds it. `fused` hands `ana` our annotated `Embed` from Slack, so the `hylo` underneath computes every `Cost` as each node is constructed. The tests verify that every single node matches between the two.

On each pruning pass, we prune every split at the cheapest cost threshold (using the current costs) and recompute costs only along the affected ancestors.

At any node, there are exactly three possibilities: nothing in this subtree meets the threshold, *this* node meets the threshold and should collapse into a leaf, or we need to descend into the children that do.

Here's `pruneAt`. This time we don't have any remaining steps to pass down, so our seed state is `Unit`; and there are no conflicting paths to fail on, so the error type is `Nothing`:

```scala
def pruneAt(tree: Annotated, threshold: Double): Annotated =
  val outcome = edit[L, Annotated, Unit, Nothing](tree, ()) { (node, _) =>
    val c = node.head
    def relevant(cost: Cost) = cost.leaves > 1 && cost.minAlpha <= threshold + 1e-12
    if !relevant(c) then Right(Edit.Keep())
    else if c.alpha <= threshold + 1e-12 then
      Right(Edit.Replace(Left(Prediction(c.counts.majority, c.counts))))
    else
      Right(Edit.Descend(node.tail.value.map(_.map(child =>
        (child, Option.when(relevant(child.head))(()))))))
  }
  outcome.fold(identity, identity)
```

`Keep`, `Replace`, `Descend`.

The exact same edit machinery that added a question to Slack's notification policy just pruned questions off a Titanic classifier.

### Did the smaller tree do any good?

I used a [seven-column extract](titanic-features.csv) of [Zainab's data](https://github.com/zainab-ali/titanic/blob/master/src/main/resources/original.csv) (her [README](https://github.com/zainab-ali/titanic#the-dataset) credits Vanderbilt). The extract drops names and post-event columns, combines family counts, and records whether a cabin was listed; see the [upstream project license](TITANIC-LICENSE.txt). The dataset is fixed at 785 training, 262 validation, and 262 test rows. Out of ten pruned candidates, we picked the one with the highest validation accuracy, breaking ties in favor of fewer leaves:

| Model | Leaves | Validation | Test |
|---|---:|---:|---:|
| Greedy | 89 | 200/262 | 206/262 |
| Selected | 10 | 200/262 | 208/262 |

Two extra correct predictions doesn't sound like much on paper. Under the hood, though, the two trees actually disagreed on 20 passengers - pruning fixed 11 mistakes and introduced nine. Even on the validation tie alone, I'd take the 10-leaf tree over the 89-leaf one.

Keep in mind this is a single split with some real modeling choices baked in. The parser maps 263 missing ages to `Adult` and two missing ports to `Southampton`. Twelve leaves end up with zero training rows, inheriting their parent's majority label while still counting toward the size penalty. And greedy splitting always misses feature interactions where neither feature looks useful on its own.

### Who wrote these ten rules?

We've picked a tree with ten leaves. I wonder what the rules look like? We already know how to turn a path into a Decisions4s rule. The only difference is what we put at the end of the row. A Titanic leaf has a prediction and the training counts. I'll keep the label.

```scala
import Tables.given  // render enum values as literals

val rows = cata(pruned)(collectPaths[Question, Prediction, Label](p => Vector(p.label)))
val table = Tables.single(schema, "Survival")(rows, HKD.gatherGivens[Passenger, LiteralShow])
```

Here's what `MarkdownRenderer.render(table)` gives us.

|(I) sex|(I) age|(I) ticket|(I) family|(I) cabin| (I) port  |(O) decision|
|-------|-------|----------|----------|---------|-----------|------------|
|Female |   -   |  First   |    -     |    -    |     -     |  Survived  |
|Female |   -   |  Second  |    -     |    -    |     -     |  Survived  |
|Female |   -   |  Third   |    -     |    -    |Southampton|    Died    |
|Female |   -   |  Third   |    -     |    -    | Cherbourg |  Survived  |
|Female |   -   |  Third   |    -     |    -    |Queenstown |  Survived  |
| Male  | Child |  First   |    -     |    -    |     -     |  Survived  |
| Male  | Child |  Second  |    -     |    -    |     -     |  Survived  |
| Male  | Child |  Third   |    -     |    -    |     -     |    Died    |
| Male  | Adult |    -     |    -     |    -    |     -     |    Died    |
| Male  | Elder |    -     |    -     |    -    |     -     |    Died    |

Look at the `family` and `cabin` columns. All dashes! Whatever use the original tree made of those two features, the pruned tree doesn't ask about either of them.

We can check this one exhaustively too. Two sexes, three age brackets, three ticket classes, three family sizes, two answers to the cabin question and three ports give us 324 possible passengers. The ten rules agree with the tree on every one of them, including combinations that never occurred in the data. This checks the translation. How good the predictions are is still a question for the test set.

Looking back at that `hylo` I wanted to write ten years ago, I'd assumed the whole story was going from a Slack flowchart to a boolean. Instead, trying to ask my son Akinator questions forced the real distinction into the open: following one path through a `Free` program versus exposing every branch as data. What I didn't see coming was using that exact same `hyloM` - this time over a description of an *edit* - to insert policy paths and prune classifiers while leaving untouched subtrees alone.

And I did eventually get my table back. It's just that I wrote the first five rules myself and the last ten came from a CSV file.

## Running the examples

The walkthrough above builds the model step by step. The runnable code uses the final shared abstractions rather than keeping every intermediate type around:

* [Boolean expressions](src/Expressions.scala), [typed fields and finite domains](src/Schema.scala) and [exporting Decisions4s tables](src/Tables.scala)
* [Slack warm-up](src/FromSlack.scala) and [composing Slack's notification policy](src/Slack.scala)
* [Akinator](src/Akinator.scala)
* [Titanic](src/Titanic.scala)
* [The shared decision tree machinery](src/Decisions.scala), [recursion schemes](src/Schemes.scala) and [information gain](src/Information.scala)

From the root of the repository, with [Scala CLI](https://scala-cli.virtuslab.org/) installed:

```sh
scala-cli run .                 # check all three examples
scala-cli run . -- --tables     # print the Slack and Titanic tables as Markdown
scala-cli run . -- --play       # y, n or ?
scala-cli run . -- --deep       # also exercise a tree 10,000 levels deep
scala-cli run . -- --bonus      # four more recursion schemes
```

---

**Still here?** [The bonus chapter](bonus/README.md) compares other ways to write the same pruning edit and shows how to compute a path-length statistic without enumerating paths. There's also a [Haskell version](haskell/README.md) if you want to see which pieces disappear once the language is lazy.
