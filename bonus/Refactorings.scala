import cats.Traverse
import cats.syntax.all.*
import higherkindness.droste.{Algebra, Coalgebra, Embed, Project}
import Decisions.*, Decisions.given
import Schemes.*, Schemes.given

/** Four variations, derived using the same stack-safe operations as the examples. */
object Refactorings:
  def para[F[_]: Traverse, T, A](tree: T)(join: F[(T, A)] => A)
      (using p: Project[F, T]): A =
    type Layer[R] = F[(T, R)]
    given Traverse[Layer] = Traverse[F].compose[[R] =>> (T, R)]
    val step = Coalgebra[Layer, T](t => p.coalgebra(t).map(child => (child, child)))
    hylo(tree)(step)(Algebra[Layer, A](join))

  def zygo[F[_]: Traverse, T, B, A](tree: T)(aux: Algebra[F, B])(
      join: F[(B, A)] => A
  )(using Project[F, T]): A =
    val both = Algebra[F, (B, A)](xs => (aux(xs.map(_._1)), join(xs)))
    cata(tree)(both)._2

  def apo[F[_]: Traverse, S, T](seed: S)(grow: S => F[Either[T, S]])
      (using e: Embed[F, T]): T =
    type Layer[R] = F[Either[T, R]]
    given Traverse[Layer] = Traverse[F].compose[[R] =>> Either[T, R]]
    val join = Algebra[Layer, T](xs => e.algebra(Traverse[F].map(xs)(_.merge)))
    hylo(seed)(Coalgebra[Layer, S](grow))(join)

  def elgot[F[_]: Traverse, S, A](seed: S)(grow: S => Either[A, F[S]])(
      join: Algebra[F, A]
  ): A =
    type Layer[R] = Either[A, F[R]]
    given Traverse[Layer] = Traverse[[R] =>> Either[A, R]].compose[F]
    val finish = Algebra[Layer, A](_.fold(identity, xs => join(xs)))
    hylo(seed)(Coalgebra[Layer, S](grow))(finish)

  def audit(tree: Slack.Cached): Unit =
    import Slack.*
    val fresh = para[L, Cached, Stats](tree) { layer =>
      statistics(layer.map(_.map { (child, recomputed) =>
        assert(child.head == recomputed)
        recomputed
      }))
    }
    assert(tree.head == fresh)

  def totalQuestions(tree: Slack.Model): Int =
    import Slack.*
    zygo[L, Model, Stats, Int](tree)(statistics) {
      case Left(_) => 0
      case Right(b) => b.edges.map { case (_, (stats, depth)) =>
        stats.covered + depth
      }.sum
    }

  // Two ways to perform a single pruning pass. The original costs stay fixed.
  def compare(tree: Titanic.Annotated, threshold: Double): Unit =
    import Titanic.*, Titanic.given
    def skip(t: Annotated) =
      t.head.leaves == 1 || t.head.minAlpha > threshold + 1e-12
    def grow(t: Annotated): L[Annotated] =
      if t.head.alpha <= threshold + 1e-12 then
        val c = t.head.counts
        Left(Prediction(c.majority, c))
      else t.tail.value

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
    verify(tree, expected, byEdge)
    verify(tree, expected, byNode)

  def check(): Unit =
    audit(Slack.cachedProgram)
    import Slack.given
    val revised = insert(Slack.cachedProgram, Slack.overridePath).toOption.get
    audit(revised)
    val depth = totalQuestions(Slack.program)
    assert(depth == 11 && depth == routes(Slack.program).map(_.steps.size).sum)
    import Titanic.*, Titanic.given
    val (training, _, _) = splitSample(read("titanic-features.csv"))
    val model = train[Annotated](training)
    compare(model, -1.0)
    val stages = pruningCandidates(model)
    stages.init.foreach(t => compare(t, t.head.minAlpha))
    println(s"Bonus: both cache audits passed, $depth questions across four routes. " +
      s"apo and elgot agree with edit on a no-op and ${stages.size - 1} pruning passes.")
