import cats.{Functor, Id, ~>}
import cats.free.Free
import higherkindness.droste.{Algebra, Coalgebra, Embed, Project, scheme}
import Decisions.{Error, Path, Step}

/** A question and its continuation describe one layer of a Free program. */
object Policy:
  type Tree[Q[_], A] = Free[Q, A]

  enum Layer[Q[_], A, R]:
    case Done(value: A)
    case Ask[Q[_], A, R, X](question: Q[X], next: X => R) extends Layer[Q, A, R]
  import Layer.*

  given [Q[_], A]: Functor[[R] =>> Layer[Q, A, R]] with
    def map[R, B](layer: Layer[Q, A, R])(f: R => B): Layer[Q, A, B] = layer match
      case Done(a) => Done(a)
      case Ask(q, next) => Ask(q, next.andThen(f))

  given embed[Q[_], A]: Embed[[R] =>> Layer[Q, A, R], Tree[Q, A]] with
    def algebra = Algebra {
      case Done(a) => Free.pure(a)
      case Ask(q, next) => Free.liftF(q).flatMap(next)
    }

  given project[Q[_], A]: Project[[R] =>> Layer[Q, A, R], Tree[Q, A]] with
    def coalgebra = Coalgebra { tree =>
      tree.foldStep[Layer[Q, A, Tree[Q, A]]](
        a => Done(a),
        q => Ask(q, a => Free.pure(a)),
        [X] => (q: Q[X], next: X => Tree[Q, A]) => Ask(q, next)
      )
    }

  def select[Q[_], A](read: Q ~> Id): Algebra[[R] =>> Layer[Q, A, R], A] =
    Algebra {
      case Done(a) => a
      case Ask(q, next) => next(read(q))
    }

  type Rules[Q[_], A] = Vector[Path[Q, A]]

  // At the first divergence two paths must take different arrows from the same diamond.
  // A pairwise check keeps validation independent of the unfold for these small policies.
  def checked[Q[_], A](rules: Rules[Q, A]): Either[Error, Policy[Q, A]] =
    def conflict(a: Path[Q, A], b: Path[Q, A]): Option[Error] =
      a.steps.iterator.zip(b.steps.iterator).find((x, y) => x != y) match
        case Some((x, y)) => Option.when(x.question != y.question)(Error.DifferentQuestions)
        case None if a.steps.size != b.steps.size => Some(Error.PathEndsAtBranch)
        case None => Option.when(a.result != b.result)(Error.ConflictingOutcome)

    val unique = rules.distinct
    if unique.exists(r => r.steps.distinctBy(_.question).size != r.steps.size) then
      Left(Error.RepeatedQuestion)
    else
      val errors = unique.combinations(2).flatMap(pair => conflict(pair(0), pair(1)))
      errors.nextOption().toLeft(new Policy(unique))

/** The seed contains the unconsumed suffixes of compatible, read-once paths.
  * Steps are map keys. Questions and answers need stable equality and hash codes,
  * and equal questions must have the same answer type, as with Schema selectors.
  */
final class Policy[Q[_], A] private (rules: Policy.Rules[Q, A]):
  import Policy.*, Policy.given, Layer.*
  type L[R] = Layer[Q, Option[A], R]
  type Seed = Rules[Q, A]

  private val grow = Coalgebra[L, Seed] { remaining =>
    remaining.headOption match
      case None => Done(None)
      case Some(rule) => rule.steps.headOption match
        case None => Done(Some(rule.result))
        case Some(first) =>
          val groups = remaining.groupMap(_.steps.head)(r => r.copy(steps = r.steps.tail))
          val q = first.question
          Ask(q, answer => groups.getOrElse(Step(q, answer), Vector.empty))
  }

  // Mapping an Ask composes with next. Only the selected continuation runs.
  lazy val tree: Tree[Q, Option[A]] = scheme.ana(grow).apply(rules)
  def fold(read: Q ~> Id): Option[A] = scheme.cata(select[Q, Option[A]](read)).apply(tree)
  def decide(read: Q ~> Id): Option[A] = scheme.hylo(select[Q, Option[A]](read), grow).apply(rules)
