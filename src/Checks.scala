import cats.{Id, Monad, ~>}
import cats.free.Free
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import higherkindness.droste.{Algebra, Coalgebra}
import Decisions.*, Decisions.given
import Schemes.*, Schemes.given

/** Shared property checks, domain-boundary tests, and stack-safety stress test. */
object Checks:
  enum Probe[A]:
    case Number extends Probe[Int]

  given (Probe ~> Finite) with
    def apply[A](q: Probe[A]): Finite[A] = q match
      case Probe.Number => Finite(Vector(0, 1))

  def answer(n: Int): Probe ~> Id = new (Probe ~> Id):
    def apply[A](q: Probe[A]): A = q match
      case Probe.Number => n

  def laws(): Unit =
    import Information.*

    // 1. Information gain bounds, scale invariance, and symmetry.
    def gainOf(ps: ((Int, Int), Double)*) = gain(Distribution.checked(ps.toVector))
    assert(gainOf((0, 0) -> 1.0, (1, 1) -> 1.0) == 1.0)
    assert(gainOf((0, 0) -> 3.0, (1, 1) -> 3.0) == 1.0)
    assert(gainOf((0, 0) -> 1.0, (0, 1) -> 1.0, (1, 0) -> 1.0, (1, 1) -> 1.0) == 0.0)

    for w <- Vector(-1.0, Double.NaN, Double.PositiveInfinity, 0.0) do
      assert(Distribution.from(Vector("x" -> w)).isLeft)
    assert(Distribution.from(Vector(0 -> Double.MaxValue, 1 -> Double.MaxValue)) == Left(Invalid.Overflow))
    assert(Information.best(Vector(0.5, Double.NaN))(identity).contains((0.5, 0.5)))

    val random = new scala.util.Random(42)
    for _ <- 1 to 100 do
      val xs = Vector.fill(20)((random.nextInt(3), random.nextInt(4)) -> random.nextDouble())
      val g = gainOf(xs*)
      val scaled = gainOf(xs.map((key, weight) => key -> (weight * 10))*)
      val swapped = gainOf(xs.map((key, weight) => key.swap -> weight)*)
      assert(g >= 0 && math.abs(g - scaled) < 1e-12 && math.abs(g - swapped) < 1e-12)

    // 2. Domain boundaries: foldMap accepts any Int, while tabulated trees reject out-of-domain answers.
    val ask = Free.liftF[Probe, Int](Probe.Number)
    assert(ask.foldMap(answer(2)) == 2 && run(tabulate(ask))(answer(2)).isLeft)

    val path = Path(Vector[Step[Probe, ?]](Step(Probe.Number, 0)), "covered")
    val tree = compose[Probe, String, PartialTree[Probe, String]](Vector(path)).toOption.get
    assert(run(tree)(answer(0)) == Right(Some("covered")))
    assert(run(tree)(answer(1)) == Right(None))
    assert(run(tree)(answer(2)).isLeft)
    assert(Branch.checked(Probe.Number, Vector(0 -> 1, 2 -> 3)) == Left(Error.OutsideDomain))
    assert(compose[Probe, Int, PartialTree[Probe, Int]](Vector(Path(Vector[Step[Probe, ?]](Step(Probe.Number, 2)), 1))).isLeft)
    assert(compose[Probe, Int, PartialTree[Probe, Int]](Vector.empty).exists(t => run(t)(answer(0)) == Right(None)))

    // 3. Visiting every leaf preserves holes. Exporting a partial policy drops only the outer None.
    assert(pathsToLeaves(tree).map(_.result) == Vector(Some("covered"), None))
    assert(pathsOf(tree) == Vector(path))
    val nested: PartialTree[Probe, Option[Int]] = tree.map(_.map(_ => None))
    assert(pathsToLeaves(nested).map(_.result) == Vector(Some(None), None))
    assert(pathsOf(nested).map(_.result) == Vector(None))
    val nullable: Tree[Probe, String] = Free.pure(null)
    assert(pathsToLeaves(nullable).map(_.result) == Vector(null))

  def suspendedLookups(): Unit =
    import Slack.*
    def unused[A]: IO[A] = IO.raiseError(new AssertionError("Read past a muted channel"))
    val lookups = Facts[IO](unused, IO.pure(true), unused, unused, unused, unused)
    val read = reader(lookups)
    assert(policy.fold(read).unsafeRunSync() == Some(false))
    assert(policy.decide(read).unsafeRunSync() == Some(false))
    assert(program.foldMap(read).unsafeRunSync() == Some(false))

  def deep(depth: Int): Unit =
    type L[R] = Layer[Probe, Int, R]
    type T = Tree[Probe, Int]

    val grow = Coalgebra[L, Int] { n =>
      if n <= 0 then Left(n)
      else Right(choices(Probe.Number)(x => if x == 0 then n - 1 else -1))
    }
    val height = Algebra[L, Int] {
      case Left(_) => 0
      case Right(b) => 1 + b.edges.map(_._2).max
    }

    // 1. Eager stack-safe schemes via Eval trampolining.
    val tree = ana[L, Int, T](depth)(grow)
    assert(cata(tree)(height) == depth)
    assert(annotate[L, T, Int](tree)(height).head == depth)
    assert(hylo(depth)(grow)(height) == depth)
    assert(run(tree)(answer(0)) == Right(0))

    // 2. Lazy tabulation defers evaluation until run and replays cleanly on each run.
    var seeds = 0
    var transitions = 0
    type Script[R] = Free[Probe, R]
    def lazyStep(n: Int): Script[Either[Int, Int]] =
      if n <= 0 then Free.pure(Right(n))
      else Free.liftF[Probe, Int](Probe.Number).map { x =>
        transitions += 1
        Left(if x == 0 then n - 1 else -1)
      }

    val lazyTree = tabulate(Free.defer[Probe, Int] {
      seeds += 1
      Monad[Script].tailRecM(depth)(lazyStep)
    })
    assert(seeds == 0 && transitions == 0)
    assert(run(lazyTree)(answer(0)) == Right(0))
    assert(seeds == 1 && transitions == depth)
    assert(run(lazyTree)(answer(0)) == Right(0))
    assert(seeds == 2 && transitions == 2 * depth)

    // 3. Deep policy composition, idempotent re-insertion, and path recovery.
    val path = Path(Vector.fill[Step[Probe, ?]](depth)(Step(Probe.Number, 0)), 7)
    val policy = compose[Probe, Int, PartialTree[Probe, Int]](Vector(path)).toOption.get
    assert(run(policy)(answer(0)) == Right(Some(7)))
    assert(insert(policy, path).exists(_ eq policy))
    assert(pathsOf(policy) == Vector(path))
    println(s"Depth $depth: ana, cata, annotation, hylo, lazy/eager evaluation, insertion, no-op and path recovery passed.")

@main def verifyAllDecisionTrees(args: String*): Unit =
  if args.contains("--traces") then
    import Slack.*, Slack.given
    // Input for the README figures and offline explorer (docs/render.mjs).
    val revised = Policy.checked(paths :+ overridePath).fold(e => sys.error(e.toString), identity)
    for (name, rows) <- List("base" -> leaves, "revised" -> revised.traces)
        path <- rows
    do
      val steps = path.steps.map(s => s"${s.question}=${s.answer}")
      println((Vector(name, path.result.fold("None")(_.toString)) ++ steps).mkString("\t"))
  else if args.headOption.contains("--sudoku") then
    Sudoku.show(args.drop(1).mkString)
  else if args.contains("--play") then Akinator.play().unsafeRunSync()
  else if args.contains("--bonus") then
    Akinator.check()
    Titanic.check("titanic-features.csv", checkFixture = true, showTable = args.contains("--tables"))
    BonusSchemes.check()
    Sudoku.check()
  else
    Checks.laws()
    if args.contains("--tables") then
      import decisions4s.markdown.MarkdownRenderer
      println(MarkdownRenderer.render(Slack.table))
    Slack.check()
    Checks.suspendedLookups()
    if args.contains("--deep") then Checks.deep(10000)
