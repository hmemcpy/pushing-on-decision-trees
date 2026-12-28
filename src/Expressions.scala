import cats.{Functor, Monad, ~>}
import cats.free.Free
import cats.syntax.all.*

/** Boolean expression AST built on Free[BoolAlg, V], where flatMap substitutes variables. */
object Expressions:

  enum BoolAlg[+A]:
    case Lit(value: Boolean)
    case And(x: A, y: A)
    case Or(x: A, y: A)
    case Not(x: A)

  import BoolAlg.*

  given Functor[BoolAlg] with
    def map[A, B](op: BoolAlg[A])(f: A => B): BoolAlg[B] = op match
      case Lit(b)    => Lit(b)
      case And(x, y) => And(f(x), f(y))
      case Or(x, y)  => Or(f(x), f(y))
      case Not(x)    => Not(f(x))

  type Expr[V] = Free[BoolAlg, V]

  def variable[V](v: V): Expr[V] = Free.pure(v)
  def literal[V](b: Boolean): Expr[V] = Free.roll[BoolAlg, V](Lit(b))

  extension [V](a: Expr[V])
    def unary_! : Expr[V] = Free.roll[BoolAlg, V](Not(a))
    def &&(b: Expr[V]): Expr[V] = Free.roll[BoolAlg, V](And(a, b))
    def ||(b: Expr[V]): Expr[V] = Free.roll[BoolAlg, V](Or(a, b))

  /** A typed question paired with a Boolean predicate on its answer. */
  final case class Test[Q[_], A](question: Q[A], accepts: A => Boolean):
    def run[F[_]: Functor](ask: Q ~> F): F[Boolean] = ask(question).map(accepts)

  // Expr[Boolean] can also be an F[Boolean]. Keep evaluation distinct from building syntax.
  extension [F[_]](a: F[Boolean])
    def notM(using Functor[F]): F[Boolean] = a.map(!_)
    def andM(b: => F[Boolean])(using Monad[F]): F[Boolean] = a.ifM(b, false.pure[F])
    def orM(b: => F[Boolean])(using Monad[F]): F[Boolean] = a.ifM(true.pure[F], b)

  /** The by-name right operands keep skipped subexpressions from calling ask, even in Id. */
  def interpret[Q[_], F[_]: Monad](expr: Expr[Test[Q, ?]])(ask: Q ~> F): F[Boolean] =
    def go(e: Expr[Test[Q, ?]]): F[Boolean] = e.resume match
      case Right(t)       => t.run(ask)
      case Left(Lit(b))   => b.pure[F]
      case Left(Not(a))   => go(a).notM
      case Left(And(a,b)) => go(a).andM(go(b))
      case Left(Or(a,b))  => go(a).orM(go(b))
    go(expr)
