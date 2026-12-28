import cats.{Id, Monad, ~>}
import cats.free.Free
import cats.effect.IO
import higherkindness.droste.Algebra
import Information.Distribution
import Decisions.*, Decisions.given
import Schemes.*, Schemes.given

/** Small Akinator-style Bayesian guessing game with typed attributes and answers. */
object Akinator:

  // --- Domain model ---

  enum Attribute(val prompt: String):
    case Real extends Attribute("Is your character a real person?")
    case Musician extends Attribute("Is your character a musician?")
    case Guitar extends Attribute("Does your character play guitar?")
    case Male extends Attribute("Is your character male?")
    case Metal extends Attribute("Is your character associated with heavy metal?")
    case Scientist extends Attribute("Is your character a scientist?")

  enum Answer derives Finite:
    case Yes, No, Unknown

  enum Character:
    case Hetfield, Mercury, Einstein, Stark, Hermione, Swift

  enum Question[A]:
    case Observe(attribute: Attribute) extends Question[Answer]

  import Attribute.*
  import Character.*
  import Answer.*

  given (Question ~> Finite) with
    def apply[A](q: Question[A]): Finite[A] = q match
      case Question.Observe(_) => summon[Finite[Answer]]

  case class Profile(character: Character, likelihoods: Map[Attribute, Double]):
    require(likelihoods.values.forall(p => p > 0 && p < 1))
    def pYes(attr: Attribute): Double = likelihoods.getOrElse(attr, 0.5)

  private val Y = 0.99
  private val N = 0.01

  private def profile(
      c: Character,
      real: Double,
      musician: Double,
      guitar: Double,
      male: Double,
      metal: Double,
      scientist: Double
  ): Profile =
    Profile(c, Map(
      Real -> real,
      Musician -> musician,
      Guitar -> guitar,
      Male -> male,
      Metal -> metal,
      Scientist -> scientist
    ))

  val profiles = Vector(
    profile(Hetfield, Y, Y, Y, Y, Y, N),
    profile(Mercury, Y, Y, 0.3, Y, N, N),
    profile(Einstein, Y, N, N, Y, N, Y),
    profile(Stark, N, N, N, Y, N, Y),
    profile(Hermione, N, N, N, N, N, N),
    profile(Swift, Y, Y, Y, N, N, N)
  )

  // --- Game state and Free program ---

  case class Guess(character: Character, confidence: Double)

  case class Game(posterior: Distribution[Profile], remaining: Vector[Attribute]):
    require(posterior.entries.map(_._1.character).distinct.size == posterior.entries.size)

    def best: Guess =
      val (p, probability) = posterior.entries.maxBy(_._2)
      Guess(p.character, probability)

    def update(q: Attribute, answer: Answer): Game =
      require(remaining.contains(q))
      val next = answer match
        case Unknown => posterior
        case _ => posterior.condition { p =>
          if answer == Yes then p.pYes(q) else 1 - p.pYes(q)
        }.fold(e => sys.error(e.toString), identity)
      copy(posterior = next, remaining = remaining.filterNot(_ == q))

    // Information gain over Yes/No answers; Unknown adds no evidence.
    def informationGain(q: Attribute): Double =
      val joint = posterior.entries.flatMap { (p, w) =>
        Vector(
          (p.character, Yes) -> (w * p.pYes(q)),
          (p.character, No)  -> (w * (1 - p.pYes(q)))
        )
      }
      Information.gain(Distribution.checked(joint))

  val initial = Game(Distribution.checked(profiles.map(_ -> 1.0)), Attribute.values.toVector)
  type L[R] = Layer[Question, Guess, R]
  type Program[R] = Free[Question, R]

  def step(game: Game): Program[Either[Game, Guess]] =
    if game.best.confidence >= 0.95 then Free.pure(Right(game.best))
    else Information.best(game.remaining)(game.informationGain) match
      case None => Free.pure(Right(game.best))
      case Some((attr, _)) =>
        Free.liftF[Question, Answer](Question.Observe(attr))
          .map(a => Left(game.update(attr, a)))

  def build(next: Game => Program[Either[Game, Guess]]): Program[Guess] =
    Free.defer[Question, Guess](Monad[Program].tailRecM(initial)(next))

  val program = build(step)
  val tree = tabulate(program)

  // --- Interpreters ---

  def simulated(target: Profile): Question ~> Id =
    new (Question ~> Id):
      def apply[A](q: Question[A]): A = q match
        case Question.Observe(attr) => if target.pYes(attr) >= 0.5 then Yes else No

  private def ask(attr: Attribute): IO[Answer] =
    IO.blocking(scala.io.StdIn.readLine(s"${attr.prompt} [y/n/?] ")).flatMap {
      case null => IO.raiseError(new java.io.EOFException)
      case line => line.trim.toLowerCase match
        case "y" | "yes"     => IO.pure(Yes)
        case "n" | "no"      => IO.pure(No)
        case "?" | "unknown" => IO.pure(Unknown)
        case _               => ask(attr)
    }

  val console = new (Question ~> IO):
    def apply[A](q: Question[A]): IO[A] = q match
      case Question.Observe(attr) => ask(attr)

  def play(): IO[Unit] =
    program.foldMap(console)
      .flatMap(g => IO.println(f"My guess: ${g.character} (${g.confidence * 100}%.2f%%)"))
      .recoverWith { case _: java.io.EOFException => IO.println("Game ended.") }

  def check(): Unit =
    // 1. Every character is identified and tabulated evaluation only expands the chosen path.
    for target <- profiles do
      var expanded = 0
      var transitioned = 0
      val traced = tabulate(build { g =>
        expanded += 1
        step(g).map { result =>
          if result.isLeft then transitioned += 1
          result
        }
      })
      assert(expanded == 0 && transitioned == 0)

      val ask = simulated(target)
      val (steps, guess) = program.foldMap(explain(ask)).run
      val asked = steps.map(_.question match
        case Question.Observe(attr) => attr)

      assert(program.foldMap(ask) == guess)
      assert(run(traced)(explain(ask)).run == (steps, Right(guess)))
      assert(guess.character == target.character)
      assert(asked.distinct == asked && expanded == asked.size + 1 && transitioned == asked.size)
      println(f"  ${guess.character}%-9s ${guess.confidence * 100}%.2f%% via ${asked.mkString(" -> ")}")

    // 2. Abstaining on every question preserves the uniform prior and breaks ties by order.
    val abstain = new (Question ~> Id):
      def apply[A](q: Question[A]): A = q match
        case Question.Observe(_) => Unknown
    val tied = program.foldMap(abstain)
    assert(tied.character == profiles.head.character && math.abs(tied.confidence - 1.0 / profiles.size) < 1e-9)

    val (first, bits) = Information.best(initial.remaining)(initial.informationGain).get
    assert(first == Musician && math.abs(bits - 0.9192068641) < 1e-9)

    // 3. Lazy root expansion, tree size, and exhaustive replay of all 233 paths.
    val size = Algebra[L, Int] {
      case Left(_) => 1
      case Right(b) => 1 + b.edges.map(_._2).sum
    }
    var expansions = 0
    val root = tabulate(build { g =>
      expansions += 1
      step(g)
    })
    assert(expansions == 0)
    assert(root.resume.left.toOption.exists(_.edges.size == 3) && expansions == 1)

    val total = cata(tree)(size)
    val allGuessPaths = pathsOf(tree.map(Option(_)))
    assert(allGuessPaths.forall(p => p.steps.map(_.question).distinct.size == p.steps.size))
    assert(allGuessPaths.forall(p => p.result.confidence.isFinite && p.result.confidence <= 1.0))
    assert(total == 1 + (allGuessPaths.size - 1) / 2 * 3)

    for path <- allGuessPaths do
      var i = 0
      val replay = new (Question ~> Id):
        def apply[X](q: Question[X]): X = q match
          case Question.Observe(_) =>
            val recorded = path.steps(i)
            assert(recorded.question == q)
            i += 1
            recorded.answer match
              case a: Answer => a
              case _ => sys.error("Invalid recorded answer")
      assert(program.foldMap(explain(replay)).run == (path.steps, path.result))

    val depth = allGuessPaths.map(_.steps.size).max
    assert((total, allGuessPaths.size, depth) == (349, 233, 6))
    println(f"Guessing model: $first scores $bits%.4f bits. $total nodes, ${allGuessPaths.size} guesses, maximum depth $depth.")
