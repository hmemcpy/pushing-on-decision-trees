# Pushing on decision trees

Nearly ten years ago I ran into a diagram showing everything Slack has to check before deciding whether to send me a notification. I remember staring at it and thinking - well, this looks an awful lot like a decision tree!

Which, having watched Zainab Ali's talk on decision trees, got me thinking. Given some initial state or configuration, we should be able to *unfold* it into a tree. And given a message and my notification settings, we should be able to *fold* that tree into an answer.

In other words, an `ana` followed by a `cata`. And if all we care about is the final yes or no, we should be able to fuse both passes into a single `hylo`.

There, I've saved you the trouble of reading the rest of this README :)

That idea sat in the back of my head for years, except I'd never actually worked out how to get from Slack's diagram to a `hylo` - until now. I wanted to sit down, model Slack's notifications in Scala, and see if a `hylo` actually falls out of it. Along the way, the same machinery ended up running an Akinator-style guessing game with pure scripted tests, incrementally assembling a policy from individual paths with structural sharing, and pruning a Titanic survival classifier.

One more twist: after going to all the trouble of building a decision tree, we'll also see how to get rid of it again - landing on a tagless final Slack policy we can run directly, and checking whether we can still recover the tree and a Decisions4s table whenever we want them.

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

There - that was a lot less work than I expected. Except... where's our tree?

### Can I have my expression back?

Suppose we want to draw the flowchart straight from the code. We can call `available` with as many `Facts` as we want, and all we'll ever get back is `true` or `false`. What we really want is our hands on the *expression* that produced that answer.

Look at what went into `available`: three variables, two negations, an `&&`, and an `||`. Toss in the two Boolean literals for completeness, and we have a tiny expression language:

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

Great. Now how do we get our `Boolean` back? Somebody has to tell us what each variable means, so we pass in a lookup function:

```scala
def evaluate(e: Expr, env: String => Boolean): Boolean = e match
  case Lit(b)    => b
  case Var(name) => env(name)
  case Not(a)    => !evaluate(a, env)
  case And(a, b) => evaluate(a, env) && evaluate(b, env)
  case Or(a, b)  => evaluate(a, env) || evaluate(b, env)
```

Wait a second - we've seen this code before!

