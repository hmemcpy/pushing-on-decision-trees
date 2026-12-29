import cats.Traverse
import cats.syntax.all.*
import higherkindness.droste.{Algebra, Coalgebra, Embed, Project}
import Decisions.*, Decisions.given
import Schemes.*, Schemes.given

/** Bonus recursion schemes (para, zygo, apo, elgot) built on the same stack-safe cata and hylo. */
object BonusSchemes:

  // --- Scheme derivations ---

  /** Paramorphism: folds bottom-up while keeping each original child subtree alongside its folded result. */
  def para[F[_]: Traverse, T, A](tree: T)(join: F[(T, A)] => A)
      (using p: Project[F, T]): A =
    type Layer[R] = F[(T, R)]
    given Traverse[Layer] = Traverse[F].compose[[R] =>> (T, R)]
    val step = Coalgebra[Layer, T](t => p.coalgebra(t).map(child => (child, child)))
    hylo(tree)(step)(Algebra[Layer, A](join))

  /** Zygomorphism: runs an auxiliary fold alongside the main fold in a single pass. */
  def zygo[F[_]: Traverse, T, B, A](tree: T)(aux: Algebra[F, B])(
      join: F[(B, A)] => A
  )(using Project[F, T]): A =
    val both = Algebra[F, (B, A)](xs => (aux(xs.map(_._1)), join(xs)))
    cata(tree)(both)._2

  /** Apomorphism: unfolds top-down, letting a parent short-circuit any edge with a finished subtree. */
  def apo[F[_]: Traverse, S, T](seed: S)(grow: S => F[Either[T, S]])
      (using e: Embed[F, T]): T =
    type Layer[R] = F[Either[T, R]]
    given Traverse[Layer] = Traverse[F].compose[[R] =>> Either[T, R]]
    val join = Algebra[Layer, T](xs => e.algebra(Traverse[F].map(xs)(_.merge)))
    hylo(seed)(Coalgebra[Layer, S](grow))(join)

  /** Elgot algebra: unfolds top-down, letting each node return immediately before producing a layer. */
  def elgot[F[_]: Traverse, S, A](seed: S)(grow: S => Either[A, F[S]])(
      join: Algebra[F, A]
  ): A =
    type Layer[R] = Either[A, F[R]]
    given Traverse[Layer] = Traverse[[R] =>> Either[A, R]].compose[F]
    val finish = Algebra[Layer, A](_.fold(identity, xs => join(xs)))
    hylo(seed)(Coalgebra[Layer, S](grow))(finish)

  // --- Slack zygomorphism ---

  def totalQuestions(tree: SlackPaths.Model): Int =
    import SlackPaths.*
    zygo[L, Model, Stats, Int](tree)(statistics) {
      case Left(_) => 0
      case Right(b) => b.edges.map { case (_, (stats, depth)) =>
        stats.covered + depth
      }.sum
    }

  // --- Three alternative Titanic pruning passes ---

  // A strict para can keep an unchanged child by reference, though it still visits it first.
  final case class Pass(change: Option[Titanic.Annotated], visited: Int)

  def bottomUp(tree: Titanic.Annotated, threshold: Double): Pass =
    import Titanic.*, Titanic.given
    para[L, Annotated, Pass](tree) {
      case Left(_) => Pass(None, 1)
      case Right(b) =>
        val cost = forkCost(b.edges.map(_._2._1.head))
        val visited = 1 + b.edges.map(_._2._2.visited).sum
        val change =
          if cost.alpha <= threshold + 1e-12 then
            val c = cost.counts
            Some(costEmbed.algebra(Left(Prediction(c.majority, c))))
          else if b.edges.exists(_._2._2.change.isDefined) then
            val kids = b.map((old, pass) => pass.change.getOrElse(old))
            Some(costEmbed.algebra(Right(kids)))
          else None
        Pass(change, visited)
    }

  /** Compare para, apo, and elgot against pruneAt on a single simultaneous pruning pass. */
  def compare(tree: Titanic.Annotated, threshold: Double): Unit =
    import Titanic.*, Titanic.given
    def skip(t: Annotated) =
      t.head.leaves == 1 || t.head.minAlpha > threshold + 1e-12
    def grow(t: Annotated): L[Annotated] =
      if t.head.alpha <= threshold + 1e-12 then
        val c = t.head.counts
        Left(Prediction(c.majority, c))
      else t.tail.value

    val pass = bottomUp(tree, threshold)
    val byChild = pass.change.getOrElse(tree)

    val byEdge =
      if skip(tree) then tree
      else apo[L, Annotated, Annotated](tree) { t =>
        grow(t).map(_.map(child => if skip(child) then Left(child) else Right(child)))
      }

    val byNode = elgot[L, Annotated, Annotated](tree) { t =>
      if skip(t) then Left(t) else Right(grow(t))
    }(costEmbed.algebra)

    val expected = pruneAt(tree, threshold)
    def verify(old: Annotated, ref: Annotated, actual: Annotated): Unit =
      if skip(old) then assert(actual eq old)
      assert(actual.head == ref.head)
      (ref.tail.value, actual.tail.value) match
        case (Left(x), Left(y)) => assert(x == y)
        case (Right(x), Right(y)) =>
          val before = old.tail.value.toOption.get
          assert(x.question == y.question && x.edges.map(_._1) == y.edges.map(_._1))
          assert(before.edges.size == x.edges.size)
          before.edges.zip(x.edges).zip(y.edges).foreach {
            case (((_, prev), (_, wanted)), (_, got)) => verify(prev, wanted, got)
          }
        case _ => sys.error("Different pruned tree shapes")

    verify(tree, expected, byChild)
    verify(tree, expected, byEdge)
    verify(tree, expected, byNode)

  def check(): Unit =
    val depth = totalQuestions(SlackPaths.partial)
    assert(depth == 16 && depth == pathsOf(SlackPaths.partial).map(_.steps.size).sum)

    import Titanic.*, Titanic.given
    val (training, _, _) = splitSample(read("titanic-features.csv"))
    val model = train[Annotated](training)
    val noChange = bottomUp(model, -1.0)
    assert(noChange.change.isEmpty)

    val size = Algebra[L, Int] {
      case Left(_) => 1
      case Right(b) => 1 + b.edges.map(_._2).sum
    }
    assert(noChange.visited == cata(model)(size))
    println(s"No-op: para visited ${noChange.visited} nodes. The cached root alone rules out pruning.")

    compare(model, -1.0)
    val stages = pruningCandidates(model)
    stages.init.foreach(t => compare(t, t.head.minAlpha))
    println(s"Bonus: $depth questions across five paths. " +
      s"para, apo and elgot agree with edit on a no-op and ${stages.size - 1} pruning passes.")
