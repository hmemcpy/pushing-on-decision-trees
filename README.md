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

[Slack](#should-i-get-a-notification) · [Akinator](#is-your-character-a-musician) · [Back to Slack](#one-more-path) · [Titanic](#will-it-float) · [Running the examples](#running-the-examples)

## Should I get a notification?

Here's the diagram in question. I found it, of all places, in an article called [*Reducing Slack’s memory footprint*](https://slack.engineering/reducing-slacks-memory-footprint/).

[![Slack’s flowchart for deciding whether to notify a user about a message, including muted channels, thread subscriptions, Do Not Disturb and notification preferences](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)](https://d34u8crftukxnk.cloudfront.net/slackpress/prod/sites/7/0_PV_09olld6K1l8jQ.png)

Let's take just the top few questions. I've set my channel preferences to receive everything and, for the time being, I'll ignore threads. I have three yes/no questions and a number of possible outcomes.

```scala
enum Question:
  case Muted, InDnD, DnDOverride

enum Outcome:
  case SendEverything, SendMention, SuppressMuted, SuppressDnD
```

At any point in the flowchart I'm either done, in which case I have an outcome, or I have a question to ask. If it's a yes/no question, I'll need two more trees to tell me what to do depending on the answer.

```scala
enum SlackTree:
  case Done(result: Outcome)
  case Ask(q: Question, yes: SlackTree, no: SlackTree)
```

Which gives me a way of writing down those first three questions.

```scala
import Question.*, Outcome.*, SlackTree.*

val notifications =
  Ask(Muted, Done(SuppressMuted),
    Ask(InDnD,
      Ask(DnDOverride, Done(SendEverything), Done(SuppressDnD)),
      Done(SendEverything)))
```

Where do I get the answers from? In this case I know the relevant settings when a message arrives. I'll keep them in a `Context`. To ask it a question, I give it a `Question` and it gives me a `Boolean`.

```scala
case class Context(muted: Boolean, dnd: Boolean, overrideDnD: Boolean):
  def answer(q: Question): Boolean = q match
    case Muted       => muted
    case InDnD       => dnd
    case DnDOverride => overrideDnD
```

Which means I can use the same tree for any context.

```scala
def decide(tree: SlackTree, ctx: Context): Outcome = tree match
  case Done(result) => result
  case Ask(q, yes, no) => decide(if ctx.answer(q) then yes else no, ctx)
```

If I'm in DnD and you override it, I get the message. If I've muted the channel, you can override DnD to your heart's content.

If you've seen Rúnar Bjarnason's excellent talk [*The Interpreter Pattern Revisited*](https://www.youtube.com/watch?v=hmX2s3pe_qk), the `Context` argument might look suspiciously familiar! `decide` is essentially the `interpret(Context)` method from the GoF book.

But what do I actually do with `ctx` in this function? The only thing I need from it is a way to answer a question. In his talk, Rúnar gets rid of the context as a special construct by supplying the functions needed to interpret an expression. When he gets to Boolean expressions with variables, the interpreter takes a function for looking up a variable's value. I can do the same thing here.

```scala
def decide(tree: SlackTree)(ask: Question => Boolean): Outcome = tree match
  case Done(result) => result
  case Ask(q, yes, no) => decide(if ask(q) then yes else no)(ask)

val ctx = Context(muted = false, dnd = true, overrideDnD = false)
val result = decide(notifications)(ctx.answer)
```

`decide` no longer needs to know anything about a `Context`. In fact, I could call it with `_ => true` or a lookup in a map of questions to answers. The context is just one way of supplying that function.

There's a recursive data type and a recursive function operating on it. I can see where the fold might come from. I've cheated somewhat with the unfold, having written out the entire tree by hand.

### How much of this is Slack?

Look at how `decide` treats an `Outcome`. It never inspects it! The distinction between `SuppressMuted` and `SuppressDnD` is important to Slack, but all the interpreter does with either one is return it. A different set of outcomes wouldn't change the structure of the tree or the way we traverse it. Let's make that a type parameter.

```scala
enum Decision[A]:
  case Done(result: A)
  case Ask(q: Question, yes: Decision[A], no: Decision[A])
```

What about the two children? Scroll down a bit in the diagram. What's the answer to “What are the user's notification preferences for this channel?” I'm going to have a hard time answering that with a yes or a no.

Up until now, every question returned a `Boolean`. I rather like the idea of encoding what sort of answer a question expects in the question's type. Let's give `Question` a type parameter.

```scala
enum Preference:
  case Everything, Mentions

enum Question[A]:
  case Muted       extends Question[Boolean]
  case InDnD       extends Question[Boolean]
  case DnDOverride extends Question[Boolean]
  case Channel     extends Question[Preference]
  case Mention     extends Question[Boolean]
```

This changes the function that interprets a question. The old `Question => Boolean` will no longer do. Given a `Question[Preference]` I need a `Preference`, but given a `Question[Boolean]` I need a `Boolean`. My context can still answer both.

```scala
case class Context(muted: Boolean = false, dnd: Boolean = false,
                   overrideDnD: Boolean = false,
                   preference: Preference = Preference.Everything,
                   mention: Boolean = false):
  def answer[X](q: Question[X]): X = q match
    case Muted       => muted
    case InDnD       => dnd
    case DnDOverride => overrideDnD
    case Channel     => preference
    case Mention     => mention
```

Previously I could simply pass `ctx.answer` as a `Question => Boolean`. I now need to pass a polymorphic function with the same relationship between its input and output types as this method. A `Question[?] => Any` would lose that relationship. Cats' `FunctionK`, written `Question ~> Id`, is just what I need. I'll wrap the method in one and call it `reader`, because all it does is read from the context.

```scala
def reader(ctx: Context): Question ~> Id =
  new (Question ~> Id):
    def apply[X](q: Question[X]): X = ctx.answer(q)
```

And what do I do about `yes` and `no`? Instead of naming the children, I could replace them with a function. Give me the answer to the question and I'll give you the rest of the tree. The type of the answer, `X`, is local to `Ask`.

```scala
enum Decision[A]:
  case Done(result: A)
  case Ask[A, X](q: Question[X], next: X => Decision[A]) extends Decision[A]

def decide[A](tree: Decision[A])(ask: Question ~> Id): A = tree match
  case Decision.Done(result) => result
  case Decision.Ask(q, next) => decide(next(ask(q)))(ask)
```

Given a tree, I can now call `decide(tree)(reader(ctx))`, just as I used to call `decide(notifications)(ctx.answer)`.

That works nicely for `decide`. But I wanted to be able to *build* a tree first, without having to supply the user's notification settings. With `next` being a function, how do I get the subtrees for all the possible answers?

In Slack's case I happen to know all the possible values of `X`. I can apply the function to each of them and keep the results.

```scala
def alternatives[R](next: Preference => R): Vector[(Preference, R)] =
  Preference.values.toVector.map(a => a -> next(a))
```

I can do the same for a Boolean. The only thing that changes is the set of possible answers. This is different from the `ask` function, which gives me the particular answer for one context. To build the tree I need the whole set. I don't need to know anything about the question type itself, as long as it can tell me which answers it admits. That's enough to abstract over `Question` as a type constructor `Q[_]`.

```scala
trait AnswerSpace[Q[_]]:
  def values[X](question: Q[X]): Vector[X]

given AnswerSpace[Question] with
  def values[X](q: Question[X]): Vector[X] = q match
    case Muted       => Vector(true, false)
    case InDnD       => Vector(true, false)
    case DnDOverride => Vector(true, false)
    case Channel     => Preference.values.toVector
    case Mention     => Vector(true, false)
```

I now have a question of type `Q[X]` and a table of answers of type `Vector[(X, R)]`. I'd like to keep the two together. I'd also like to be able to put a question about the channel immediately after a question about DnD, so I can't have the type of the first answer appearing in the type of the entire tree.

I'll call that a `Branch`.

```scala
sealed abstract class Branch[Q[_], R] private ():
  type X
  val question: Q[X]
  val edges: Vector[(X, R)]
```

Each branch gets to choose its own `X`. I can still look up an answer because I know that the question and the keys in *that particular table* agree on the type.

`choices(q)(f)` is our little `alternatives` function generalised to any such question. We enumerate the answers and apply `f` to each of them. Here's a sketch of the constructor.

```scala
object Branch:
  private def make[Q[_], A, R](q: Q[A], children: Vector[(A, R)]): Branch[Q, R] =
    new Branch[Q, R]:
      type X = A
      val question = q
      val edges = children

  def choices[Q[_]: AnswerSpace, A, R](q: Q[A])(f: A => R): Branch[Q, R] =
    val answers = summon[AnswerSpace[Q]].values(q)
    require(answers.nonEmpty && answers.distinct.size == answers.size)
    make(q, answers.map(a => a -> f(a)))

import Branch.choices
```

In the full implementation the constructor also validates edge tables supplied by the caller.

Let's put the tree back together.

```scala
enum DecisionTree[Q[_], A]:
  case Done(result: A)
  case Ask(branch: Branch[Q, DecisionTree[Q, A]])
```

### Abstract over the recursive bit

In `DecisionTree` there's still one place where we're talking about the tree itself. This is exactly the step Rob takes when he replaces the recursive type of a professor's students with a type parameter in [`ProfF`](https://github.com/tpolecat/cofree/blob/sbtb/tut/slides.html). Let's do the same thing. Instead of `Branch[Q, DecisionTree[Q, A]]` I can have a `Branch[Q, R]`.

```scala
enum DecisionF[Q[_], A, R]:
  case Done(result: A)
  case Ask(branch: Branch[Q, R])
```

We don't have a tree anymore. We have the description of a *single layer*. If I put a tree back in for `R`, though, I can get back the structure I started with. I'd like to say `type DecisionTree[Q[_], A] = DecisionF[Q, A, DecisionTree[Q, A]]`. Scala won't let me write a recursive type alias, but I can put the recursion in a case class, just as Rob did.

```scala
case class DecisionTree[Q[_], A](layer: DecisionF[Q, A, DecisionTree[Q, A]])
```

Look at `DecisionF` again. It's a sum of an `A` and a `Branch[Q, R]`. Do I need a new data type for that? I'll use `Either` and call this one-layer view of the tree `View`.

```scala
type View[Q[_], A, R] = Either[A, Branch[Q, R]]

case class DecisionTree[Q[_], A](layer: View[Q, A, DecisionTree[Q, A]])
```

The only remaining reference to `Q` in that description of a layer is in `Branch[Q, R]`. For a fixed `Q`, a branch is a type constructor in `R`. I can abstract over that type constructor, too. Inlining `View` and replacing `[R] =>> Branch[Q, R]` with `F[_]` gives me this.

```scala
case class DecisionTree[F[_], A](layer: Either[A, F[DecisionTree[F, A]]])
```

Hang on. If I were using Rob's `Fix`, I'd write `Fix[[R] =>> Either[A, F[R]]]`. I recognise that particular fixpoint from his talk (and from the end of Rúnar's Interpreter talk). This is the shape of `Free`! A value at a leaf, or an `F` containing more of the same structure. In our case the `F` describes a question together with its answer-labelled children.

To use it, `Branch` needs a `Functor` in its recursive position. To map it, all I have to do is apply a function to the children while leaving the question and the answer labels alone. Let's add a method to `Branch`.

```scala
def map[B](f: R => B): Branch[Q, B] =
  Branch.make(question, edges.map((a, r) => a -> f(r)))
```

I don't need my `DecisionTree` definition after all. The `Functor` for this particular `F` is just that method.

```scala
given branchFunctor[Q[_]]: Functor[[R] =>> Branch[Q, R]] with
  def map[A, B](b: Branch[Q, A])(f: A => B): Branch[Q, B] = b.map(f)
```

And I can use Cats' `Free`.

```scala
type Tree[Q[_], A] = Free[[R] =>> Branch[Q, R], A]
type Model = Tree[Question, Outcome]
```

`Done(a)` becomes `Free.pure(a)`, and a whole branch of subtrees becomes `Free.roll(branch)`. Conversely, `resume` on Cats' `Free` returns an `Either` of the branch and the result, in the opposite order to our `View`. In other words, we've already got the two operations for constructing and taking apart a layer of our tree.

### Unfold the tree

We can finally get back to the original problem. When building the Slack tree I don't need to provide entire subtrees for each question. I can give each stage of the flowchart a name and describe where to go for each answer. The type of a single layer will be `View[Question, Outcome, R]`. I'll fix the question and leaf types and leave the recursive position open, since it's going to change.

```scala
type L[R] = View[Question, Outcome, R]

enum Stage:
  case Start, CheckDnD, CheckOverride
  case Finish(result: Outcome)

import Stage.*
```

What do I need from a given `Stage`? An `L[Stage]` - either I'm done, or I have a question with another `Stage` for each of its answers. Droste calls that function a `Coalgebra[L, Stage]`.

```scala
val next = Coalgebra[L, Stage] {
  case Start => Right(choices(Muted)(a => if a then Finish(SuppressMuted) else CheckDnD))
  case CheckDnD => Right(choices(InDnD)(a => if a then CheckOverride else Finish(SendEverything)))
  case CheckOverride => Right(choices(DnDOverride)(a =>
    if a then Finish(SendEverything) else Finish(SuppressDnD)))
  case Finish(result) => Left(result)
}
```

`next(Start)` gives me a question and two *destinations*. I can ask for the next layer by applying the very same function to each of those names. The recursive calls replace the `Stage`s with finished `Model`s, so I can put the resulting layer together with `Free`.

```scala
def build(s: Stage): Model = next(s) match
  case Left(a)  => Free.pure(a)
  case Right(b) => Free.roll[[R] =>> Branch[Question, R], Outcome](b.map(build))
```

### Fold the tree

Now let's look at `decide` again. I want to end up with an `Outcome`, so suppose somebody's done all the recursive calls for me. Instead of a branch of trees, I have a branch of outcomes. What's left is a function from `L[Outcome]` to `Outcome`. Droste calls that an `Algebra[L, Outcome]`.

```scala
def select(ask: Question ~> Id): Algebra[L, Outcome] = Algebra {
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

There's the other half of Rúnar's trick. We got rid of the interpreter's dependency on `Context` by passing in the function answering questions. Now we've extracted the recursion from the interpreter, too. What's specific to interpreting Slack's notification decision is entirely contained in `select(ask)`.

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
    case Right(b) => Free.roll[[R] =>> Branch[Question, R], Outcome](b)
  }
```

Mapping over `L` means mapping over the right side of the `Either` and then over the branch's children. The stack-safe implementation uses `Traverse`, which I'll come back to. With those instances in scope, here's the experiment I wanted to do in the first place.

```scala
val ask = reader(Context(dnd = true))
val tree = ana[L, Stage, Model](Start)(next)
val result = cata(tree)(select(ask))           // SuppressDnD
```

What if I only care about the decision? I build a layer solely to take it apart again. If I inline the construction and subsequent projection, all that's left is the coalgebra, the algebra and the recursion between them. I've taken off the Droste wrappers to make the types a bit easier to read.

```scala
def fused[F[_]: Functor, S, A](s: S)(grow: S => F[S])(join: F[A] => A): A =
  join(Functor[F].map(grow(s))(child => fused(child)(grow)(join)))
```

There's my `hylo`! I don't even need to say what kind of tree I would have constructed.

```scala
assert(hylo(Start)(next)(select(ask)) == result)
```

So, yes. It works. The checks compare the original recursive function, the two passes and the fused version on all eight combinations of settings. The actual implementation uses `Eval` for stack safety.

There's a catch, though. Suppose I've muted the channel. How many questions does the original `decide` ask? One. How many times does the fused version call `ask`?

Three.

In this strict fold the children have already been evaluated by the time `select` gets to choose one. I've saved myself the intermediate tree. I'd also quite like to save myself the work.

## Is your character a musician?

The reason I got back to that old Slack problem in the first place is somewhat unexpected. I was trying to explain to my son how [Akinator](https://akinator.com/) works. You think of a character and the genie asks you questions until, somewhat annoyingly, it guesses who you're thinking of.

I had a go at implementing something like it in Scala. I wasn't thinking about Slack or recursion schemes at all. I was mostly curious how the genie knows which question to ask next.

I have no idea what the actual genie does. In my little guessing game each character has a profile assigning a probability to each yes answer. I ask the question with the highest expected information gain, update the probabilities using Bayes' rule and remove the question. An unknown answer simply removes it. Once the best candidate reaches 95% or I run out of questions, I make a guess. Three of my six characters are musicians, so as it happens the most informative first question is about musicians (about 0.92 bits).

Rather than using strings to represent the questions and answers, I can model them like so.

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

`Distribution` is a little helper for keeping a normalised distribution. `Game` has three operations: `best: Guess`, `informationGain(attr: Attribute): Double` and `update(attr: Attribute, a: Answer): Game`. The bit that chooses the most informative attribute doesn't care where the answers come from. Here's a perfectly reasonable way of playing the game.

```scala
def playDirect(game: Game)(ask: Attribute => IO[Answer]): IO[Guess] =
  if game.best.confidence >= 0.95 then IO.pure(game.best)
  else Information.best(game.remaining)(game.informationGain) match
    case None => IO.pure(game.best)
    case Some((attr, _)) =>
      ask(attr).flatMap(a => playDirect(game.update(attr, a))(ask))
```

At this point the questions and answers started looking suspiciously familiar. In the Slack example I had a question called `Muted` whose answer was a `Boolean`, and a question called `Channel` whose answer was a `Preference`. Here I had a question about an `Attribute`, whose answer was an `Answer`.

Was I modelling a decision tree again?

I can give the questions in the guessing game the same shape as the Slack ones, even though every question in this game happens to have the same answer type.

```scala
enum Question[A]:
  case Observe(attribute: Attribute) extends Question[Answer]

given AnswerSpace[Question] with
  def values[A](q: Question[A]): Vector[A] = q match
    case Question.Observe(_) => Answer.values.toVector
```

And here's the more interesting bit. Remember the `Q[_]` and the `A` we abstracted over in Slack?

```scala
type SlackLayer[R] = View[Slack.Question, Slack.Outcome, R]
type L[R]          = View[Question, Guess, R]
```

In Slack I knew the flowchart ahead of time. Here the next question depends on all the answers I've received so far. But I don't need to know how a question was selected in order to model the decision. I need the question and a way of producing the next state for each answer. The code in `playDirect` already tells me how to do both.

```scala
val next = Coalgebra[L, Game] { game =>
  if game.best.confidence >= 0.95 then Left(game.best)
  else Information.best(game.remaining)(game.informationGain) match
    case None => Left(game.best)
    case Some((attr, _)) =>
      Right(choices(Question.Observe(attr))(a => game.update(attr, a)))
}
```

Compare this with the Slack coalgebra. Where `choices(Muted)` had two possible `Stage`s, `choices(Question.Observe(attr))` has three possible `Game`s. One tree ends in notification outcomes, the other in guesses. The business of building and consuming the tree hasn't changed.

Which was not at all what I set out to do! There's one rather important difference between the two examples, though. My son's the one supplying the answer. Remember that we abstracted away the context entirely in Slack and passed a `Question ~> Id`. Here I need a `Question ~> IO` instead. I can use the `ask` I already wrote.

```scala
val console = new (Question ~> IO):
  def apply[X](q: Question[X]): IO[X] = q match
    case Question.Observe(attr) => ask(attr)
```

`select` was a function from `L[Outcome]` to `Outcome`. If I try to write the same interpreter for the game, it can't give me a `Guess` without asking a question. It gives me an `IO[Guess]`. What happens to my nice little `hylo` when there's an `IO` involved?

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

I can pass `next` and `chooseOne` to the very same `hylo` I used for Slack. Now only the action selected by his answer gets executed. With an eager coalgebra I'd still have to construct the actions for every possible game state up front. For six attributes I can live with that. With dozens of attributes the number of hypothetical games I'd have to construct can grow exponentially. The [Haskell version](haskell/src/Guessing.hs) gets away with exactly this trick thanks to laziness.

I could just ask the question in the step, as in `playDirect` above, and return a single next state. If I only wanted to play the game, that would do nicely. The reason I started modelling the thing as a tree, though, was that I'd like to see what questions the genie could ask for different answers - for example, to replay a known sequence of answers in a test, or inspect what would happen if my son had answered differently. I want to be able to do that without generating the entire tree every time I play.

### Two uses for Free

Remember that function `X => Decision[A]` I got rid of earlier? Suddenly it looks rather attractive. I'd like to describe a question and what to do with the answer, leaving the business of supplying one until later.

```scala
def observe(attr: Attribute): Free[Question, Answer] =
  Free.liftF[Question, Answer](Question.Observe(attr))
```

In `playDirect` I asked for an `IO[Answer]`. If the act of asking is a `Free[Question, Answer]` instead, I can describe how the answer produces the next game without obtaining it yet. Each step either gives me another game to play or a final guess.

```scala
type Program[R] = Free[Question, R]

def step(game: Game): Program[Either[Game, Guess]] =
  if game.best.confidence >= 0.95 then Free.pure(Right(game.best))
  else Information.best(game.remaining)(game.informationGain) match
    case None => Free.pure(Right(game.best))
    case Some((attr, _)) =>
      observe(attr).map(a => Left(game.update(attr, a)))
```

The type I ended up with is `Game => Program[Either[Game, Guess]]`. There's only one recursive position per answer, and there's nothing to combine on the way back up. In this representation the recursion I need is already a method on `Monad` - `tailRecM`.

```scala
val program = Free.defer[Question, Guess](Monad[Program].tailRecM(initial)(step))
val play = program.foldMap(console)
```

And there's the `foldMap` Rúnar gets to at the end of his talk! This time I'm interpreting a description of a conversation, with `console` supplying the meaning of each question. Earlier, I was interpreting an explicitly branched tree.

The `defer` is deliberate. I don't even want to score the first batch of questions until somebody runs the program.

Try answering yes three times. Musician, male, metal. James Hetfield, with 98.97% confidence. With six hand-picked candidates I too can do impressive things with statistics.

### Where did my tree go?

I can now play the game with a real person or with a simulated character, just by changing the interpreter. But how do I inspect its other possible continuations, or test that every route to a guess stops without repeating a question? What was rather useful about the Slack questions was that I could enumerate the answers. I didn't need that ability to *play*.

```scala
// Describe a conversation
type Program[A] = Free[Question, A]

// Inspect its possible continuations
type GameTree[A] = Free[[R] =>> Branch[Question, R], A]
```

Here's the bit I particularly like. I can turn a `Q[X]` into a `Branch[Q, X]`. What do I put against each possible answer? The answer itself! The rest of the program already knows what to do with it.

```scala
def tabulate[Q[_]: AnswerSpace, A](script: Free[Q, A]): Tree[Q, A] =
  type B[R] = Branch[Q, R]
  Free.defer[B, A](
    script.mapK(new (Q ~> B):
      def apply[X](q: Q[X]): B[X] = choices(q)(identity)
    )
  )
```

The natural transformation here is beautifully uninteresting. For `Observe(Musician)` it produces the table `Yes -> Yes`, `No -> No`, `Unknown -> Unknown`. The continuation in `program` supplies the Bayesian update. I've managed to recover the tree without having to write a second version of the game.

There's a second `defer` around `mapK` because translating the program can otherwise expose the first question immediately. Resuming the translated tree gives me the three suspended continuations. Inspecting that layer performs zero Bayesian updates. Folding the whole thing visits 349 nodes. The checks recover 233 paths and replay every one against the original program, checking each question and the final guess. Replaying can redo the work. Nothing here memoizes it.

Two qualifications. Finite answers don't guarantee a finite game. Removing a question on every turn does. And if a question returns an `Int` but its table only allows 0 and 1, `foldMap` will happily accept 2. The tree evaluator reports `InvalidAnswer` in that case.

Remember my muted channel? We can now run the tree from the first example by following one edge at a time.

```scala
val muted = Slack.Context(muted = true)
val answer = run(tree)(Slack.reader(muted))  // Right(SuppressMuted)
```

And `run` takes the tree and an `ask: Q ~> F` for any `Monad[F]`. Its evaluator asks for one layer with `Project`, obtains the answer and uses `tailRecM` to continue with the selected child. One question. Finally!

## One more path

Back to Slack. I'd written the whole tree out by hand, then turned it into a little state machine. What I'd actually like to do now is take one path through the diagram at a time and compose the policy out of those paths. Let's put the channel preferences back in while we're at it.

| Muted | DnD | Override | Channel preference | Mentioned | Outcome |
|---|---|---|---|---|---|
| Yes | – | – | – | – | SuppressMuted |
| No | Yes | No | – | – | SuppressDnD |
| No | No | – | Everything | – | SendEverything |
| No | No | – | Mentions | Yes | SendMention |

I'm in Do Not Disturb. I haven't muted the channel. You've overridden DnD. Do I get the message?

I knew the answer in my little three-question example. In this table? Beats me. I haven't written that path yet.

The original `SlackTree` required an `Outcome` at every leaf. Fortunately we abstracted over the result type a while ago. `None` means we haven't supplied that path yet. `Some(SuppressDnD)` means we did, and decided to suppress the notification.

```scala
type Policy[Q[_], A] = Tree[Q, Option[A]]
type Model = Policy[Question, Outcome]
```

Here's how I can describe the second row. Just as in `Branch`, the question and the answer have to agree on `X`. I'm quite happy to forget what `X` was once I've paired them up.

```scala
final case class Step[Q[_], X](question: Q[X], answer: X)
final case class Path[Q[_], A](steps: Vector[Step[Q, ?]], result: A)

val dndPath = Path(Vector[Step[Question, ?]](
  Step(Muted, false), Step(InDnD, true), Step(DnDOverride, false)
), SuppressDnD)
```

I know how to build the tree for one path already. Its seed is the remaining steps, if I'm still on that path. `Some(Nil)` means I matched the entire path. `None` means I took a wrong turn somewhere, and the answer on that branch is unspecified.

```scala
type L[R] = View[Question, Option[Outcome], R]
type Cursor = Option[List[Step[Question, ?]]]

def follow(path: Path[Question, Outcome]): Coalgebra[L, Cursor] =
  Coalgebra {
    case None => Left(None)
    case Some(Nil) => Left(Some(path.result))
    case Some(head :: tail) =>
      Right(choices(head.question)(a => Option.when(a == head.answer)(tail)))
  }

val onePath = ana[L, Cursor, Model](Some(dndPath.steps.toList))(follow(dndPath))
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

When I'm extending a policy, a total is only so useful. I'd like to know which branches still have holes, without calculating the same stats again for every subtree. On the way back up through the fold I've already computed those stats. Rather than throw them away, I can keep them with the corresponding layer.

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

Let's return to inserting paths. Suppose I add the missing override path for someone who wants every message. I shouldn't have to rebuild and recount the DnD-off subtree, since none of its decisions have changed. And if I accidentally add the same path twice, I shouldn't have to rebuild anything. I'd like the same insertion logic to work whether my tree is plain `Free` or annotated `Cofree`: I know how to take apart and put together a layer of both.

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

val plain  = compose[Question, Outcome, Model](paths)
val cached = compose[Question, Outcome, Cached](paths)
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

Looking back at the little `hylo` I wanted to write in the first place, I'd expected the interesting part to be getting from a flowchart to a yes or a no. It took all of three questions to discover that I'd ask the lot of them even if the channel was muted.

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
