import cats.{Functor, Monad, ~>}
import higherkindness.droste.{Algebra, Coalgebra, scheme}
import higherkindness.droste.data.Fix
import Decisions.{Error, Path, Step, answers, explain}

/** Unfold rules into a decision tree and fold it with a reader. */
object Policy:

  enum TreeF[Q[_], A, R]:
    case Leaf(value: A)
    case Node[Q[_], A, R, X](question: Q[X], next: X => R) extends TreeF[Q, A, R]
  import TreeF.*

  given [Q[_], A]: Functor[[R] =>> TreeF[Q, A, R]] with
    def map[R, B](layer: TreeF[Q, A, R])(f: R => B): TreeF[Q, A, B] = layer match
      case Leaf(a) => Leaf(a)
      case Node(q, next) => Node(q, next.andThen(f))

  // Id selects one answer. Writer records it. Vector follows every answer.
  def interpret[Q[_], F[_]: Monad, A](ask: Q ~> F): Algebra[[R] =>> TreeF[Q, A, R], F[A]] =
    Algebra {
      case Leaf(a)       => Monad[F].pure(a)
      case Node(q, next) => Monad[F].flatMap(ask(q))(next)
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

  // Act IV derives leaf substitution on the same Fix. No second tree in Policy.
  object Fixed:
    type Tree[Q[_], A] = Fix[[R] =>> TreeF[Q, A, R]]

    def leaf[Q[_], A](a: A): Tree[Q, A] = Fix(Leaf(a))
    def node[Q[_], A, X](q: Q[X], next: X => Tree[Q, A]): Tree[Q, A] =
      Fix(Node(q, next))

    extension [Q[_], A](tree: Tree[Q, A])
      def flatMap[B](f: A => Tree[Q, B]): Tree[Q, B] =
        val replace = Algebra[[R] =>> TreeF[Q, A, R], Tree[Q, B]] {
          case Leaf(a)       => f(a)
          case Node(q, next) => node(q, next)
        }
        scheme.cata(replace).apply(tree)

    def ask[Q[_], X](q: Q[X]): Tree[Q, X] = node(q, x => leaf(x))

/** The seed contains the unconsumed suffixes of compatible, read-once paths.
  * Steps are map keys. Questions and answers need stable equality and hash codes,
  * and equal questions must have the same answer type, as with Schema selectors.
  */
final class Policy[Q[_], A] private (rules: Policy.Rules[Q, A]):
  import Policy.*, Policy.given, TreeF.*
  type L[R] = TreeF[Q, Option[A], R]
  type Seed = Rules[Q, A]

  private val grow = Coalgebra[L, Seed] { remaining =>
    remaining.headOption match
      case None => Leaf(None)
      case Some(rule) => rule.steps.headOption match
        case None => Leaf(Some(rule.result))
        case Some(first) =>
          val groups = remaining.groupMap(_.steps.head)(r => r.copy(steps = r.steps.tail))
          val q = first.question
          Node(q, answer => groups.getOrElse(Step(q, answer), Vector.empty))
  }

  // Mapping a Node composes with next. Only the selected continuations run.
  lazy val tree: Fix[L] = scheme.ana(grow).apply(rules)

  def fold[F[_]: Monad](ask: Q ~> F): F[Option[A]] =
    scheme.cata(interpret[Q, F, Option[A]](ask)).apply(tree)

  def decide[F[_]: Monad](ask: Q ~> F): F[Option[A]] =
    scheme.hylo(interpret[Q, F, Option[A]](ask), grow).apply(rules)

  def traces(using Q ~> Finite): Vector[Path[Q, Option[A]]] =
    decide(explain(answers[Q])).run.map((steps, result) => Path(steps, result))