In his excellent talk [*The Interpreter Pattern Revisited*](https://www.youtube.com/watch?v=hmX2s3pe_qk), Rúnar Bjarnason pulls out the Gang of Four Interpreter pattern and builds almost this exact language. Remember the `Context` object you had to thread into `interpret`? All that's left of it here is `env`.

Here's a great move from Rúnar's talk. Suppose we want to treat `available` and `relevant` as variables inside a larger expression and substitute their definitions later:

```scala
val notifications = And(Var("available"), Var("relevant"))

def replace(e: Expr, env: String => Expr): Expr = e match
  case Lit(b)    => Lit(b)
  case Var(name) => env(name)
  case Not(a)    => Not(replace(a, env))
  case And(a, b) => And(replace(a, env), replace(b, env))
  case Or(a, b)  => Or(replace(a, env), replace(b, env))
```

Why on earth are we hardcoding `String` for variable names? Time for Rob's trick: abstract over the thing that changes. Give `Expr[V]` variables of type `V`, and `replace` can even swap variables of one type for expressions over a *different* type:

```scala
// Signature after abstracting over the variables
def replace[A, B](e: Expr[A])(env: A => Expr[B]): Expr[B]
```

Recognize that signature? Rename `replace` to `flatMap`, and `Var` is `pure`! Pull `Var` out of the algebra and replace the recursive `Expr` slots with a type parameter `R`:

```scala
enum BoolAlg[+R]:
  case Lit(value: Boolean)
  case Not(a: R)
  case And(a: R, b: R)
  case Or(a: R, b: R)

type Expr[V] = Free[BoolAlg, V]
```

That's where Rúnar lands us. At each step we either have a variable (`Free.pure`) or one layer of Boolean operators wrapping subexpressions (`Free.roll`). Cats gives us `resume` to peel off that layer (using a `Functor[BoolAlg]` that maps over the operands). Notice why `Lit` belongs in `BoolAlg` while variables go in `pure`: try substituting a variable inside `Lit(false)` - there's nothing to substitute!

### It's the wrong tree!

We set out to draw Slack's flowchart. Put the expression tree we just built next to the `available` slice of Slack's diagram:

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

Look at `Muted`. On the left it's buried at a leaf; on the right it's the root! And where did `And` go?

Think about what `a && b` actually means: `if a then b else false`. Same for `a || b`: `if a then true else b`. The Boolean operators tell us *which question to ask next* once we know the current answer. If the channel is muted, we never even bother checking DnD.

For a yes/no question we could store two subtrees - or equivalently, a function `Boolean => Tree`. Except one of our questions, "What are the user's notification preferences for this channel?", returns a `Preference`. Let's model each question as a `Fact[A]`, where `A` is the type of answer we expect back:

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

Now we can write `Node(Muted, muted => ...)`. Except I really liked being able to write `available && relevant`! How do we compose two of these decision trees?

At a `false` leaf of `available`, we stop. At a `true` leaf, we continue into `relevant`. That takes a function `Boolean => Tree`. And there's a second reason to abstract over `Boolean`: what if we want a tiny tree that just asks `Channel` and returns the `Preference`? While we're at it, nothing about this structure is specific to Slack either:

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

There's that exact signature again! Rúnar's `flatMap` substituted *variables* with expressions; ours substitutes *outcomes* with follow-up decisions. And `Node(q, next)` is literally `ask(q).flatMap(next)`. So we're right back to Cats' `Free` - this time with `Free.liftF(q)` for `ask(q)` and `Free.pure(a)` for `Leaf(a)`:

```scala
type Program[A] = Free[Fact, A]
```

### Can we interpret one tree into the other?

We already know how to evaluate an `Expr`. Look back at `evaluate` - what changed? Now looking up a variable gives us a `Program[Boolean]`. For `Muted` we keep the boolean as-is; for `Channel` we test whether it equals `Preference.Everything`:

```scala
case class Test[A](question: Fact[A], accepts: A => Boolean)

val muted = Test(Muted, identity)
val everything = Test(Channel, _ == Preference.Everything)

type E = Expr[Test[?]]
```

Let's add a bit of syntax for variables and operators so the expression reads cleanly again:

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

Now for the fun part. Remember the `if` inside `a && b`? Cats calls the monadic version `ifM`, and it takes both branches by name - which is exactly what we need for short-circuiting:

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

Trace the `And` in `available`: if `Muted` comes back `true`, `Not` flips it to `false`, and `ifM` immediately takes `Free.pure(false)`. Neither `InDnD` nor `Channel` is ever asked. That's the right-hand tree, without wiring a single `Node` by hand!

To run `slackProgram`, we need the equivalent of `env` for *any* `Fact[A]`. In Cats, that's a natural transformation: `Fact ~> Id`.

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

We could go back to `compile` and thread a log through every recursive call. Wait - who actually answers every question in our program? `readFacts` does! Instead of changing the tree or writing a new runner, what if our interpreter keeps a log of every question it answers?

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

We just went to a lot of trouble to build two layers of syntax trees just so we could tear them back down on every message. We want to *keep* the ability to inspect the tree, without paying for two AST allocations every time someone posts in `#general`.

Alexander Konovalov [shows a slick move toward the end of his talk](https://www.youtube.com/watch?v=q_xPKaAcWtI&t=3750s). Write down the signature of running `slackProgram`:

```scala
def policy[F[_]: Monad](ask: Fact ~> F): F[Boolean] =
  slackProgram.foldMap(ask)
```

That's the tagless final signature! Okay, that's cheating a little - `slackProgram` is still hiding inside the body. Can we drop it?

Look back at `compile`. The only two things tying its *output* to `Free` were `Free.liftF` and `Free.pure`. We already have `ask` for the first and `Monad[F].pure` for the second! So `interpret(expr)(ask)` runs the exact same recursion into any `Monad[F]`, with `test(t)` calling `ask(t.question).map(t.accepts)` and `Free.pure(b)` becoming `b.pure[F]`. Pick `F` at the call site - and `interpret(expr)(Free.liftK[Fact])` hands us right back `compile(expr)`.

Can we get rid of the *input* tree too? I'd like to write `!ask(Muted) && ...` again. Except we've already written the code for short-circuiting `&&` once, inside `compile`. Let's pull it out and give it a name.

```scala
extension [F[_]](a: F[Boolean])
  def notM(using Functor[F]): F[Boolean] = a.map(!_)
  def andM(b: => F[Boolean])(using Monad[F]): F[Boolean] = a.ifM(b, false.pure[F])
  def orM(b: => F[Boolean])(using Monad[F]): F[Boolean] = a.ifM(true.pure[F], b)
```

Here are the three corresponding cases in `interpret`.

```scala
case Left(Not(a))   => go(a).notM
case Left(And(a,b)) => go(a).andM(go(b))
case Left(Or(a,b))  => go(a).orM(go(b))
```

Why `andM`? Didn't I just say I wanted `&&`?

Well, suppose `a` and `b` are both `Expr[Boolean]`. We already gave `a && b` a perfectly good meaning - build an `And(a, b)`. But `Expr[Boolean]` is also `Free[BoolAlg, Boolean]`, which fits `F[Boolean]` just fine! Now `a.andM(b)` makes sense too - run `a` and only continue with `b` if we get `true`. Call both of these `&&` in the same scope and Scala quite reasonably asks us to make up our minds.

So let's give those three operations their familiar spelling just inside `policy`.

```scala
object BooleanOps:
  extension [F[_]: Monad](a: F[Boolean])
    def unary_! : F[Boolean] = a.notM
    def &&(b: => F[Boolean]): F[Boolean] = a.andM(b)
    def ||(b: => F[Boolean]): F[Boolean] = a.orM(b)

def policy[F[_]: Monad](ask: Fact ~> F): F[Boolean] =
  import BooleanOps.*
  def available = !ask(Muted) && (!ask(InDnD) || ask(DnDOverride))
  def relevant = ask(Channel).map(_ == Preference.Everything) ||
    ask(DirectMessage) || ask(Mention)

  available && relevant
```

Notice `relevant` is a `def`, for the same reason the right operands of `&&` and `||` are by-name: if the channel is muted, we never even call `ask(Channel)`. Because these operators short-circuit, reordering the arguments to `&&` can change which questions get asked.

```scala
val sent = policy(readFacts)
val explained = policy(explain(readFacts))
val recovered: Free[Fact, Boolean] = policy(Free.liftK[Fact])
```

We can move freely from the initial encoding (`Free`) to the final encoding (`policy`) and back - and when all we want is the `Boolean`, we skip both syntax trees completely.

### Haven't I written this type before?

I added `DirectMessage` while revising this README. First I added a `Boolean` field to `Facts`. Then I added a `Fact[Boolean]` case to `Fact`. Then I had to explain to `reader` that the answer to `DirectMessage` was - surprise! - `directMessage`.

Line those three columns up next to each other:

```scala
// the answer          the question              asking it
// Boolean             Fact[Boolean]             F[Boolean]
// Preference          Fact[Preference]          F[Preference]
```

What if we abstract over that first column too? `Boolean` is just `Id[Boolean]`, after all:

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

That's *higher-kinded data* (HKD). `Facts[Id]` is our original case class. `Facts[Fact]` is a record of questions! Given any `Fact ~> F`, we can populate every field with the result of asking its question; going the other way, given a `Facts[F]`, any question picks out its `F[A]`:

```scala
def fields[F[_]](ask: Fact ~> F): Facts[F] =
  Facts(ask(Channel), ask(Muted), ask(InDnD), ask(DnDOverride),
        ask(DirectMessage), ask(Mention))
```

Which is neat, except we've now typed `DirectMessage` a *fourth* time.

### Can we derive the questions?

Pause and ask what `Channel` really is. Give it a `Facts[F]` and it pulls out the `F[Preference]` - it's just a typed field selector! As it turns out, [Decisions4s](https://business4s.org/decisions4s/docs/) already knows how to derive those selectors. Slap `derives HKD` on `Facts` and we get:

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

Why `field.extract(q)` instead of passing `field` directly? Because `construct` allocates fresh `FieldUtils` instances every time it runs. Later we'll compare questions for equality when merging paths, so we always want the exact same canonical `q.muted`. In the runnable code, [`Schema[D]`](src/Schema.scala) wraps each selector in a path-dependent `schema.Question[A]` (so you can't mix questions from two schemas, and `toString` prints `muted` instead of an anonymous class name) and also gives us `schema.all` in declaration order. We'll reuse it on the Titanic too.

And now, finally, here's the policy:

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

Scroll back up to our very first `notifyUser`. We barely changed a thing - we just picked up a `.map`, and for `Id` we can even call `policy(facts)` directly with no `reader` or `fields` at all! (One honest note on `fields`: populating a strict `Facts[F]` calls `ask` once per field upfront, which is free when `facts` is already in memory or `F` suspends effects like `Eval`, `IO`, or `Free`; if you have an expensive eager `Fact ~> Id` that must not run on skipped branches, stick to `Fact ~> F` or `Free`.)

### What were those dashes in the table?

Earlier we said a dash (`–`) meant "we don't care what the answer is". Wait - that's just a predicate that always returns `true`! What if we fill the exact same `Facts` record with *predicates* instead of values?

Decisions4s calls a single-column predicate a `UnaryTest`. Here's our full policy written as a decision table - start from a row of all dashes (`any`) and override only the columns each rule cares about:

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

Rule order matters here: if I'm mentioned in a muted channel, two valid rules disagree, and `HitPolicy.First` picks the earlier one. Our original five rows were disjoint, with a few uncovered gaps left open - we'll come back to those in a moment.

So far we've pulled a decision, an audit trace, and a Decisions4s table out of this exercise without a single recursion scheme. Whatever happened to that `hylo`?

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

There goes `reader` again! `HKD.gatherGivens` fills each field with the `Finite` instance for its type. In the runnable source we take this one step further: Scala 3's `Mirror.SumOf` lists enum cases in declaration order and `ValueOf` grabs each singleton value, so we can just write `enum Preference derives Finite` (and the same for `Answer`). Any case with arguments would still need its own explicit enumeration.

Akinator only has one question shape (`Observe(attribute)`), so introducing an HKD record there wouldn't buy us much:

```scala
given (Question ~> Finite) with
  def apply[A](q: Question[A]): Finite[A] = q match
    case Question.Observe(_) => summon[Finite[Answer]]
```

Notice we only need this `Finite` interpreter once we want to inspect *all* branches - you can still run a `Free` program that asks for a free-text username without enumerating every possible string first.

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

Stop and look at `TreeF` now. With `Branch` in hand, a single layer is literally just an `Either` of a leaf value `A` or a `Branch[Q, R]`! And what is `Fix[[R] =>> Either[A, Branch[Q, R]]]`? We've seen that exact shape before - it's `Free` again, except this time over a functor of explicit `Branch`es instead of individual questions. Let's call a single layer `Layer`:

```scala
type Layer[Q[_], A, R] = Either[A, Branch[Q, R]]
type Tree[Q[_], A] = Free[[R] =>> Branch[Q, R], A]
type Model = Tree[Fact, Boolean]
```

`Leaf(a)` is `Free.pure(a)`, wrapping a branch of children is `Free.roll(branch)`, and `tree.resume.swap` peels off one layer as a `Layer`.

Now here's a fun question: can we recover this inspectable tree directly from the `Free` programs we *already* wrote? We know how to interpret a program into any monad - and what is `Tree`? A monad!

All `foldMap` asks for is a way to turn a single question into a one-level `Tree` returning its answer. Just like `ask` earlier, except now we tabulate every possible answer pointing back to itself, and let the program's own continuations wire up the rest of the tree:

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

Which raises a fair question: why pass through `Free[Fact, Boolean]` at all if we already know we want the explicit tree? Plug `branch[Fact]` straight into our Slack expression or tagless final policy (using the derived `q.muted`, `q.preference`, etc.):

```scala
val fromExpression = interpret(notifications)(branch[Fact])
val fromPolicy     = policy(fields(branch[Fact]))
```

That's the whole trip from the left-hand expression tree to the right-hand flowchart! The first line interprets Rúnar's syntax directly; the second starts from the tagless final policy. Both produce the exact same ten paths, including the order of questions - which we explicitly assert, since checking only the final `Boolean` would be a pretty lousy test of short-circuiting.

### Unfold the tree

We just tabulated an existing program into a tree. Now let's go back to our original itch: can we unfold the exact same tree directly from Slack's flowchart?

Let's give every box in the flowchart a name (`Stage`). A single layer of our tree has type `Layer[Fact, Boolean, R]`, so we'll pin down the question and leaf types and leave only the recursive slot `R` open:

```scala
type L[R] = Layer[Fact, Boolean, R]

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
type L[R] = Layer[Question, Guess, R]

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
given layerTraverse[Q[_], A]: Traverse[[R] =>> Layer[Q, A, R]] =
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
type PartialTree[Q[_], A] = Tree[Q, Option[A]]
type Model = PartialTree[Fact, Boolean]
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
type L[R] = Layer[Fact, Option[Boolean], R]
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
type Annotated = Cofree[L, Stats]
given statsEmbed: Embed[L, Annotated] = cachedEmbed(statistics)

val plain     = compose[Fact, Boolean, Model](paths)
val annotated = compose[Fact, Boolean, Annotated](paths)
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

We started with five rows and built a tree. Let's fold it back into paths. At a leaf we have the result and an empty vector of steps. On the way back up, prepend each edge's question and answer.

```scala
val all = pathsToLeaves(Slack.partial)
assert(all.size == 7)
```

Hang on. Seven?

Of course! We picked up the two holes as well. If I want to know which paths I've forgotten to cover, those are precisely the two I'm interested in. If I'm exporting a decision table, what on earth would I put in their output column?

Abstract over the thing that changes. How many paths does a leaf contribute? For Akinator, every guess contributes one. For the Slack table, `Some(false)` contributes one and `None` contributes zero. Which, conveniently, is exactly what `Option.toVector` does.

```scala
def pathsToLeaves[Q[_], A](tree: Tree[Q, A]): Vector[Path[Q, A]] =
  cata(tree)(collectPaths[Q, A, A](a => Vector(a)))

def pathsOf[Q[_], A](tree: PartialTree[Q, A]): Vector[Path[Q, A]] =
  cata(tree)(collectPaths[Q, Option[A], A](_.toVector))
```

The argument to `collectPaths` has type `V => Vector[A]`. That lets us go from a leaf holding an `Option[Boolean]` to a row holding a `Boolean`, without changing how we collect the steps along the way.

```scala
val rows = pathsOf(Slack.partial)
assert(rows.size == 5)
val table = Slack.decisionTable(rows)
val result = table.evaluateSingle(facts).output.map(_.map(_.decision))
```

Since `facts` still has DnD on and no override, `result` is `Right(Some(false))`.

Inside `Slack.decisionTable`, we build a `Facts[UnaryTest]` using `fields`: if the path answered that question, test equality against that answer; otherwise drop in `it.catchAll` - our dash! This assumes read-once paths with valid domain answers, so `Tables.single` rejects repeated questions and out-of-domain values upfront.

Here we don't want rule order hiding a bug in the exported table, so we use `HitPolicy.Single`: two matching rows become an error (`Left`), a hole becomes `Right(None)`, and an explicit "don't notify" stays `Right(Some(false))`. Our checks even sneak in a duplicate muted row to make sure every muted input is rejected.

Notice what a table gives up compared to a tree: the table tells you *what* to decide given all the facts, not *which question to ask first*. Swap the DnD and muted columns and the table's output doesn't budge - yet reconstructing a tree in that order would completely change our `Writer` trace.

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
type L[R] = Layer[Question, Prediction, R]
```

`q.ticket.extract(passenger)` pulls out the ticket class, the other enums derive `Finite` just like `Ticket`, and `schema.all` gives us all six questions in declaration order without repeating the field names. Unlike Slack, we don't know the branches ahead of time. Our seed is a `Training` state: the labeled rows left at this node, the unused feature questions, and a fallback label in case a branch ends up empty:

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

We landed on a 10-leaf tree. Let's see what those ten rules actually say! We already know how to export paths into a Decisions4s table - the only difference is what sits at the leaf. A Titanic leaf holds both a label and training counts, so we project just the label:

```scala
import Tables.given  // render enum values as literals

val rows = cata(pruned)(collectPaths[Question, Prediction, Label](p => Vector(p.label)))
val table = Tables.single(schema, "Survival")(rows, HKD.gatherGivens[Passenger, LiteralShow])
```

Here's what `MarkdownRenderer.render(table)` prints:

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

Look at the `family` and `cabin` columns - all dashes! Whatever use the greedy tree made of those two features, the pruned classifier doesn't look at either of them.

We can verify this translation exhaustively too: 2 sexes × 3 age brackets × 3 ticket classes × 3 family sizes × 2 cabin values × 3 ports gives 324 possible passenger profiles. The ten Decisions4s rules agree with the pruned tree on every single one of them, including combinations that never appeared in the CSV. (That verifies the export itself - whether the predictions generalize is still up to the test set.)

Looking back at that `hylo` I wanted to write ten years ago, I'd assumed the whole story was going from a Slack flowchart to a boolean. Instead, trying to ask my son Akinator questions forced the real distinction into the open: following one path through a `Free` program versus exposing every branch as data. What I didn't see coming was using that exact same `hyloM` - this time over a description of an *edit* - to insert policy paths and prune classifiers while leaving untouched subtrees alone.

And we did eventually get our table back - it's just that I wrote the first five rules by hand and the last ten came from a CSV file.

## Running the examples

The walkthrough above builds the model step by step. The runnable code uses the final shared abstractions rather than keeping every intermediate type around:

* [Boolean expressions](src/Expressions.scala), [typed fields and finite domains](src/Schema.scala) and [exporting Decisions4s tables](src/Tables.scala)
* [Slack expressions and tagless final](src/SlackPolicy.scala) and [composing Slack's partial policy](src/Slack.scala)
* [Akinator](src/Akinator.scala)
* [Titanic](src/Titanic.scala)
* [The shared decision tree machinery](src/Decisions.scala), [recursion schemes](src/Schemes.scala) and [information gain](src/Information.scala)

From the root of the repository, with [Scala CLI](https://scala-cli.virtuslab.org/) installed:

```sh
scala-cli run .                 # check all three examples
scala-cli run . -- --tables     # print the Slack and Titanic tables as Markdown
scala-cli run . -- --play       # y, n or ?
scala-cli run . -- --deep       # also exercise a tree 10,000 levels deep
scala-cli run . -- --bonus      # recursion schemes, map colouring and Sudoku
```

---

**Still here?** [The bonus chapter](bonus/README.md) compares other ways to write the same pruning edit and shows how to compute a path-length statistic without enumerating paths. Or, if you'd like to know what happens when we try *every* answer, [let's colour a map and solve a Sudoku](bonus/Sudoku.md). There's also a [Haskell version](haskell/README.md) if you want to see which pieces disappear once the language is lazy.
