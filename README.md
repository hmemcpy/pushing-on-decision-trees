# Pushing on decision trees

Nearly ten years ago I came across a diagram describing what Slack has to go through in order to decide whether to send me a notification. I remember looking at it and thinking - well, this looks an awful lot like a decision tree!

Which, having seen Zainab Ali's talk on decision trees, got me thinking. Given some initial state or configuration, I should be able to *unfold* it into a tree. And given a particular message and my notification settings, I should be able to *fold* that tree into an answer.

So, an `ana` followed by a `cata`. And if all I'm interested in is the answer, I should be able to do both in one go with a `hylo`.

There, I've saved you the trouble of reading the rest of this README :)

The idea has been in my head ever since, but I'd never quite worked out how to get from that diagram to a `hylo` - until now. I wanted to sit down and model Slack's notifications in Scala and see if I'd actually arrive at one. A good opportunity to try an approach I'd seen in Rob Norris's talk - start with a concrete data type and see what happens if I start abstracting over parts of it.

### Before we start

I'm assuming you're reasonably comfortable with Scala 3 and Cats and have seen the following two excellent talks. Consider them required viewing.

* Rob Norris, [Pure Functional Database Programming with Fixpoint Types](https://www.youtube.com/watch?v=rBmx9NsNSXM)
* Zainab Ali, [Exploring Decision Trees with Matryoshka](https://www.youtube.com/watch?v=TrPlVnoLxTI)

Rob refers to this as “pushing types”. Write a perfectly ordinary, very specific implementation. Change one thing about the problem, see which part of the code gets in the way, and abstract over the thing that changes. Every once in a while, have a good look at the type you've just written. You may recognise it.

I'll be redefining things as we go.

[Slack](#should-i-get-a-notification) · [Akinator](#is-your-character-a-musician) · [Inspecting the tree](#where-are-the-children) · [Back to Slack](#one-more-path) · [Titanic](#will-it-float) · [Running the examples](#running-the-examples)

## Should I get a notification?

Here's the diagram in question. I found it, of all places, in an article called [*Reducing Slack’s memory footprint*](https://slack.engineering/reducing-slacks-memory-footprint/).

[![Slack’s flowchart for deciding whether to notify a user about a message, including muted channels, thread subscriptions, Do Not Disturb and notification preferences](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)

Let's pick a slice of the diagram. Follow the arrows for a top-level message in a channel where I've chosen to receive mentions. If it's not muted, I'm not in DnD and the message mentions me, I get a notification.

Here are four paths I'd like to model, ignoring the thread and device checks.

| Muted | DnD | Override | Channel preference | Mentioned | Notify? |
|---|---|---|---|---|---|
| No | No | – | Mentions | Yes | Yes |
| No | No | – | Everything | – | Yes |
| Yes | – | – | – | – | No |
| No | Yes | No | – | – | No |

Look at the questions on the way down. Most have two answers, but “What are the user's notification preferences for this channel?” has a different type of answer. I'll call the things we're asking about `Fact[A]`s, where `A` is the type of the answer. The only result I care about is whether to send a notification.

```scala
enum Preference:
  case Everything, Mentions

enum Fact[A]:
  case Muted       extends Fact[Boolean]
  case InDnD       extends Fact[Boolean]
  case DnDOverride extends Fact[Boolean]
  case Channel     extends Fact[Preference]
  case Mention     extends Fact[Boolean]

import Fact.*
```

The facts about a particular message and recipient are known when Slack has to make its decision. For our slice they fit in a record.

```scala
case class Facts(
    preference: Preference = Preference.Everything,
    muted: Boolean = false,
    dnd: Boolean = false,
    overrideDnD: Boolean = false,
    mention: Boolean = false
):
  def answer[A](q: Fact[A]): A = q match
    case Muted       => muted
    case InDnD       => dnd
    case DnDOverride => overrideDnD
    case Channel     => preference
    case Mention     => mention
```

Now the tree. What lies at the other end of an arrow is another tree. To find out which arrow to take, ask a question and give its answer to the continuation.

```scala
enum Tree:
  case Node[A](fact: Fact[A], next: A => Tree) extends Tree
  case Leaf(outcome: Boolean)

import Tree.*
```

Let's write the decisions down. I'll also give the two cases not covered by our four paths their natural destinations - a DnD override still goes through the preference check, and a mentions-only channel suppresses a message that doesn't mention me.

```scala
val preferences = Node(Channel, {
  case Preference.Everything => Leaf(true)
  case Preference.Mentions =>
    Node(Mention, mentioned => Leaf(mentioned))
})

val notifications = Node(Muted, muted =>
  if muted then Leaf(false)
  else Node(InDnD, dnd =>
    if !dnd then preferences
    else Node(DnDOverride, overrideDnD =>
      if overrideDnD then preferences else Leaf(false))))
```

And given a particular message, follow the arrows to an outcome.

```scala
def choose(tree: Tree, facts: Facts): Boolean = tree match
  case Leaf(outcome)    => outcome
  case Node(fact, next) => choose(next(facts.answer(fact)), facts)

choose(notifications, Facts(preference = Preference.Mentions, mention = true))
// true
```

If you've seen Rúnar Bjarnason's [*The Interpreter Pattern Revisited*](https://www.youtube.com/watch?v=hmX2s3pe_qk), the `facts` argument should look familiar. I don't really need a `Facts` here, just the ability to answer any `Fact[A]`. Cats' `Fact ~> Id` has exactly that signature.

```scala
def reader(facts: Facts): Fact ~> Id =
  new (Fact ~> Id):
    def apply[A](q: Fact[A]): A = facts.answer(q)

def choose(tree: Tree)(ask: Fact ~> Id): Boolean = tree match
  case Leaf(outcome)    => outcome
  case Node(fact, next) => choose(next(ask(fact)))(ask)
```

### What's specific to Slack?

Look at `choose`. It doesn't inspect the outcome and the only thing it does with a `Fact[A]` is ask the question. Nothing about that code depends on Slack. Abstract over the result and over the type of the questions.

```scala
enum Tree[Q[_], A]:
  case Node[Q[_], A, X](question: Q[X], next: X => Tree[Q, A]) extends Tree[Q, A]
  case Leaf(value: A)

def choose[Q[_], A](tree: Tree[Q, A])(ask: Q ~> Id): A = tree match
  case Tree.Leaf(value)    => value
  case Tree.Node(q, next)  => choose(next(ask(q)))(ask)
```

Have a look at the type of `next` in `Node`. It’s `X => Tree[Q, A]`. If asking a question were itself a tree returning an `X`, this is exactly the function I'd pass to `flatMap`!

In Cats, asking the question without interpreting it is `Free.liftF(q)`, of type `Free[Q, X]`. With `Tree[Q, A]` replaced by `Free[Q, A]`, `Node(q, next)` is literally `Free.liftF(q).flatMap(next)`. A leaf is just `pure`. Here's the conversion from the tree I already have.

```scala
def toProgram[Q[_], A](tree: Tree[Q, A]): Free[Q, A] = tree match
  case Tree.Leaf(a)       => Free.pure(a)
  case Tree.Node(q, next) => Free.liftF(q).flatMap(x => toProgram(next(x)))
```

And there's the rest of Rúnar's interpreter. With `notifications` now a `Tree[Fact, Boolean]`, I can dispense with `choose` altogether.

```scala
val slackProgram: Free[Fact, Boolean] = toProgram(notifications)
val readFacts: Fact ~> Id = reader(Facts(dnd = true))

val notifyMe: Boolean = slackProgram.foldMap(readFacts) // false
```

### Why didn't I get a notification?

Well, `false` is a perfectly good answer to the question I asked. I'd also quite like to know *how* Slack arrived at it.

I could go back to `choose` and keep track of every question and its answer. But hang on, who answers all the questions? `readFacts` does. What if I get it to keep a log?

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

Each `Step` pairs a question with an answer of the right type. The `=>>` is Scala 3's type-lambda arrow. Fixing `Q` gives me a `Writer` with the log type filled in and the answer type still open.

```scala
val (steps, sent) = slackProgram.foldMap(explain(readFacts)).run
// (Vector(Step(Muted,false), Step(InDnD,true), Step(DnDOverride,false)), false)
```

Ah. DnD was on and nobody overrode it. Notice that the channel preference doesn't appear in the log. We never got that far.

I haven't touched the policy. I went from `Fact ~> Id` to `Fact ~> Trace[Fact]` and `foldMap` took care of the rest. In fact, it'll take a `Q ~> F` for any `Monad[F]`.

So far I've managed to answer both questions without using a single recursion scheme. Which was, if you recall, the whole point of this exercise :)

## Is your character a musician?

The reason I got back to that old Slack problem in the first place is somewhat unexpected. I was trying to explain to my son how [Akinator](https://akinator.com/) works. You think of a character and the genie asks you questions until, somewhat annoyingly, it guesses who you're thinking of.

I had a go at implementing something like it in Scala. I wasn't thinking about Slack or recursion schemes at all. I was mostly curious how the genie knows which question to ask next.

I have no idea what the actual genie does. In my little guessing game each character has a profile assigning a probability to each yes answer. I ask the question with the highest expected information gain, update the probabilities using Bayes' rule and remove the question. An unknown answer simply removes it. Once the best candidate reaches 95% or I run out of questions, I make a guess. Three of my six characters are musicians, so as it happens the most informative first question is about musicians (about 0.92 bits).

Here's my little domain model.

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

Given an attribute, I can ask my son about it. Here's a little console version of `ask`.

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

My `Game` keeps the current distribution of candidates and the remaining attributes to ask about. Its state looks like this (leaving out the probability calculations).

```scala
case class Profile(character: Character, likelihoods: Map[Attribute, Double])
case class Game(posterior: Distribution[Profile], remaining: Vector[Attribute])
```

`Distribution` is a little helper for keeping a normalised distribution. The three operations on `Game` are `best: Guess`, `informationGain(attr: Attribute): Double` and `update(attr: Attribute, a: Answer): Game`. The bit that chooses the most informative attribute doesn't care where the answers come from. Here's a perfectly reasonable way of playing the game.

```scala
def playDirect(game: Game)(ask: Attribute => IO[Answer]): IO[Guess] =
  if game.best.confidence >= 0.95 then IO.pure(game.best)
  else Information.best(game.remaining)(game.informationGain) match
    case None => IO.pure(game.best)
    case Some((attr, _)) =>
      ask(attr).flatMap(a => playDirect(game.update(attr, a))(ask))
```

At this point the questions and answers started looking suspiciously familiar. In the Slack example I had a fact called `Muted` whose answer was a `Boolean`, and another called `Channel` whose answer was a `Preference`. Here I had a question about an `Attribute`, whose answer was an `Answer`.

Was I modelling a decision tree again?

I can give the questions in the guessing game the same shape as the Slack ones, even though every question in this game happens to have the same answer type.

```scala
enum Question[A]:
  case Observe(attribute: Attribute) extends Question[Answer]
```

In Slack I'd read a fact or record it along with its answer. My son's the one supplying the answers here, so my interpreter has to be able to ask him. I already have the function for that.

```scala
val console = new (Question ~> IO):
  def apply[X](q: Question[X]): IO[X] = q match
    case Question.Observe(attr) => ask(attr)
```

What about the program? The interesting bit in `playDirect` was choosing the next question. I can keep that bit and replace the call to `ask` with a description of the question, exactly as I did with Slack.

```scala
def observe(attr: Attribute): Free[Question, Answer] =
  Free.liftF[Question, Answer](Question.Observe(attr))
```

Each step either gives me another game to play or a final guess.

```scala
type Program[R] = Free[Question, R]

def step(game: Game): Program[Either[Game, Guess]] =
  if game.best.confidence >= 0.95 then Free.pure(Right(game.best))
  else Information.best(game.remaining)(game.informationGain) match
    case None => Free.pure(Right(game.best))
    case Some((attr, _)) =>
      observe(attr).map(a => Left(game.update(attr, a)))
```

I have a `Vector[Profile]` called `profiles`, one per candidate. I give each candidate equal weight to start with and repeat the step until I get a guess. There's only one recursive position per answer, and there's nothing to combine on the way back up. In this representation the recursion I need is already a method on `Monad` - `tailRecM`.

```scala
val initial = Game(Distribution.checked(profiles.map(_ -> 1.0)), Attribute.values.toVector)
val program = Free.defer[Question, Guess](Monad[Program].tailRecM(initial)(step))
val play: IO[Guess] = program.foldMap(console)
```

Same `foldMap` again, this time into `IO`. The `defer` suspends the first step until the program is interpreted.

Try answering yes three times. Musician, male, metal. James Hetfield, with 98.97% confidence. With six hand-picked candidates I too can do impressive things with statistics.

I'd quite like to test that the genie asks those three questions in that order and guesses Hetfield. Do I have to sit there typing `y` every time I run it?

```scala
val yes = new (Question ~> Id):
  def apply[A](q: Question[A]): A = q match
    case Question.Observe(_) => Answer.Yes

val (transcript, guess) = program.foldMap(explain(yes)).run
val expected = Vector(Attribute.Musician, Attribute.Male, Attribute.Metal)
assert(transcript.map(_.question) == expected.map(Question.Observe(_)))
assert(guess.character == Character.Hetfield)
```

## Where are the children?

I now know which questions led the genie to James Hetfield. What would it have asked had I answered *no* to the second question?

The transcript tells me about one path. I'd like to inspect *all* the paths and, going back to Slack, compose a tree from the four paths I started with. For that I'd like to see the children at each fork. The continuation in `Node` only gives me a child once I've supplied an answer.

Let's go back to the original `Tree[Q, A]`. To unfold it, I need to describe a single layer without supplying the rest of the tree. Just as Rob does with [`ProfF`](https://github.com/tpolecat/cofree/blob/sbtb/tut/slides.html), let's abstract over the recursive position.

```scala
enum TreeF[Q[_], A, R]:
  case Node[Q[_], A, R, X](question: Q[X], next: X => R) extends TreeF[Q, A, R]
  case Leaf(value: A)

// Scala won't let me write the recursive alias:
// type Tree[Q[_], A] = TreeF[Q, A, Tree[Q, A]]

case class Tree[Q[_], A](unfix: TreeF[Q, A, Tree[Q, A]])
```

The wrapper ties the recursive knot. But why restrict it to `TreeF`? There's our friend `Fix`.

```scala
case class Fix[F[_]](unfix: F[Fix[F]])

type Tree[Q[_], A] = Fix[[R] =>> TreeF[Q, A, R]]
```

Here `[R] =>> TreeF[Q, A, R]` leaves just the recursive position open.

But the `Node` in `TreeF` still has a function for its continuation. I can supply an answer and get the next layer, but I can't tell what all the possible answers are from `Q[X]`. For Slack I can read them off the diagram. For the game they're `Yes`, `No` and `Unknown`. That's another thing I can supply from the outside.

```scala
trait AnswerSpace[Q[_]]:
  def values[X](q: Q[X]): Vector[X]

given AnswerSpace[Fact] with
  def values[X](q: Fact[X]): Vector[X] = q match
    case Muted       => Vector(true, false)
    case InDnD       => Vector(true, false)
    case DnDOverride => Vector(true, false)
    case Channel     => Preference.values.toVector
    case Mention     => Vector(true, false)

given AnswerSpace[Question] with
  def values[A](q: Question[A]): Vector[A] = q match
    case Question.Observe(_) => Answer.values.toVector
```

I can represent the continuation `X => R` as a table of answers and children. Each branch has its own answer type. Mapping over the branch changes the children but leaves the question and the labels alone.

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

  def choices[Q[_]: AnswerSpace, A, R](q: Q[A])(next: A => R): Branch[Q, R] =
    val answers = summon[AnswerSpace[Q]].values(q)
    require(answers.nonEmpty && answers.distinct.size == answers.size)
    make(q, answers.map(a => a -> next(a)))

  given branchFunctor[Q[_]]: Functor[[R] =>> Branch[Q, R]] with
    def map[A, B](b: Branch[Q, A])(f: A => B): Branch[Q, B] = b.map(f)

import Branch.choices
```

With that representation, `TreeF` is just an `Either` of a leaf value or a branch. The fixpoint `Fix[[R] =>> Either[A, Branch[Q, R]]]` looks familiar, too. It's the shape of `Free`, this time over a functor of explicit branches rather than questions. I'll call the single layer `View`.

```scala
type View[Q[_], A, R] = Either[A, Branch[Q, R]]
type Tree[Q[_], A] = Free[[R] =>> Branch[Q, R], A]
type Model = Tree[Fact, Boolean]
```

`Leaf(a)` becomes `Free.pure(a)`, a layer of children becomes `Free.roll(branch)`, and `tree.resume.swap` gives me the layer back as a `View`.

Can I recover this tree from the program I already wrote? `Free.mapK` requires a `Q[X] => Branch[Q, X]`, for any answer type `X`. The table is just the possible answers, each pointing to itself. The program's own continuations tell me what happens next.

```scala
def tabulate[Q[_]: AnswerSpace, A](program: Free[Q, A]): Tree[Q, A] =
  type B[R] = Branch[Q, R]
  Free.defer[B, A](
    program.mapK(new (Q ~> B):
      def apply[X](q: Q[X]): B[X] = choices(q)(identity)
    )
  )
```

```scala
val slackTree = tabulate(slackProgram)
val gameTree  = tabulate(program)
```

The transformation maps `Observe(Musician)` to the table `Yes -> Yes`, `No -> No`, `Unknown -> Unknown`. The continuation in `program` supplies the Bayesian update. Resuming the tree gives the question and its three continuations. The checks recover all 233 paths and replay each one against the original program, checking the questions and the final guess.

Two qualifications. Finite answers don't guarantee a finite game. Removing a question on every turn does. And if a question returns an `Int` but its table only allows 0 and 1, `foldMap` will happily accept 2. The tree evaluator, `run`, reports `InvalidAnswer` in that case.

`run` asks for one layer at a time and follows the edge matching the answer. It accepts a `Q ~> F` just like `foldMap`, so the very same `Writer` interpreter works here too.

```scala
val (taken, checked) = run(slackTree)(explain(readFacts)).run
assert(taken == steps && checked == Right(sent))
```

### Unfold the tree

I've recovered a tree from a program. Can I get the same tree from the diagram directly? I can give each stage of the flowchart a name and describe where to go for each answer. The type of a single layer will be `View[Fact, Boolean, R]`. I'll fix the question and leaf types and leave the recursive position open, since it's going to change.

```scala
type L[R] = View[Fact, Boolean, R]

enum Stage:
  case Start, CheckDnD, CheckOverride, CheckChannel, CheckMention
  case Finish(result: Boolean)

import Stage.*
```

What do I need from a given `Stage`? An `L[Stage]` - either I'm done, or I have a question with another `Stage` for each of its answers. Droste calls that function a `Coalgebra[L, Stage]`.

```scala
val next = Coalgebra[L, Stage] {
  case Start => Right(choices(Muted)(a => if a then Finish(false) else CheckDnD))
  case CheckDnD => Right(choices(InDnD)(a => if a then CheckOverride else CheckChannel))
  case CheckOverride => Right(choices(DnDOverride)(a => if a then CheckChannel else Finish(false)))
  case CheckChannel => Right(choices(Channel) {
    case Preference.Everything => Finish(true)
    case Preference.Mentions => CheckMention
  })
  case CheckMention => Right(choices(Mention)(a => Finish(a)))
  case Finish(result) => Left(result)
}
```

`next(Start)` gives me a question and two *destinations*. I can ask for the next layer by applying the very same function to each of those names. The recursive calls replace the `Stage`s with finished `Model`s, so I can put the resulting layer together with `Free`.

```scala
def build(s: Stage): Model = next(s) match
  case Left(a)  => Free.pure(a)
  case Right(b) => Free.roll[[R] =>> Branch[Fact, R], Boolean](b.map(build))
```

### Fold the tree

Now let's look at the original recursive `choose` again. I want to end up with a `Boolean`, so suppose somebody's done all the recursive calls for me. Instead of a branch of trees, I have a branch of outcomes. What's left is a function from `L[Boolean]` to `Boolean`. Droste calls that an `Algebra[L, Boolean]`.

```scala
def select(ask: Fact ~> Id): Algebra[L, Boolean] = Algebra {
  case Left(result) => result
  case Right(b) =>
    val answer = ask(b.question)
    b.edges.find(_._1 == answer).get._2
}
```

The `.get` relies on the closed enums and the exhaustive table. The general evaluator checks for answers outside the declared domain.

The tree traversal itself doesn't care what the algebra returns, so I can abstract over its result type. All it does is expose one layer, recursively process the children and pass the resulting layer to the supplied algebra.

```scala
def collapse[A](tree: Model)(alg: Algebra[L, A]): A = tree.resume.swap match
  case Left(a)  => alg(Left(a))
  case Right(b) => alg(Right(b.map(child => collapse(child)(alg))))
```

There's the other half of Rúnar's trick. We got rid of the interpreter's dependency on `Facts` by passing in the function answering questions. Now we've extracted the recursion from the interpreter, too. What's specific to interpreting Slack's notification decision is entirely contained in `select(readFacts)`.

### Build it, tear it down, fuse the two

Read `build` and `collapse` side by side. Both map over the children. In one direction I supply a function of type `Stage => L[Stage]` and a way of putting a finished layer together. In the other I supply a way of taking a layer apart and a function of type `L[A] => A`.

Nothing about that recursion depends on `Stage`, `L` or the particular representation of the tree. If I abstract over them, the two operations I need are

```scala
// ana  (S => F[S]) => (F[T] => T) => S => T
// cata (T => F[T]) => (F[A] => A) => T => A
```

Droste calls the operations `F[T] => T` and `T => F[T]` `Embed` and `Project`, respectively. For our `Free` tree we've already worked out what they have to do.

```scala
given Project[L, Model] with
  def coalgebra = Coalgebra(tree => tree.resume.swap)

given Embed[L, Model] with
  def algebra = Algebra {
    case Left(a) => Free.pure(a)
    case Right(b) => Free.roll[[R] =>> Branch[Fact, R], Boolean](b)
  }
```

Mapping over `L` means mapping over the right side of the `Either` and then over the branch's children. I'll come back to the `Traverse` instance when we get to `hyloM`. With those instances in scope, here's the experiment I wanted to do in the first place.

```scala
val tree = ana[L, Stage, Model](Start)(next)
val result = cata(tree)(select(readFacts)) // false
```

What if I only care about the decision? I build a layer solely to take it apart again. If I inline the construction and subsequent projection, all that's left is the coalgebra, the algebra and the recursion between them. I've taken off the Droste wrappers to make the types a bit easier to read.

```scala
def fused[F[_]: Functor, S, A](s: S)(grow: S => F[S])(join: F[A] => A): A =
  join(Functor[F].map(grow(s))(child => fused(child)(grow)(join)))
```

There's my `hylo`! I don't even need to say what kind of tree I would have constructed.

```scala
assert(hylo(Start)(next)(select(readFacts)) == result)
```

The checks compare all 32 combinations of facts. They also verify that `ana` and `tabulate` produce the same paths, and that the one recorded by `Writer` is the one selected by the facts.

### What about asking my son?

Can I do the same thing with the guessing game? In Slack the seed was a position in the diagram. Here it's the state of the game. The code in `step` already tells me how to pick the question and update the game for each answer.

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

Compare this with the Slack coalgebra. Where `choices(Muted)` had two possible `Stage`s, `choices(Question.Observe(attr))` has three possible `Game`s. One tree ends in notification outcomes, the other in guesses. The business of building and consuming the tree hasn't changed.

`select` was a function from `L[Boolean]` to `Boolean`. If I try to write the same interpreter for the game, it can't give me a `Guess` without asking a question. It gives me an `IO[Guess]`. What happens to my nice little `hylo` when there's an `IO` involved?

```scala
// step  : S => M[F[S]]
// join  : F[A] => M[A]
// hyloM : S => M[A]
```

Enter `hyloM`. The implementation of our pure operations actually uses this with `Eval` to trampoline the recursion. There's a detail here I managed to gloss over in the definition of `fused`. In order to pass the results to `join`, I now have to get from `F[M[A]]` to `M[F[A]]`. Hence the `Traverse`. The final implementation replaces our earlier `Functor` for `Branch` with a `Traverse` that traverses the vector of children, keeping the labels. For the whole layer, we compose it with the one for `Either`.

```scala
given viewTraverse[Q[_], A]: Traverse[[R] =>> View[Q, A, R]] =
  Traverse[[R] =>> Either[A, R]].compose[[R] =>> Branch[Q, R]]
```

Suppose I keep all three children and ask the question in the algebra, much like I did in `select`. To get to the point where I can ask “Is your character a musician?”, `hyloM` with `IO` has to sequence the three child games. I'll be asking my son the follow-up questions before he's had a chance to answer the first one!

There's a rather neat alternative. Go back to the ordinary `hylo` and make the *result* of the fold an `IO[Guess]`.

```scala
val chooseOne = Algebra[L, IO[Guess]] {
  case Left(guess) => IO.pure(guess)
  case Right(b) => console(b.question).flatMap { a =>
    b.edges.find(_._1 == a).get._2
  }
}
```

`hylo(initial)(next)(chooseOne)` builds an action that asks a question before running the selected child. That's the order I got from `program.foldMap(console)` in the first place. Both work. The nice thing about the program is that I can run it with `explain(yes)` or hand it to `tabulate` when I want to inspect all the alternatives.

## One more path

Back to Slack. Instead of assuming I know the whole policy, what if I start with just the four paths we picked at the beginning? I'd like to construct the tree out of those paths.

I'm in Do Not Disturb. I haven't muted the channel. You've overridden DnD. Do I get the message?

I supplied the extra branches in my original tree. Given only those four paths? Beats me. I haven't written that path yet.

The original `Tree` required a `Boolean` at every leaf. Fortunately we abstracted over the result type a while ago. `None` means we haven't supplied that path yet. `Some(false)` means we did, and decided to suppress the notification.

```scala
type Policy[Q[_], A] = Tree[Q, Option[A]]
type Model = Policy[Fact, Boolean]
```

Remember the steps `Writer` recorded when I was in DnD? Pair them with the result and I've got one of the four rows of my table.

```scala
final case class Path[Q[_], A](steps: Vector[Step[Q, ?]], result: A)

val dndPath = Path(steps, sent)
// Path(Vector(Step(Muted,false), Step(InDnD,true), Step(DnDOverride,false)), false)
```

What came out of one interpreter is now the input to a tree builder.

I know how to build the tree for one path already. Its seed is the remaining steps, if I'm still on that path. `Some(Nil)` means I matched the entire path. `None` means I took a wrong turn somewhere, and the answer on that branch is unspecified.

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

Even an uncovered branch has a trace. If I mute the channel, the very first answer takes me off the DnD path.

```scala
val muted = reader(Facts(muted = true))
val (prefix, decision) = run(onePath)(explain(muted)).run
// (Vector(Step(Muted,true)), Right(None))
```

For more than one path, I'd like to start at an uncovered leaf and insert the paths one by one. If two paths share a prefix, I need to follow the existing questions until I get to the place where they diverge, rather than build and merge a fresh tree every time. If I reach an existing outcome, I must check that it agrees with the new path.

### How much of the diagram have I drawn?

As I add paths, I want to see what's still unspecified. There are two sorts of leaves now, covered ones and holes. I already know how to consume the tree; I just need another algebra. I'll count the question nodes as well, so I can see how much of the policy I've built.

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

When I'm extending a policy, a total is only so useful. I'd like to know which branches still have holes, not just the total at the root. On the way back up through the fold I've already computed those stats. Rather than throw them away, I can keep them with the corresponding layer.

```scala
case class Counted(stats: Stats, children: L[Counted])

def rollCounted(layer: L[Counted]): Counted =
  Counted(statistics(layer.map(_.map(_.stats))), layer)
```

This looks familiar, too. The recursion is showing up in `L[Counted]`, and I never use anything specific about `Stats` or `L` in the act of keeping the annotation. I only need an algebra and a way to map over the children. Abstracting over those two types gives me

```scala
case class Annotated[F[_], M](head: M, tail: F[Annotated[F, M]])
```

Unlike `Free`, where the `A` is only at a leaf, this has an `M` at every node. With an `Eval` around `tail` it's Cats' `Cofree`.

```scala
def annotateLayer[F[_]: Functor, M](
    alg: Algebra[F, M]
): Algebra[F, Cofree[F, M]] =
  Algebra(layer => Cofree(alg(layer.map(_.head)), Eval.now(layer)))
```

`annotateLayer(statistics)` has precisely the type of algebra I need to put together a layer of the annotated tree. That's an `Embed`. To take a layer apart, I can just ask for `tail.value`. That's a `Project`.

```scala
def cachedEmbed[F[_]: Functor, M](alg: Algebra[F, M]): Embed[F, Cofree[F, M]] =
  new Embed[F, Cofree[F, M]]:
    def algebra = annotateLayer(alg)

given cachedProject[F[_], M]: Project[F, Cofree[F, M]] with
  def coalgebra = Coalgebra(_.tail.value)
```

Use the same summary algebra throughout, as the type of the annotation alone doesn't tell me what I counted.

Let's return to inserting paths. Suppose I add the missing override path for someone who wants every message. The DnD-off subtree is not part of that edit; it should stay as it is. Adding the same path twice shouldn't change the policy at all. I'd like the same insertion logic to work whether my tree is plain `Free` or annotated `Cofree`: I know how to take apart and put together a layer of both.

What would I actually do at the first fork? I want to leave the yes branch of `Muted` alone and continue down the no branch with the rest of my path. `insert` marks the children like this, once it's checked the question and the answer.

```scala
val marked = b.mapWithAnswer { (a, child) =>
  (child, Option.when(Step(b.question, a) == first)(tail))
}
```

The old child stays put. Next to it I put the remaining work, if any. If I get to an uncovered leaf with questions still remaining, I'll introduce a new fork; if the path is finished, I can install its outcome. If it's already covered, I can either keep what I've got or report a conflict. The comparison here assumes that equal questions have the same answer type, which holds for these enums. See [the Haskell version](haskell/src/Decisions.hs) for a way of asking for evidence of that.

I spent some time looking for a recursion scheme that would let me do this. Then I looked at the type of the edit.

```scala
enum Edit[F[_], T, R]:
  case Keep()
  case Replace(layer: F[T])
  case Descend(children: F[(T, Option[R])])
```

**What if the thing I'm unfolding is the edit?**

`Keep` and `Replace` have no recursive positions. In `Descend` I keep the old child next to an optional bit of work. The `Traverse` instance visits each edge and recurses only on the `Some`s. This time that's precisely what I want `hyloM` to do.

On the way down, `R` is the old child and the remaining steps. A conflicting outcome fails the edit in `EitherT[Eval, Error, A]`. On the way up, `R` is an `Option[T]`. Now the two `Option`s are telling me two different things.

| Child result | What happened |
|---|---|
| `None` | I didn't visit the child. |
| `Some(None)` | I visited it and nothing changed. |
| `Some(Some(t))` | Use the new subtree `t`. |

Only the last case requires me to rebuild the parent. The embedding computes its new annotation from the children's heads. Here's where the types land in `edit`.

```scala
type Check[A] = EitherT[Eval, E, A]
type Seed     = (T, S)
type Layer[R] = Edit[F, T, R]

// step: CoalgebraM[Check, Layer, Seed]
// join: Algebra[Layer, Option[T]]
val result = scheme.hyloM(join.lift[Check], step).apply((root, initial))
result.value.value.map(_.getOrElse(root))
```

One subtlety. If I supply a different layer to `Descend` and none of the children changes, that layer gets thrown away. For an unconditional change I have to use `Replace`.

`compose` starts with a single uncovered leaf and folds over the paths with `insert`. It needs both operations because each insertion inspects an existing tree before putting it back together.

```scala
type Cached = Cofree[L, Stats]
given statsEmbed: Embed[L, Cached] = cachedEmbed(statistics)

val plain  = compose[Fact, Boolean, Model](paths)
val cached = compose[Fact, Boolean, Cached](paths)
```

The fifth path rebuilds three existing questions, adds a fourth and fills one leaf. The other subtrees are shared between versions of the policy.

| Policy | Covered leaves | Holes | Uncovered contexts out of 32 | New annotations for the edit |
|---|---:|---:|---:|---:|
| Four paths | 4 | 2 | 6 | – |
| Add override for Everything | 5 | 2 | 4 | 5 |
| Add it again | 5 | 2 | 4 | 0 |

Why are there still two holes? I've replaced one hole with a question. I supplied an answer for Everything. I'm still missing Mentions.

These are ordered paths. Insertion order can vary, but two paths that share a prefix must agree on the next question. And a path that asks whether the channel is muted twice and requires different answers is structurally possible and unreachable in a fixed context. That's why the checks also compare all 32 contexts against a separate specification.

## Will it float?

What started out as modelling Slack's notifications turned into a way of modelling another problem entirely. I wanted to try a third one. Would Zainab's [Titanic example](https://github.com/zainab-ali/titanic) fit?

This time I don't know the paths. I have a bunch of passengers and I know who survived. I'd like to learn a tree from those examples that will predict the outcome for a passenger it hasn't seen before.

As with Slack, a question says what kind of answer to expect. For example, the ticket-class question has three possible answers. The outcome of the tree is a prediction with the training counts that led to it. Here's just the ticket-class portion of the domain; I've omitted the other passenger fields and feature questions.

```scala
enum Ticket:
  case First, Second, Third

enum Label:
  case Survived, Died

enum Question[A]:
  case TicketClass extends Question[Ticket]
  // Other questions include gender, age bracket, family size, cabin and port.

case class Counts(survived: Int, died: Int):
  def size = survived + died
  def majority: Label = if survived > died then Label.Survived else Label.Died
  def errors = math.min(survived, died)

case class Example(passenger: Passenger, label: Label)
case class Prediction(label: Label, counts: Counts)

type Model = Tree[Question, Prediction]
type L[R] = View[Question, Prediction, R]
```

`Passenger.answer` supplies the corresponding feature, and `AnswerSpace[Question]` supplies its possible values. The choices in the tree aren't known in advance, though. The seed is a set of labelled rows, the remaining features and a fallback prediction.

```scala
case class Training(rows: Vector[Example], remaining: Vector[Question[?]], fallback: Label)
```

The information gain function from the guessing game works unchanged. In one case the joint distribution is over characters and possible answers, weighted by the current posterior. In the other it's over survival labels and observed answers, obtained by counting rows. Pick the most informative feature, partition the rows by answer and remove that feature. A pure group, or a group with no useful split, becomes a leaf.

I'll keep the features in a vector called `questions` and use two little functions to get the training statistics.

```scala
def counts(rows: Vector[Example]): Counts =
  val yes = rows.count(_.label == Label.Survived)
  Counts(yes, rows.size - yes)

def gain[X](rows: Vector[Example], q: Question[X]): Double =
  Information.gain(Distribution.checked(rows.map(e => (e.label, e.passenger.answer(q)) -> 1.0)))
```

Here's the bit of the coalgebra that does the splitting. Once I've chosen, say, the ticket class, I need a training set for each of First, Second and Third, even if nobody in the current sample travelled third class.

```scala
private def split[X](q: Question[X], state: Training, fallback: Label): L[Training] =
  val groups = state.rows.groupBy(_.passenger.answer(q))
  val next = state.remaining.filterNot(_ == q)
  Right(choices(q)(a => Training(groups.getOrElse(a, Vector.empty), next, fallback)))
```

There's our old friend `choices`. In Slack I put the name of the next stage against each answer. Here I put a smaller training problem. All that's left for the coalgebra is the rule for picking the next question or deciding to stop.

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

To make a prediction, I can use the same single-path evaluator from Slack, with `reader(passenger): Question ~> Id` reading the passenger's features instead of notification settings. I now have a classifier. The tree I get from my training set has 89 leaves.

### A smaller tree

The trouble with greedily splitting until I can't find a useful feature is that the tree can fit the peculiarities of the training sample. I'd like to see whether a smaller tree predicts unseen passengers at least as well. That means removing questions from the tree while leaving the rest alone.

For each split I can calculate the extra training errors I'd make by replacing the whole subtree with a majority prediction, divided by the number of leaves I'd remove. This is the cost of pruning that split per removed leaf. I need the total counts, the number of leaves and errors under each node to compute its cost. I also want the smallest pruning cost anywhere in a subtree, so that when I look at a node I know whether I need to visit it at all.

```scala
case class Cost(counts: Counts, leaves: Int, risk: Int, alpha: Double, minAlpha: Double)

val summarize = Algebra[L, Cost] {
  case Left(prediction) => leafCost(prediction.counts)
  case Right(b) => forkCost(b.edges.map(_._2))
}
```

Here `leafCost` gives me one leaf and its minority count as the number of errors (a leaf itself can't be pruned). `forkCost` sums the children's counts, leaves and errors, computes `alpha = (counts.errors - risk).toDouble / (leaves - 1)`, and sets `minAlpha` to the minimum of it and the children's minima.

That's another annotation, like the coverage statistics in Slack. To annotate an existing tree, all I need is the fold with the embedding we wrote earlier.

```scala
def annotate[F[_]: Traverse, T, M](tree: T)(alg: Algebra[F, M])
    (using Project[F, T]): Cofree[F, M] =
  cata(tree)(annotateLayer(alg))
```

I can first construct the plain classifier and annotate it with `summarize`. But every time I train a classifier for pruning I'm going to do this. The only thing that needs to change about the unfold is what I do when I put a layer together. So I'll abstract over its embedding, rather than write a second training function.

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

The first line builds a tree and folds it. In the second, `ana` uses the annotated embedding from Slack, so the `hylo` underneath computes each cost as it builds the node. The tests compare every node.

On each pass I prune all the splits with the weakest cost, using the old costs, then recompute costs at the affected ancestors.

Which leaves me with three possibilities. The subtree contains no candidate, the current node is a candidate, or I have to go looking for candidates in its children.

Here's `pruneAt`. This time I don't have any remaining steps to pass down, so the state is `Unit`. And there's no such thing as a conflicting path, so the error type is `Nothing`.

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

The same edit that added a question to Slack just removed one from a classifier.

### Did the smaller tree do any good?

I used a [seven-column extract](titanic-features.csv) of [Zainab's data](https://github.com/zainab-ali/titanic/blob/master/src/main/resources/original.csv). Her [README](https://github.com/zainab-ali/titanic#the-dataset) credits Vanderbilt. The extract omits names and post-event fields, combines family counts and records cabin presence. See the [upstream project licence](TITANIC-LICENSE.txt). The split is fixed at 785 training, 262 validation and 262 test rows. Of ten candidates I picked the one with the most correct validation predictions, breaking ties in favour of fewer leaves.

| Model | Leaves | Validation | Test |
|---|---:|---:|---:|
| Greedy | 89 | 200/262 | 206/262 |
| Selected | 10 | 200/262 | 208/262 |

Two more correct predictions sounds rather uninteresting. The two trees actually disagreed on 20 passengers. Pruning fixed 11 mistakes and introduced nine. I'd take the smaller tree on the validation tie alone.

This is one split with some fairly consequential modelling choices. The parser assigns 263 missing ages to Adult and two missing ports to Southampton. Twelve leaves have no training rows. They inherit a prediction and count towards the size penalty. A greedy search also misses interactions when neither feature is useful individually.

Looking back at the little `hylo` I wanted to write in the first place, I'd expected the interesting part to be getting from a flowchart to a yes or a no. The distinction between interpreting all branches and following a path became much clearer once I had to ask another person the questions.

What I hadn't anticipated was that I'd use the same idea, this time with `hyloM` over a description of an edit, to decide which parts of the tree I could leave alone.

## Running the examples

The code above develops the model in steps. The runnable version uses the final, shared abstractions, rather than keeping every intermediate type around.

* [Slack warm-up](src/FromSlack.scala) and [composing Slack's notification policy](src/Slack.scala)
* [Akinator](src/Akinator.scala)
* [Titanic](src/Titanic.scala)
* [The shared decision tree machinery](src/Decisions.scala), [recursion schemes](src/Schemes.scala) and [information gain](src/Information.scala)

From the root of the repository, with [Scala CLI](https://scala-cli.virtuslab.org/) installed:

```sh
scala-cli run .                 # check all three examples
scala-cli run . -- --play       # y, n or ?
scala-cli run . -- --deep       # also exercise a tree 10,000 levels deep
scala-cli run . -- --bonus      # four more recursion schemes
```

---

**Still here?** [The bonus chapter](bonus/README.md) compares alternative ways of doing the same pruning edit and shows how to compute a path-length statistic without enumerating the paths. There's also a [Haskell version](haskell/README.md) if you'd like to see which bits disappear when the language is lazy.
